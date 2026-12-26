(ns kala.transactor
  "The standalone transactor: a TCP server owning the database's single
  writer. Peers and clients speak the wire protocol (docs/wire-protocol.md);
  writes serialize through one lock into a single total order, then commit
  to durable storage. Reads run against the transactor's db value, pinned
  to a t (as-of), a since view, or history when the request asks."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [kala.api :as api]
            [kala.core :as core]
            [kala.eid :as eid]
            [kala.storage :as storage]
            [kala.wire :as wire])
  (:import [java.io IOException]
           [java.net InetAddress ServerSocket Socket SocketException SocketTimeoutException]
           [java.nio.channels FileChannel FileLock OverlappingFileLockException]
           [java.nio.file LinkOption OpenOption StandardOpenOption]
           [java.util.concurrent ArrayBlockingQueue BlockingQueue ConcurrentHashMap
            RejectedExecutionException SynchronousQueue ThreadFactory ThreadPoolExecutor TimeUnit]
           [java.util.concurrent.atomic AtomicBoolean AtomicLong]))

;; server state: the single-writer connection atom, the set of active
;; notification listener entries, a registry of speculative db values (from
;; :with) addressable by id, since they have no log presence, a monotonic
;; sequence for speculative ids, the set of accepted client sockets, a stop
;; flag, the optional :connect token — nil means the wire requires no auth —
;; and whether the wire may trigger compaction (:compact true, ADR-0010),
;; plus a bounded window of recent immutable db values so concurrent client
;; reads pinned just behind head stay O(1) instead of triggering cold replay
(defrecord TransactorState [conn listeners speculative spec-seq sockets stopped? token compact? recent-dbs])

(def ^:private max-speculative 100)
(def ^:private max-recent-dbs 128)
(def ^:private listener-queue-capacity 1024)
(def ^:private default-handshake-timeout-ms 10000)
(def ^:private default-max-connections 512)

(defn- remember-recent! [state db]
  (when-let [t (core/db-t db)]
    (swap! (:recent-dbs state)
           (fn [{:keys [order by-t]}]
             (if (contains? by-t t)
               {:order order :by-t (assoc by-t t db)}
               (let [order (conj order t)
                     by-t (assoc by-t t db)]
                 (if (> (count order) max-recent-dbs)
                   (let [evicted (peek order)]
                     {:order (pop order)
                      :by-t (dissoc by-t evicted)})
                   {:order order :by-t by-t})))))))

