(ns kala.compaction-test
  "The compaction seam: checkpoint-and-prune preserves the live db, the
  allocation counter, and time travel above the base on both backends;
  history below the base is loudly pruned (:db/pruned-t); and the
  monotonicity guard survives a log that pruning emptied — including
  across a reopen, where no log files remain to derive the floor from."
  (:require [clojure.test :refer [deftest is testing]]
            [kala.api :as api]
            [kala.client :as client]
            [kala.compaction :as compaction]
            [kala.core :as core]
            [kala.storage :as storage]
            [kala.storage.file :as file]
            [kala.storage.memory :as memory]
            [kala.time-travel :as time-travel]
            [kala.transactor :as tx])
  (:import [java.util UUID]
           [java.util.concurrent CountDownLatch]))

(defn- tmp-dir []
  (str (java.nio.file.Files/createTempDirectory
        (str "kala-compact-" (UUID/randomUUID))
        (make-array java.nio.file.attribute.FileAttribute 0))))

(def ^:private schema
  [[:db/add "s1" :db/ident :x/name]
   [:db/add "s1" :db/valueType :db.type/string]
   [:db/add "s1" :db/cardinality :db.cardinality/one]
   [:db/add "s2" :db/ident :x/age]
   [:db/add "s2" :db/valueType :db.type/long]
   [:db/add "s2" :db/cardinality :db.cardinality/one]
   [:db/add "s3" :db/ident :x/friend]
   [:db/add "s3" :db/valueType :db.type/ref]
   [:db/add "s3" :db/cardinality :db.cardinality/one]])

