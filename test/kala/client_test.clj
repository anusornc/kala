(ns kala.client-test
  "Client-mode coverage the peer-only suites cannot provide: the full
  time-travel surface over the wire, transaction-completion notifications,
  the explicit peer-only boundary, error-data parity across the wire, and
  the wire's refusal discipline — an unparseable frame gets a structured
  :protocol/bad-frame reply before the connection closes (#32)."
  (:require [clojure.test :refer [deftest is testing]]
            [kala.api :as api]
            [kala.client :as client]
            [kala.eid :as eid]
            [kala.storage :as storage]
            [kala.storage.memory :as memory]
            [kala.transactor :as tx]
            [kala.test-util :refer [define! install-tx-fn! write-raw-frame!]]
            [kala.wire :as wire]))

(defn- tmp-dir []
  (str (java.nio.file.Files/createTempDirectory
        (str "kala-client-" (java.util.UUID/randomUUID))
        (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- start-transactor! []
  (tx/start! {:storage :file :path (tmp-dir) :port 0}))

(defn- q-set [db q & inputs]
  (set (map first (apply api/q q db inputs))))

(deftest time-travel-over-the-wire
  (let [t (start-transactor!)
        conn (client/connect {:host "127.0.0.1" :port (:port t)})]
    (try
      (define! conn "n" :person/name :db.type/string)
      (define! conn "a" :person/age :db.type/long)
      (let [r1 (api/transact conn [[:db/add "alice" :person/name "Alice"]
                                   [:db/add "alice" :person/age 30]])
            alice (get (:tempids r1) "alice")
            tx2 (:t r1)
            _ (api/transact conn [[:db/add "bob" :person/name "Bob"]
                                  [:db/add "bob" :person/age 25]])
            _ (api/transact conn [[:db/retract alice :person/age 30]])
            db-now (api/db conn)]
        (testing "as-of pins q, pull, and datoms to the past"
          (let [db2 (api/as-of db-now tx2)]
            (is (= #{30} (q-set db2 '[:find ?a :in $ ?p :where [?p :person/age ?a]] alice)))
            (is (= {:person/name "Alice" :person/age 30}
                   (dissoc (api/pull db2 [:person/name :person/age] alice) :db/id)))
            (is (= [30] (mapv :v (api/datoms db2 :eavt [alice (api/entid db2 :person/age)]))))))
        (testing "history shows assertion and retraction with status"
          (let [ages (filter #(= :person/age (:a %))
                             (api/datoms (api/history db-now) :eavt [alice]))]
            (is (= [true false] (mapv :added ages)))))
        (testing "with() runs server-side without storage effect"
          (let [report (api/with db-now [[:db/add "ghost" :person/name "Ghost"]])]
            (is (= 1 (count (q-set (:db-after report)
                                   '[:find ?p :where [?p :person/name "Ghost"]]))))
            (is (= #{} (q-set db-now '[:find ?p :where [?p :person/name "Ghost"]])))))
        (testing "since hides facts from t and earlier"
          (let [db-since (api/since db-now tx2)]
            (is (= 1 (count (q-set db-since '[:find ?p :where [?p :person/name "Bob"]]))))
            (is (= #{} (q-set db-since '[:find ?n :in $ ?p :where [?p :person/name ?n]] alice))))))
      (finally ((:stop! t))))))

(deftest notifications-push-tx-completions
  (let [t (start-transactor!)
        conn (client/connect {:host "127.0.0.1" :port (:port t)})]
    ;; schema goes in before the listener subscribes, so the expected push
    ;; set is deterministic
    (define! conn "n" :person/name :db.type/string)
    (let [received (atom [])
          listener (client/listen conn (fn [msg] (swap! received conj msg)))]
      (try
        (testing "the subscription is active before we write"
          (Thread/sleep 300))
        (let [{:keys [t]} (api/transact conn [[:db/add "alice" :person/name "Alice"]])]
          (loop [n 0]
            (when (and (empty? @received) (< n 50))
              (Thread/sleep 100)
              (recur (inc n))))
          (is (= [{:notification :tx-completed :t t}] @received)))
        (finally
          ((:stop! listener))
          ((:stop! t)))))))

(deftest peer-only-operations-are-rejected-explicitly-in-client-mode
  (let [t (start-transactor!)
        conn (client/connect {:host "127.0.0.1" :port (:port t)})]
    (try
      (define! conn "n" :person/name :db.type/string)
      (api/transact conn [[:db/add "a" :person/name "Alice"]])
      (let [db (api/db conn)
            eid (api/entid db :person/name)]
        (testing "entity navigation"
          (try (api/entity db eid)
               (is false "expected ex-info")
               (catch clojure.lang.ExceptionInfo e
                 (is (= :client/peer-only (:kala/error (ex-data e)))))))
        (testing "seek-datoms"
          (try (api/seek-datoms db :eavt [])
               (is false "expected ex-info")
               (catch clojure.lang.ExceptionInfo e
                 (is (= :client/peer-only (:kala/error (ex-data e))))))))
      (finally ((:stop! t))))))

;; ---- error-data parity (#26, #28) ----------------------------------------------

(defn- err-keys [f]
  (try (f) nil
    (catch clojure.lang.ExceptionInfo e
      (sort (disj (into #{} (keys (ex-data e))) :kala/error)))))

(defn- load-parity-fixture! [conn]
  (define! conn "n" :person/name :db.type/string)
  (define! conn "a" :person/age :db.type/long)
  (define! conn "f" :person/friend :db.type/ref)
  (define! conn "em" :person/email :db.type/string {:unique :db.unique/value})
  (define! conn "lg" :person/login :db.type/string {:unique :db.unique/identity})
  (api/transact conn [[:db/add "alice" :person/name "Alice"]
                      [:db/add "h1" :person/login "va"]
                      [:db/add "h2" :person/login "vb"]]))

;; Kinds whose raise sites all carry the same keys: the trigger's keys are
;; exactly the whitelist.
(def exact-triggers
  [[:db/view-not-writable #(api/with (api/since (api/db %) 1) [[:db/add "x" :person/name "y"]])]
   [:transact/unknown-attribute #(api/transact % [[:db/add "x" :person/nope 1]])]
   [:transact/unknown-ident #(api/transact % [[:db/add "alice" :person/friend :no/such]])]
   [:transact/bad-value-type #(api/transact % [[:db/add "x" :person/age :oops]])]
   [:transact/unknown-value-type
    #(api/transact % [[:db/add "x" :db/ident :t/wv]
                      [:db/add "x" :db/valueType (api/entid (api/db %) :db.cardinality/one)]])]
   [:transact/unknown-cardinality
    #(api/transact % [[:db/add "x" :db/ident :t/uc]
                      [:db/add "x" :db/valueType :db.type/string]
                      [:db/add "x" :db/cardinality :db.type/long]])]
   [:transact/unique-not-supported
    #(api/transact % [[:db/add "x" :db/ident :t/un]
                      [:db/add "x" :db/valueType :db.type/bytes]
                      [:db/add "x" :db/unique :db.unique/value]])]
   [:transact/unique-conflict
    #(do (api/transact % [[:db/add "x" :person/email "a@x"]])
         (api/transact % [[:db/add "y" :person/email "a@x"]]))]
   [:transact/bad-lookup-ref
    #(api/transact % [[:db/add [:person/email "no-such@x"] :person/name "N"]])]
   [:transact/conflicting-upserts
    #(api/transact % [[:db/add "t1" :person/login "va"] [:db/add "t1" :person/login "vb"]])]
   [:transact/cas-failed
    #(let [{:keys [tempids]} (api/transact % [[:db/add "x" :person/age 30]])]
       (api/transact % [[:db.fn/cas (get tempids "x") :person/age 99 100]]))]
   [:transact/unknown-tx-fn #(api/transact % [[:t/no-such-tx-fn]])]
   ;; definition and bad source ride one tx, so the abort leaves nothing behind
   [:transact/bad-tx-fn
    #(api/transact % [[:db/add "fn" :db/ident :t/bad-tx-fn]
                      [:db/add "fn" :db/fn "(fn [db] nope-symbol)"]])]
   ;; ADR-0009: an upsert-registration cannot change the holder's value type
   [:transact/schema-conflict
    #(api/transact % [[:db/add "dup" :db/ident :person/name]
                      [:db/add "dup" :db/valueType :db.type/long]])]
   [:transact/tx-fn-failed
    #(do (install-tx-fn! % :t/boom-tx-fn "(fn [db] (throw (ex-info \"boom\" {})))")
         (api/transact % [[:t/boom-tx-fn]]))]
   [:transact/tx-fn-overflow
    #(do (install-tx-fn! % :t/spin-tx-fn "(fn [db] [[:t/spin-tx-fn]])")
         (api/transact % [[:t/spin-tx-fn]]))]
   [:transact/nested-map-requires-component
    #(api/transact % [{:db/id "alice" :person/friend {:db/id "nested" :person/name "N"}}])]
   [:datoms/unknown-index #(api/datoms (api/db %) :nope [])]
   [:datoms/bad-components #(api/datoms (api/db %) :eavt [1 2 3 4])]
   [:pull/unknown-attribute #(api/pull (api/db %) [:person/nope] 1)]
   [:query/bad-query #(api/q '[:find ?x] (api/db %))]
   [:query/arity #(api/q '[:find ?x :in $ $ :where [?x :person/name _]] (api/db %))]
   [:query/bad-clause #(api/q '[:find ?x :where 5] (api/db %))]
   [:query/bad-find #(api/q '[:find 5 :where [?x :person/name _]] (api/db %))]
   [:query/bad-attribute #(api/q '[:find ?x :where [?x 5 ?v]] (api/db %))]
   [:query/unknown-attribute #(api/q '[:find ?x :where [?x :person/nope 1]] (api/db %))]
   [:query/unknown-ident #(api/q '[:find ?x :where [?x :person/friend :no/such]] (api/db %))]
   ;; the :e slot's entity reference raises the same kind as the :v slot's (#34)
   [:query/unknown-ident #(api/q '[:find ?x :where [:no/such :person/name _]] (api/db %))]
   [:query/unknown-aggregate #(api/q '[:find (nope ?x) :where [?x :person/name _]] (api/db %))]
   [:query/unknown-builtin #(api/q '[:find ?x :where [?x :person/name ?n] [(nope ?n)]] (api/db %))]
   [:query/unbound-var #(api/q '[:find ?x :where [?x :person/name ?n] [(+ ?missing)]] (api/db %))]
   [:query/unknown-rule
    (fn [conn] (api/q '[:find ?x :in $ % :where (r ?x)] (api/db conn)
                      '[[(real ?x) [?x :person/name _]]]))]
   ;; bodies that synthesize ever-fresh values never reach the fixed point:
   ;; a counting rule walks the integers past the fuel guard (see the
   ;; solve-rules doc comment in kala.query)
   [:query/rule-overflow
    (fn [conn]
      (let [rules [[(list 'r '?y) [(list '+ 1 1) '?y]]
                   [(list 'r '?y) (list 'r '?x) [(list '+ '?x 1) '?y]]]]
        (api/q '[:find ?y :in $ % :where (r ?y)] (api/db conn) rules)))]])

;; Kinds whose raise sites carry differing key subsets: the whitelist is the
;; union (see wire/error-data-keys), so the trigger pins one site's subset and
;; the client must receive exactly what the peer carried.
(def union-triggers
  [[:db/bad-t
    ;; the client's as-of is a lazy db pin: the t validation surfaces on the
    ;; first read through it
    #(api/q '[:find ?x :where [?x :person/name _]] (api/as-of (api/db %) "nope"))]
   [:transact/bad-op #(api/transact % [[:db/add "x" :person/name]])]
   [:transact/bad-entity #(api/transact % [[:db/retract "t1" :person/login "va"]])]
   [:query/bad-aggregate #(api/q '[:find (sum) :where [?x :person/name _]] (api/db %))]
   [:query/bad-binding #(api/q '[:find ?x :where [?x :person/name ?n] [(+ _)]] (api/db %))]
   [:query/bad-rules (fn [conn] (api/q '[:find ?x :in $ % :where (r ?x)] (api/db conn) 5))]
   [:pull/bad-pattern #(api/pull (api/db %) 5 1)]])

;; Kinds only a transactor reply can carry, triggered from a client: the
;; peer side has no flag or credential to trip, so there is no peer-side
;; key set to compare (:compact/disabled, ADR-0010).
(def client-triggers
  [[:compact/disabled #(api/compact %)]
   [:db/stale-ref
    (fn [conn]
      (let [db (api/db conn)
            first-ref (:db-after (api/with db [[:db/add "s0" :person/name "s0"]]))]
        (dotimes [i 100]
          (api/with db [[:db/add (str "s" (inc i)) :person/name "s"]]))
        (api/q '[:find ?x :where [?x :person/name _]] first-ref)))]])

(def pinned-kinds
  "Kinds that never ride a transactor reply, pinned with the reason."
  {:query/no-db "the transactor's :q handler always binds $ — the kind is only reachable in-process on peer reads"
   :connect/missing-path "peer-side connect error — clients send no storage options"
   :connect/unknown-storage "peer-side connect error — same"
   :connect/store-locked "transactor-side startup lock when another transactor holds <path>/.lock; never rides a reply"
   :client/peer-only "client-boundary error — the peer runs these ops in-process and never raises it"
   :client/error "fallback kind for a reply frame without :error; the transactor's fail frames always carry one"
   :storage/non-monotonic-t "peer mode triggers it through the public path below (a lying adapter); client mode cannot carry an adapter — the transactor config is EDN keywords"
   :storage/io-error "needs an unreadable or deleted storage directory during scan/list; keys enumerated for the reply path"
   :storage/prune-failed "needs filesystem fault injection blocking delete during prune-log!; keys enumerated for the reply path"
   :storage/rename-failed "needs filesystem fault injection between temp write and rename; keys enumerated for the reply path"
   :db/pruned-t "compaction-test covers peer and client :db/pruned-t (the wire whitelist ships :t only; :base stays in-process)"
   :connect/bad-token "transactor-side startup validation (start! refuses a non-string or empty :token before binding); never rides a reply"
   :connect/bad-option "transactor-side startup validation (start! refuses a non-boolean :compact before binding); never rides a reply"
   :memory/bad-tx-data "raised at the MCP edge (kala.mcp's tx-data-arg!) and in-process by memory/record — it never crosses a transactor reply"})

(def raw-frame-kinds
  "Reply-level protocol kinds: raised by the wire layer itself, so they are
  asserted on raw frames rather than through the client. :protocol/bad-frame
  is also reachable naturally — a client value that pr-str's to an EDN tag
  the transactor cannot read (a RemoteDb riding :args) hits it too.
  :protocol/unauthorized is the client fixture in token-auth-gates-the-
  handshake; a raw frame asserts its shape."
  {:protocol/version-mismatch [:server-version :client-version]
   :protocol/connect-required [:op]
   :transactor/unknown-op [:op]
   :protocol/bad-frame []
   :protocol/unauthorized []})

(deftest error-data-parity-between-peer-and-client
  (let [t (start-transactor!)
        pconn (api/connect {:storage :memory})
        cconn (client/connect {:host "127.0.0.1" :port (:port t)})]
    (try
      (load-parity-fixture! pconn)
      (load-parity-fixture! cconn)
      (testing "every whitelisted kind is triggered or pinned with a reason"
        (is (= (set (keys wire/error-data-keys))
               (set (concat (map first exact-triggers)
                            (map first union-triggers)
                            (map first client-triggers)
                            (keys raw-frame-kinds)
                            (keys pinned-kinds))))))
      (testing "single-site kinds ship exactly their whitelisted keys in both modes"
        (doseq [[kind trigger] exact-triggers]
          (let [peer-keys (err-keys #(trigger pconn))
                client-keys (err-keys #(trigger cconn))]
            (is (= (sort (wire/error-data-keys-for kind)) peer-keys)
                (str kind " carries exactly its whitelisted keys in peer mode"))
            (is (= peer-keys client-keys)
                (str kind " client mode receives what peer mode carries")))))
      (testing "union kinds: the site's keys ride the whitelist and parity holds"
        (doseq [[kind trigger] union-triggers]
          (let [peer-keys (err-keys #(trigger pconn))
                client-keys (err-keys #(trigger cconn))]
            (is (every? (set (wire/error-data-keys-for kind)) peer-keys)
                (str kind " peer keys are within the whitelist"))
            (is (= peer-keys client-keys)
                (str kind " client mode receives what peer mode carries")))))
      (testing "client-only kinds ship exactly their whitelisted keys"
        (doseq [[kind trigger] client-triggers]
          (let [client-keys (err-keys #(trigger cconn))]
            (is (= (sort (wire/error-data-keys-for kind)) client-keys)
                (str kind " carries exactly its whitelisted keys client-side")))))
      (finally
        ((:stop! t))
        (when-some [p (:socket pconn)] (client/close p))))))

(defn- raw-socket! [t]
  (let [sock (java.net.Socket. "127.0.0.1" (int (:port t)))]
    {:sock sock
     :in (java.io.BufferedInputStream. (.getInputStream sock))
     :out (java.io.BufferedOutputStream. (.getOutputStream sock))}))

(defn- frame-keys [reply]
  (sort (disj (into #{} (keys reply)) :status :error :message)))

(deftest protocol-error-kinds-carry-their-keys-on-raw-frames
  (let [t (start-transactor!)]
    (try
      (testing "the first message on a connection must be :connect"
        (let [{:keys [sock in out]} (raw-socket! t)]
          (try
            (wire/write-msg out {:op :datoms :index :eavt :components []})
            (let [reply (wire/read-msg in)]
              (is (= :protocol/connect-required (:error reply)))
              (is (= [:op] (frame-keys reply))))
            (finally (.close sock)))))
      (testing "a version mismatch is a structured error and closes the connection"
        (let [{:keys [sock in out]} (raw-socket! t)]
          (try
            (wire/write-msg out {:op :connect :protocol-version (inc wire/protocol-version)})
            (let [reply (wire/read-msg in)]
              (is (= :protocol/version-mismatch (:error reply)))
              (is (= [:client-version :server-version] (frame-keys reply))))
            (finally (.close sock)))))
      (testing "an op the wire table does not know"
        (let [{:keys [sock in out]} (raw-socket! t)]
          (try
            (wire/write-msg out {:op :connect :protocol-version wire/protocol-version})
            (is (= :ok (:status (wire/read-msg in))))
            (wire/write-msg out {:op :no/such})
            (let [reply (wire/read-msg in)]
              (is (= :transactor/unknown-op (:error reply)))
              (is (= [:op] (frame-keys reply))))
            (finally (.close sock)))))
      (testing "a tokened transactor refuses a tokenless :connect (#33)"
        (let [t2 (tx/start! {:storage :memory :port 0 :token "k"})]
          (try
            (let [{:keys [sock in out]} (raw-socket! t2)]
              (try
                (wire/write-msg out {:op :connect :protocol-version wire/protocol-version})
                (let [reply (wire/read-msg in)]
                  (is (= :protocol/unauthorized (:error reply)))
                  (is (= [] (frame-keys reply))))
                (finally (.close sock))))
            (finally ((:stop! t2))))))
      (testing "the token gates before the version check — a probe learns nothing (#33)"
        (let [t2 (tx/start! {:storage :memory :port 0 :token "k"})]
          (try
            (let [{:keys [sock in out]} (raw-socket! t2)]
              (try
                (wire/write-msg out {:op :connect :protocol-version (inc wire/protocol-version)})
                (let [reply (wire/read-msg in)]
                  (is (= :protocol/unauthorized (:error reply)))
                  (is (nil? (wire/read-msg in)) "the connection is closed"))
                (finally (.close sock))))
            (finally ((:stop! t2))))))
      (testing "skipping :connect does not bypass the token — the refusal closes (review finding)"
        (let [t2 (tx/start! {:storage :memory :port 0 :token "k"})]
          (try
            (let [{:keys [sock in out]} (raw-socket! t2)]
              (try
                (wire/write-msg out {:op :db})
                (is (= :protocol/connect-required (:error (wire/read-msg in))))
                (wire/write-msg out {:op :db})
                (is (nil? (wire/read-msg in))
                    "no second reply — the connection is closed, unauthenticated ops go nowhere")
                (finally (.close sock))))
            (finally ((:stop! t2))))))
      (testing "an unparseable frame gets a structured reply, then the connection closes (#32)"
        (let [{:keys [sock in out]} (raw-socket! t)]
          (try
            (wire/write-msg out {:op :connect :protocol-version wire/protocol-version})
            (is (= :ok (:status (wire/read-msg in))))
            (write-raw-frame! out "{:op :q :args [#kala.no/Such {}]}")
            (let [reply (wire/read-msg in)]
              (is (= :protocol/bad-frame (:error reply)))
              (is (= [] (frame-keys reply)))
              (is (.contains (:message reply) "kala.no/Such")))
            (testing "the connection is closed after the bad-frame reply"
              (is (nil? (wire/read-msg in))))
            (finally (.close sock)))))
      (finally
        ((:stop! t))))))

(deftest a-client-sent-bad-frame-gets-a-fail-frame-not-a-bare-eof
  ;; the original poison (#32): a RemoteDb rides :args, pr-str emits an
  ;; #kala.client.RemoteDb tag, and the connection used to close with no
  ;; reply at all — the client saw a bare EOF framed as :client/error
  (let [t (start-transactor!)
        conn (client/connect {:host "127.0.0.1" :port (:port t)})]
    (try
      (define! conn "n" :person/name :db.type/string)
      (let [db (api/db conn)]
        (try (api/q '[:find ?x :in $ ?db :where [?x :person/name _]] db db)
             (is false "expected ex-info")
             (catch clojure.lang.ExceptionInfo e
               ;; the reply's :message is the reader error itself (the walk
               ;; in the codec dissolves the record, so the first unreadable
               ;; tag is #object) — not the generic "Client request failed"
               (is (= :protocol/bad-frame (:kala/error (ex-data e))))
               (is (.startsWith (ex-message e) "No reader function for tag")))))
      (testing "only that connection dies — the transactor takes a fresh one"
        (let [conn2 (client/connect {:host "127.0.0.1" :port (:port t)})]
          (try
            (is (int? (api/entid (api/db conn2) :person/name)))
            (finally (client/close conn2)))))
      (finally
        ((:stop! t))))))

(deftest listen-refusal-raises-not-swallows
  ;; the listener handshake ran on the daemon thread and swallowed every
  ;; failure — a refusal (version mismatch, a future server) produced a
  ;; listener that never fired the callback and never said why. The fake
  ;; server refuses every connection it gets: the marker conn listen
  ;; derives its endpoint from, then listen's own socket.
  (let [server (java.net.ServerSocket. 0 50 (java.net.InetAddress/getByName "127.0.0.1"))
        port (.getLocalPort server)
        acceptor (Thread. (fn []
                            (try
                              (dotimes [_ 2]
                                (let [sock (.accept server)]
                                  (wire/write-msg (.getOutputStream sock)
                                                  {:status :error
                                                   :error :protocol/version-mismatch
                                                   :message "future server"})
                                  (.close sock)))
                              (catch Exception _))))
        sock (java.net.Socket. "127.0.0.1" (int port))
        conn (client/->ClientConn sock
                                  (java.io.BufferedInputStream. (.getInputStream sock))
                                  (java.io.BufferedOutputStream. (.getOutputStream sock))
                                  (Object.) nil)]
    (try
      (.start acceptor)
      (try (client/listen conn (fn [_]))
           (is false "expected listen to raise")
           (catch clojure.lang.ExceptionInfo e
             (is (= :protocol/version-mismatch (:kala/error (ex-data e))))
             (is (= "future server" (ex-message e)))))
      (finally
        (.close sock)
        (.close server)))))

(deftest listen-ack-refusal-raises
  ;; the ack is part of the subscription contract: a non-ok ack raises,
  ;; it does not return a listener that silently never fires
  (let [server (java.net.ServerSocket. 0 50 (java.net.InetAddress/getByName "127.0.0.1"))
        port (.getLocalPort server)
        acceptor (Thread. (fn []
                            (try
                              ;; the marker conn listen derives its endpoint from
                              (let [marker (.accept server)]
                                (wire/write-msg (.getOutputStream marker)
                                                {:status :error
                                                 :error :protocol/version-mismatch
                                                 :message "no"})
                                (.close marker))
                              ;; listen's socket: handshake ok, ack refused
                              (let [sock (.accept server)]
                                (.setSoTimeout sock 5000)
                                (let [in (java.io.BufferedInputStream. (.getInputStream sock))
                                      out (java.io.BufferedOutputStream. (.getOutputStream sock))]
                                  (wire/read-msg in)
                                  (wire/write-msg out {:status :ok
                                                       :protocol-version wire/protocol-version
                                                       :t 2})
                                  (wire/read-msg in)
                                  (wire/write-msg out {:status :error
                                                       :error :protocol/version-mismatch
                                                       :message "ack refused"})
                                  (.close sock)))
                              (catch Exception _))))
        sock (java.net.Socket. "127.0.0.1" (int port))
        conn (client/->ClientConn sock
                                  (java.io.BufferedInputStream. (.getInputStream sock))
                                  (java.io.BufferedOutputStream. (.getOutputStream sock))
                                  (Object.) nil)]
    (try
      (.start acceptor)
      (try (client/listen conn (fn [_]))
           (is false "expected listen to raise")
           (catch clojure.lang.ExceptionInfo e
             (is (= :protocol/version-mismatch (:kala/error (ex-data e))))
             (is (= "ack refused" (ex-message e)))))
      (finally
        (.close sock)
        (.close server)))))

(deftest token-auth-gates-the-handshake
  ;; #33 scope (b): a shared token checked at :connect, constant-time on the
  ;; transactor side; listen inherits the token from the same connection
  (let [t (tx/start! {:storage :memory :port 0 :token "s3cret"})]
    (try
      (testing "no token is refused with a structured kind"
        (try (client/connect {:host "127.0.0.1" :port (:port t)})
             (is false "expected ex-info")
             (catch clojure.lang.ExceptionInfo e
               (is (= :protocol/unauthorized (:kala/error (ex-data e)))))))
      (testing "a wrong token is refused the same way"
        (try (client/connect {:host "127.0.0.1" :port (:port t) :token "nope"})
             (is false "expected ex-info")
             (catch clojure.lang.ExceptionInfo e
               (is (= :protocol/unauthorized (:kala/error (ex-data e)))))))
      (finally ((:stop! t))))))

(deftest the-right-token-works
  (let [t (tx/start! {:storage :memory :port 0 :token "s3cret"})]
    (try
      (let [conn (client/connect {:host "127.0.0.1" :port (:port t) :token "s3cret"})]
        (try
          (is (int? (:t (api/transact conn [[:db/add "x" :db/ident :t/token-probe]]))))
          (finally (client/close conn))))
      (finally ((:stop! t))))))

(deftest listen-inherits-the-token
  (let [t (tx/start! {:storage :memory :port 0 :token "s3cret"})]
    (try
      (let [conn (client/connect {:host "127.0.0.1" :port (:port t) :token "s3cret"})
            received (atom [])
            listener (client/listen conn (fn [m] (swap! received conj m)))]
        (try
          (Thread/sleep 200)
          (api/transact conn [[:db/add "y" :db/ident :t/token-probe-2]])
          (loop [n 0]
            (when (and (empty? @received) (< n 30))
              (Thread/sleep 100)
              (recur (inc n))))
          (is (= 1 (count @received)))
          (is (int? (:t (first @received))))
          (finally
            ((:stop! listener))
            (client/close conn))))
      (finally ((:stop! t))))))

(deftest pinned-kinds-carry-their-keys-where-they-are-constructible
  (testing "peer-side connect kinds never ride a reply"
    (let [ex (try (api/connect {:storage :file}) nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :connect/missing-path (:kala/error (ex-data ex))))
      (is (= [] (sort (disj (into #{} (keys (ex-data ex))) :kala/error)))))
    (let [ex (try (api/connect {:storage :nope}) nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :connect/unknown-storage (:kala/error (ex-data ex))))
      (is (= [:storage] (sort (disj (into #{} (keys (ex-data ex))) :kala/error))))))
  (testing "the non-monotonic guard raises at the storage seam both modes share"
    (let [ms (memory/empty-storage)]
      (storage/append-log ms {:t 5 :datoms []})
      (let [ex (try (storage/append-log ms {:t 3 :datoms []}) nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= :storage/non-monotonic-t (:kala/error (ex-data ex))))
        (is (= [:last-t :t] (sort (disj (into #{} (keys (ex-data ex))) :kala/error)))))))
  (testing "the non-monotonic guard raises through the public path with a lying adapter"
    ;; an adapter whose log-scan hides its high last-t: the rebuilt conn
    ;; replays a low t, so its first append violates the backend's guard
    (let [inner (memory/empty-storage)]
      (storage/append-log inner {:t 100 :datoms []})
      (let [lying (reify storage/Storage
                    (put-segment [_ id data] (storage/put-segment inner id data))
                    (get-segment [_ id] (storage/get-segment inner id))
                    (list-segments [_] (storage/list-segments inner))
                    (append-log [_ entry] (storage/append-log inner entry))
                    (log-scan [_ from-t to-t]
                      (filter #(< (:t %) 100) (storage/log-scan inner from-t to-t)))
                    (prune-log! [_ up-to-t] (storage/prune-log! inner up-to-t)))
            conn (api/connect {:storage lying})
            ex (try (api/transact conn [[:db/add "x" :db/ident :t/x]]) nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= :storage/non-monotonic-t (:kala/error (ex-data ex))))
        (is (= [:last-t :t] (sort (disj (into #{} (keys (ex-data ex))) :kala/error)))))))
  (testing "the client-boundary kind is :client/peer-only carrying its op"
    (let [t (start-transactor!)
          conn (client/connect {:host "127.0.0.1" :port (:port t)})]
      (try
        (api/entity (api/db conn) 1)
        (is false "expected ex-info")
        (catch clojure.lang.ExceptionInfo e
          (is (= :client/peer-only (:kala/error (ex-data e))))
          (is (= [:op] (sort (disj (into #{} (keys (ex-data e))) :kala/error)))))
        (finally
          ((:stop! t))))))

  (testing "start! refuses a token that is not a non-empty string (review finding)"
    (doseq [bad [12345 ""]]
      (let [ex (try (tx/start! {:storage :memory :port 0 :token bad}) nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "token " (pr-str bad)))
        (is (= :connect/bad-token (:kala/error (ex-data ex))))
        (is (= [] (sort (disj (into #{} (keys (ex-data ex))) :kala/error)))))))
  (testing "start! refuses a :compact that is not a boolean (ADR-0010)"
    ;; a truthy string like "false" would silently invert operator intent
    (doseq [bad ["false" 1]]
      (let [ex (try (tx/start! {:storage :memory :port 0 :compact bad}) nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "compact " (pr-str bad)))
        (is (= :connect/bad-option (:kala/error (ex-data ex))))
        (is (= [:option] (sort (disj (into #{} (keys (ex-data ex))) :kala/error)))))))
  (testing "start! refuses a second transactor on an already-locked :path"
    (let [dir (tmp-dir)
          t1 (tx/start! {:storage :file :path dir :port 0})
          t2-atom (atom nil)]
      (try
        (let [ex (try
                   (let [t2 (tx/start! {:storage :file :path dir :port 0})]
                     (reset! t2-atom t2)
                     nil)
                   (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex))
          (is (= :connect/store-locked (:kala/error (ex-data ex))))
          (is (= [:path] (sort (disj (into #{} (keys (ex-data ex))) :kala/error))))
          (is (= dir (:path (ex-data ex)))))
        (finally
          (when-let [t2 @t2-atom] ((:stop! t2)))
          ((:stop! t1)))))))

(deftest evicted-or-unknown-db-ref-raises-stale-ref
  (let [t (start-transactor!)
        conn (client/connect {:host "127.0.0.1" :port (:port t)})]
    (try
      (define! conn "n" :person/name :db.type/string)
      (let [db0 (api/db conn)
            r0 (api/with db0 [[:db/add "ghost" :person/name "Ghost"]])
            spec-db (:db-after r0)
            ghost-eid (get-in r0 [:tempids "ghost"])]
        (is (= #{"Ghost"} (q-set spec-db '[:find ?n :where [?e :person/name ?n]])))
        ;; commit a real entity to live db so any silent fallback would see it
        (api/transact conn [[:db/add "live" :person/name "Live"]])
        ;; evict spec-db via 100 subsequent :with calls (window size = 100)
        (dotimes [i 100]
          (api/with db0 [[:db/add (str "pad-" i) :person/name (str "Pad-" i)]]))
        (doseq [[label f]
                [["q" #(api/q '[:find ?n :where [?e :person/name ?n]] spec-db)]
                 ["pull" #(api/pull spec-db [:person/name] ghost-eid)]
                 ["datoms" #(api/datoms spec-db :eavt [])]
                 ["with" #(api/with spec-db [[:db/add "x" :person/name "X"]])]
                 ["entid" #(api/entid spec-db :person/name)]]]
          (testing (str "evicted db-ref fails loudly on " label)
            (let [ex (try (f) nil (catch clojure.lang.ExceptionInfo e e))]
              (is (some? ex))
              (is (= :db/stale-ref (:kala/error (ex-data ex))))
              (is (= (:spec spec-db) (:db-ref (ex-data ex)))))))
        (testing "unknown fabricated db-ref fails with :db/stale-ref"
          (let [fake-db (client/->RemoteDb conn :spec nil "w-nonexistent")
                ex (try (api/q '[:find ?e :where [?e :person/name _]] fake-db) nil
                        (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex))
            (is (= :db/stale-ref (:kala/error (ex-data ex))))
            (is (= "w-nonexistent" (:db-ref (ex-data ex))))))
        (testing "false db-ref on RemoteDb is not treated as nil"
          (let [false-db (client/->RemoteDb conn :spec nil false)
                ex (try (api/q '[:find ?e :where [?e :person/name _]] false-db) nil
                        (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex))
            (is (= :db/stale-ref (:kala/error (ex-data ex))))
            (is (= false (:db-ref (ex-data ex)))))))
      (finally
        (client/close conn)
        ((:stop! t))))))

(deftest connect-timeout-options-validation
  (let [t (start-transactor!)]
    (try
      (doseq [bad [0 -1 "100" nil (inc Integer/MAX_VALUE)]]
        (let [ex (try
                   (let [c (client/connect {:host "127.0.0.1" :port (:port t) :connect-timeout-ms bad})]
                     (client/close c)
                     nil)
                   (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex) (str "bad :connect-timeout-ms " (pr-str bad)))
          (is (= :connect/bad-option (:kala/error (ex-data ex))))
          (is (= :connect-timeout-ms (:option (ex-data ex))))))
      (doseq [bad [0 -1 "100" (inc Integer/MAX_VALUE)]]
        (let [ex (try
                   (let [c (client/connect {:host "127.0.0.1" :port (:port t) :read-timeout-ms bad})]
                     (client/close c)
                     nil)
                   (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex) (str "bad :read-timeout-ms " (pr-str bad)))
          (is (= :connect/bad-option (:kala/error (ex-data ex))))
          (is (= :read-timeout-ms (:option (ex-data ex))))))
      (let [c-default (client/connect {:host "127.0.0.1" :port (:port t) :read-timeout-ms nil})
            c-timed (client/connect {:host "127.0.0.1" :port (:port t) :read-timeout-ms 250})]
        (try
          (is (= 0 (.getSoTimeout ^java.net.Socket (:socket c-default))))
          (is (= 250 (.getSoTimeout ^java.net.Socket (:socket c-timed))))
          (finally
            (client/close c-default)
            (client/close c-timed))))
      (finally
        ((:stop! t))))))

(deftest connect-and-read-timeouts-normalize-to-client-error
  (testing "stalled handshake normalizes SocketTimeoutException to :client/error"
    (let [server (java.net.ServerSocket. 0 50 (java.net.InetAddress/getByName "127.0.0.1"))
          port (.getLocalPort server)
          accepted (promise)
          acceptor (Thread. (fn []
                              (try
                                (let [s (.accept server)]
                                  (deliver accepted s)
                                  (Thread/sleep 2000)
                                  (.close s))
                                (catch Exception _))))]
      (.setDaemon acceptor true)
      (.start acceptor)
      (try
        (let [res (deref (future
                           (try
                             (let [c (client/connect {:host "127.0.0.1" :port port :connect-timeout-ms 150})]
                               (client/close c)
                               ::connected)
                             (catch clojure.lang.ExceptionInfo e e)))
                         1500
                         ::timeout)]
          (is (instance? clojure.lang.ExceptionInfo res) (str "got " (pr-str res)))
          (when (instance? clojure.lang.ExceptionInfo res)
            (is (= :client/error (:kala/error (ex-data res))))
            (is (instance? java.net.SocketTimeoutException (ex-cause res)))))
        (finally
          (when (realized? accepted) (try (.close ^java.net.Socket @accepted) (catch Exception _)))
          (.close server)))))
  (testing "read timeout during request normalizes SocketTimeoutException to :client/error"
    (let [server (java.net.ServerSocket. 0 50 (java.net.InetAddress/getByName "127.0.0.1"))
          port (.getLocalPort server)
          accepted (promise)
          acceptor (Thread. (fn []
                              (try
                                (let [s (.accept server)
                                      in (java.io.BufferedInputStream. (.getInputStream s))
                                      out (java.io.BufferedOutputStream. (.getOutputStream s))]
                                  (deliver accepted s)
                                  (wire/read-msg in)
                                  (wire/write-msg out {:status :ok
                                                       :protocol-version wire/protocol-version
                                                       :t 1})
                                  (wire/read-msg in)
                                  (Thread/sleep 2000)
                                  (.close s))
                                (catch Exception _))))]
      (.setDaemon acceptor true)
      (.start acceptor)
      (try
        (let [conn (client/connect {:host "127.0.0.1" :port port :connect-timeout-ms 1000 :read-timeout-ms 150})]
          (try
            (let [res (deref (future
                               (try (api/db conn) ::ok
                                    (catch clojure.lang.ExceptionInfo e e)))
                             1500
                             ::timeout)]
              (is (instance? clojure.lang.ExceptionInfo res) (str "got " (pr-str res)))
              (when (instance? clojure.lang.ExceptionInfo res)
                (is (= :client/error (:kala/error (ex-data res))))
                (is (instance? java.net.SocketTimeoutException (ex-cause res)))))
            (finally
              (client/close conn))))
        (finally
          (when (realized? accepted) (try (.close ^java.net.Socket @accepted) (catch Exception _)))
          (.close server))))))

(deftest closed-socket-and-stopped-transactor-normalize-to-client-error
  (testing "directly closed client socket normalizes IOException to :client/error"
    (let [t (start-transactor!)
          conn (client/connect {:host "127.0.0.1" :port (:port t)})]
      (try
        (client/close conn)
        (let [ex (try (api/db conn) nil
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex))
          (is (= :client/error (:kala/error (ex-data ex))))
          (is (instance? java.io.IOException (ex-cause ex))))
        (let [ex (try (api/transact conn [[:db/add "a" :db/ident :t/x]]) nil
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex))
          (is (= :client/error (:kala/error (ex-data ex))))
          (is (instance? java.io.IOException (ex-cause ex))))
        (finally
          ((:stop! t))))))
  (testing "stopping transactor closes accepted socket and client fails with :client/error without auto-reconnect"
    (let [t (start-transactor!)
          conn (client/connect {:host "127.0.0.1" :port (:port t) :read-timeout-ms 2000})]
      (try
        (is (int? (:t (api/db conn))))
        ((:stop! t))
        (let [res (deref (future
                           (try (api/db conn) ::ok
                                (catch clojure.lang.ExceptionInfo e e)))
                         1500
                         ::timeout)]
          (is (instance? clojure.lang.ExceptionInfo res) (str "got " (pr-str res)))
          (when (instance? clojure.lang.ExceptionInfo res)
            (is (= :client/error (:kala/error (ex-data res))))))
        (finally
          (client/close conn)
          ((:stop! t)))))))

(deftest listen-keeps-so-timeout-zero-when-idle
  (let [t (start-transactor!)
        c1 (client/connect {:host "127.0.0.1" :port (:port t) :connect-timeout-ms 100 :read-timeout-ms 100})
        c2 (client/connect {:host "127.0.0.1" :port (:port t)})
        received (atom [])
        listener (client/listen c1 (fn [msg] (swap! received conj msg)))]
    (try
      ;; Exceed both connect-timeout-ms and read-timeout-ms with zero traffic
      (Thread/sleep 350)
      (let [{tx-t :t} (api/transact c2 [[:db/add "x" :db/ident :t/idle-listen]])]
        (loop [n 0]
          (when (and (empty? @received) (< n 40))
            (Thread/sleep 50)
            (recur (inc n))))
        (is (= [{:notification :tx-completed :t tx-t}] @received)))
      (finally
        ((:stop! listener))
        (client/close c1)
        (client/close c2)
        ((:stop! t))))))

(deftest read-timeout-closes-socket-preventing-frame-desync
  (let [server (java.net.ServerSocket. 0 50 (java.net.InetAddress/getByName "127.0.0.1"))
        port (.getLocalPort server)
        accepted (promise)
        sent-first-reply (promise)
        acceptor (Thread.
                  (fn []
                    (try
                      (let [s (.accept server)
                            in (java.io.BufferedInputStream. (.getInputStream s))
                            out (java.io.BufferedOutputStream. (.getOutputStream s))]
                        (deliver accepted s)
                        (wire/read-msg in)
                        (wire/write-msg out {:status :ok
                                             :protocol-version wire/protocol-version
                                             :t 1})
                        ;; Read req1 (:db), delay 250ms past client's 80ms read-timeout-ms
                        (wire/read-msg in)
                        (Thread/sleep 250)
                        (try
                          (wire/write-msg out {:status :ok :t 111})
                          (catch Exception _))
                        (deliver sent-first-reply true)
                        ;; If client left socket open, answer req2 with :t 222
                        (try
                          (when (wire/read-msg in)
                            (wire/write-msg out {:status :ok :t 222}))
                          (catch Exception _))
                        (try (.close s) (catch Exception _)))
                      (catch Exception _))))]
    (.setDaemon acceptor true)
    (.start acceptor)
    (try
      (let [conn (client/connect {:host "127.0.0.1"
                                  :port port
                                  :connect-timeout-ms 1000
                                  :read-timeout-ms 80})]
        (try
          (let [res1 (try (api/db conn)
                          (catch clojure.lang.ExceptionInfo e e))]
            (is (instance? clojure.lang.ExceptionInfo res1) (str "req1 got " (pr-str res1)))
            (when (instance? clojure.lang.ExceptionInfo res1)
              (is (= :client/error (:kala/error (ex-data res1))))
              (is (instance? java.net.SocketTimeoutException (ex-cause res1)))))
          (is (true? (deref sent-first-reply 2000 false)))
          (let [res2 (try (api/db conn)
                          (catch clojure.lang.ExceptionInfo e e))]
            (is (instance? clojure.lang.ExceptionInfo res2)
                (str "req2 must fail with :client/error, not return delayed reply: " (pr-str res2)))
            (when (instance? clojure.lang.ExceptionInfo res2)
              (is (= :client/error (:kala/error (ex-data res2))))))
          (finally
            (client/close conn))))
      (finally
        (when (realized? accepted)
          (try (.close ^java.net.Socket @accepted) (catch Exception _)))
        (.close server)))))

(deftest chained-client-with-preserves-db-before
  (let [t (start-transactor!)
        conn (client/connect {:host "127.0.0.1" :port (:port t)})]
    (try
      (load-parity-fixture! conn)
      (let [r1 (api/with (api/db conn) [[:db/add "a" :person/name "SpecA"]])
            r2 (api/with (:db-after r1) [[:db/add "b" :person/name "SpecB"]])]
        (is (= (:db-after r1) (:db-before r2)))
        (is (= #{["SpecA"]}
               (set (api/q '[:find ?n :where [_ :person/name ?n] [(= ?n "SpecA")]]
                           (:db-before r2)))))
        (is (= #{}
               (set (api/q '[:find ?n :where [_ :person/name ?n] [(= ?n "SpecB")]]
                           (:db-before r2))))))
      (finally
        ((:stop! t))))))

(deftest db-t-returns-remote-db-t
  (let [t (start-transactor!)
        conn (client/connect {:host "127.0.0.1" :port (:port t)})]
    (try
      (let [d0 (api/db conn)]
        (is (int? (api/db-t d0)))
        (is (= (:t d0) (api/db-t d0)))
        (let [rep (api/transact conn [[:db/add "a" :db/ident :t/name]
                                      [:db/add "a" :db/valueType :db.type/string]])
              d1 (api/db conn)]
          (is (= (:t rep) (api/db-t d1)))
          (is (= (inc (api/db-t d0)) (api/db-t d1)))))
      (finally
        (client/close conn)
        ((:stop! t))))))

(deftest client-time-travel-pinning-db-t-and-entid-parity
  (let [t (start-transactor!)
        conn (client/connect {:host "127.0.0.1" :port (:port t)})]
    (try
      (define! conn "n" :person/name :db.type/string)
      (let [r1 (api/transact conn [[:db/add "a" :person/name "Alice"]])
            t1 (:t r1)
            db1 (api/db conn)
            r2 (api/transact conn [[:db/add "b" :person/name "Bob"]])
            t2 (:t r2)
            _ (api/transact conn [[:db/add "c" :person/name "Carol"]])
            db3 (api/db conn)]
        (testing "history on pinned db or as-of stays pinned to t and does not leak later commits"
          (is (= #{"Alice"} (q-set (api/history db1) '[:find ?n :where [_ :person/name ?n]])))
          (is (= #{"Alice"} (q-set (api/history (api/as-of db3 t1)) '[:find ?n :where [_ :person/name ?n]]))))
        (testing "since on as-of keeps upper bound t"
          (is (= #{"Bob"} (q-set (api/since (api/as-of db3 t2) t1) '[:find ?n :where [_ :person/name ?n]]))))
        (testing "nested as-of clamps monotonically to the earlier t"
          (is (= #{"Alice"} (q-set (api/as-of (api/as-of db3 t1) t2) '[:find ?n :where [_ :person/name ?n]]))))
        (testing "db-t returns normalized t on as-of(tx-eid), since, history, and with :db-after"
          (is (= t1 (api/db-t (api/as-of db3 (eid/tx-eid t1)))))
          (is (= (:t db3) (api/db-t (api/since db3 t1))))
          (is (= t1 (api/db-t (api/history db1))))
          (let [w (api/with db3 [[:db/add "w" :person/name "Spec"]])]
            (is (= (:t w) (api/db-t (:db-after w))))))
        (testing "entid works on a since view in client mode"
          (is (= (api/entid db3 :person/name)
                 (api/entid (api/since db3 t2) :person/name)))))
      (finally
        (client/close conn)
        ((:stop! t))))))

(deftest pre-handshake-slowloris-respects-monotonic-deadline
  (let [t (tx/start! {:storage :memory :port 0 :handshake-timeout-ms 200})]
    (try
      (with-open [sock (java.net.Socket. "127.0.0.1" (int (:port t)))]
        (.setSoTimeout sock 2000)
        (let [out (java.io.DataOutputStream. (.getOutputStream sock))
              in (.getInputStream sock)
              start-ms (System/currentTimeMillis)]
          (.writeInt out 200)
          (.flush out)
          (loop [i 0]
            (when (< i 12)
              (try
                (.write out (int \space))
                (.flush out)
                (Thread/sleep 40)
                (catch java.io.IOException _))
              (recur (inc i))))
          (is (neg? (try (.read in) (catch java.io.IOException _ -1)))
              "transactor must close trickling unauthenticated socket past deadline")
          (is (< (- (System/currentTimeMillis) start-ms) 1500))))
      (finally ((:stop! t))))))