(defn- prune-recent! [state base-t]
  (swap! (:recent-dbs state)
         (fn [{:keys [order by-t]}]
           (let [kept-order (into clojure.lang.PersistentQueue/EMPTY
                                  (filter #(>= % base-t))
                                  order)
                 kept-by-t (select-keys by-t kept-order)]
             {:order kept-order :by-t kept-by-t}))))

(defn- lookup-recent [state t]
  (when (int? t)
    (let [norm-t (if (eid/tx-eid? t) (eid/eid->t t) t)
          cur-db (api/db (:conn state))
          s (core/db-storage cur-db)
          cached-base (when s (storage/cached-checkpoint-base s))
          base (cond
                 (::core/base-t cur-db) (if (int? cached-base)
                                          (max (::core/base-t cur-db) cached-base)
                                          (::core/base-t cur-db))
                 (int? cached-base) cached-base
                 :else nil)]
      (when-not (and base (< norm-t base))
        (get-in @(:recent-dbs state) [:by-t norm-t])))))

(defn- remember-speculative [state db]
  (let [id (str "w-" (.incrementAndGet ^AtomicLong (:spec-seq state)))]
    (swap! (:speculative state)
           (fn [{:keys [order by-id]}]
             (let [order (conj order id)
                   by-id (assoc by-id id db)]
               (if (> (count order) max-speculative)
                 (let [evicted (peek order)]
                   {:order (pop order)
                    :by-id (dissoc by-id evicted)})
                 {:order order
                  :by-id by-id}))))
    id))

(defn- lookup-speculative [state db-ref]
  (get-in @(:speculative state) [:by-id db-ref]))

(defn- db-at [state {:keys [t since-t history db-ref]}]
  (let [base (if (some? db-ref)
               (let [s (or (lookup-speculative state db-ref)
                           (core/err :db/stale-ref
                                     (str "Unknown or evicted speculative db-ref: " (pr-str db-ref))
                                     {:db-ref db-ref}))]
                 (if (some? t) (api/as-of s t) s))
               (let [db (api/db (:conn state))]
                 (if (some? t)
                   (or (lookup-recent state t)
                       (api/as-of db t))
                   db)))
        with-since (if (some? since-t) (api/since base since-t) base)]
    (if history
      (api/history with-since)
      with-since)))

(defn- ok [body]
  (merge {:status :ok} body))

(defn- fail [kind message extra]
  (merge {:status :error :error kind :message message} extra))

(defn- public-datoms [datoms]
  (mapv #(select-keys % [:e :a :v :tx :added]) datoms))

(defn- close-listener! [listeners {:keys [^Socket sock ^BlockingQueue queue ^AtomicBoolean closed? thread] :as entry}]
  (swap! listeners disj entry)
  (when (.compareAndSet closed? false true)
    (.clear queue)
    (try (.close sock) (catch Exception _))
    (when-some [^Thread t @thread]
      (when (not= t (Thread/currentThread))
        (.interrupt t)))))

(defn- register-listener! [state ^Socket sock out]
  (let [listeners (:listeners state)
        ^BlockingQueue queue (ArrayBlockingQueue. (int listener-queue-capacity))
        closed? (AtomicBoolean. false)
        thread-ref (atom nil)
        entry {:sock sock :out out :queue queue :closed? closed? :thread thread-ref}
        writer (Thread.
                (fn []
                  (try
                    (loop []
                      (when-not (.get closed?)
                        (let [msg (.take queue)]
                          (when-not (.get closed?)
                            (wire/write-msg out msg)
                            (recur)))))
                    (catch InterruptedException _)
                    (catch Exception _
                      (close-listener! listeners entry))
                    (finally
                      (close-listener! listeners entry)))))]
    (reset! thread-ref writer)
    (.setDaemon writer true)
    (swap! listeners conj entry)
    (if (.get ^AtomicBoolean (:stopped? state))
      (do
        (close-listener! listeners entry)
        nil)
      entry)))

(defn- notify! [listeners msg]
  (doseq [{:keys [^BlockingQueue queue ^AtomicBoolean closed?] :as entry} @listeners]
    (when-not (.get closed?)
      (when-not (.offer queue msg)
        (close-listener! listeners entry)))))

;; One handler per op in the wire table (kala.wire/ops); handle-op dispatches
;; by lookup, and the transactor test pins the two key sets equal — an op
;; added to the table without a handler (or the reverse) fails loudly.
(def handlers
  {:connect
   (fn [{:keys [conn token]} msg]
     ;; the token gates before the version check — an unauthenticated
     ;; probe learns nothing about the server's protocol version
     (if-not (wire/token-ok? token (:token msg))
       (fail :protocol/unauthorized
             "Invalid or missing token" {})
       (if (= wire/protocol-version (:protocol-version msg))
         (ok {:protocol-version wire/protocol-version
              :t (api/db-t (api/db conn))})
         (fail :protocol/version-mismatch
               (str "Protocol version mismatch: server "
                    wire/protocol-version ", client " (:protocol-version msg))
               {:server-version wire/protocol-version
                :client-version (:protocol-version msg)}))))

   :db
   (fn [{:keys [conn]} _msg]
     (ok {:t (api/db-t (api/db conn))}))

   :transact
   (fn [state msg]
     (let [report (api/transact (:conn state) (:tx-data msg))]
       (remember-recent! state (:db-after report))
       (notify! (:listeners state) {:notification :tx-completed :t (:t report)})
       (ok {:t (:t report)
            :tx-data (public-datoms (:tx-data report))
            :tempids (:tempids report)})))

   :compact
   (fn [{:keys [conn compact?] :as state} _msg]
     ;; ADR-0010: pruning history over the wire is the operator's opt-in;
     ;; the table flags :is-write?, so this runs under the single-writer
     ;; lock and the report's :t is exact. Not a transaction — listeners
     ;; get no notification.
     (if compact?
       (let [{:keys [t datoms pruned]} (api/compact conn)]
         (prune-recent! state t)
         (ok {:t t :datoms datoms :pruned pruned}))
       (fail :compact/disabled
             "Client compaction is not enabled on this transactor (start it with :compact true)"
             {})))

   :with
   (fn [state msg]
     ;; the api dispatch — every sibling handler's shape; a server-side db
     ;; value takes the same peer branch it always did
     (let [report (api/with (db-at state msg) (:tx-data msg))
           db-ref (remember-speculative state (:db-after report))]
       (ok {:t (:t report)
            :db-ref db-ref
            :tx-data (public-datoms (:tx-data report))
            :tempids (:tempids report)})))

   :q
   (fn [state msg]
     (ok {:rows (apply api/q (:query msg) (db-at state msg) (:args msg))}))

   :pull
   (fn [state msg]
     (ok {:doc (api/pull (db-at state msg) (:pattern msg) (:eid msg))}))

   :datoms
   (fn [state msg]
     (ok {:datoms (public-datoms
                   (api/datoms (db-at state msg) (:index msg) (:components msg)))}))

   :listen
   (fn [_state _msg]
     (ok {:listening true}))})

(defn- handle-op [state msg]
  (if-some [h (get handlers (:op msg))]
    (h state msg)
    (fail :transactor/unknown-op "Unknown op" {:op (:op msg)})))

(defn- handle [state msg]
  (try
    (handle-op state msg)
    (catch clojure.lang.ExceptionInfo e
      (let [kind (or (:kala/error (ex-data e)) :transactor/error)]
        (fail kind
              (.getMessage e)
              (select-keys (ex-data e) (wire/error-data-keys-for kind)))))
    (catch Exception e
      (fail :transactor/error (.getMessage e) {}))))

;; a frame that arrived whole but cannot be read as EDN is refused with a
;; structured reply before the connection closes — the client sees the
;; reader error, not a bare EOF (#32). The frame's :op is unknowable (the
;; canonical poison — a record that pr-str's to an unknown tag — embeds
;; #object prints no EDN reader can pass), so the kind carries no data keys.
(defn- bad-frame-reply [e]
  (fail :protocol/bad-frame
        (or (ex-message (ex-cause e)) (ex-message e) "Unparseable request frame")
        {}))

(defn- handle-connection [state ^java.util.concurrent.locks.ReentrantLock lock ^Socket sock handshake-timeout-ms]
  ;; the protocol requires :connect as the first message on every connection;
  ;; a version mismatch gets its structured error and the connection closes.
  ;; :listen turns the socket into a push channel: the listener joins the set
  ;; before the ack is written so commits immediately after the ack cannot be
  ;; missed, and the writer thread starts right after the ack flushes.
  (try
    (with-open [s sock]
      (when-not (.get ^AtomicBoolean (:stopped? state))
        (.setSoTimeout s (int handshake-timeout-ms))
        (let [handshake-deadline (+ (System/nanoTime)
                                    (.toNanos TimeUnit/MILLISECONDS (long handshake-timeout-ms)))
              in (java.io.BufferedInputStream. (.getInputStream s))
              out (java.io.BufferedOutputStream. (.getOutputStream s))]
          (loop [handshaked? false]
            (let [max-bytes (if handshaked?
                              wire/max-frame-bytes
                              wire/pre-handshake-max-frame-bytes)]
              (when-some [msg (try
                                (if handshaked?
                                  (wire/read-msg in max-bytes)
                                  (wire/read-msg in max-bytes s handshake-deadline))
                                (catch SocketTimeoutException _
                                  nil)
                                (catch clojure.lang.ExceptionInfo e
                                  (wire/write-msg out (bad-frame-reply e))
                                  nil))]
                (let [first-msg? (not handshaked?)
                      reply (cond
                              (and first-msg? (not= :connect (:op msg)))
                              (fail :protocol/connect-required
                                    "First message must be :connect" {:op (:op msg)})

                              first-msg?
                              (handle state msg)

                              ;; kala.wire/ops owns the single-writer invariant:
                              ;; whatever it flags :is-write? serializes here
                              (wire/write-op? (:op msg))
                              (do
                                (.lock lock)
                                (try
                                  (handle state msg)
                                  (finally
                                    (.unlock lock))))

                              :else
                              (handle state msg))]
                  (cond
                    (and (= :listen (:op msg)) (= :ok (:status reply)))
                    (when-some [entry (register-listener! state s out)]
                      (try
                        (wire/write-msg out reply)
                        (.start ^Thread @(:thread entry))
                        (loop []
                          (when-not (neg? (.read in))
                            (recur)))
                        (catch Throwable _
                          (close-listener! (:listeners state) entry))
                        (finally
                          (close-listener! (:listeners state) entry))))

                    :else
                    (do
                      (wire/write-msg out reply)
                      (when (and first-msg? (= :ok (:status reply)))
                        (.setSoTimeout s 0))
                      (when-not (and first-msg? (not= :ok (:status reply)))
                        (recur true)))))))))))
    (catch Exception e
      (when-not (or (.get ^AtomicBoolean (:stopped? state))
                    (instance? SocketException e))
        (println :CONN-ERR (pr-str (ex-data e)) (.getMessage e))))
    (finally
      (.remove ^java.util.Set (:sockets state) sock))))

(defn- validate-pos-int-opt! [opt v]
  (when-not (and (int? v) (pos? v) (<= v Integer/MAX_VALUE))
    (core/err :connect/bad-option
              (str "The transactor " opt " option must be a positive integer")
              {:option opt})))

(defonce ^:private active-store-locks (ConcurrentHashMap.))

(defn- acquire-store-lock! [path]
  (let [dir (io/file path)]
    (.mkdirs dir)
    (let [real-dir (.toRealPath (.toPath dir) (make-array LinkOption 0))
          lock-path (.resolve real-dir ".lock")
          key (str lock-path)
          owner (Object.)]
      ;; Check/claim the canonical lock path in-JVM BEFORE opening FileChannel:
      ;; on POSIX, closing any FileChannel/FD for the same inode immediately
      ;; drops all fcntl FileLocks held by this process on that inode.
      (when-not (nil? (.putIfAbsent ^ConcurrentHashMap active-store-locks key owner))
        (core/err :connect/store-locked
                  (str "Storage directory is already locked: " path)
                  {:path (str path)}))
      (let [ch-ref (atom nil)]
        (try
          (let [ch (FileChannel/open lock-path
                                     (into-array OpenOption
                                                 [StandardOpenOption/CREATE
                                                  StandardOpenOption/WRITE]))
                _ (reset! ch-ref ch)
                lock (try
                       (.tryLock ch)
                       (catch OverlappingFileLockException _ nil))]
            (if lock
              [ch lock key owner]
              (core/err :connect/store-locked
                        (str "Storage directory is already locked: " path)
                        {:path (str path)})))
          (catch Throwable t
            (when-let [^FileChannel ch @ch-ref]
              (try (.close ch) (catch Exception _)))
            (.remove ^ConcurrentHashMap active-store-locks key owner)
            (throw t)))))))

(defn- release-store-lock! [lock-entry]
  (when-let [[^FileChannel ch ^FileLock lk key owner] lock-entry]
    (try
      (try
        (when (and lk (.isValid lk))
          (.release lk))
        (finally
          (when ch
            (try (.close ch) (catch Exception _)))))
      (finally
        (when (and key owner)
          (.remove ^ConcurrentHashMap active-store-locks key owner))))))

(defn start!
  "Start a transactor. Opts: :port (0 picks an ephemeral port), :host,
  :storage (:memory or :file), :path (for file storage), :token (a shared
  secret every :connect must carry — nil, the default, requires no auth;
  a token that is present must be a non-empty string), :compact (true to
  let clients trigger compaction over the wire — the default refuses
  :compact with :compact/disabled; peer-mode api/compact on the
  transactor's own connection is unaffected, ADR-0010),
  :handshake-timeout-ms (default 10000), :max-connections (default 512).
  Returns a map with :port, :stop!, :acceptor, :conn. The transactor owns
  one connection; concurrent client writes serialize through it."
  [{:keys [host port storage path token compact handshake-timeout-ms max-connections]
    :or {port 0
         storage :memory
         compact false
         handshake-timeout-ms default-handshake-timeout-ms
         max-connections default-max-connections}}]
  (when (some? token)
    (when-not (and (string? token) (pos? (.length ^String token)))
      (core/err :connect/bad-token
                "The transactor :token must be a non-empty string" {})))
  (when-not (boolean? compact)
    (core/err :connect/bad-option
              "The transactor :compact option must be true or false"
              {:option :compact}))
  (validate-pos-int-opt! :handshake-timeout-ms handshake-timeout-ms)
  (validate-pos-int-opt! :max-connections max-connections)
  (when (and (= :file storage) (not path))
    (core/err :connect/missing-path "File storage requires :path" {}))
  ;; a truthy non-boolean would silently invert operator intent on the one
  ;; irreversible op, so it is refused above; this one only advises
  (when (and compact (not token))
    (println :WARN ":compact true without a :token — any client that reaches"
             "the wire may prune history (ADR-0010)"))
  (let [store-lock (when (= :file storage)
                     (acquire-store-lock! path))
        server-ref (atom nil)
        executor-ref (atom nil)]
    (try
      (let [conn (api/connect (if (= :file storage)
                                {:storage :file :path path}
                                {:storage storage}))
            sockets (ConcurrentHashMap/newKeySet)
            stopped? (AtomicBoolean. false)
            stop-done (promise)
            init-db (api/db conn)
            init-t (core/db-t init-db)
            recent-dbs (atom (if init-t
                               {:order (conj clojure.lang.PersistentQueue/EMPTY init-t)
                                :by-t {init-t init-db}}
                               {:order clojure.lang.PersistentQueue/EMPTY :by-t {}}))
            state (->TransactorState conn
                                     (atom #{})
                                     (atom {:order clojure.lang.PersistentQueue/EMPTY :by-id {}})
                                     (AtomicLong. 0)
                                     sockets
                                     stopped?
                                     token
                                     (boolean compact)
                                     recent-dbs)
            lock (java.util.concurrent.locks.ReentrantLock.)
            server (ServerSocket. port 50 (InetAddress/getByName (or host "127.0.0.1")))
            _ (reset! server-ref server)
            executor (ThreadPoolExecutor. 0 (int max-connections) 60 TimeUnit/SECONDS
                                          (SynchronousQueue.)
                                          (reify ThreadFactory
                                            (newThread [_ r]
                                              (doto (Thread. r) (.setDaemon true)))))
            _ (reset! executor-ref executor)
            acceptor (Thread.
                      (fn []
                        (loop []
                          (when-not (or (.isClosed server) (.get stopped?))
                            (try
                              (let [sock (.accept server)]
                                (if (.get stopped?)
                                  (try (.close sock) (catch Exception _))
                                  (do
                                    (.add sockets sock)
                                    (if (.get stopped?)
                                      (do
                                        (.remove sockets sock)
                                        (try (.close sock) (catch Exception _)))
                                      (try
                                        (.execute executor #(handle-connection state lock sock handshake-timeout-ms))
                                        (catch RejectedExecutionException _
                                          (.remove sockets sock)
                                          (try (.close sock) (catch Exception _))))))))
                              (catch SocketException _)
                              (catch IOException _
                                (when-not (or (.isClosed server) (.get stopped?))
                                  (try (Thread/sleep 50) (catch InterruptedException _)))))
                            (recur)))))]
        (.setDaemon acceptor true)
        (.start acceptor)
        {:port (.getLocalPort server)
         :server server
         :conn conn
         :acceptor acceptor
         :stop! (fn []
                  (when (.compareAndSet stopped? false true)
                    (try
                      (try (.close server) (catch Exception _))
                      (doseq [entry @(:listeners state)]
                        (close-listener! (:listeners state) entry))
                      (doseq [^Socket s (vec sockets)]
                        (try (.close s) (catch Exception _)))
                      (.shutdownNow executor)
                      (doseq [^Socket s (vec sockets)]
                        (try (.close s) (catch Exception _)))
                      (.clear sockets)
                      (let [terminated?
                            (let [deadline (+ (System/nanoTime) (.toNanos TimeUnit/SECONDS 5))]
                              (loop [interrupted? false]
                                (let [rem (- deadline (System/nanoTime))]
                                  (if (<= rem 0)
                                    (do (when interrupted? (.interrupt (Thread/currentThread)))
                                        false)
                                    (let [res (try
                                                [:ok (.awaitTermination executor rem TimeUnit/NANOSECONDS)]
                                                (catch InterruptedException _
                                                  [:interrupted false]))]
                                      (if (= :interrupted (res 0))
                                        (recur true)
                                        (do (when interrupted? (.interrupt (Thread/currentThread)))
                                            (res 1))))))))]
                        (if terminated?
                          (release-store-lock! store-lock)
                          (when store-lock
                            (println :STOP-WARN "Executor did not terminate within 5s; keeping store lock pinned"))))
                      (finally
                        (deliver stop-done true))))
                  @stop-done
                  nil)})
      (catch Throwable t
        (when-let [^ServerSocket s @server-ref]
          (try (.close s) (catch Exception _)))
        (when-let [^ThreadPoolExecutor ex @executor-ref]
          (.shutdownNow ex))
        (release-store-lock! store-lock)
        (throw t)))))

(defn parse-config
  "The transactor config file: EDN map with :host, :port, :storage, :path,
  :token (a shared secret every client must carry; generate one with e.g.
  `openssl rand -hex 32`), and :compact (true to let clients compact the
  store over the wire)."
  [s]
  (edn/read-string s))

(defn -main [config-path & _]
  (let [config (parse-config (slurp config-path))
        {:keys [port ^Thread acceptor stop!]} (start! config)]
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. ^Runnable #(try (stop!) (catch Throwable _))))
    (println "Transactor listening on" port "storage" (:storage config))
    (.join acceptor)))
