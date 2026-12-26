(ns kala.storage.memory
  "Volatile in-memory Storage adapter for development and testing."
  (:require [kala.storage :as storage]))

(defn empty-storage []
  (let [lock (Object.)
        segments (atom {})
        log (atom (sorted-map))
        ;; the t floor prune-log! raises: the sorted map alone cannot hold
        ;; it once pruning removes the newest entries
        floor (atom 0)
        s (reify storage/Storage
            (put-segment [this id data]
              (locking lock
                (swap! segments assoc id data)
                (when (= id storage/checkpoint-segment-id)
                  (storage/record-checkpoint-base!
                   this (when (storage/valid-checkpoint? data) (:t data))))
                :ok))
            (get-segment [_ id]
              (locking lock
                (get @segments id)))
            (list-segments [_]
              (locking lock
                (vec (keys @segments))))
            (append-log [_ entry]
              (locking lock
                (let [t (:t entry)]
                  (storage/check-monotonic-t
                   t (max (or (some-> (rseq @log) first key) 0) @floor))
                  (swap! log assoc t entry)
                  :ok)))
            (log-scan [_ from-t to-t]
              (locking lock
                (vals (subseq @log >= from-t <= to-t))))
            (prune-log! [_ up-to-t]
              (locking lock
                (let [before (count @log)
                      after-m (into (sorted-map) (filter #(> (key %) up-to-t)) @log)]
                  (reset! log after-m)
                  (swap! floor max up-to-t)
                  (- before (count after-m))))))]
    (storage/record-checkpoint-base! s nil)
    s))