(def ^:private names-q '[:find ?n :where [_ :x/name ?n]])

(defn- project [db]
  (mapv (fn [^kala.core.Datom d]
          [(.e d) (.a d) (.v d) (.tx d) (.added d)])
        (api/datoms db :eavt [])))

(defn- by-name
  [db n]
  (ffirst (api/q '[:find ?e :in $ ?n :where [?e :x/name ?n]] db n)))

(defn- build-store!
  "Schema, three people, a friend edge, and a correction (retract and
  re-assert alice's age) — a log with history worth pruning."
  [connect-opts]
  (let [conn (api/connect connect-opts)
        _ (api/transact conn schema)
        _ (api/transact conn [[:db/add "a" :x/name "alice"]
                              [:db/add "a" :x/age 30]
                              [:db/add "b" :x/name "bob"]
                              [:db/add "b" :x/age 25]
                              [:db/add "c" :x/name "carol"]])
        db (api/db conn)
        alice (by-name db "alice")
        bob (by-name db "bob")
        _ (api/transact conn [[:db/add alice :x/friend bob]])
        _ (api/transact conn [[:db/retract alice :x/age 30]
                              [:db/add alice :x/age 31]])]
    {:conn conn
     :t (api/db-t (api/db conn))
     :names (fn [] (set (map first (api/q names-q (api/db conn)))))}))

(deftest compaction-preserves-the-live-db
  (doseq [[label opts] [["memory" {:storage :memory}]
                        ["file" {:storage :file :path (tmp-dir)}]]]
    (testing (str label " backend")
      (let [{:keys [conn names] :as built} (build-store! opts)
            before (project (api/db conn))
            storage-h (api/db-storage (api/db conn))
            prunable (count (storage/log-scan storage-h 0 (:t built)))
            report (api/compact conn)]
        (testing "the report names the base and its work"
          (is (= (:t built) (:t report)))
          (is (pos? (:datoms report)))
          (is (= prunable (:pruned report))))
        (testing "the live db is untouched"
          (is (= (:t built) (api/db-t (api/db conn))))
          (is (= before (project (api/db conn))))
          (is (= #{"alice" "bob" "carol"} (names))))
        (testing "the log below the base is gone; the checkpoint segment exists"
          (is (empty? (storage/log-scan storage-h 0 (:t report))))
          (is (some? (storage/get-segment storage-h storage/checkpoint-segment-id)))
          (is (= (:t report) (compaction/checkpoint-base storage-h))))))))

(deftest reopen-after-compaction-replays-checkpoint-plus-tail
  (let [dir (tmp-dir)
        {:keys [conn]} (build-store! {:storage :file :path dir})
        before (project (api/db conn))
        report (api/compact conn)
        ;; writes above the base: a new entity and fresh vocabulary
        _ (api/transact conn [[:db/add "s4" :db/ident :x/email]
                              [:db/add "s4" :db/valueType :db.type/string]
                              [:db/add "s4" :db/cardinality :db.cardinality/one]])
        _ (api/transact conn [[:db/add "d" :x/name "dave"]
                              [:db/add "d" :x/email "d@x.io"]])
        tail-t (api/db-t (api/db conn))
        reopened (api/connect {:storage :file :path dir})]
    (testing "the reopened store is the pre-compaction db plus the tail"
      (is (= tail-t (api/db-t (api/db reopened))))
      (is (= (project (api/db conn)) (project (api/db reopened))))
      (is (= before (project (api/as-of (api/db reopened) (:t report))))))
    (testing "vocabulary registered before the base resolves after reopen"
      (is (= "d@x.io" (:x/email (api/pull (api/db reopened) '[*]
                                          (ffirst (api/q '[:find ?e :in $ ?n :where [?e :x/name ?n]]
                                                          (api/db reopened) "dave"))))))
      (is (= #{"alice" "bob" "carol" "dave"}
             (set (map first (api/q names-q (api/db reopened)))))))
    (testing "the monotonicity guard survives the reopen with no log files below the base"
      (let [fresh (file/open-storage dir)]
        (is (thrown-with-msg? Exception #"strictly increasing"
                              (storage/append-log fresh {:t 2 :datoms []}))))
      (testing "and on the running adapter too"
        (let [live (file/open-storage dir)]
          (is (thrown-with-msg? Exception #"strictly increasing"
                                (storage/append-log live {:t (:t report) :datoms []}))))))))

(deftest as-of-below-the-base-raises-and-above-it-is-exact
  (let [dir (tmp-dir)
        {:keys [conn]} (build-store! {:storage :file :path dir})
        base (:t (api/compact conn))
        _ (api/transact conn [[:db/add "e" :x/name "erin"]])
        db (api/db conn)
        reopened (api/connect {:storage :file :path dir})
        reopened-db (api/db reopened)]
    (testing "as-of below the base raises the pruned-history kind, both processes"
      (doseq [d [db reopened-db]]
        (let [e (try (api/as-of d (dec base)) nil
                     (catch Exception e e))]
          (is (some? e))
          (is (= :db/pruned-t (:kala/error (ex-data e))))
          (is (= base (:base (ex-data e)))))))
    (testing "as-of at the base is the checkpoint state"
      (is (= #{"alice" "bob" "carol"}
             (set (map first (api/q names-q (api/as-of db base)))))))
    (testing "as-of above the base sees pre-base facts by their original tx"
      (is (= #{"alice" "bob" "carol" "erin"}
             (set (map first (api/q names-q (api/as-of db (api/db-t db)))))))
      (is (= #{"alice" "bob" "carol" "erin"}
             (set (map first (api/q names-q (api/as-of reopened-db (api/db-t reopened-db))))))))))

(deftest allocation-counter-survives-retracted-entities
  ;; the regression the explicit :next-idx exists for: an entity whose
  ;; every datom was retracted contributes nothing to a datom-max over
  ;; live state, so its id could be re-allocated after compaction
  (let [dir (tmp-dir)
        conn (api/connect {:storage :file :path dir})
        _ (api/transact conn schema)
        doomed (get (:tempids (api/transact conn [[:db/add "doomed" :x/name "gone"]])) "doomed")
        _ (api/transact conn [[:db.fn/retractEntity doomed]])
        _ (api/compact conn)
        after (get (:tempids (api/transact conn [[:db/add "fresh" :x/name "here"]])) "fresh")]
    (testing "the retracted entity's id is never reused"
      (is (> after doomed))
      (testing "and the counter survives the reopen too"
        (let [reopened (api/connect {:storage :file :path dir})
              later (get (:tempids (api/transact reopened [[:db/add "fresh2" :x/name "here2"]])) "fresh2")]
          (is (> later after)))))))

(deftest compaction-repeats-and-advances-the-base
  (let [dir (tmp-dir)
        {:keys [conn]} (build-store! {:storage :file :path dir})
        first-base (:t (api/compact conn))
        between (get (:tempids (api/transact conn [[:db/add "z" :x/name "zoe"]])) "z")
        _ (api/transact conn [[:db/retract between :x/name "zoe"]])
        second (:t (api/compact conn))]
    (testing "a second compaction moves the base forward"
      (is (< first-base second))
      (is (= second (compaction/checkpoint-base (api/db-storage (api/db conn))))))
    (testing "the window between the bases stays readable as-of"
      (let [db (api/db conn)]
        (is (some? (api/q '[:find ?e :in $ ?n :where [?e :x/name ?n]] (api/as-of db second) "zoe"))))
      (testing "and below the first base still raises"
        (is (= :db/pruned-t (:kala/error (try (api/as-of (api/db conn) (dec first-base)) nil
                                              (catch Exception e (ex-data e))))))))
    (testing "the re-run pruned the tail it covered"
      (is (empty? (storage/log-scan (api/db-storage (api/db conn)) 0 second))))))

(deftest history-after-compaction-shows-survivors-plus-the-tail
  (let [dir (tmp-dir)
        {:keys [conn]} (build-store! {:storage :file :path dir})
        alice (ffirst (api/q '[:find ?e :in $ ?n :where [?e :x/name ?n]] (api/db conn) "alice"))
        _ (api/compact conn)
        _ (api/transact conn [[:db/retract alice :x/age 31]])
        h (api/history (api/db conn))
        age-story (set (map (juxt :v :added)
                            (filter #(= :x/age (:a %)) (api/datoms h :eavt [alice]))))]
    (testing "the correction's OUTCOME survives; the trail below the base does not"
      ;; pre-base: 30 asserted then corrected away; the checkpoint holds
      ;; only the live 31, so history shows no 30 at all
      (is (contains? age-story [31 true]))
      (is (not (contains? age-story [30 true])))
      (is (not (contains? age-story [30 false])))
      (testing "post-compaction retracts are full history members"
        (is (contains? age-story [31 false]))))
    (testing "the name (never touched) reads as ever-asserted"
      (is (contains? (set (map (juxt :v :added)
                               (filter #(= :x/name (:a %)) (api/datoms h :eavt [alice]))))
                     ["alice" true])))))

(deftest compaction-crash-windows-replay-identically
  ;; ADR-0008's crash claim, executed rather than argued: every window
  ;; between the checkpoint put and the end of the prune replays to the
  ;; same store. The simulation is exact at the protocol level — the
  ;; checkpoint put is the only durable act before pruning starts, and a
  ;; partial prune is just a log missing some pre-base entries.
  (let [dir (tmp-dir)
        {:keys [conn] :as built} (build-store! {:storage :file :path dir})
        before (project (api/db conn))
        base (:t built)
        s (api/db-storage (api/db conn))]
    (testing "dies after the checkpoint put, before any pruning"
      (storage/put-segment s storage/checkpoint-segment-id
                           (compaction/checkpoint (api/db conn)))
      (let [reopened (api/connect {:storage :file :path dir})]
        (is (= base (api/db-t (api/db reopened))))
        (is (= before (project (api/db reopened))))))
    (testing "dies mid-prune: pre-base leftovers are skipped by range"
      (storage/prune-log! s (- base 2))
      (let [reopened (api/connect {:storage :file :path dir})]
        (is (= before (project (api/db reopened))))))
    (testing "the surviving process finishes the job; the store stays whole"
      (let [report (api/compact conn)]
        (is (= base (:t report)))
        (is (empty? (storage/log-scan s 0 base)))
        (is (= before (project (api/db conn))))
        (api/transact conn [[:db/add "post" :x/name "post-crash"]])
        (is (contains? (set (map first (api/q names-q (api/db conn))))
                       "post-crash"))))))

(deftest monotonic-guard-after-compaction-memory
  ;; the memory backend's prune floor, the twin of the file adapter's
  ;; reopen floor: an emptied log still rejects a stale t
  (let [{:keys [conn]} (build-store! {:storage :memory})]
    (api/compact conn)
    (is (thrown-with-msg? Exception #"strictly increasing"
                          (storage/append-log (api/db-storage (api/db conn))
                                              {:t 2 :datoms []})))))

(deftest compaction-races-concurrent-client-writes-without-loss
  ;; compact! is safe to interleave with live writes (its docstring
  ;; claims it; this proves it): concurrent client transacts through a
  ;; real transactor while compaction runs on the transactor's own peer
  ;; connection — the callers never share a lock. Every tx that acked
  ;; must survive, whether it landed before the base (in the checkpoint)
  ;; or after it (in the tail), across a reopen.
  (let [dir (tmp-dir)
        t (tx/start! {:storage :file :path dir :port 0})
        per-writer 50
        writers 4]
    (try
      (api/transact (:conn t) schema)
      (let [acks (atom 0)
            fs (mapv (fn [w]
                       (future
                         (let [conn (client/connect {:host "127.0.0.1" :port (:port t)})]
                           (try
                             (mapv (fn [i]
                                     (api/transact conn
                                                   [[:db/add (str "w" w "i" i)
                                                     :x/name (str "writer " w " #" i)]])
                                     (swap! acks inc))
                                   (range per-writer))
                             (finally (client/close conn))))))
                     (range writers))]
        ;; overlap, deterministically enough: compact as soon as the first
        ;; ack lands — the writers still have almost everything to go
        (loop [] (when (zero? @acks) (Thread/sleep 1) (recur)))
        (let [report (api/compact (:conn t))]
          (doseq [f fs] (deref f))
          (let [expected (set (for [w (range writers), i (range per-writer)]
                                (str "writer " w " #" i)))
                reopened (api/connect {:storage :file :path dir})
                got (set (map first (api/q names-q (api/db reopened))))]
            (testing "every acked write survives the race and the reopen"
              (is (= expected got)))
            (testing "the base sits at or before everything that followed it"
              (is (<= (:t report) (api/db-t (api/db reopened))))))))
      (finally
        ((:stop! t))))))

(deftest a-transactor-refuses-client-compaction-by-default
  ;; ADR-0010: pruning history over the wire is the operator's opt-in —
  ;; the default transactor refuses with the structured kind, and the
  ;; refusal is a per-op failure: the connection lives on.
  (let [t (tx/start! {:storage :memory :port 0})]
    (try
      (let [conn (client/connect {:host "127.0.0.1" :port (:port t)})]
        (api/transact conn schema)
        (api/transact conn [[:db/add "a" :x/name "alice"]])
        (testing "the refusal is the structured kind"
          (is (= :compact/disabled
                 (:kala/error (try (api/compact conn) nil
                                   (catch Exception e (ex-data e)))))))
        (testing "the connection lives on after the refusal"
          (api/transact conn [[:db/add "b" :x/name "bob"]])
          (is (= #{"alice" "bob"}
                 (set (map first (api/q names-q (api/db conn))))))))
      (finally
        ((:stop! t))))))

(deftest client-mode-compaction-checkpoints-and-prunes-the-transactors-store
  ;; ADR-0010: with :compact true, any client bounds boot replay — the
  ;; peer's own {:t :datoms :pruned} report, the same loud pruned-history
  ;; rules, and a reopen that replays checkpoint + tail.
  (let [dir (tmp-dir)
        t (tx/start! {:storage :file :path dir :port 0 :compact true})
        conn (client/connect {:host "127.0.0.1" :port (:port t)})
        _ (api/transact conn schema)
        _ (api/transact conn [[:db/add "a" :x/name "alice"]
                              [:db/add "a" :x/age 30]])
        alice (ffirst (api/q '[:find ?e :in $ ?n :where [?e :x/name ?n]]
                              (api/db conn) "alice"))
        ;; a correction worth pruning: the trail is the point
        correction (api/transact conn [[:db/retract alice :x/age 30]
                                       [:db/add alice :x/age 31]])
        pre-t (:t correction)
        report (api/compact conn)]
    (try
      (testing "the reply is the peer's report"
        (is (= pre-t (:t report)))
        (is (pos? (:datoms report)))
        (is (pos? (:pruned report))))
      (testing "as-of below the base raises the pruned kind through the wire"
        (let [e (try (api/q '[:find ?v :where [_ :x/age ?v]]
                            (api/as-of (api/db conn) (dec pre-t)))
                     nil
                     (catch Exception e e))]
          (is (= :db/pruned-t (:kala/error (ex-data e))))
          ;; the wire whitelist keeps the requested t; :base stays in-process
          (is (= (dec pre-t) (:t (ex-data e))))))
      (testing "the store keeps taking writes above the base"
        (api/transact conn [[:db/add "d" :x/name "dave"]])
        (is (= #{"alice" "dave"}
               (set (map first (api/q names-q (api/db conn)))))))
      ;; the transactor releases the store before the reopen reads it
      ((:stop! t))
      (testing "the reopen replays checkpoint + tail"
        (let [reopened (api/connect {:storage :file :path dir})]
          (is (= #{"alice" "dave"}
                 (set (map first (api/q names-q (api/db reopened))))))))
      (finally
        ((:stop! t))))))

(deftest concurrent-peer-transact-and-compact-preserve-base-t-and-all-writes
  (doseq [[label mk-opts] [["memory" (fn [] {:storage :memory})]
                           ["file" (fn [] {:storage :file :path (tmp-dir)})]]]
    (testing (str label " backend")
      (let [opts (mk-opts)
            conn (api/connect opts)
            _ (api/transact conn schema)
            writers 4
            phase1-per-writer 25
            phase2-per-writer 15
            total-per-writer (+ phase1-per-writer phase2-per-writer)
            expected (set (for [w (range writers) i (range total-per-writer)]
                            (str "p-" w "-" i)))
            start-gate (CountDownLatch. 1)
            phase1-done (CountDownLatch. writers)
            phase2-gate (CountDownLatch. 1)
            stop-compactors? (atom false)
            compact-reports (atom [])
            writer-futs
            (mapv (fn [w]
                    (future
                      (.await start-gate)
                      (let [res1 (mapv (fn [i]
                                         (try
                                           {:ok (api/transact conn
                                                              [[:db/add (str "e-" w "-" i)
                                                                :x/name (str "p-" w "-" i)]])}
                                           (catch Throwable t {:err t})))
                                       (range phase1-per-writer))
                            _ (.countDown phase1-done)
                            _ (.await phase2-gate)
                            res2 (mapv (fn [i]
                                         (try
                                           {:ok (api/transact conn
                                                              [[:db/add (str "e-" w "-" i)
                                                                :x/name (str "p-" w "-" i)]])}
                                           (catch Throwable t {:err t})))
                                       (range phase1-per-writer total-per-writer))]
                        (into res1 res2))))
                  (range writers))
            compactor-futs
            (mapv (fn [_]
                    (future
                      (.await start-gate)
                      (loop [errs []]
                        (if @stop-compactors?
                          errs
                          (let [err (try
                                      (let [r (api/compact conn)]
                                        (swap! compact-reports conj r))
                                      nil
                                      (catch Throwable t t))]
                            (Thread/yield)
                            (recur (if err (conj errs err) errs)))))))
                  (range 2))]
        (.countDown start-gate)
        (.await phase1-done)
        (loop []
          (when (empty? @compact-reports)
            (Thread/sleep 1)
            (recur)))
        (reset! stop-compactors? true)
        (let [compactor-errors (mapcat deref compactor-futs)
              _ (.countDown phase2-gate)
              writer-results (mapcat deref writer-futs)
              writer-errors (keep :err writer-results)
              reports @compact-reports
              max-base (apply max (map :t reports))
              db-now (api/db conn)
              storage-h (api/db-storage db-now)
              got (set (map first (api/q names-q db-now)))]
          (is (empty? writer-errors) (pr-str (mapv ex-message writer-errors)))
          (is (empty? compactor-errors) (pr-str (mapv ex-message compactor-errors)))
          (is (seq reports))
          (is (= expected got))
          (is (= max-base (::core/base-t db-now)))
          (is (= max-base (compaction/checkpoint-base storage-h)))
          (let [e (try (api/as-of db-now 1) nil (catch Exception ex ex))]
            (is (some? e))
            (is (= :db/pruned-t (:kala/error (ex-data e))))
            (is (= max-base (:base (ex-data e)))))
          (let [restored (if (= :file (:storage opts))
                           (api/db (api/connect opts))
                           (time-travel/restore-db storage-h))]
            (is (= (api/db-t db-now) (api/db-t restored)))
            (is (= max-base (::core/base-t restored)))
            (is (= expected (set (map first (api/q names-q restored)))))))))))

(deftest single-writer-transact-does-not-clobber-concurrent-compact-base-t
  (doseq [[label mk-opts] [["memory" (fn [] {:storage :memory})]
                           ["file" (fn [] {:storage :file :path (tmp-dir)})]]]
    (testing (str label " backend")
      (let [opts (mk-opts)
            conn (api/connect opts)
            _ (api/transact conn schema)
            phase1-count 80
            total-count 120
            expected (set (map #(str "sw-" %) (range total-count)))
            start-gate (CountDownLatch. 1)
            phase1-done (CountDownLatch. 1)
            phase2-gate (CountDownLatch. 1)
            stop-compactor? (atom false)
            compact-reports (atom [])
            writer-fut
            (future
              (.await start-gate)
              (let [res1 (mapv (fn [i]
                                 (try
                                   {:ok (api/transact conn
                                                      [[:db/add (str "sw-" i)
                                                        :x/name (str "sw-" i)]])}
                                   (catch Throwable t {:err t})))
                               (range phase1-count))
                    _ (.countDown phase1-done)
                    _ (.await phase2-gate)
                    res2 (mapv (fn [i]
                                 (try
                                   {:ok (api/transact conn
                                                      [[:db/add (str "sw-" i)
                                                        :x/name (str "sw-" i)]])}
                                   (catch Throwable t {:err t})))
                               (range phase1-count total-count))]
                (into res1 res2)))
            compactor-fut
            (future
              (.await start-gate)
              (loop [errs []]
                (if @stop-compactor?
                  errs
                  (let [err (try
                              (swap! compact-reports conj (api/compact conn))
                              nil
                              (catch Throwable t t))]
                    (Thread/yield)
                    (recur (if err (conj errs err) errs))))))]
        (.countDown start-gate)
        (.await phase1-done)
        (loop []
          (when (empty? @compact-reports)
            (Thread/sleep 1)
            (recur)))
        (reset! stop-compactor? true)
        (let [compactor-errors @compactor-fut
              _ (.countDown phase2-gate)
              writer-results @writer-fut
              writer-errors (keep :err writer-results)
              db-now (api/db conn)
              storage-h (api/db-storage db-now)
              ckpt-base (compaction/checkpoint-base storage-h)]
          (is (empty? writer-errors) (pr-str (mapv ex-message writer-errors)))
          (is (empty? compactor-errors) (pr-str (mapv ex-message compactor-errors)))
          (is (= expected (set (map first (api/q names-q db-now)))))
          (is (= ckpt-base (::core/base-t db-now)))
          (let [e (try (api/as-of db-now 1) nil (catch Exception ex ex))]
            (is (some? e))
            (is (= :db/pruned-t (:kala/error (ex-data e))))
            (is (= ckpt-base (:base (ex-data e))))))))))

(defn- names-of [db]
  (set (map first (api/q names-q db))))

(defn- barrier-storage
  "Storage wrapper that invokes a one-shot hook (if armed) right as log-scan
  begins — deterministically interleaving compaction between replay's
  get-segment and log-scan without deadlocking even if a lock is held."
  [s arm compact-futs]
  (reify storage/Storage
    (put-segment [_ id data] (storage/put-segment s id data))
    (get-segment [_ id] (storage/get-segment s id))
    (list-segments [_] (storage/list-segments s))
    (append-log [_ entry] (storage/append-log s entry))
    (log-scan [_ from-t to-t]
      (when-some [hook @arm]
        (when (compare-and-set! arm hook nil)
          (let [f (future (hook))]
            (deref f 100 nil)
            (swap! compact-futs conj f))))
      (storage/log-scan s from-t to-t))
    (prune-log! [_ up-to-t] (storage/prune-log! s up-to-t))))

(deftest concurrent-compact-and-time-travel-replay-are-consistent
  (doseq [[label mk-opts] [["memory" (fn [] {:storage :memory})]
                           ["file" (fn [] {:storage :file :path (tmp-dir)})]]]
    (testing (str label " backend: first compaction vs as-of, history, restore-db, and replay-caches")
      (let [anomalies (atom [])]
        (dotimes [trial 30]
          (let [conn (api/connect (mk-opts))
                _ (api/transact conn schema)
                _ (dotimes [i 4]
                    (api/transact conn [[:db/add (str "e-" i) :x/name (str "n-" i)]]))
                db (api/db conn)
                t-now (api/db-t db)
                t-mid (- t-now 2)
                expected-mid #{"n-0" "n-1"}
                expected-all #{"n-0" "n-1" "n-2" "n-3"}
                stor (api/db-storage db)
                gate (CountDownLatch. 1)
                fc (future (.await gate)
                           (try {:ok (api/compact conn)}
                                (catch Throwable t {:err t})))
                fa (future (.await gate)
                           (try {:ok (api/as-of db t-mid)}
                                (catch clojure.lang.ExceptionInfo e {:err (ex-data e)})
                                (catch Throwable t {:unexpected t})))
                fh (future (.await gate)
                           (try {:ok (api/history db)}
                                (catch clojure.lang.ExceptionInfo e {:err (ex-data e)})
                                (catch Throwable t {:unexpected t})))
                fr (future (.await gate)
                           (try {:ok (time-travel/restore-db stor)}
                                (catch Throwable t {:unexpected t})))
                _ (.countDown gate)
                cr @fc
                ar @fa
                hr @fh
                rr @fr]
            (when (or (:err cr) (not= t-now (get-in cr [:ok :t])))
              (swap! anomalies conj {:trial trial :op :compact :res cr}))
            (cond
              (:unexpected ar)
              (swap! anomalies conj {:trial trial :op :as-of :unexpected (:unexpected ar)})

              (:err ar)
              (when-not (and (= :db/pruned-t (:kala/error (:err ar)))
                             (= t-now (:base (:err ar))))
                (swap! anomalies conj {:trial trial :op :as-of :err (:err ar)}))

              (:ok ar)
              (let [d (:ok ar)
                    got (try (names-of d) (catch Throwable t {:q-err t}))]
                (when-not (and (= t-mid (api/db-t d)) (= expected-mid got))
                  (swap! anomalies conj {:trial trial :op :as-of :db-t (api/db-t d) :got got}))))
            ;; Post-compaction repeat as-of must never serve a poisoned cache entry
            (let [repeat-asof (try {:ok (api/as-of db t-mid)}
                                   (catch clojure.lang.ExceptionInfo e {:err (ex-data e)})
                                   (catch Throwable t {:unexpected t}))]
              (cond
                (:unexpected repeat-asof)
                (swap! anomalies conj {:trial trial :op :repeat-as-of :unexpected (:unexpected repeat-asof)})

                (:err repeat-asof)
                (when-not (and (= :db/pruned-t (:kala/error (:err repeat-asof)))
                               (= t-now (:base (:err repeat-asof))))
                  (swap! anomalies conj {:trial trial :op :repeat-as-of :err (:err repeat-asof)}))

                (:ok repeat-asof)
                (let [d (:ok repeat-asof)
                      got (try (names-of d) (catch Throwable t {:q-err t}))]
                  (when-not (and (= t-mid (api/db-t d)) (= expected-mid got))
                    (swap! anomalies conj {:trial trial :op :repeat-as-of :db-t (api/db-t d) :got got})))))
            ;; (api/db-t db) == t-now == base, so history must always succeed (and never poison cache)
            (doseq [[op res] [[:history hr]
                              [:repeat-history (try {:ok (api/history db)}
                                                    (catch clojure.lang.ExceptionInfo e {:err (ex-data e)})
                                                    (catch Throwable t {:unexpected t}))]]]
              (if-let [h (:ok res)]
                (let [got (try (names-of h) (catch Throwable t {:q-err t}))]
                  (when-not (and (= t-now (api/db-t h)) (= expected-all got))
                    (swap! anomalies conj {:trial trial :op op :db-t (api/db-t h) :got got})))
                (swap! anomalies conj {:trial trial :op op :res res})))
            (if-let [r (:ok rr)]
              (let [got (try (names-of r) (catch Throwable t {:q-err t}))]
                (when-not (and (= t-now (api/db-t r)) (= expected-all got))
                  (swap! anomalies conj {:trial trial :op :restore-db :db-t (api/db-t r) :got got})))
              (swap! anomalies conj {:trial trial :op :restore-db :res rr}))))
        (is (empty? @anomalies) (pr-str (take 3 @anomalies)))))
    (testing (str label " backend: second compaction vs restore-db never truncates to prior checkpoint")
      (let [anomalies (atom [])]
        (dotimes [trial 10]
          (let [conn (api/connect (mk-opts))
                _ (api/transact conn schema)
                _ (dotimes [i 2] (api/transact conn [[:db/add (str "a-" i) :x/name (str "a-" i)]]))
                _ (api/compact conn)
                _ (dotimes [i 2] (api/transact conn [[:db/add (str "b-" i) :x/name (str "b-" i)]]))
                db (api/db conn)
                t-now (api/db-t db)
                stor (api/db-storage db)
                gate (CountDownLatch. 1)
                fc (future (.await gate) (api/compact conn))
                fr (future (.await gate) (time-travel/restore-db stor))
                _ (.countDown gate)
                _ @fc
                r @fr
                got (try (names-of r) (catch Throwable t {:q-err t}))]
            (when-not (and (= t-now (api/db-t r))
                           (= #{"a-0" "a-1" "b-0" "b-1"} got))
              (swap! anomalies conj {:trial trial :db-t (api/db-t r) :got got}))))
        (is (empty? @anomalies) (pr-str (take 3 @anomalies)))))))

(deftest replay-interleaved-with-compact-via-storage-barrier-never-returns-corrupt-db
  (doseq [[label mk-raw] [["memory" memory/empty-storage]
                          ["file" #(file/open-storage (tmp-dir))]]]
    (testing (str label " backend")
      (doseq [op-kind [:as-of :history :restore-db :restore-db-2nd]]
        (testing (name op-kind)
          (let [raw (mk-raw)
                arm (atom nil)
                compact-futs (atom [])
                spy (barrier-storage raw arm compact-futs)
                conn (api/connect {:storage spy})
                _ (api/transact conn schema)
                _ (dotimes [i 4]
                    (api/transact conn [[:db/add (str "e-" i) :x/name (str "n-" i)]]))
                _ (when (= op-kind :restore-db-2nd)
                    (api/compact conn)
                    (dotimes [i 2]
                      (api/transact conn [[:db/add (str "f-" i) :x/name (str "f-" i)]])))
                db (api/db conn)
                t-now (api/db-t db)
                t-mid (- t-now 2)
                expected-mid #{"n-0" "n-1"}
                expected-all (if (= op-kind :restore-db-2nd)
                               #{"n-0" "n-1" "n-2" "n-3" "f-0" "f-1"}
                               #{"n-0" "n-1" "n-2" "n-3"})
                _ (reset! arm #(api/compact conn))
                res (case op-kind
                      :as-of (try {:ok (api/as-of db t-mid)}
                                  (catch clojure.lang.ExceptionInfo e {:err (ex-data e)}))
                      :history {:ok (api/history db)}
                      (:restore-db :restore-db-2nd) {:ok (time-travel/restore-db spy)})]
            (doseq [f @compact-futs]
              (is (= t-now (:t @f))))
            (case op-kind
              :as-of
              (do
                (if-let [d (:ok res)]
                  (do
                    (is (= t-mid (api/db-t d)))
                    (is (= expected-mid (names-of d))))
                  (do
                    (is (= :db/pruned-t (:kala/error (:err res))))
                    (is (= t-now (:base (:err res))))))
                ;; Repeat call after compaction must match (no poisoned cache)
                (let [r2 (try {:ok (api/as-of db t-mid)}
                              (catch clojure.lang.ExceptionInfo e {:err (ex-data e)}))]
                  (if-let [d2 (:ok r2)]
                    (do
                      (is (= t-mid (api/db-t d2)))
                      (is (= expected-mid (names-of d2))))
                    (do
                      (is (= :db/pruned-t (:kala/error (:err r2))))
                      (is (= t-now (:base (:err r2))))))))

              :history
              (let [h (:ok res)]
                (is (= t-now (api/db-t h)))
                (is (= expected-all (names-of h)))
                (let [h2 (api/history db)]
                  (is (= t-now (api/db-t h2)))
                  (is (= expected-all (names-of h2)))))

              (:restore-db :restore-db-2nd)
              (let [r (:ok res)]
                (is (= t-now (api/db-t r)))
                (is (= expected-all (names-of r)))))))))))

(deftest stale-pre-compaction-db-raises-pruned-t-for-as-of-and-history
  (doseq [[label mk-opts] [["memory" (fn [] {:storage :memory})]
                           ["file" (fn [] {:storage :file :path (tmp-dir)})]]
          pre-warm? [false true]]
    (testing (str label " backend, pre-warm=" pre-warm?)
      (let [conn (api/connect (mk-opts))
            _ (api/transact conn schema)
            _ (dotimes [i 3] (api/transact conn [[:db/add (str "a-" i) :x/name (str "a-" i)]]))
            db-old (api/db conn)
            t-old (api/db-t db-old)
            t-mid (dec t-old)
            _ (when pre-warm?
                (is (= #{"a-0" "a-1"} (names-of (api/as-of db-old t-mid))))
                (is (= #{"a-0" "a-1" "a-2"} (names-of (api/history db-old)))))
            gone (get (:tempids (api/transact conn [[:db/add "gone" :x/name "gone"]])) "gone")
            _ (api/transact conn [[:db.fn/retractEntity gone]])
            t-between (inc t-old)
            _ (dotimes [i 3] (api/transact conn [[:db/add (str "b-" i) :x/name (str "b-" i)]]))
            db-at-base (api/db conn)
            _ (when pre-warm?
                (is (contains? (names-of (api/history db-at-base)) "gone")))
            base (:t (api/compact conn))]
        (testing "as-of on stale pre-compaction db raises :db/pruned-t across t < db-t, t = db-t, db-t < t < base, and t = base"
          (doseq [[t expected-t] [[t-mid t-mid]
                                  [t-old t-old]
                                  [t-between t-between]
                                  [base t-old]]]
            (dotimes [_ 2]
              (let [e (try (api/as-of db-old t) nil
                           (catch clojure.lang.ExceptionInfo ex ex))]
                (is (some? e) (str "expected :db/pruned-t for t=" t))
                (is (= :db/pruned-t (:kala/error (ex-data e))))
                (is (= base (:base (ex-data e))))
                (is (= expected-t (:t (ex-data e))))))))
        (testing "history on stale pre-compaction db with db-t < base raises :db/pruned-t"
          (dotimes [_ 2]
            (let [e (try (api/history db-old) nil
                         (catch clojure.lang.ExceptionInfo ex ex))]
              (is (some? e))
              (is (= :db/pruned-t (:kala/error (ex-data e))))
              (is (= base (:base (ex-data e))))
              (is (= t-old (:t (ex-data e)))))))
        (testing "ADR-0008 positive guards: db at or above base still works for as-of and history"
          (let [db-now (api/db conn)
                expected #{"a-0" "a-1" "a-2" "b-0" "b-1" "b-2"}]
            (is (= base (api/db-t (api/as-of db-now base))))
            (is (= expected (names-of (api/history db-now))))
            (is (= db-at-base (api/as-of db-at-base base)))
            (is (= expected (names-of (api/history db-at-base))))
            (let [e (try (api/as-of db-at-base t-mid) nil
                         (catch clojure.lang.ExceptionInfo ex ex))]
              (is (= :db/pruned-t (:kala/error (ex-data e))))
              (is (= base (:base (ex-data e)))))))
        (testing "since and with on stale pre-compaction db remain pure in-memory and leak no future state"
          (is (= #{"a-2"} (names-of (api/since db-old (dec t-old)))))
          (let [spec (api/with db-old [[:db/add "spec" :x/name "spec"]])]
            (is (= (inc t-old) (:t spec)))
            (is (= #{"a-0" "a-1" "a-2" "spec"} (names-of (:db-after spec))))))))))
