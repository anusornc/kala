(ns kala.storage.file-test
  "Storage seam: the file adapter must satisfy the Storage protocol contract
  independently of the database above it — including durability-before-ack,
  observed as visibility to a freshly opened adapter over the same directory."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [kala.storage :as storage]
            [kala.storage.file :as file])
  (:import [java.io File IOException]
           [java.net URLEncoder]
           [java.nio.file AtomicMoveNotSupportedException Files StandardCopyOption]
           [java.util UUID]
           [java.util.concurrent CountDownLatch]))

(defn- tmp-dir []
  (str (Files/createTempDirectory
        (str "kala-file-test-" (UUID/randomUUID))
        (make-array java.nio.file.attribute.FileAttribute 0))))

(def ^:private root (tmp-dir))

(defn- fresh-storage [] (file/open-storage (str root "/" (UUID/randomUUID))))

(defn- entry [t] {:t t :datoms [[1 2 (str "v" t) t true]]})

(deftest segment-round-trip
  (let [s (fresh-storage)]
    (storage/put-segment s "seg/a" {:payload 1})
    (is (= {:payload 1} (storage/get-segment s "seg/a")))
    (is (nil? (storage/get-segment s "seg/missing")))))

(deftest segment-put-is-idempotent
  (let [s (fresh-storage)]
    (storage/put-segment s "seg/a" {:n 1})
    (storage/put-segment s "seg/a" {:n 1})
    (is (= {:n 1} (storage/get-segment s "seg/a")))
    (is (= ["seg/a"] (storage/list-segments s)))))

(deftest list-segments-returns-all
  (let [s (fresh-storage)]
    (storage/put-segment s "seg/a" 1)
    (storage/put-segment s "seg/b" 2)
    (is (= #{"seg/a" "seg/b"} (set (storage/list-segments s))))))

(deftest log-scan-returns-entries-in-t-order
  (let [s (fresh-storage)]
    (doseq [t [2 5 9]] (storage/append-log s (entry t)))
    (is (= [2 5 9] (mapv :t (storage/log-scan s 0 Long/MAX_VALUE))))))

(deftest log-scan-respects-range
  (let [s (fresh-storage)]
    (doseq [t [2 5 9]] (storage/append-log s (entry t)))
    (is (= [5] (mapv :t (storage/log-scan s 5 5))))
    (is (= [5 9] (mapv :t (storage/log-scan s 5 Long/MAX_VALUE))))
    (is (= [] (mapv :t (storage/log-scan s 10 Long/MAX_VALUE))))))

(deftest log-append-requires-strictly-increasing-t
  (let [s (fresh-storage)]
    (storage/append-log s (entry 5))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"strictly increasing"
                          (storage/append-log s (entry 5))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"strictly increasing"
                          (storage/append-log s (entry 4))))
    (is (= [5] (mapv :t (storage/log-scan s 0 Long/MAX_VALUE))))))

(deftest log-entries-round-trip-content
  (let [s (fresh-storage)
        e {:t 3 :datoms [[7 8 9 3 true]]}]
    (is (= :ok (storage/append-log s e)))
    (is (= [e] (storage/log-scan s 3 3)))))

(deftest acked-appends-are-durable-across-fresh-open
  (testing "durability-before-ack: a new adapter over the same directory
            sees every acked entry — the crash-recovery contract"
    (let [dir (str root "/" (UUID/randomUUID))
          s1 (file/open-storage dir)]
      (storage/append-log s1 (entry 2))
      (storage/append-log s1 (entry 3))
      (storage/put-segment s1 "seg/x" {:v 42})
      (let [s2 (file/open-storage dir)]
        (is (= [2 3] (mapv :t (storage/log-scan s2 0 Long/MAX_VALUE))))
        (is (= {:v 42} (storage/get-segment s2 "seg/x")))))))

(deftest append-after-fresh-open-enforces-monotonic-t
  (testing "a reopened adapter derives last-t from the directory: the
            next t appends, lower t throws — the cold-derive path for
            the O(1) append check"
    (let [dir (str root "/" (UUID/randomUUID))
          s1 (file/open-storage dir)]
      (storage/append-log s1 (entry 2))
      (storage/append-log s1 (entry 3))
      (let [s2 (file/open-storage dir)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"strictly increasing"
                              (storage/append-log s2 (entry 3))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"strictly increasing"
                              (storage/append-log s2 (entry 2))))
        (is (= :ok (storage/append-log s2 (entry 4))))
        (is (= [2 3 4] (mapv :t (storage/log-scan s2 0 Long/MAX_VALUE))))))))

(deftest concurrent-append-prune-and-scan-are-serialized
  (testing "simultaneous append-log at same t accepts one and rejects the other"
    (let [s (fresh-storage)
          gate (CountDownLatch. 1)
          f1 (future (.await gate)
                     (try {:ok (storage/append-log s (entry 5))}
                          (catch Throwable t {:err t})))
          f2 (future (.await gate)
                     (try {:ok (storage/append-log s (entry 5))}
                          (catch Throwable t {:err t})))]
      (.countDown gate)
      (let [results [@f1 @f2]
            oks (keep :ok results)
            errs (keep :err results)]
        (is (= [:ok] oks))
        (is (= 1 (count errs)))
        (is (= :storage/non-monotonic-t (:kala/error (ex-data (first errs))))))))
  (testing "concurrent append-log, prune-log!, log-scan, and segment ops stay consistent"
    (let [s (fresh-storage)
          stop? (atom false)
          appended-t (atom 0)
          writer (future
                   (mapv (fn [t]
                           (try
                             (storage/append-log s (entry t))
                             (reset! appended-t t)
                             nil
                             (catch Throwable th th)))
                         (range 2 101)))
          pruner (future
                   (loop [errs []]
                     (if @stop?
                       errs
                       (let [upto (min 50 @appended-t)
                             err (when (pos? upto)
                                   (try
                                     (storage/prune-log! s upto)
                                     nil
                                     (catch Throwable th th)))]
                         (Thread/yield)
                         (recur (if err (conj errs err) errs))))))
          scanner (future
                    (loop [errs [] i 0]
                      (if @stop?
                        errs
                        (let [err (try
                                    (let [entries (storage/log-scan s 0 Long/MAX_VALUE)]
                                      (when (and (seq entries)
                                                 (not (apply < (map :t entries))))
                                        (throw (ex-info "Non-increasing scan" {:entries entries}))))
                                    (storage/put-segment s "seg/live" {:n i})
                                    (let [v (storage/get-segment s "seg/live")]
                                      (when-not (map? v)
                                        (throw (ex-info "Missing segment" {:v v}))))
                                    nil
                                    (catch Throwable th th))]
                          (Thread/yield)
                          (recur (if err (conj errs err) errs) (inc i))))))
          writer-errs (remove nil? @writer)]
      (reset! stop? true)
      (let [prune-errs @pruner
            scan-errs @scanner]
        (is (empty? writer-errs) (pr-str (mapv ex-message writer-errs)))
        (is (empty? prune-errs) (pr-str (mapv ex-message prune-errs)))
        (is (empty? scan-errs) (pr-str (mapv ex-message scan-errs)))
        (storage/prune-log! s 50)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"strictly increasing"
                              (storage/append-log s (entry 100))))
        (is (= (vec (range 51 101))
               (mapv :t (storage/log-scan s 51 100))))))))

