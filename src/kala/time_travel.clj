(ns kala.time-travel
  "Time travel over the storage log: replay, as-of checkpoints, since views,
  history, and speculative with(). Rebuilding a db re-applies every log
  entry through the transaction pipeline's index and schema primitives, so
  a rebuilt db value equals the live one."
  (:require [kala.core :as core]
            [kala.eid :as eid]
            [kala.storage :as storage]
            [kala.tx :as tx])
  (:import [java.lang.ref SoftReference]
           [java.util Collections LinkedHashMap Map WeakHashMap]
           [java.util.concurrent.locks Lock ReentrantReadWriteLock]
           [kala.core Datom]))

(defn- normalize-t [x]
  (cond
    (not (int? x))
    (core/err :db/bad-t "t must be a counter or a tx entity id" {:t x})
    (eid/tx-eid? x) (eid/eid->t x)
    (eid/user-eid? x)
    (core/err :db/bad-t "Expected t or a tx entity id, got a user entity id" {:e x})
    :else x))

;; Log entries round-trip through Java serialization, which yields Boolean
;; instances that are NOT reference-identical to the compiled true/false
;; literals — so true?/false? (identity checks) would misclassify them.
;; Compare by value and canonicalize.
(defn- canon-bool [v]
  (if (instance? Boolean v) (boolean v) v))

(defn- raw->datom [[e a v tx added]]
  (core/->Datom e a (canon-bool v) tx (= added true)))

(defn- restore-next-idx [db datoms]
  (let [n (reduce (fn [mx ^Datom d]
                    (let [mx (if-some [ei (eid/user-alloc-index (.e d))]
                               (max mx ei)
                               mx)]
                      (if (core/ref-datom? db d)
                        (if-some [vi (eid/user-alloc-index (.v d))]
                          (max mx vi)
                          mx)
                        mx)))
                  (get-in db [::core/next-idx 1] 0)
                  datoms)]
    (assoc-in db [::core/next-idx 1] n)))

(defn- apply-entry [db {:keys [t datoms]} history?]
  (let [datoms (mapv raw->datom datoms)
        db1 (-> (reduce (fn [db ^Datom d]
                          (if (or history? (.added d))
                            (tx/update-indexes db conj d)
                            (tx/retract-from-indexes db d)))
                        db datoms)
                (tx/derive-schema datoms))
        eavt (::core/eavt db1)
        db2 (reduce (fn [db ^Datom d]
                      (if (and (core/ref-datom? db1 d) (contains? eavt d))
                        (update db ::core/vaet conj d)
                        db))
                    db1 datoms)]
    (-> db2
        (restore-next-idx datoms)
        (assoc ::core/t t))))

;; Fair per-storage ReadWriteLock coordinating replay's checkpoint+log read
;; window against compaction's put-segment+prune-log! mutation window.
;; ReentrantReadWriteLock holds no reference to storage, so WeakHashMap entries
;; are reclaimed once the storage handle becomes unreachable.
(def ^:private replay-locks
  (WeakHashMap.))

(defn storage-rw-lock
  "Per-storage fair ReadWriteLock coordinating replay reads with compaction."
  ^ReentrantReadWriteLock [storage]
  (locking replay-locks
    (or (.get ^Map replay-locks storage)
        (let [rw (ReentrantReadWriteLock. true)]
          (.put ^Map replay-locks storage rw)
          rw))))

(defn- live-base [db storage]
  (let [db-base (::core/base-t db)
        ckpt (when storage
               (let [cached (storage/cached-checkpoint-base storage)]
                 (if (= ::storage/unknown cached)
                   (when-let [s (storage/get-segment storage storage/checkpoint-segment-id)]
                     (when (storage/valid-checkpoint? s)
                       (:t s)))
                   cached)))]
    (cond
      (and db-base ckpt) (max db-base ckpt)
      db-base db-base
      :else ckpt)))

;; Rebuild a db value from storage up to up-to-t. A store that has been
;; compacted replays its checkpoint of live state first, then only the log
;; entries above the checkpoint's base — entries at or below it are covered
;; by the checkpoint, and an interrupted prune's leftovers are skipped by
;; the same range. The checkpoint's explicit allocation counter wins over
;; the datom max: a live-state-only max cannot recover the ids of
;; entities whose every datom was retracted before the base.
(defn- replay [storage up-to-t history?]
  (let [^Lock rlock (.readLock (storage-rw-lock storage))
        [snap entries]
        (do
          (.lock rlock)
          (try
            (let [raw-snap (storage/get-segment storage storage/checkpoint-segment-id)
                  snap (when (storage/valid-checkpoint? raw-snap) raw-snap)]
              (when (and snap (< up-to-t (:t snap)))
                (core/err :db/pruned-t
                          "History before the compaction base is pruned"
                          {:t up-to-t :base (:t snap)}))
              (let [base (or (:t snap) core/bootstrap-t)
                    entries (if (and snap (= up-to-t (:t snap)))
                              []
                              (vec (storage/log-scan storage (inc base) up-to-t)))]
                [snap entries]))
            (finally
              (.unlock rlock))))
        db0 (if snap
              (let [db1 (apply-entry (core/empty-db storage)
                                     {:t (:t snap) :datoms (:datoms snap)}
                                     history?)]
                (-> db1
                    (assoc-in [::core/next-idx 1]
                              (max (or (:next-idx snap) 0)
                                   (get-in db1 [::core/next-idx 1] 0)))
                    (assoc ::core/base-t (:t snap))))
              (core/empty-db storage))]
    (reduce (fn [db entry] (apply-entry db entry history?))
            db0
            entries)))

