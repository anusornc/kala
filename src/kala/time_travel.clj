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
(defn- raw->datom [[e a v tx added]]
  (core/->Datom e a v tx (= added true)))

;; Restore the user allocation counter by taking the max over every datom's
;; entity slot: an allocated eid always appears in the e-slot of the entry
;; that created it, so a whole-log max cannot miss one. kala.eid's
;; user-alloc-index is the packing's own inverse; value slots are skipped.
(defn- restore-next-idx [db datoms]
  (if-some [n (transduce (comp (map (fn [^Datom d] (.e d)))
                               (keep eid/user-alloc-index))
                         max 0 datoms)]
    (assoc-in db [::core/next-idx 1] (max n (get-in db [::core/next-idx 1] 0)))
    db))

;; Apply one log entry's datoms to a db value. history? keeps retraction
;; entries as visible datoms (added=false) instead of applying them as
;; removals. The checkpoint entry (kala.compaction) rides the same path.
(defn- apply-entry [db {:keys [t datoms]} history?]
  (let [datoms (mapv raw->datom datoms)]
    (-> (reduce (fn [db ^Datom d]
                  (if (or history? (.added d))
                    (tx/update-indexes db conj d)
                    (tx/retract-from-indexes db d)))
                db datoms)
        (tx/derive-schema datoms)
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
                     (let [built (dissoc (replay storage up-to-t history?) ::core/storage)
                           actual-ek [up-to-t history? (::core/base-t built)]]
                       (locking lru
                         (or (when-some [^SoftReference r (.get lru actual-ek)]
                               (.get r))
                             (do (.put lru actual-ek (SoftReference. built))
                                 built)))))]
    (assoc stripped ::core/storage storage)))

(defn as-of
  "The db value as of transaction t (a t counter or a tx entity id).
  Raises :db/pruned-t when the store has been compacted and t is below
  the checkpoint's base — those entries no longer exist, and a silently
  wrong answer would misstate what the db believed."
  [db t]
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
        (cached-replay storage t false base)))))

(defn since
  "A view of the db exposing only datoms asserted after t (a t counter or a
  tx entity id). Facts from t and earlier are invisible even though they
  remain current. Views are read-only: transact/with reject them."
  [db t]
  (let [t (normalize-t t)]
    (-> (reduce (fn [db index]
                  (let [{:keys [set cmp]} (core/index-specs index)]
                    (assoc db set
                           ;; datoms carry tx entity ids; tx-eid is
                           ;; monotonic in t (see kala.eid/tx-eid), so
                           ;; the packed longs compare directly
                           (into (sorted-set-by cmp)
                                 (filter (fn [^Datom d] (> (.tx d) (eid/tx-eid t)))
                                         (get db set))))))
                db
                (keys core/index-specs))
        (assoc ::core/view :since))))

(defn history
  "The db value containing every assertion and retraction ever transacted,
  each with its added flag. After compaction this is the checkpoint's
  surviving datoms plus the full post-compaction story — the trail below
  the base is pruned with the log (ADR-0008)."
  [db]
  (let [storage (::core/storage db)
        base (live-base db storage)]
    (when (and base (< (::core/t db) base))
      (core/err :db/pruned-t
                "History before the compaction base is pruned"
                {:t (::core/t db) :base base}))
    (cached-replay storage (::core/t db) true base)))

(defn db-with
  "Speculative transaction: applies tx-data against a db value and returns
  the report {:db-before :db-after :t :tx-data :tempids} without touching
  storage or the connection."
  [db tx-data]
  (dissoc (tx/transact-report db tx-data) :raw-datoms))

(defn restore-db
  "Rebuild the current db value from the complete storage log. Opening an
  existing database is: open storage, restore-db, continue — nothing is
  lost or applied twice."
  ;; deliberately uncached: its up-to-t is the complete CURRENT log, which
  ;; grows — a fixed-t cache entry would serve stale entries. as-of/history
  ;; keys are pinned by their caller's db t, so their content is frozen.
  [storage]
  (replay storage Long/MAX_VALUE false))
