(ns kala.tx
  "The transaction pipeline: op validation and resolution, tempid/upsert
  machinery, entity-map expansion, transaction-function invocation, schema
  re-derivation (schema is data), and the transact/with entry points. No
  I/O beyond the Storage protocol's append-log at the very end of
  `transact`.

  Db values keep their shape from kala.core — plain maps keyed :kala.core/*,
  referenced here through the ::core/ alias. Index maintenance goes through
  core's index-specs table and slice primitive; nothing index-shaped is
  re-implemented here."
  (:require [kala.core :as core]
            [kala.eid :as eid]
            [kala.storage :as storage]
            [kala.weak-cache :as weak-cache])
  (:import [kala.core Datom]))

(def ^:private schema-attr-idents
  "The bootstrap attributes whose WRITES are schema registration. ADR-0007:
  adds carrying these apply before every other op of the same transaction,
  with the registry re-derived between the phases, so fresh vocabulary is
  usable in the transaction that defines it."
  #{:db/ident :db/valueType :db/cardinality :db/unique
    :db/isComponent :db/fn})

(def ^:private schema-registry-attrs
  #{:db/ident :db/valueType :db/cardinality :db/unique :db/isComponent})

(deftype ^:private InternalTempid [])

(defn- tempid? [x]
  (or (string? x) (instance? InternalTempid x)))

(defn- lookup-ref-form? [x]
  (and (vector? x) (= 2 (count x)) (keyword? (first x))))

(def ^:private retract-entity-ops #{:db.fn/retractEntity :db/retractEntity})

;; The op heads that name pipeline features rather than stored transaction
;; functions: a keyword op head outside this set resolves as a fn call (ADR-0004).
(def ^:private reserved-op-heads
  #{:db/add :db/retract :db/retractEntity :db.fn/retractEntity :db.fn/cas :db.fn/call})

(defn- tx-fn-call?
  "A keyword op head that names no pipeline feature resolves as a stored
  transaction-function call (ADR-0004): the bare ident, or :db.fn/call with
  the ident as its target."
  [op]
  (let [head (first op)]
    (and (keyword? head)
         (or (= :db.fn/call head)
             (not (contains? reserved-op-heads head))))))

;; The reserved tempid that names the transaction entity itself, so tx
;; metadata is ordinary map-form data: {:db/id "datomic.tx" :db/txInstant ...}
(def ^:private tx-tempid "datomic.tx")

;; User tempids ("p1", "alice") resolve within ONE transaction only: the
;; same string in a later transaction is a fresh tempid and mints a fresh
;; entity (upserting unique attrs excepted). Callers that touch an entity
;; across transactions must carry the resolved eid from the earlier
;; report's :tempids.

(defn- current-datom [db e a-id v]
  (first (filter #(core/value-eq v (.v ^Datom %))
                 (core/slice (::core/eavt db) :eavt [e a-id]))))

(defn- current-datom-any-v [db e a-id]
  (first (core/slice (::core/eavt db) :eavt [e a-id])))

(defn- avet-holder [db a-id v]
  (when-some [^Datom d (first (core/slice (::core/avet db) :avet [a-id v]))]
    (.e d)))

;; Map form -> list-form ops. Returns [eid ops]. Nested maps are allowed only
;; under component attributes (Datomic semantics); cardinality-many values
;; given as collections expand to one op per element. Entities without :db/id
;; get an opaque internal tempid that can never collide with user tempids.
(defn- expand-adds [eid k v]
  (mapv (fn [x] [eid k x]) v))

(defn- parse-entity-map [db m]
  (let [eid (or (:db/id m) (->InternalTempid))]
    (loop [[[k v] & more] (seq (dissoc m :db/id))
           adds []
           child-ops []]
      (if-not k
        [eid (into (mapv (fn [[e a v]] [:db/add e a v]) adds) child-ops)]
        (let [attr (core/require-attr db k :transact/unknown-attribute)
              many? (= :db.cardinality/many (:cardinality attr))
              ref? (= :db.type/ref (:value-type attr))
              nest! (fn [cm]
                      (when-not (:component? attr)
                        (core/err :transact/nested-map-requires-component
                                  "Nested maps require a component attribute" {:attribute k}))
                      (parse-entity-map db cm))]
          (cond
            (and ref? (map? v))
            (let [[child cops] (nest! v)]
              (recur more (conj adds [eid k child]) (into child-ops cops)))

            (and ref? (lookup-ref-form? v))
            (recur more (conj adds [eid k v]) child-ops)

            (and ref? (coll? v))
            (if (and (seq v) (every? map? v))
              (let [parsed (mapv nest! v)]
                (recur more
                       (into adds (map (fn [[child _]] [eid k child]) parsed))
                       (into child-ops (mapcat second parsed))))
              (if many?
                (recur more (into adds (expand-adds eid k v)) child-ops)
                (recur more (conj adds [eid k v]) child-ops)))

            (and (coll? v) many?)
            (recur more (into adds (expand-adds eid k v)) child-ops)

            :else
            (recur more (conj adds [eid k v]) child-ops)))))))

(defn- validate-op [op]
  (when-not (vector? op)
    (core/err :transact/bad-op "Operations must be vectors" {:op op}))
  (let [head (first op)]
    (cond
      (and (contains? #{:db/add :db/retract} head) (= 4 (count op))) op
      (and (contains? retract-entity-ops head) (= 2 (count op))) op
      (and (= :db.fn/cas head) (= 5 (count op))) op
      ;; the reserved call head with no target is a malformed op, not a fn
      ;; call — everything else keyword-headed resolves as a stored
      ;; transaction-function call; whether the ident names a fn is checked
      ;; against the db in invoke-tx-fn, so validation stays structural
      (and (= :db.fn/call head) (< (count op) 2))
      (core/err :transact/bad-op
                "Operations must be [:db/add e a v], [:db/retract e a v], [:db.fn/retractEntity e], [:db.fn/cas e a old new], or a transaction-function call"
                {:op op})
      (tx-fn-call? op) op
      :else (core/err :transact/bad-op
                      "Operations must be [:db/add e a v], [:db/retract e a v], [:db.fn/retractEntity e], [:db.fn/cas e a old new], or a transaction-function call"
                      {:op op}))))

(declare resolve-lookup-ref)

(defn- resolve-static-e [db x]
  (cond
    (vector? x) (second (resolve-lookup-ref db x {:e x}))
    (int? x) (if (pos? x)
               x
               (core/err :transact/bad-entity "Entity id must be positive" {:e x}))
    (keyword? x) (or (core/entid db x)
                     (core/err :transact/unknown-ident "No entity with ident" {:ident x}))
    :else (core/err :transact/bad-entity
                    "Entity must be a positive id, tempid string, lookup ref, or ident" {:e x})))

(defn- resolve-v [db kind attr x ensure-temp]
  (if (not= :db.type/ref (:value-type attr))
    [db (if (instance? java.math.BigInteger x) (bigint x) x)]
    (cond
      (tempid? x) (if (= :db/add kind)
                    (ensure-temp db x)
                    (core/err :transact/bad-entity "Cannot retract using a tempid" {:v x}))
      (vector? x) (resolve-lookup-ref db x {:v x})
      (keyword? x) [db (or (core/entid db x)
                           (core/err :transact/unknown-ident "No entity with ident" {:ident x}))]
      (int? x) (if (pos? x)
                 [db x]
                 (core/err :transact/bad-entity "Entity id must be positive" {:v x}))
      :else (core/err :transact/bad-entity
                      "Ref value must be a positive entity id, ident, lookup ref, or tempid"
                      {:v x}))))

;; Public for kala.time-travel: replay maintains the indexes through this
;; one primitive so a rebuilt db is exactly the transacted db.
(defn update-indexes [db f ^Datom d]
  (reduce (fn [db {:keys [set ref-only]}]
            (if (and ref-only (= conj f) (not (core/ref-datom? db d)))
              db
              (update db set f d)))
          db
          (vals core/index-specs)))

;; Public for kala.time-travel: replay applies a logged retraction through
;; this primitive, not raw disj. A raw retraction datom carries the RETRACTING
;; tx, which no indexed datom shares (indexes hold asserting txs), and the
;; index comparator orders by (e a v tx) — disj by the retraction itself would
;; never match. The datom it retracts is the unique live datom with its
;; (e a v) — the same lookup the live path performs in apply-retract — and an
;; absent datom means already retracted: a no-op, as on the live path.
(defn retract-from-indexes [db ^Datom d]
  (if-some [current (current-datom db (.e d) (.a d) (.v d))]
    (update-indexes db disj current)
    db))

(defn- add-datom [db ^Datom d]
  [(update-indexes db conj d)
   [d]])

(defn- drop-datom [db ^Datom current retract-d]
  [(update-indexes db disj current)
   [retract-d]])

(defn- apply-add [db tx attr e v]
  (let [a-id (:id attr)]
    (if (= :db.cardinality/one (:cardinality attr))
      (if-let [current (current-datom-any-v db e a-id)]
        (if (core/value-eq (.v ^Datom current) v)
          [db []]
          (let [[db' rd] (drop-datom db current (core/->Datom e a-id (.v ^Datom current) tx false))
                [db'' ad] (add-datom db' (core/->Datom e a-id v tx true))]
            [db'' (into rd ad)]))
        (add-datom db (core/->Datom e a-id v tx true)))
      (if (current-datom db e a-id v)
        [db []]
        (add-datom db (core/->Datom e a-id v tx true))))))

(defn- apply-retract [db tx attr e v]
  (let [a-id (:id attr)]
    (if-let [current (current-datom db e a-id v)]
      (drop-datom db current (core/->Datom e a-id v tx false))
      [db []])))

(defn- schema-attr-ids [db pred]
  (into #{}
        (comp (filter (fn [[_ a]] (pred a)))
              (map key))
        (::core/schema-by-id db)))

;; Datomic semantics: retracts every datom of the entity, every incoming
;; reference to it, and recurses through component children.
(defn- retract-entity [db tx e]
  (when (eid/bootstrap-eid? e)
    (core/err :transact/bad-entity "Cannot retract a bootstrap schema entity" {:e e}))
  (let [ref-ids (schema-attr-ids db (fn [a] (= :db.type/ref (:value-type a))))
        component-ids (schema-attr-ids db :component?)]
    (loop [db db
           stack [e]
           processed #{}
           acc []]
      (if-some [e' (first stack)]
        (if (contains? processed e')
          (recur db (rest stack) processed acc)
          (let [subject (vec (core/slice (::core/eavt db) :eavt [e']))
                incoming (vec (for [a ref-ids
                                    d (core/slice (::core/avet db) :avet [a e'])]
                                d))
                retracted (distinct (concat subject incoming))
                db' (reduce (fn [db ^Datom d]
                              (update-indexes db disj d))
                            db retracted)
                kids (keep (fn [^Datom d]
                             (when (contains? component-ids (.a d)) (.v d)))
                           subject)
                retract-datoms (mapv (fn [^Datom d]
                                       (core/->Datom (.e d) (.a d) (.v d) tx false))
                                     retracted)]
            (recur db'
                   (into (rest stack) kids)
                   (conj processed e')
                   (into acc retract-datoms))))
        [db acc]))))

(def ^:private value-preds
  {:db.type/string  string?
   :db.type/keyword keyword?
   :db.type/symbol  symbol?
   :db.type/long    (fn [x] (instance? Long x))
   :db.type/bigint  (fn [x] (or (instance? clojure.lang.BigInt x)
                                (instance? java.math.BigInteger x)))
   :db.type/float   (fn [x] (instance? Float x))
   :db.type/double  (fn [x] (instance? Double x))
   :db.type/boolean boolean?
   :db.type/instant (fn [x] (instance? java.util.Date x))
   :db.type/uuid    (fn [x] (instance? java.util.UUID x))
   :db.type/uri     (fn [x] (instance? java.net.URI x))
   :db.type/bytes   bytes?
   :db.type/ref     (fn [x] (and (int? x) (pos? x)))})

(defn- value-type-pred [attr]
  (or (get value-preds (:value-type attr))
      (core/err :transact/unknown-value-type
                "Unknown value type"
                {:attribute (:ident attr) :value-type (:value-type attr)})))

(defn- validate-value-type [attr v op]
  (when-not ((value-type-pred attr) v)
    (core/err :transact/bad-value-type
              "Value does not match the attribute's value type"
              {:attribute (:ident attr)
               :value-type (:value-type attr)
               :op op})))

(defn- resolve-lookup-ref
  "A vector entity reference [unique-attr value] — Datomic lookup-ref
  semantics: the attribute must be unique-identity (:db/ident qualifies),
  and the ref must resolve to an existing entity; anything else is an
  error, never a silent allocation. A resolved lookup ref works anywhere
  an entity id does, retraction included."
  [db [a v :as ref] _op]
  (cond
    (or (not= 2 (count ref)) (not (keyword? a)) (nil? v))
    (core/err :transact/bad-lookup-ref "A lookup ref is [unique-attr value]" {:ref ref})
    :else
    (let [a-id (get (::core/idents db) a)]
      (cond
        (nil? a-id)
        (core/err :transact/bad-lookup-ref "Unknown attribute in lookup ref" {:ref ref})
        (not= :db.unique/identity (:unique (get (::core/schema-by-id db) a-id)))
        (core/err :transact/bad-lookup-ref
                  "A lookup ref's attribute must be unique-identity"
                  {:ref ref})
        :else
        (if-some [e (avet-holder db a-id v)]
          [db e]
          (core/err :transact/bad-lookup-ref
                    "No entity matches the lookup ref" {:ref ref}))))))

;; ADR-0009: a registration tempid upserts onto the ident's existing holder
;; — unless this very transaction retracts that ident from its holder
;; (ADR-0007's "retract here, define elsewhere"), in which case the tempid
;; must still mint its own entity. The retraction is detectable only up
;; front, from the written ops: both [:db/retract e :db/ident v] and
;; retractEntity name their target, so the holders they kill resolve
;; against db-before. A transaction function that splices such a retraction
;; is out of this reach — its registration then upserts, and net-state-wins
;; (ADR-0003) gives the retraction the last word.
(defn- retracted-ident-holders [db tx-data]
  (into #{}
        (comp (filter vector?)
              (keep (fn [[head e a]]
                      (cond
                        (and (= head :db/retract) (= a :db/ident))
                        (try (resolve-static-e db e) (catch Exception _ nil))
                        (contains? retract-entity-ops head)
                        (try (resolve-static-e db e) (catch Exception _ nil))
                        :else nil))))
        tx-data))

(defn- resolve-e [db kind e unique-holder unique {:keys [temps ensure-temp upsert-claimants retracted-holders upserted-idents]} op]
  (cond
    (vector? e) (resolve-lookup-ref db e op)
    (tempid? e)
    (if (= :db/retract kind)
      (core/err :transact/bad-entity "Cannot retract using a tempid" {:op op})
      (let [ident-op? (= :db/ident (nth op 2 nil))
            effective-holder (if (and ident-op? unique-holder (contains? retracted-holders unique-holder))
                               nil
                               unique-holder)
            allocated (get @temps e)]
        (cond
          (and effective-holder allocated (not= allocated effective-holder))
          (if (= :db.unique/identity unique)
            (core/err :transact/conflicting-upserts
                      "Tempid already resolves to a different entity" {:op op})
            (core/err :transact/unique-conflict
                      "Tempid's entity already holds a different value for a unique attribute" {:op op}))

          allocated
          (do
            (when (and ident-op? effective-holder)
              (vswap! upserted-idents conj (nth op 3 nil)))
            (when (and (= :db.unique/identity unique) (not effective-holder))
              (when-not (contains? @upsert-claimants allocated)
                (vswap! upsert-claimants assoc allocated e)))
            [db allocated])

          (and effective-holder (= :db.unique/value unique))
          (core/err :transact/unique-conflict
                    "Unique value already held by another entity" {:op op})

          effective-holder
          (do (when-let [claimant (get @upsert-claimants effective-holder)]
                (when (not= claimant e)
                  (core/err :transact/conflicting-upserts
                            "Two tempids upsert the same unique value" {:op op})))
              (when ident-op?
                (vswap! upserted-idents conj (nth op 3 nil)))
              (vswap! upsert-claimants assoc effective-holder e)
              (vswap! temps assoc e effective-holder)
              [db effective-holder])

          :else
          (let [[db' eid] (ensure-temp db e)]
            (when (= :db.unique/identity unique)
              (vswap! upsert-claimants assoc eid e))
            [db' eid]))))
    :else
    (let [e' (resolve-static-e db e)]
      (when (and (= :db/add kind) unique-holder (not= e' unique-holder))
        (core/err :transact/unique-conflict
                  "Unique value already held by another entity" {:op op}))
      [db e'])))

(defn- apply-cas [db {:keys [tx ensure-temp]} [_ e a old new :as op]]
  (let [attr (core/require-attr db a :transact/unknown-attribute)]
    (when (= :db.cardinality/many (:cardinality attr))
      (core/err :transact/bad-op "CAS requires a cardinality-one attribute" {:op op}))
    (let [e (resolve-static-e db e)
          resolved-old (if (and (some? old) (= :db.type/ref (:value-type attr)))
                         (second (resolve-v db :db/retract attr old ensure-temp))
                         (if (instance? java.math.BigInteger old) (bigint old) old))
          current (some-> (current-datom-any-v db e (:id attr)) :v)
          matches? (if (nil? resolved-old)
                     (nil? current)
                     (and (some? current) (core/value-eq current resolved-old)))]
      (if (not matches?)
        (core/err :transact/cas-failed "CAS failed — the current value does not match :old"
                  {:op op :old old :new new :actual current})
        (if (nil? new)
          (if (some? current)
            (apply-retract db tx attr e current)
            [db []])
          (let [[db v] (resolve-v db :db/add attr new ensure-temp)
                _ (validate-value-type attr v op)
                holder (when (:unique attr) (avet-holder db (:id attr) v))]
            (when (and holder (not= holder e))
              (core/err :transact/unique-conflict
                        "Unique value already held by another entity" {:op op}))
            (apply-add db tx attr e v)))))))

;; ---- transaction functions (ADR-0004) -----------------------------------------
;;
;; A transaction function is stored as data: an entity whose ident names it
;; and whose :db/fn attribute holds its source — an EDN-transportable string,
;; read with the full Clojure reader (the trust posture admits full eval, so
;; the reader is not restricted either). Invocation is by that ident, bare as
;; the op head or via [:db.fn/call ident args...]. Source compiles once per
;; string in the fn-env namespace — which requires kala.api and nothing of
;; kala.tx — memoized through kala.weak-cache keyed by the source itself (the
;; compiled fn never references its source string, so the no-self-reference
;; invariant holds). The function receives the accumulated db (prior ops of
;; the same tx applied) and its arguments unresolved, and returns nil,
;; sequential tx-data, or an entity map, spliced at the call position. Trust
;; is documented, not engineered (ADR-0004): transact access is code
;; execution on the transactor.

(def ^:private tx-fn-fuel
  "Transaction-function invocations one transaction may make — aligned with
  kala.query's rule fuel; both guard the same runaway-recursion shape."
  1000)

(def ^:private fn-env-ns
  ;; created lazily, not at kala.tx load time: requiring kala.api mid-load
  ;; would find kala.api itself mid-load and leave its vars unbound here.
  ;; create-ns installs no mappings, so core is referred explicitly — stored
  ;; fn bodies use bare core names — and the setup itself runs qualified.
  (delay (let [ns (create-ns 'kala.tx-fn-env)]
           (binding [*ns* ns]
             (eval '(clojure.core/refer-clojure))
             (eval '(clojure.core/require 'kala.api)))
           ns)))

(def ^:private fn-compiles (weak-cache/make))

(defn- compile-tx-fn
  "The fn object for stored source — read with the full Clojure reader and
  compiled in fn-env, once per source string. Store-time callers run this as
  the structural validation: the source must read and eval to an ifn before
  the :db/fn datom is accepted. Clojure compiles fn bodies eagerly, so
  unresolved symbols fail here too — at store time, never silently stored."
  [source op]
  (weak-cache/fetch fn-compiles source ::fn
    (fn []
      (let [form (try (read-string source)
                      (catch Exception e
                        (core/err :transact/bad-tx-fn
                                  (str "Transaction function source does not read: " (.getMessage e))
                                  {:op op :source source})))
            f (try (binding [*ns* @fn-env-ns] (eval form))
                   (catch Exception e
                     (let [^Throwable cause (or (ex-cause e) e)]
                       (core/err :transact/bad-tx-fn
                                 (str "Transaction function source does not compile: "
                                      (.getMessage cause))
                                 {:op op :source source}))))]
        (when-not (ifn? f)
          (core/err :transact/bad-tx-fn
                    "Transaction function source must evaluate to a function"
                    {:op op :source source}))
        f))))

(defn- fn-output->ops
  "A transaction function's return value as list-form ops spliced at the
  call position: nil is a no-op, sequential values expand any map elements
  and keep vector ops, a map is one entity-map expansion against the db as
  of the call position. Anything else is a structural fn failure
  (:transact/bad-tx-fn)."
  [db out op source]
  (cond
    (nil? out) []
    (sequential? out) (into [] (mapcat (fn [x]
                                         (if (map? x)
                                           (second (parse-entity-map db x))
                                           [x])))
                            out)
    (map? out) (second (parse-entity-map db out))
    :else (core/err :transact/bad-tx-fn
                    "Transaction function must return nil, sequential tx-data, or an entity map"
                    {:op op :source source})))

(defn- invoke-tx-fn
  "Resolve the op head to a stored fn, invoke it against the accumulated db,
  and return [db expansion-ops]. Every failure mode has a structured kind:
  the head names no stored fn (:transact/unknown-tx-fn), or the fn threw
  (:transact/tx-fn-failed, wrapping the throw so peer and client see the
  same shape)."
  [db op]
  (let [[head & more] op
        call? (= :db.fn/call head)
        ident (if call? (second op) head)
        args (if call? (nnext op) more)]
    (when-not (keyword? ident)
      (core/err :transact/unknown-tx-fn
                "Transaction functions are invoked by ident keyword"
                {:op op :ident ident}))
    (let [fn-e (or (core/entid db ident)
                   (core/err :transact/unknown-tx-fn "No entity carries this ident" {:op op :ident ident}))
          source (some-> (current-datom-any-v db fn-e (core/attr-eid :db/fn)) :v)]
      (when-not (string? source)
        (core/err :transact/unknown-tx-fn
                  "The ident's entity carries no :db/fn source" {:op op :ident ident}))
      (let [f (compile-tx-fn source op)
            out (try (apply f db args)
                     (catch Exception ex
                       (core/err :transact/tx-fn-failed
                                 "Transaction function threw"
                                 {:fn ident :message (.getMessage ex)})))]
        [db (fn-output->ops db out op source)]))))

(defn- apply-op [db {:keys [tx ensure-temp] :as txn} [kind e a v :as op]]
  (if (contains? retract-entity-ops kind)
    (let [[db' ds] (retract-entity db tx (resolve-static-e db e))]
      [db' ds])
    (if (= :db.fn/cas kind)
      (apply-cas db txn op)
      (let [attr (core/require-attr db a :transact/unknown-attribute)
            [db v] (resolve-v db kind attr v ensure-temp)
            _ (validate-value-type attr v op)
            ;; eager validation: a :db/fn source must read and eval to an
            ;; ifn before the datom is accepted — a broken fn is never stored
            _ (when (and (= :db/add kind) (= :db/fn (:ident attr)))
                (compile-tx-fn v op))
            unique (:unique attr)
            unique-holder (when (and unique (= :db/add kind))
                            (avet-holder db (:id attr) v))
            [db e] (resolve-e db kind e unique-holder unique txn op)
            _ (when (and (= :db/retract kind) (eid/bootstrap-eid? e))
                (core/err :transact/bad-entity
                          "Cannot retract datoms of a bootstrap schema entity"
                          {:e e :op op}))
            _ (when (and (= :db/add kind) (= :db/valueType (:ident attr)))
                (when-some [^Datom cur (current-datom-any-v db e (:id attr))]
                  (when (not= (.v cur) v)
                    (let [idents-by-eid (into {} (map (fn [[k eid]] [eid k])) (::core/idents db))]
                      (core/err :transact/schema-conflict
                                "Cannot change an attribute's value type"
                                {:attribute (or (idents-by-eid e) e)
                                 :was (or (idents-by-eid (.v cur)) (.v cur))
                                 :now (or (idents-by-eid v) v)})))))
            [db' datoms] (if (= :db/add kind)
                           (apply-add db tx attr e v)
                           (apply-retract db tx attr e v))]
        [db' datoms]))))

;; Schema is data: entities that gain a :db/ident become resolvable, and those
;; that also carry :db/valueType become attributes, re-derived from their datoms
;; through core/attr-map — the registry's one constructor.
(defn- register-new-entities [db datoms]
  (if-some [ident-aid (get (::core/idents db) :db/ident)]
    (let [registry-aids (into #{} (keep #(get (::core/idents db) %)) schema-registry-attrs)
          touched (into (sorted-set)
                        (comp (filter (fn [^Datom d] (contains? registry-aids (.a d))))
                              (map (fn [^Datom d] (.e d))))
                        datoms)]
      (reduce (fn [db e]
                (let [by-a (into {} (map (fn [^Datom d] [(.a d) (.v d)]))
                                 (core/slice (::core/eavt db) :eavt [e]))
                      ident (get by-a ident-aid)]
                  (if ident
                    (if-some [vt (get by-a (get (::core/idents db) :db/valueType))]
                      (let [idents-by-eid (into {} (map (fn [[k v]] [v k])) (::core/idents db))
                            attr (core/attr-map {:db/ident ident
                                                 :db/valueType (get idents-by-eid vt)
                                                 :db/cardinality (get idents-by-eid (get by-a (get (::core/idents db) :db/cardinality)))
                                                 :db/unique (get idents-by-eid (get by-a (get (::core/idents db) :db/unique)))
                                                 :db/isComponent (get by-a (get (::core/idents db) :db/isComponent))}
                                                e)
                            _ (value-type-pred attr)
                            _ (when-not (contains? #{:db.cardinality/one :db.cardinality/many}
                                                   (:cardinality attr))
                                (core/err :transact/unknown-cardinality
                                          "Unknown cardinality"
                                          {:attribute ident :cardinality (:cardinality attr)}))
                            _ (when (and (:unique attr) (= :db.type/bytes (:value-type attr)))
                                (core/err :transact/unique-not-supported
                                          "Byte values cannot be unique" {:attribute ident}))
                            _ (when (and (:unique attr) (= :db.cardinality/many (:cardinality attr)))
                                (core/err :transact/unique-not-supported
                                          "Unique attributes must have cardinality one" {:attribute ident}))
                            _ (when (and (:component? attr) (not= :db.type/ref (:value-type attr)))
                                (core/err :transact/schema-conflict
                                          "Component attributes must have value type :db.type/ref"
                                          {:attribute ident :was (:value-type attr) :now :db/isComponent}))]
                        (-> db
                            (update ::core/idents assoc ident e)
                            (assoc-in [::core/schema-by-ident ident] attr)
                            (assoc-in [::core/schema-by-id e] attr)))
                      (update db ::core/idents assoc ident e))
                    db)))
              db
              touched))
    db))

;; Schema is data on the way out too: a tx that retracts an entity's :db/ident
;; datom kills the registry entries the entity's net datoms no longer justify —
;; an attribute's entries, or an enum's ::idents entry (ADR-0003). Keying on
;; the ident datom (rather than "entity gone") keeps a rebuilt db consistent:
;; re-derivation on replay needs the ident datom to register, so the live db
;; must drop the entry the moment its ident datom is retracted. Orphaned data
;; datoms of the dead attribute stay in the indexes; only the registry is
;; pruned. The register-then-prune ordering lives on tx/derive-schema.
(defn- prune-retracted-schema [db datoms]
  (if-some [ident-aid (get (::core/idents db) :db/ident)]
    (let [retracted (into #{}
                     (comp (filter (fn [^Datom d]
                                     (and (not (.added d)) (= ident-aid (.a d)))))
                           (map (fn [^Datom d] (.e d))))
                     datoms)]
      (reduce (fn [db e]
                ;; ADR-0003: net state wins. Register-new-entities has already
                ;; re-derived whatever the surviving ident datom justifies, so
                ;; the prune drops only entries the entity's slice no longer
                ;; carries: an entity keeps exactly its current ident's
                ;; entries — a same-tx re-assertion survives and a rename
                ;; leaves no stale key.
                (let [current-ident (when-some [^Datom d (current-datom-any-v db e ident-aid)]
                                      (.v d))]
                  (as-> db db
                    (update db ::core/idents
                            (fn [m]
                              (into {} (remove (fn [[ident holder]]
                                                 (and (= holder e) (not= ident current-ident))))
                                     m)))
                    (update db ::core/schema-by-ident
                            (fn [m]
                              (into {} (remove (fn [[ident attr]]
                                                 (and (= (:id attr) e) (not= ident current-ident))))
                                     m)))
                    (if (nil? current-ident)
                      (update db ::core/schema-by-id dissoc e)
                      db))))
              db
              retracted))
    db))

(defn derive-schema
  "Re-derive the schema registry from a tx's net datoms: register what they
  justify, then prune what they no longer carry (ADR-0003). Public for
  kala.time-travel: the live pipeline and replay call this alike, so the
  register-then-prune ordering is the registry's contract, stated here once.
  Its caller must have finished the datom pass: retract-entity resolves
  ref/component attributes through the registry mid-pass, so the prune must
  not run until every op has applied."
  [db datoms]
  (-> db
      (register-new-entities datoms)
      (prune-retracted-schema datoms)))

;; The upsert's one hard edge: a registration may not change the value
;; type of the attribute it lands on. Datomic treats :db/valueType as
;; immutable, and the accident this catches is re-running an edited
;; schema file — the old data keeps its type's datoms while the attribute
;; validates a different one (the rerun that silently hid alice from
;; every query before ADR-0009). Cardinality and unique alterations keep
;; following the ordinary rules; only valueType is refused.
(defn- check-upserted-value-types! [db-before db-after upserted]
  (let [idents-by-eid (into {} (map (fn [[k v]] [v k])) (::core/idents db-after))
        vt-aid (get (::core/idents db-after) :db/valueType)
        vt (fn [db e]
             (some->> (current-datom-any-v db e vt-aid) :v idents-by-eid))]
    (doseq [ident upserted
            :let [holder (get (::core/idents db-after) ident)]]
      ;; the registry lags a valueType-only change (it re-derives from
      ;; :db/ident datoms), so both sides read the holder's actual datom
      (let [was (vt db-before holder)
            now (vt db-after holder)]
        (when (and was now (not= was now))
          (core/err :transact/schema-conflict
                    "A registration cannot change an attribute's value type"
                    {:attribute ident :was was :now now}))))))

(defn transact-report
  "Pure transaction: applies tx-data against a db value and returns the
  report {:db-before :db-after :t :tx-data :tempids :raw-datoms} WITHOUT
  touching storage. This is the speculative path (with) and the core of
  the write path; the transactor (TT9) owns serialization across processes.
  :raw-datoms carries internal (attr-id) datoms for the storage log."
  [db-before tx-data]
  (when (::core/view db-before)
    (core/err :db/view-not-writable "Filtered db views (since) cannot be transacted against" {:view (::core/view db-before)}))
  (when-not (and (vector? tx-data) (every? #(or (vector? %) (map? %)) tx-data))
    (core/err :transact/bad-op "Transaction data must be a vector of operations or entity maps" {:tx-data tx-data}))
  (let [t (inc (::core/t db-before))
        tx (eid/tx-eid t)
        temps (volatile! {tx-tempid tx})
        upsert-claimants (volatile! {})
        upserted-idents (volatile! #{})
        retracted-holders (retracted-ident-holders db-before tx-data)
        ensure-temp (fn [db tempid]
                      (if-some [e (get @temps tempid)]
                        [db e]
                        (let [n (get (::core/next-idx db) 1 0)
                              e (eid/alloc-user-eid n)]
                          (vswap! temps assoc tempid e)
                          [(assoc-in db [::core/next-idx 1] (inc n)) e])))
        txn {:tx tx
             :temps temps
             :ensure-temp ensure-temp
             :upsert-claimants upsert-claimants
             :retracted-holders retracted-holders
             :upserted-idents upserted-idents}
        ;; The op pass, in two phases (ADR-0007): schema-registration ops —
        ;; adds writing the bootstrap schema attributes — apply first, the
        ;; registry re-derives, and then everything else applies. Fresh
        ;; vocabulary is therefore usable in the transaction that defines
        ;; it, the way Datomic behaves. Replay needs no special case: the
        ;; log keeps the datoms in phase order and re-derives per entry.
        ;; A transaction-function call splices its returned tx-data at the
        ;; call position (DataScript sequential semantics): the fn sees
        ;; every earlier op of its phase applied, and its effects are in
        ;; the db for everything after it. Fuel bounds runaway recursion
        ;; across the whole call tree, per phase; the log records only the
        ;; expansion, so replay never re-runs a fn. A schema op returned
        ;; by a tx fn lands in the data phase — same-tx use of it stays a
        ;; next-turn affair, the pass does not re-partition mid-flight.
        run-ops (fn run-ops [db0 ops0 txn0 fuel0]
                  (loop [db db0
                         acc []
                         pending ops0
                         fuel fuel0
                         txn txn0]
                    (if-some [op (first pending)]
                      (let [op (validate-op op)
                            pending (rest pending)]
                        (if (tx-fn-call? op)
                          (do
                            (when (zero? fuel)
                              (core/err :transact/tx-fn-overflow
                                        "Transaction functions exceeded the invocation fuel"
                                        {:iterations tx-fn-fuel}))
                            (let [[db' more] (invoke-tx-fn db op)]
                              (recur db' acc (into (vec more) pending) (dec fuel) txn)))
                          (let [[db' ds] (apply-op db txn op)]
                            (recur db' (into acc ds) pending fuel txn))))
                      [db acc])))
        pre-resolve-upserts! (fn [db0 ops0 {:keys [temps upsert-claimants retracted-holders upserted-idents]}]
                               (doseq [op ops0
                                       :when (and (vector? op) (= 4 (count op)) (= :db/add (nth op 0)))
                                       :let [[_ e a v] op]
                                       :when (tempid? e)
                                       :let [attr (core/lookup-attr db0 a)]
                                       :when (= :db.unique/identity (:unique attr))]
                                 (let [resolved-v (cond
                                                    (not= :db.type/ref (:value-type attr))
                                                    (if (instance? java.math.BigInteger v) (bigint v) v)
                                                    (keyword? v) (core/entid db0 v)
                                                    (and (int? v) (pos? v)) v
                                                    :else nil)
                                       holder (when (some? resolved-v)
                                                (avet-holder db0 (:id attr) resolved-v))
                                       ident-op? (= :db/ident (:ident attr))]
                                   (when (and holder (not (and ident-op? (contains? retracted-holders holder))))
                                     (when-let [existing (get @temps e)]
                                       (when (not= existing holder)
                                         (core/err :transact/conflicting-upserts
                                                   "Tempid already resolves to a different entity" {:op op})))
                                     (when-let [claimant (get @upsert-claimants holder)]
                                       (when (not= claimant e)
                                         (core/err :transact/conflicting-upserts
                                                   "Two tempids upsert the same unique value" {:op op})))
                                     (when ident-op?
                                       (vswap! upserted-idents conj resolved-v))
                                     (vswap! temps assoc e holder)
                                     (vswap! upsert-claimants assoc holder e)))))
        pin-ident-retract (fn [el]
                            (if (vector? el)
                              (let [[head e a] el]
                                (cond
                                  (and (= head :db/retract) (= a :db/ident) (keyword? e))
                                  (if-some [eid (core/entid db-before e)]
                                    (assoc el 1 eid)
                                    el)
                                  (and (contains? retract-entity-ops head) (keyword? e))
                                  (if-some [eid (core/entid db-before e)]
                                    (assoc el 1 eid)
                                    el)
                                  :else el))
                              el))
        schema-element? (fn [x]
                          (boolean
                           (or (and (vector? x)
                                    (= :db/add (nth x 0 nil))
                                    (string? (nth x 1 nil))
                                    (contains? schema-attr-idents (nth x 2 nil)))
                               (and (map? x)
                                    (boolean (some schema-attr-idents (keys x)))))))
        expand (fn [db0 elements]
                 (vec (mapcat (fn [x]
                                (if (map? x)
                                  (second (parse-entity-map db0 x))
                                  [x]))
                              elements)))
        [db-after datoms]
        (let [schema-elements (filter schema-element? tx-data)
              data-elements (mapv pin-ident-retract (remove schema-element? tx-data))
              [db-mid schema-datoms]
              (if (seq schema-elements)
                (let [schema-ops (expand db-before schema-elements)
                      _ (pre-resolve-upserts! db-before schema-ops txn)
                      [db1 d1] (run-ops db-before schema-ops txn tx-fn-fuel)
                      db2 (derive-schema db1 d1)
                      _ (check-upserted-value-types! db-before db2 @upserted-idents)]
                  [db2 d1])
                [db-before []])
              data-ops (expand db-mid data-elements)
              _ (pre-resolve-upserts! db-mid data-ops txn)
              [db-final data-datoms] (run-ops db-mid data-ops txn tx-fn-fuel)]
          [db-final (into schema-datoms data-datoms)])
        
        ;; Every transaction entity carries :db/txInstant unless the tx itself
        ;; supplied one via metadata. The stamp is part of the transaction: it
        ;; goes to the log, the indexes, and the report's :tx-data.
        [db-stamped tx-stamp]
        (if (current-datom-any-v db-after tx (core/attr-eid :db/txInstant))
          [db-after []]
          (let [attr (get (::core/schema-by-id db-after) (core/attr-eid :db/txInstant))
                [db' ds] (apply-add db-after tx attr tx (java.util.Date.))]
            [db' ds]))
        db-after (derive-schema db-stamped datoms)
        final-db (assoc db-after ::core/t t)]
    {:db-before db-before
     :db-after final-db
     :t t
     :tx-data (mapv (partial core/public-datom final-db) (into datoms tx-stamp))
     :raw-datoms (into datoms tx-stamp)
     :tempids (-> (into {} (filter (fn [[k _]] (string? k)) @temps))
                  (assoc :db/current-tx tx))}))

(defn transact
  "Apply transaction data against the connection (list-form ops, map-form
  entity maps, any mix) and return the tx report with :db-before,
  :db-after, :tx-data, and :tempids. Appends to the storage log and swaps
  the connection atom."
  [conn tx-data]
  (locking conn
    (let [{:keys [db-after t raw-datoms] :as report} (transact-report @conn tx-data)]
      (storage/append-log (::core/storage db-after)
                          {:t t
                           :datoms (mapv (fn [^Datom d] [(.e d) (.a d) (.v d) (.tx d) (.added d)])
                                         raw-datoms)})
      (reset! conn db-after)
      (dissoc report :raw-datoms))))