;; ---- replay cache ----------------------------------------------------------------
;; The log is append-only, so a replay up to a fixed t is a pure function of
;; entries that can never change: as-of and history are cacheable with no
;; invalidation. Each storage handle gets a bounded access-ordered LRU map
;; (max-replay-entries) of SoftReference values inside a WeakHashMap keyed by
;; the storage handle — bounding retained snapshots even while conn is alive,
;; allowing GC under memory pressure, and dropping the per-storage LRU once
;; the storage handle becomes unreachable. Entries strip ::storage per the
;; module's no-self-reference invariant, and every fetch re-assocs the live
;; handle, restoring a db equal to a fresh replay.

(def ^:private max-replay-entries 64)

(def ^:private replay-caches
  (Collections/synchronizedMap (WeakHashMap.)))

(defn- replay-lru-for ^Map [storage]
  (locking replay-caches
    (or (.get ^Map replay-caches storage)
        (let [m (proxy [LinkedHashMap] [(int 16) (float 0.75) true]
                  (removeEldestEntry [_]
                    (> (.size ^Map this) (int max-replay-entries))))]
          (.put ^Map replay-caches storage m)
          m))))

;; The cache key carries the compaction base: compaction rewrites what a
;; replay reads (checkpoint + tail), so a pre-compaction entry must never
;; serve a post-compaction question. nil means never compacted — a key
;; no compaction can invalidate.
(defn- cached-replay [storage up-to-t history? base]
  (let [lru (replay-lru-for storage)
        ek [up-to-t history? base]
        hit (locking lru
              (when-some [^SoftReference r (.get lru ek)]
                (or (.get r)
                    (do (.remove lru ek) nil))))
        stripped (or hit
                     (let [built (dissoc (replay storage up-to-t history?) ::core/storage)]
                       (if (< (::core/t built) up-to-t)
                         built
                         (let [actual-ek [up-to-t history? (::core/base-t built)]]
                           (locking lru
                             (or (when-some [^SoftReference r (.get lru actual-ek)]
                                   (.get r))
                                 (do (.put lru actual-ek (SoftReference. built))
                                     built)))))))]
    (assoc stripped ::core/storage storage)))

(declare since)

(defn as-of
  "The db value as of transaction t (a t counter or a tx entity id).
  Raises :db/pruned-t when the store has been compacted and t is below
  the checkpoint's base — those entries no longer exist, and a silently
  wrong answer would misstate what the db believed."
  [db t]
  (when (::core/speculative? db)
    (core/err :db/view-not-writable "Cannot call as-of on a speculative db" {:t (::core/t db)}))
  (let [t (normalize-t t)]
    (when (< t core/bootstrap-t)
      (core/err :db/bad-t "t is before the bootstrap transaction" {:t t}))
    (let [storage (::core/storage db)
          base (live-base db storage)]
      (when (and base (< t base))
        (core/err :db/pruned-t
                  "History before the compaction base is pruned"
                  {:t t :base base}))
      (when (and base (< (::core/t db) base))
        (core/err :db/pruned-t
                  "History before the compaction base is pruned"
                  {:t (::core/t db) :base base}))
      (if (>= t (::core/t db))
        db
        (let [replayed (cached-replay storage t false base)]
          (if-some [st (::core/since-t db)]
            (since replayed st)
            replayed))))))

(defn since
  "A view of the db exposing only datoms asserted after t (a t counter or a
  tx entity id). Facts from t and earlier are invisible even though they
  remain current. Views are read-only: transact/with reject them."
  [db t]
  (let [t (normalize-t t)]
    (when (< t 0)
      (core/err :db/bad-t "t must be non-negative" {:t t}))
    (let [eff-t (if-some [prev (::core/since-t db)] (max prev t) t)]
      (-> (reduce (fn [db index]
                    (let [{:keys [set cmp]} (core/index-specs index)]
                      (assoc db set
                             (into (sorted-set-by cmp)
                                   (filter (fn [^Datom d] (> (.tx d) (eid/tx-eid eff-t)))
                                           (get db set))))))
                  db
                  (keys core/index-specs))
          (assoc ::core/view :since
                 ::core/since-t eff-t)))))

(defn history
  "The db value containing every assertion and retraction ever transacted,
  each with its added flag. After compaction this is the checkpoint's
  surviving datoms plus the full post-compaction story — the trail below
  the base is pruned with the log (ADR-0008)."
  [db]
  (when (::core/speculative? db)
    (core/err :db/view-not-writable "Cannot call history on a speculative db" {:t (::core/t db)}))
  (let [storage (::core/storage db)
        base (live-base db storage)]
    (when (and base (< (::core/t db) base))
      (core/err :db/pruned-t
                "History before the compaction base is pruned"
                {:t (::core/t db) :base base}))
    (let [replayed (cached-replay storage (::core/t db) true base)]
      (if-some [st (::core/since-t db)]
        (since replayed st)
        replayed))))

(defn db-with
  "Speculative transaction: applies tx-data against a db value and returns
  the report {:db-before :db-after :t :tx-data :tempids} without touching
  storage or the connection."
  [db tx-data]
  (-> (dissoc (tx/transact-report db tx-data) :raw-datoms)
      (update :db-after assoc ::core/speculative? true)))

(defn restore-db
  "Rebuild the current db value from the complete storage log. Opening an
  existing database is: open storage, restore-db, continue — nothing is
  lost or applied twice."
  ;; deliberately uncached: its up-to-t is the complete CURRENT log, which
  ;; grows — a fixed-t cache entry would serve stale entries. as-of/history
  ;; keys are pinned by their caller's db t, so their content is frozen.
  [storage]
  (replay storage Long/MAX_VALUE false))