(deftest segment-put-overwrites-existing-key
  (let [dir (str root "/" (UUID/randomUUID))
        s (file/open-storage dir)]
    (storage/put-segment s "seg/overwrite" {:v 1})
    (storage/put-segment s "seg/overwrite" {:v 2})
    (storage/put-segment s "seg/overwrite" {:v 3})
    (storage/put-segment s storage/checkpoint-segment-id {:t 1})
    (storage/put-segment s storage/checkpoint-segment-id {:t 2})
    (is (= {:v 3} (storage/get-segment s "seg/overwrite")))
    (is (= {:t 2} (storage/get-segment s storage/checkpoint-segment-id)))
    (is (= #{"seg/overwrite" storage/checkpoint-segment-id}
           (set (storage/list-segments s))))
    (is (empty? (filter #(re-matches #".*\.tmp\z" (.getName ^File %))
                        (.listFiles (io/file dir "segments")))))
    (let [s2 (file/open-storage dir)]
      (is (= {:v 3} (storage/get-segment s2 "seg/overwrite")))
      (is (= {:t 2} (storage/get-segment s2 storage/checkpoint-segment-id))))))

(deftest rename-failure-raises-structured-error-and-cleans-temp-file
  (let [dir (str root "/" (UUID/randomUUID))
        s (file/open-storage dir)
        target (io/file dir "segments" (URLEncoder/encode "seg/blocked" "UTF-8"))]
    (.mkdirs target)
    (spit (io/file target "child") "keep")
    (let [e (try
              (storage/put-segment s "seg/blocked" {:v 1})
              nil
              (catch clojure.lang.ExceptionInfo ex ex))]
      (is (some? e))
      (is (= :storage/rename-failed (:kala/error (ex-data e))))
      (is (= (str target) (:target (ex-data e))))
      (is (instance? IOException (ex-cause e))))
    (is (empty? (filter #(re-matches #".*\.tmp\z" (.getName ^File %))
                        (.listFiles (io/file dir "segments")))))))

(deftest rename-falls-back-when-atomic-move-unsupported
  (let [dir (str root "/" (UUID/randomUUID))
        s (file/open-storage dir)
        calls (atom [])
        real-move (fn [^File src ^File dst ^"[Ljava.nio.file.CopyOption;" opts]
                    (Files/move (.toPath src) (.toPath dst) opts))]
    (storage/put-segment s "seg/fallback" {:v 1})
    (with-redefs [kala.storage.file/move-file!
                  (fn [src dst opts]
                    (let [opt-set (set opts)]
                      (swap! calls conj opt-set)
                      (if (contains? opt-set StandardCopyOption/ATOMIC_MOVE)
                        (throw (AtomicMoveNotSupportedException.
                                (str src) (str dst) "atomic move unsupported"))
                        (real-move src dst opts))))]
      (is (= :ok (storage/put-segment s "seg/fallback" {:v 2}))))
    (is (= [#{StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING}
            #{StandardCopyOption/REPLACE_EXISTING}]
           @calls))
    (is (= {:v 2} (storage/get-segment s "seg/fallback")))
    (is (empty? (filter #(re-matches #".*\.tmp\z" (.getName ^File %))
                        (.listFiles (io/file dir "segments")))))))

(deftest prune-log-returns-removed-count
  (let [dir (str root "/" (UUID/randomUUID))
        s (file/open-storage dir)]
    (doseq [t [1 2 3 4]]
      (storage/append-log s (entry t)))
    (is (= 2 (storage/prune-log! s 2)))
    (is (= 0 (storage/prune-log! s 2)))
    (is (= [3 4] (mapv :t (storage/log-scan s 0 10))))))
