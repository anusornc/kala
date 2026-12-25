(ns kala.transactor-test
  "Behavioral seam for the service mode: tests speak the raw wire protocol
  against a running transactor, exactly as a remote client would."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kala.api :as api]
            [kala.client :as client]
            [kala.transactor :as tx]
            [kala.wire :as wire])
  (:import [java.net Socket]))

(defn- tmp-dir []
  (str (java.nio.file.Files/createTempDirectory
        (str "kala-tx-" (java.util.UUID/randomUUID))
        (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- with-socket [{:keys [port]} f]
  (with-open [sock (Socket. "127.0.0.1" port)]
    (f (.getInputStream sock) (.getOutputStream sock))))

(defn- request [sock-refs msg]
  (let [[in out] sock-refs]
    (wire/write-msg out msg)
    (wire/read-msg in)))

(defn- connect! [refs]
  (request refs {:op :connect :protocol-version wire/protocol-version}))

(defn- start-file-transactor! []
  (tx/start! {:storage :file :path (tmp-dir) :port 0}))

(deftest wire-frame-round-trips-rich-values
  (let [msg {:op :x
             :vals ["s" :kw 'sym 42 (java.util.Date. 0) (java.util.UUID/randomUUID)
                    (byte-array (map byte [1 2 3])) [1 [2 [3]]] {:m {:nested :v}} true nil]}]
    ;; clean EOF reads as nil, not an exception
    (is (nil? (wire/read-msg (java.io.ByteArrayInputStream. (byte-array 0)))))
    ;; round-trip through the codec via pipes
    (let [pip-in (java.io.PipedInputStream.)
          pip-out (java.io.PipedOutputStream. pip-in)]
      (future (wire/write-msg pip-out msg))
      (let [back (wire/read-msg pip-in)]
        (is (= (dissoc msg :vals) (dissoc back :vals)))
        (is (= "s" (get-in back [:vals 0])))
        (is (= 42 (get-in back [:vals 3])))
        (is (= (java.util.Date. 0) (get-in back [:vals 4])))
        (is (instance? java.util.UUID (get-in back [:vals 5])))
        (is (= (seq (map byte [1 2 3])) (seq (get-in back [:vals 6]))))))))

(deftest connect-negotiates-protocol-version
  (let [t (start-file-transactor!)]
    (try
      (testing "matching version connects"
        (with-socket t
          (fn [in out]
            (let [reply (request [in out] {:op :connect :protocol-version wire/protocol-version})]
              (is (= :ok (:status reply)))
              (is (pos? (:t reply)))))))
      (testing "a fresh socket rejects a bad version"
        (with-open [s2 (Socket. "127.0.0.1" (:port t))]
          (let [reply (request [(.getInputStream s2) (.getOutputStream s2)]
                               {:op :connect :protocol-version 999})]
            (is (= :error (:status reply)))
            (is (= :protocol/version-mismatch (:error reply))))))
      (finally ((:stop! t))))))

(deftest transact-and-read-over-the-wire
  (let [t (start-file-transactor!)]
    (try
      (with-socket t
        (fn [in out]
          (connect! [in out])
          (testing "schema + data transact with reports"
            (let [r1 (request [in out]
                              {:op :transact
                               :tx-data [[:db/add "n" :db/ident :person/name]
                                         [:db/add "n" :db/valueType :db.type/string]]})]
              (is (= :ok (:status r1)))
              (let [r2 (request [in out] {:op :transact :tx-data [[:db/add "a" :person/name "Alice"]]})
                    name-datom (some #(when (= :person/name (:a %)) %) (:tx-data r2))]
                (is (= :ok (:status r2)))
                (is (= "Alice" (:v name-datom)))
                (is (pos? (get-in r2 [:tempids "a"])))))
            (testing "q runs server-side"
              (let [r (request [in out] {:op :q :query '[:find ?n :where [?p :person/name ?n]]})]
                (is (= ["Alice"] (mapv first (:rows r))))))
            (testing "q pins a t via :t"
              (let [db-r (request [in out] {:op :db})
                    t (:t db-r)
                    r (request [in out] {:op :transact :tx-data [[:db/add "b" :person/name "Bob"]]})
                    _ (is (= :ok (:status r)))
                    stale (request [in out] {:op :q :t t
                                             :query '[:find ?n :where [?p :person/name ?n]]})]
                (is (= ["Alice"] (mapv first (:rows stale))))
                (is (= 1 (count (:rows stale)))))))
          (testing "pull and datoms run server-side"
            (let [d (request [in out] {:op :datoms :index :aevt
                                       :components [(api/entid (api/db (:conn t)) :person/name)]})]
              (is (seq (:datoms d))))
            (let [eid (ffirst (:rows (request [in out] {:op :q :query '[:find ?p :where [?p :person/name "Alice"]]})))
                  doc (:doc (request [in out] {:op :pull :pattern [:person/name] :eid eid}))]
              (is (= "Alice" (:person/name doc)))))))
      (finally ((:stop! t))))))

(deftest concurrent-writers-serialize-into-one-total-order
  (let [t (start-file-transactor!)]
    (try
      (with-socket t
        (fn [in out]
          (connect! [in out])
          (request [in out] {:op :transact
                             :tx-data [[:db/add "c" :db/ident :counter/n]
                                       [:db/add "c" :db/valueType :db.type/long]]})
          (testing "20 concurrent increments all land, in one total order"
            (let [replies (atom [])
                  threads
                  (mapv (fn [i]
                          (Thread. (fn []
                                     (with-open [s (Socket. "127.0.0.1" (:port t))]
                                       (let [refs [(.getInputStream s) (.getOutputStream s)]]
                                         (connect! refs)
                                         (let [r (request refs
                                                          {:op :transact
                                                           :tx-data [[:db/add (str "i" i) :counter/n i]]})]
                                           (swap! replies conj r)))))))
                        (range 20))]
              (doseq [th threads] (.start th))
              (doseq [th threads] (.join th))
              (let [ts (mapv :t @replies)]
                (testing "every writer got a distinct t from one contiguous range"
                  (is (= 20 (count (distinct ts))))
                  (is (= 20 (- (apply max ts) (apply min ts) -1))))
                (let [rows (request [in out] {:op :q :query '[:find ?n :where [?p :counter/n ?n]]})]
                  (is (= 20 (count (:rows rows))))
                  (is (= (set (range 20)) (set (map first (:rows rows)))))))))))
      (finally ((:stop! t))))))

(deftest unique-conflicts-return-structured-error-replies
  (let [t (start-file-transactor!)]
    (try
      (with-socket t
        (fn [in out]
          (connect! [in out])
          (request [in out] {:op :transact
                             :tx-data [[:db/add "em" :db/ident :person/email]
                                       [:db/add "em" :db/valueType :db.type/string]
                                       [:db/add "em" :db/unique :db.unique/value]]})
          (let [r1 (request [in out] {:op :transact :tx-data [[:db/add "e1" :person/email "x@y.io"]]})
                _ (is (= :ok (:status r1)))
                r2 (request [in out] {:op :transact :tx-data [[:db/add "e2" :person/email "x@y.io"]]})]
            (is (= :error (:status r2)))
            (is (= :transact/unique-conflict (:error r2)))
            (is (string? (:message r2))))
          (testing "the db is untouched after the failed write; a retry with a new value succeeds"
            (let [r3 (request [in out] {:op :transact :tx-data [[:db/add "e2" :person/email "y@z.io"]]})]
              (is (= :ok (:status r3)))))))
      (finally ((:stop! t))))))

(deftest transactor-restart-resumes-from-existing-storage
  (let [dir (tmp-dir)
        t1 (tx/start! {:storage :file :path dir :port 0})
        t1-last (try
                  (with-socket t1
                    (fn [in out]
                      (connect! [in out])
                      (request [in out] {:op :transact
                                         :tx-data [[:db/add "n" :db/ident :person/name]
                                                   [:db/add "n" :db/valueType :db.type/string]]})
                      (:t (request [in out] {:op :transact :tx-data [[:db/add "a" :person/name "Alice"]]}))))
                  (finally
                    ((:stop! t1))))]
    ;; the old transactor "dies"; a new one opens the same storage
    (let [t2 (tx/start! {:storage :file :path dir :port 0})]
      (try
        (with-socket t2
          (fn [in out]
            (let [hello (connect! [in out])]
              (testing "the restarted transactor resumes at the old t"
                (is (= :ok (:status hello)))
                (is (= t1-last (:t hello))))
              (let [r (request [in out] {:op :transact :tx-data [[:db/add "b" :person/name "Bob"]]})]
                (testing "t continues monotonically after restart"
                  (is (= :ok (:status r)))
                  (is (= (inc t1-last) (:t r))))
                (let [rows (:rows (request [in out] {:op :q :query '[:find ?n :where [?p :person/name ?n]]}))]
                  (is (= #{"Alice" "Bob"} (set (map first rows)))))))))
        (finally
          ((:stop! t2)))))))

(deftest parse-config-reads-edn
  (is (= {:port 4334 :storage :file :path "/var/db"}
         (tx/parse-config "{:port 4334 :storage :file :path \"/var/db\"}")))
  ;; the config leg of the :compact opt-in (ADR-0010): the key survives
  ;; parsing into the map start! consumes
  (is (= true (:compact (tx/parse-config "{:port 4334 :storage :file :compact true}")))))

(deftest op-handlers-cover-the-wire-table
  ;; every op the protocol table declares has a transactor-side handler, and
  ;; no handler exists for an op the table doesn't know (#26)
  (is (= (set (keys wire/ops))
         (set (keys kala.transactor/handlers)))))

(deftest file-lock-prevents-concurrent-transactors
  (testing "same-JVM second start! on the same :path throws :connect/store-locked"
    (let [dir (tmp-dir)
          t1 (tx/start! {:storage :file :path dir :port 0})
          unexpected-t2 (atom nil)]
      (try
        (let [ex (try
                   (let [t2 (tx/start! {:storage :file :path dir :port 0})]
                     (reset! unexpected-t2 t2)
                     nil)
                   (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex))
          (is (= :connect/store-locked (:kala/error (ex-data ex))))
          (is (= dir (:path (ex-data ex)))))
        (finally
          (when-let [t2 @unexpected-t2] ((:stop! t2)))
          ((:stop! t1))))
      (let [t3 (tx/start! {:storage :file :path dir :port 0})]
        (try
          (is (pos? (:port t3)))
          (finally
            ((:stop! t3)))))))

  (testing "cross-process OS FileLock on <path>/.lock blocks start! until released"
    (let [dir (tmp-dir)
          lock-script (str "(let [p (.toPath (clojure.java.io/file " (pr-str dir) " \".lock\"))"
                           "      _ (.mkdirs (clojure.java.io/file " (pr-str dir) "))"
                           "      ch (java.nio.channels.FileChannel/open p (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE java.nio.file.StandardOpenOption/WRITE]))"
                           "      lk (.lock ch)]"
                           "  (println \"LOCKED\") (flush)"
                           "  (.read System/in)"
                           "  (.release lk) (.close ch))")
          pb (ProcessBuilder. [(str (System/getProperty "java.home") "/bin/java")
                               "-cp" (System/getProperty "java.class.path")
                               "clojure.main" "-e" lock-script])
          proc (.start pb)
          reader (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream proc)))
          unexpected-t (atom nil)]
      (try
        (is (= "LOCKED" (.readLine reader)))
        (let [ex (try
                   (let [t (tx/start! {:storage :file :path dir :port 0})]
                     (reset! unexpected-t t)
                     nil)
                   (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex))
          (is (= :connect/store-locked (:kala/error (ex-data ex))))
          (is (= dir (:path (ex-data ex)))))
        (finally
          (when-let [t @unexpected-t] ((:stop! t)))
          (.destroyForcibly proc)
          (.waitFor proc 5 java.util.concurrent.TimeUnit/SECONDS)))
      (let [t-after (tx/start! {:storage :file :path dir :port 0})]
        (try
          (is (pos? (:port t-after)))
          (finally
            ((:stop! t-after)))))))

  (testing "failed start! after acquiring lock (e.g. BindException) releases lock cleanly"
    (let [dir1 (tmp-dir)
          dir2 (tmp-dir)
          t1 (tx/start! {:storage :file :path dir1 :port 0})]
      (try
        (is (thrown? java.net.BindException
                     (tx/start! {:storage :file :path dir2 :port (:port t1)})))
        (let [t2 (tx/start! {:storage :file :path dir2 :port 0})]
          (try
            (is (pos? (:port t2)))
            (finally
              ((:stop! t2)))))
        (finally
          ((:stop! t1)))))))

(deftest speculative-with-ids-are-unique-under-concurrency-and-evict-loudly
  (let [t (tx/start! {:storage :memory :port 0})]
    (try
      (with-socket t
        (fn [in out]
          (connect! [in out])
          (request [in out] {:op :transact
                             :tx-data [[:db/add "n" :db/ident :person/name]
                                       [:db/add "n" :db/valueType :db.type/string]]})
          (testing "8 concurrent threads x 12 :with ops produce 96 unique db-refs without collisions"
            (let [n-threads 8
                  per-thread 12
                  barrier (java.util.concurrent.CyclicBarrier. n-threads)
                  results (atom [])
                  threads (mapv (fn [tid]
                                  (Thread.
                                   (fn []
                                     (with-socket t
                                       (fn [tin tout]
                                         (connect! [tin tout])
                                         (dotimes [round per-thread]
                                           (.await barrier)
                                           (let [tag (str "t" tid "-r" round)
                                                 r (request [tin tout]
                                                            {:op :with
                                                             :tx-data [[:db/add "e" :person/name tag]]})]
                                             (swap! results conj [tag r]))))))))
                                (range n-threads))]
              (doseq [th threads] (.start th))
              (doseq [th threads] (.join th))
              (let [refs (mapv (comp :db-ref second) @results)]
                (is (= (* n-threads per-thread) (count refs)))
                (is (= (count refs) (count (distinct refs))))
                (doseq [[tag r] @results]
                  (let [qr (request [in out] {:op :q
                                              :db-ref (:db-ref r)
                                              :query '[:find ?n :where [?e :person/name ?n]]})]
                    (is (= :ok (:status qr)))
                    (is (= [[tag]] (:rows qr))))))))
          (testing "105 sequential :with ops evict the oldest 5 loudly with :db/stale-ref"
            (request [in out] {:op :transact
                               :tx-data [[:db/add "live" :person/name "LiveOnly"]]})
            (let [reps (mapv (fn [i]
                               (request [in out]
                                          {:op :with
                                           :tx-data [[:db/add "w" :person/name (str "Spec-" i)]]}))
                             (range 105))
                  evicted (subvec reps 0 5)
                  retained (subvec reps 5 105)]
              (doseq [r evicted]
                (let [ref (:db-ref r)
                      eid (get-in r [:tempids "w"])]
                  (doseq [req [{:op :q :db-ref ref :query '[:find ?n :where [?e :person/name ?n]]}
                               {:op :pull :db-ref ref :pattern [:person/name] :eid eid}
                               {:op :datoms :db-ref ref :index :eavt :components []}
                               {:op :with :db-ref ref :tx-data [[:db/add "x" :person/name "X"]]}]]
                    (let [err (request [in out] req)]
                      (is (= :error (:status err)) (str "expected stale-ref for " (:op req)))
                      (is (= :db/stale-ref (:error err)))
                      (is (= ref (:db-ref err)))))))
              (doseq [[idx r] (map-indexed vector retained)]
                (let [qr (request [in out] {:op :q
                                            :db-ref (:db-ref r)
                                            :query '[:find ?n :where [?e :person/name ?n]]})]
                  (is (= :ok (:status qr)))
                  (is (some #{[(str "Spec-" (+ idx 5))]} (:rows qr)))))))))
      (finally
        ((:stop! t))))))

(deftest async-notify-isolates-stalled-listeners-and-preserves-commit-order
  (testing "stalled listener does not block 15000 transacts; healthy listener receives all in strict order"
    (let [t (tx/start! {:storage :memory :port 0})
          stalled-sock (Socket.)
          healthy-sock (Socket.)]
      (try
        (.setReceiveBufferSize stalled-sock 1024)
        (.connect stalled-sock (java.net.InetSocketAddress. "127.0.0.1" (int (:port t))) 2000)
        (.setSoTimeout stalled-sock 2000)
        (.connect healthy-sock (java.net.InetSocketAddress. "127.0.0.1" (int (:port t))) 2000)
        (.setSoTimeout healthy-sock 5000)
        (let [s-in (.getInputStream stalled-sock)
              s-out (.getOutputStream stalled-sock)
              h-in (java.io.BufferedInputStream. (.getInputStream healthy-sock))
              h-out (java.io.BufferedOutputStream. (.getOutputStream healthy-sock))]
          (is (= :ok (:status (connect! [s-in s-out]))))
          (is (= :ok (:status (request [s-in s-out] {:op :listen}))))
          (is (= :ok (:status (connect! [h-in h-out]))))
          (is (= :ok (:status (request [h-in h-out] {:op :listen}))))
          (with-socket t
            (fn [raw-in raw-out]
              (let [w-in (java.io.BufferedInputStream. raw-in)
                    w-out (java.io.BufferedOutputStream. raw-out)]
                (connect! [w-in w-out])
                (is (= :ok (:status (request [w-in w-out]
                                             {:op :transact
                                              :tx-data [[:db/add "c" :db/ident :counter/n]
                                                        [:db/add "c" :db/valueType :db.type/long]]}))))
                ;; drain the schema notification on healthy listener (stalled never reads again)
                (is (= :tx-completed (:notification (wire/read-msg h-in))))
                (let [n-tx 15000
                      received (atom [])
                      reader-fut (future
                                   (dotimes [_ n-tx]
                                     (when-some [m (wire/read-msg h-in)]
                                       (swap! received conj m))))
                      writer-res (deref
                                  (future
                                    (dotimes [i n-tx]
                                      (let [r (request [w-in w-out]
                                                       {:op :transact
                                                        :tx-data [[:db/add (str "k" i) :counter/n i]]})]
                                        (when (not= :ok (:status r))
                                          (throw (ex-info "tx failed" r)))))
                                    :done)
                                  90000
                                  ::timeout)]
                  (is (= :done writer-res) "stalled listener must not block transacts")
                  (when (= :done writer-res)
                    (is (not= ::timeout (deref reader-fut 10000 ::timeout)))
                    (is (= n-tx (count @received)))
                    (let [ts (mapv :t @received)]
                      (is (apply < ts) "notifications must arrive in strict ascending :t order"))))))))
        (finally
          (try (.close stalled-sock) (catch Exception _))
          (try (.close healthy-sock) (catch Exception _))
          ((:stop! t))))))

  (testing "concurrent writers deliver identical strict ascending commit order to multiple listeners"
    (let [t (tx/start! {:storage :memory :port 0})
          l1 (Socket. "127.0.0.1" (int (:port t)))
          l2 (Socket. "127.0.0.1" (int (:port t)))]
      (try
        (.setSoTimeout l1 5000)
        (.setSoTimeout l2 5000)
        (let [in1 (.getInputStream l1) out1 (.getOutputStream l1)
              in2 (.getInputStream l2) out2 (.getOutputStream l2)]
          (connect! [in1 out1])
          (is (= :ok (:status (request [in1 out1] {:op :listen}))))
          (connect! [in2 out2])
          (is (= :ok (:status (request [in2 out2] {:op :listen}))))
          (with-socket t
            (fn [sin sout]
              (connect! [sin sout])
              (request [sin sout] {:op :transact
                                   :tx-data [[:db/add "c" :db/ident :counter/n]
                                             [:db/add "c" :db/valueType :db.type/long]]})
              (let [total 101
                    f1 (future (vec (repeatedly total #(wire/read-msg in1))))
                    f2 (future (vec (repeatedly total #(wire/read-msg in2))))
                    writers (mapv (fn [tid]
                                    (Thread.
                                     (fn []
                                       (with-socket t
                                         (fn [win wout]
                                           (connect! [win wout])
                                           (dotimes [i 25]
                                             (request [win wout]
                                                      {:op :transact
                                                       :tx-data [[:db/add (str "w" tid "-" i) :counter/n i]]})))))))
                                  (range 4))]
                (doseq [w writers] (.start w))
                (doseq [w writers] (.join w))
                (let [m1 (deref f1 5000 nil)
                      m2 (deref f2 5000 nil)]
                  (is (= total (count m1)))
                  (is (= m1 m2))
                  (is (apply < (map :t m1))))))))
        (finally
          (.close l1)
          (.close l2)
          ((:stop! t)))))))

(deftest transactor-timeouts-max-connections-and-stop-closes-sockets
  (testing "invalid :handshake-timeout-ms and :max-connections raise :connect/bad-option"
    (doseq [[opt bad] [[:handshake-timeout-ms 0]
                       [:handshake-timeout-ms -1]
                       [:handshake-timeout-ms "10"]
                       [:max-connections 0]
                       [:max-connections -1]
                       [:max-connections "5"]]]
      (let [unexpected-t (atom nil)
            ex (try
                 (let [t (tx/start! {:storage :memory :port 0 opt bad})]
                   (reset! unexpected-t t)
                   nil)
                 (catch clojure.lang.ExceptionInfo e e))]
        (when-let [t @unexpected-t] ((:stop! t)))
        (is (some? ex) (str opt " " (pr-str bad)))
        (is (= :connect/bad-option (:kala/error (ex-data ex))))
        (is (= opt (:option (ex-data ex)))))))

  (testing "handshake timeout closes idle pre-connect sockets, and resets SO_TIMEOUT after :connect"
    (let [t (tx/start! {:storage :memory :port 0 :handshake-timeout-ms 150})]
      (try
        (with-open [idle (Socket. "127.0.0.1" (int (:port t)))]
          (.setSoTimeout idle 1500)
          (is (nil? (try (wire/read-msg (.getInputStream idle))
                         (catch java.net.SocketTimeoutException _ ::client-timeout)))))
        (with-socket t
          (fn [in out]
            (is (= :ok (:status (connect! [in out]))))
            (Thread/sleep 300)
            (is (= :ok (:status (request [in out] {:op :db}))))))
        (finally
          ((:stop! t))))))

  (testing "bounded :max-connections rejects overflow while keeping active connections alive"
    (let [t (tx/start! {:storage :memory :port 0 :max-connections 2})
          s1 (Socket. "127.0.0.1" (int (:port t)))
          s2 (Socket. "127.0.0.1" (int (:port t)))]
      (try
        (let [r1 [(.getInputStream s1) (.getOutputStream s1)]
              r2 [(.getInputStream s2) (.getOutputStream s2)]]
          (is (= :ok (:status (connect! r1))))
          (is (= :ok (:status (connect! r2))))
          (with-open [s3 (Socket. "127.0.0.1" (int (:port t)))]
            (.setSoTimeout s3 1500)
            (let [res (try
                        (connect! [(.getInputStream s3) (.getOutputStream s3)])
                        (catch java.net.SocketTimeoutException _ ::timeout)
                        (catch java.net.SocketException _ nil))]
              (is (nil? res) (str "expected 3rd connection to be rejected/closed, got " (pr-str res)))))
          (is (= :ok (:status (request r1 {:op :db}))))
          (is (= :ok (:status (request r2 {:op :db}))))
          (.close s1)
          (let [deadline (+ (System/currentTimeMillis) 2000)
                res (loop []
                      (let [attempt (try
                                      (with-socket t
                                        (fn [in4 out4]
                                          [(connect! [in4 out4])
                                           (request [in4 out4] {:op :db})]))
                                      (catch java.io.IOException _ nil))]
                        (if (and attempt (= :ok (:status (first attempt))))
                          attempt
                          (when (< (System/currentTimeMillis) deadline)
                            (Thread/sleep 10)
                            (recur)))))]
            (is (some? res))
            (is (= :ok (:status (first res))))
            (is (= :ok (:status (second res))))))
        (finally
          (try (.close s1) (catch Exception _))
          (try (.close s2) (catch Exception _))
          ((:stop! t))))))

  (testing ":stop! closes open handshaked and :listen sockets promptly"
    (let [t (tx/start! {:storage :memory :port 0})
          s-idle (Socket. "127.0.0.1" (int (:port t)))
          s-listen (Socket. "127.0.0.1" (int (:port t)))]
      (try
        (.setSoTimeout s-idle 1500)
        (.setSoTimeout s-listen 1500)
        (is (= :ok (:status (connect! [(.getInputStream s-idle) (.getOutputStream s-idle)]))))
        (is (= :ok (:status (connect! [(.getInputStream s-listen) (.getOutputStream s-listen)]))))
        (is (= :ok (:status (request [(.getInputStream s-listen) (.getOutputStream s-listen)] {:op :listen}))))
        ((:stop! t))
        (is (nil? (try (wire/read-msg (.getInputStream s-idle))
                       (catch java.net.SocketTimeoutException _ ::client-timeout))))
        (is (nil? (try (wire/read-msg (.getInputStream s-listen))
                       (catch java.net.SocketTimeoutException _ ::client-timeout))))
        (finally
          (try (.close s-idle) (catch Exception _))
          (try (.close s-listen) (catch Exception _))
          ((:stop! t)))))))

(deftest listener-stop-race-emits-no-uncaught-exceptions
  (let [uncaught (atom [])
        prev-handler (Thread/getDefaultUncaughtExceptionHandler)]
    (Thread/setDefaultUncaughtExceptionHandler
     (reify Thread$UncaughtExceptionHandler
       (uncaughtException [_ thread throwable]
         (swap! uncaught conj {:thread (.getName thread)
                               :class (class throwable)
                               :message (.getMessage throwable)}))))
    (try
      (dotimes [_ 30]
        (let [t (tx/start! {:storage :memory :port 0})
              conn (client/connect {:host "127.0.0.1" :port (:port t)})]
          (try
            (let [tx-fut (future
                           (dotimes [_ 10]
                             (try
                               (api/transact conn [[:db/add "a" :db/ident :t/race]])
                               (catch Exception _))))
                  l-futs (mapv (fn [_]
                                 (future
                                   (dotimes [_ 5]
                                     (try
                                       (let [l (client/listen conn (fn [_]))]
                                         ((:stop! l)))
                                       (catch Exception _)))))
                               (range 4))]
              (Thread/sleep 2)
              ((:stop! t))
              (doseq [f l-futs] @f)
              @tx-fut)
            (finally
              (client/close conn)
              ((:stop! t))))))
      (is (empty? @uncaught) (str "Unexpected uncaught exceptions: " (pr-str @uncaught)))
      (finally
        (Thread/setDefaultUncaughtExceptionHandler prev-handler)))))

(deftest stop-closes-concurrently-accepted-sockets-without-stalling
  (dotimes [_ 10]
    (let [dir (tmp-dir)
          t (tx/start! {:storage :file :path dir :port 0})
          conns (atom [])
          stop-flag (atom false)
          connectors (mapv
                      (fn [_]
                        (future
                          (while (not @stop-flag)
                            (try
                              (let [c (client/connect {:host "127.0.0.1"
                                                       :port (:port t)
                                                       :connect-timeout-ms 200
                                                       :read-timeout-ms 200})]
                                (swap! conns conj c))
                              (catch Exception _)))))
                      (range 4))]
      (try
        (Thread/sleep 30)
        (let [t0 (System/nanoTime)]
          ((:stop! t))
          (let [elapsed-ms (/ (- (System/nanoTime) t0) 1e6)]
            (reset! stop-flag true)
            (doseq [f connectors] @f)
            (is (< elapsed-ms 1500.0)
                (str ":stop! stalled (elapsed-ms=" elapsed-ms "); leaked handler thread?"))))
        (let [t2 (tx/start! {:storage :file :path dir :port 0})]
          ((:stop! t2)))
        (finally
          (reset! stop-flag true)
          (doseq [f connectors] @f)
          (doseq [c @conns] (try (client/close c) (catch Exception _)))
          ((:stop! t)))))))

(defn- run-child-start-probe [dir]
  (let [script (str "(require '[kala.transactor :as tx])"
                    "(try"
                    "  (let [t (tx/start! {:storage :file :path " (pr-str dir) " :port 0})]"
                    "    ((:stop! t))"
                    "    (println \"STARTED\"))"
                    "  (catch clojure.lang.ExceptionInfo e"
                    "    (println \"ERR\" (pr-str (:kala/error (ex-data e))))))")
        pb (doto (ProcessBuilder. [(str (System/getProperty "java.home") "/bin/java")
                                   "-cp" (System/getProperty "java.class.path")
                                   "clojure.main" "-e" script])
             (.redirectErrorStream true))
        proc (.start pb)]
    (try
      (let [out (slurp (.getInputStream proc))
            finished? (.waitFor proc 30 java.util.concurrent.TimeUnit/SECONDS)]
        {:finished? finished?
         :exit (when finished? (.exitValue proc))
         :out (str/trim out)})
      (finally
        (.destroyForcibly proc)))))

(deftest same-jvm-lock-refusal-preserves-os-file-lock
  (let [dir (tmp-dir)
        link-parent (java.nio.file.Files/createTempDirectory
                     (str "kala-tx-link-" (java.util.UUID/randomUUID))
                     (make-array java.nio.file.attribute.FileAttribute 0))
        link-path (.resolve link-parent "store-link")
        t1-ref (atom nil)
        unexpected-t (atom nil)]
    (try
      (java.nio.file.Files/createSymbolicLink
       link-path
       (java.nio.file.Paths/get dir (make-array String 0))
       (make-array java.nio.file.attribute.FileAttribute 0))
      (reset! t1-ref (tx/start! {:storage :file :path dir :port 0}))
      (testing "initial cross-process start! is refused while t1 holds .lock"
        (let [res (run-child-start-probe dir)]
          (is (:finished? res))
          (is (= 0 (:exit res)))
          (is (= "ERR :connect/store-locked" (:out res)))))
      (testing "same-JVM start! on dir, dir/., and symlink are refused without dropping t1's OS FileLock"
        (doseq [p [dir (str dir "/.") (str link-path)]]
          (let [ex (try
                     (let [t2 (tx/start! {:storage :file :path p :port 0})]
                       (reset! unexpected-t t2)
                       nil)
                     (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex) (str "expected :connect/store-locked for " p))
            (is (= :connect/store-locked (:kala/error (ex-data ex)))))))
      (testing "subsequent cross-process start! while t1 is still alive is STILL refused"
        (let [res (run-child-start-probe dir)]
          (is (:finished? res))
          (is (= 0 (:exit res)))
          (is (= "ERR :connect/store-locked" (:out res)))))
      (finally
        (when-let [t @unexpected-t] ((:stop! t)))
        (when-let [t1 @t1-ref] ((:stop! t1)))
        (try (java.nio.file.Files/deleteIfExists link-path) (catch Exception _))
        (try (java.nio.file.Files/deleteIfExists link-parent) (catch Exception _))))
    (testing "restart succeeds after t1 stops"
      (let [t-after (tx/start! {:storage :file :path dir :port 0})]
        (try
          (is (pos? (:port t-after)))
          (finally
            ((:stop! t-after))))))))

(deftest concurrent-stop-waits-for-lock-release
  (dotimes [round 20]
    (let [dir (tmp-dir)
          t (tx/start! {:storage :file :path dir :port 0})
          c (client/connect {:host "127.0.0.1" :port (:port t)})
          l (client/listen c (fn [_]))
          barrier (java.util.concurrent.CyclicBarrier. 2)
          start-err (atom nil)
          restarted (atom nil)]
      (try
        (let [th1 (Thread. (fn []
                             (.await barrier)
                             ((:stop! t))))
              th2 (Thread. (fn []
                             (.await barrier)
                             ((:stop! t))
                             (try
                               (reset! restarted (tx/start! {:storage :file :path dir :port 0}))
                               (catch Throwable ex
                                 (reset! start-err ex)))))]
          (.start th1)
          (.start th2)
          (.join th1 10000)
          (.join th2 10000)
          (is (nil? @start-err) (str "round " round " failed: " (pr-str @start-err)))
          (is (some? @restarted) (str "round " round " did not restart"))
          (when-let [t2 @restarted]
            (is (pos? (:port t2)))))
        (finally
          (when-let [t2 @restarted] (try ((:stop! t2)) (catch Exception _)))
          (try ((:stop! l)) (catch Exception _))
          (try (client/close c) (catch Exception _))
          (try ((:stop! t)) (catch Exception _)))))))

(deftest recent-db-window-avoids-cold-replay-and-respects-compaction
  (let [t (tx/start! {:storage :memory :port 0 :compact true})
        c (client/connect {:host "127.0.0.1" :port (:port t)})
        replays (atom 0)
        replay-var (requiring-resolve 'kala.time-travel/replay)
        orig-replay @replay-var]
    (try
      (api/transact c [[:db/add "a" :db/ident :r/name]
                       [:db/add "a" :db/valueType :db.type/string]
                       [:db/add "a" :db/cardinality :db.cardinality/one]])
      (let [db1 (api/db c)
            _ (api/transact c [[:db/add "e1" :r/name "first"]])
            db2 (api/db c)
            _ (api/transact c [[:db/add "e2" :r/name "second"]])
            db3 (api/db c)]
        (is (= (inc (api/db-t db1)) (api/db-t db2)))
        (is (= (inc (api/db-t db2)) (api/db-t db3)))
        (with-redefs-fn {replay-var (fn [& args]
                                      (swap! replays inc)
                                      (apply orig-replay args))}
          (fn []
            (is (= #{["first"]} (set (api/q '[:find ?n :where [_ :r/name ?n]] db2))))
            (is (zero? @replays) "recent pinned db2 must be served from recent-dbs without cold replay")))
        (let [base (:t (api/compact c))]
          (is (= base (api/db-t db3)))
          (let [err (try
                      (api/q '[:find ?n :where [_ :r/name ?n]] db2)
                      nil
                      (catch clojure.lang.ExceptionInfo e e))]
            (is (some? err))
            (is (= :db/pruned-t (:kala/error (ex-data err)))))))
      (finally
        (client/close c)
        ((:stop! t))))))
