(ns kala.memory
  "The memory layer: an agent's runs held as datoms under the memory spine.

  One turn is exactly one transaction, attributed to its session by tx-meta
  (:memory/session on the transaction entity); a session is an ordinary
  entity resumed by its :memory.session/id; derivations cite their turn via
  :memory/source. The spine is the only schema this namespace owns — all
  content attributes are the developer's registered vocabulary, rejected by
  the transactor when unregistered.

  Every function here is uniform over both access modes: pass a peer
  connection or a client connection from kala.client. Errors ride the
  library-wide :kala/error contract with :memory/* kinds; they are raised
  in the caller's process and never cross the wire."
  (:require [clojure.string :as str]
            [kala.api :as api]
            [kala.core :as core]
            [kala.eid :as eid]))

;; ---- the spine ---------------------------------------------------------------

(def spine
  "The provenance spine: the only idents kala.memory registers. Anything
  else in a memory transaction is the developer's vocabulary."
  [{:db/id "memory/session"
    :db/ident :memory/session
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/id "memory.session/id"
    :db/ident :memory.session/id
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/unique :db.unique/identity}
   {:db/id "memory/source"
    :db/ident :memory/source
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/many}])

(def ^:private spine-idents (mapv :db/ident spine))

(def ^:private reserved-write-attrs
  "Session attribution and executable transaction functions are outside the
  data-only memory write boundary. record refuses them — including reverse-ref
  spellings and their numeric entity ids."
  #{:memory/session :memory/_session :memory.session/id :memory.session/_id
    :db/fn :db/_fn})

(def ^:private reserved-attr-base-idents
  [:memory/session :memory.session/id :db/fn])

(def ^:private spine-ident-set (set spine-idents))

(def ^:private data-only-op-heads
  "The agent write surface is data-only: adds, retracts, compare-and-swap.
  Everything else a transaction can carry is refused by record itself —
  retractEntity would erase a session entity from current state (the
  provenance join would lose its target), and transaction-function calls
  would hand the stored code a chance to write what the data rules refuse
  (ADR-0004: those are the developer's code, reached through the
  developer's own transacts, never through record)."
  #{:db/add :db/retract :db.fn/cas})

(def ^:private current-tx-tempid "datomic.tx")

(def ^:private session-tempid "kala.memory/session")

(defn install
  "Register the memory spine on conn. Idempotent: returns the transaction
  report when the spine was installed, nil when it was already present.
  Call it explicitly at setup — the schema stays visible where the
  developer's own vocabulary is registered."
  [conn]
  (let [db (api/db conn)
        missing (remove #(some? (api/entid db %)) spine-idents)]
    (when (seq missing)
      (let [by-ident (into {} (map (juxt :db/ident identity)) spine)]
        (api/transact conn (mapv #(get by-ident %) missing))))))

(defn- ensure-spine!
  [db]
  (when-not (every? #(some? (api/entid db %)) spine-idents)
    (core/err :memory/not-installed
              "The memory spine is not installed; call kala.memory/install first"
              {:spine spine-idents})))

;; ---- sessions ----------------------------------------------------------------

(defn- session-entity-id
  "Resolve a session handle — a session entity id or a :memory.session/id
  string — to its entity id; nil when no session carries it."
  [db session]
  (cond
    (int? session)
    (when (seq (api/q '[:find ?id :in $ ?e :where [?e :memory.session/id ?id]]
                      db session))
      session)

    (string? session)
    (ffirst (api/q '[:find ?e :in $ ?id :where [?e :memory.session/id ?id]]
                   db session))

    :else
    (core/err :memory/unknown-session
              "A session is a session entity id or a :memory.session/id string"
              {:session session})))

(defn session
  "Open a memory session, returning its entity id:

     (session conn)                    ; a fresh generated id
     (session conn {:id \"run-42\"})   ; your own id

  Re-opening an id returns the SAME session entity — the id is a
  unique-identity attribute, so resume is an upsert and provenance never
  forks across processes."
  ([conn]
   (session conn {:id (str (java.util.UUID/randomUUID))}))
  ([conn {:keys [id] :or {id (str (java.util.UUID/randomUUID))}}]
   (when-not (and (string? id) (pos? (.length ^String id)))
     (core/err :memory/unknown-session
               "A session id must be a non-empty string"
               {:id id}))
   (let [db (api/db conn)]
     (ensure-spine! db)
     (or (session-entity-id db id)
         (get (:tempids (api/transact conn [{:db/id session-tempid
                                             :memory.session/id id}]))
              session-tempid)))))

;; ---- recording ---------------------------------------------------------------

(declare check-entity-map!)

(defn- check-source-value!
  "The citation coordinate is the transaction entity id (:tx from record),
  or the string \"datomic.tx\" for the current turn — never the turn's t.
  Dangling refs would be accepted silently by the transactor, so the spine
  validates its own namespace here (issue #51)."
  [db v]
  (cond
    (= v current-tx-tempid) nil
    (and (int? v) (eid/tx-eid? v) (seq (api/datoms db :eavt [v]))) nil
    :else
    (core/err :memory/bad-source
              ":memory/source cites a turn's tx entity id (the :tx value from record), or \"datomic.tx\" for the current turn"
              {:value v})))

(defn- write-guard-context [db]
  {:db db
   :reserved-aids (into #{} (keep #(api/entid db %)) reserved-attr-base-idents)
   :source-aid (api/entid db :memory/source)
   :ident-aid (api/entid db :db/ident)
   :spine-eids (into #{} (keep #(api/entid db %)) spine-idents)})

(defn- reserved-attr? [{:keys [reserved-aids]} a]
  (or (contains? reserved-write-attrs a)
      (contains? reserved-aids a)))

(defn- source-attr? [{:keys [source-aid]} a]
  (or (= a :memory/source) (and source-aid (= a source-aid))))

(defn- ident-attr? [{:keys [ident-aid]} a]
  (or (= a :db/ident) (and ident-aid (= a ident-aid))))

(defn- check-spine-ident-touch! [{:keys [spine-eids]} e v]
  (when (or (contains? spine-eids e)
            (contains? spine-ident-set e)
            (contains? spine-ident-set v))
    (core/err :memory/reserved-attr
              "The memory spine attributes cannot be modified or retracted through record"
              {:attr :db/ident :entity e :value v})))

(defn- check-source-values! [db v]
  (if (and (coll? v) (not (map? v)))
    (if (empty? v)
      (core/err :memory/bad-source
                ":memory/source collection must not be empty"
                {:value v})
      (run! #(check-source-value! db %) v))
    (check-source-value! db v)))

(defn- check-value!
  "Walk a map form's values: component children are entity maps too (including
  inside vectors, lists, and sets)."
  [ctx v]
  (cond
    (map? v) (check-entity-map! ctx v)
    (coll? v) (run! #(check-value! ctx %) v)
    :else nil))

(defn- check-entity-map!
  [{:keys [db] :as ctx} m]
  (let [e (:db/id m)]
    (doseq [[k v] m]
      (cond
        (reserved-attr? ctx k)
        (core/err :memory/reserved-attr
                  "Session attribution and :db/fn cannot be written through record"
                  {:attr k})
        (ident-attr? ctx k) (check-spine-ident-touch! ctx e v)
        (source-attr? ctx k) (check-source-values! db v)
        :else (check-value! ctx v)))))

(defn- check-op!
  "One op vector. Data-only is an allowlist, not a case list: an op whose
  head record does not name is refused outright, whatever it is — the
  transactor grows op kinds, and a refusal must not depend on remembering
  to enumerate the dangerous ones. For the allowed heads, the attribute
  slot is checked against both keywords and numeric attribute entity ids."
  [{:keys [db] :as ctx} op]
  (let [[head & args] op]
    (cond
      (not (keyword? head)) nil
      (not (data-only-op-heads head))
      (core/err :memory/data-only
                "record takes data-only writes: :db/add, :db/retract, :db.fn/cas"
                {:op head})
      :else
      (let [e (nth args 0 nil)
            attr (nth args 1 nil)
            val (nth args 2 nil)]
        (cond
          (reserved-attr? ctx attr)
          (core/err :memory/reserved-attr
                    "Session attribution and :db/fn cannot be written through record"
                    {:attr attr})
          (ident-attr? ctx attr)
          (do
            (check-spine-ident-touch! ctx e val)
            (when (= head :db.fn/cas)
              (check-spine-ident-touch! ctx e (nth args 3 nil))))
          (source-attr? ctx attr)
          (do
            (check-source-value! db val)
            (when (= head :db.fn/cas)
              (when-some [nv (nth args 3 nil)]
                (check-source-value! db nv)))))))))

(defn- check-user-ops!
  "Refuse reserved attributes anywhere in user transaction data — op
  vectors, entity maps, and nested component maps (including in sets) — and
  validate citation coordinates."
  [db tx-data]
  (let [ctx (write-guard-context db)]
    (run! (fn [op]
            (cond
              (map? op) (check-entity-map! ctx op)
              (vector? op) (check-op! ctx op)
              :else nil))
          tx-data)))

(defn- require-session!
  [db session]
  (or (session-entity-id db session)
      (core/err :memory/unknown-session
                "No session carries this handle"
                {:session session})))

(defn- turn-count
  "How many turns the session has — its transactions in the log. The newest
  of them is the turn just recorded, so the count is its 1-based ordinal."
  [db s-eid]
  (or (ffirst (api/q '[:find (count ?tx) :in $ ?s :where [?tx :memory/session ?s]]
                     db s-eid))
      0))

(defn record
  "Record one turn of memory: tx-data becomes exactly one transaction,
  attributed to session (an entity id or a :memory.session/id string) by
  tx-meta. Returns the turn's coordinates:

     {:t 60        ; the turn's t — address every read with it
      :turn 4      ; its 1-based ordinal within the session
      :tx 9700001  ; the transaction entity id — citable as :memory/source
      :tempids {\"p\" 12}  ; your tempids, resolved
      :datoms 3}   ; datoms the turn wrote, attribution and stamp included

  Inside tx-data, the string \"datomic.tx\" in a ref position cites the
  current turn; earlier turns are cited by the :tx returned then, and a
  map form keyed \"datomic.tx\" carries your own tx-meta. A
  cardinality-one add over a different current value is a correction —
  the old belief stays in history; [:db.fn/cas e a old new] is the
  guarded variant for concurrent sessions."
  [conn session tx-data]
  (let [db (api/db conn)]
    (ensure-spine! db)
    (check-user-ops! db tx-data)
    (let [s-eid (require-session! db session)
          report (api/transact conn (into [{:db/id current-tx-tempid :memory/session s-eid}]
                                          tx-data))]
      {:t (:t report)
       :turn (turn-count (:db-after report) s-eid)
       :tx (get-in report [:tempids :db/current-tx])
       :tempids (dissoc (:tempids report) :db/current-tx current-tx-tempid)
       :datoms (count (:tx-data report))})))

;; ---- client-surface option mapping ---------------------------------------------
;; The one args→opts mapping both client surfaces (the MCP server and the
;; mem CLI) share, so the two edges cannot drift: hand each builder a
;; native-EDN args map — structure-bearing values as EDN data, numbers as
;; numbers, absent or nil keys meaning absent — and get the opts map its
;; read door takes. Required-argument validation stays at each edge (the
;; kinds differ per surface); the mapping lives here.

(defn- as-long [v]
  (when (some? v)
    (if (int? v)
      (long v)
      (core/err :memory/bad-option "Expected an integer option" {:value v}))))

(defn context-opts
  [{:keys [as-of cap corrections with-t min-t]}]
  (cond-> {}
    as-of (assoc :as-of (as-long as-of))
    cap (assoc :cap (as-long cap))
    (some? corrections) (assoc :corrections? (boolean corrections))
    (some? with-t) (assoc :with-t (boolean with-t))
    min-t (assoc :min-t (as-long min-t))))

(defn recall-opts
  [{:keys [args as-of limit]}]
  (cond-> {:args (or args [])}
    as-of (assoc :as-of (as-long as-of))
    limit (assoc :limit (as-long limit))))

(defn read-opts
  [{:keys [pattern as-of]}]
  (cond-> {}
    pattern (assoc :pattern pattern)
    as-of (assoc :as-of (as-long as-of))))

(defn- scope-keyword
  "The history scope as a keyword — :entity, \"entity\" and \":entity\"
  all mean :entity."
  [v]
  (cond
    (keyword? v) v
    (string? v) (keyword (str/replace-first v #"^:" ""))
    :else (core/err :memory/bad-option "history :scope must be :entity or :session" {:scope v})))

(defn history-opts
  "The args key is :session-id (both client surfaces' spelling); it maps
  to memory/history's :session opt."
  [{:keys [scope entity session-id attrs from-t to-t as-of limit]}]
  (cond-> {:scope (scope-keyword scope)}
    (some? entity) (assoc :entity (if (int? entity) (long entity) entity))
    session-id (assoc :session session-id)
    attrs (assoc :attrs attrs)
    from-t (assoc :from-t (as-long from-t))
    to-t (assoc :to-t (as-long to-t))
    as-of (assoc :as-of (as-long as-of))
    limit (assoc :limit (as-long limit))))

(defn turns-opts
  [{:keys [as-of limit]}]
  (cond-> {}
    as-of (assoc :as-of (as-long as-of))
    limit (assoc :limit (as-long limit))))

;; ---- read doors ----------------------------------------------------------------

(def ^:private default-limit 100)
(def ^:private max-limit "The hard ceiling a caller's :limit clamps to." 1000)
(def ^:private max-pull-chars "The serialized-size cap of one pulled document." 16000)

(defn- pin-db
  "Doors take :as-of so pinning a belief state is structural — every
  section of the read sees the same t."
  [db {:keys [as-of]}]
  (if (some? as-of) (api/as-of db as-of) db))

(defn- opt-int!
  "A positive-integer option, clamped to its ceiling — every budget knob
  in the layer behaves the same way: absent means the default, above the
  ceiling means the ceiling, garbage means :memory/bad-option."
  [k v default ceiling]
  (when (some? v)
    (when-not (pos-int? v)
      (core/err :memory/bad-option
                (str (subs (str k) 1) " must be a positive integer")
                {k v})))
  (min (or v default) ceiling))

(defn- opt-t!
  [k v]
  (when (some? v)
    (when-not (nat-int? v)
      (core/err :memory/bad-option (str (subs (str k) 1) " must be a t (non-negative integer)") {k v})))
  v)

(defn- truncated
  [shown dropped limit]
  (if (pos? dropped)
    {:capped? true :shown (count shown) :dropped dropped :limit limit}
    {:capped? false}))

(defn- cap-list
  "Cap a list-shaped result. A silently truncated answer would misstate
  the agent's belief, so the cap always rides along visibly."
  [rows limit]
  (let [shown (vec (take limit rows))
        dropped (- (count rows) (count shown))]
    {:result shown
     :truncated (truncated shown dropped limit)}))

(defn query
  "Run a Datalog query over memory — joins included:

     (query db '[:find ?v :in $ ?e :where [?e :proj/deploy-command ?v]]
            {:args [[:proj/kala]] :as-of 43})

  The db binds $; {:args [...]} feeds the rest of :in in order. List
  results are capped at :limit (default 100, hard ceiling 1000) and any
  capped answer carries :truncated. Scalar and collection find shapes
  pass through uncapped. kala's own error kinds surface verbatim."
  [db query-form {:keys [args as-of limit] :or {args []}}]
  (let [db (pin-db db {:as-of as-of})
        limit (opt-int! :limit limit default-limit max-limit)
        result (if (seq args)
                 (apply api/q query-form db args)
                 (api/q query-form db))]
    (if (sequential? result)
      (cap-list result limit)
      {:result result :truncated {:capped? false}})))

(defn pull
  "Shape one entity into a document — the whole entity by default:

     (pull db eid {:as-of 43})
     (pull db eid {:pattern [:proj/name]})

  All or nothing: a document over the serialized-size cap refuses the
  read with :memory/result-too-large and a narrower-pattern hint, so a
  pulled entity is never partially shaped. A nonexistent entity is nil."
  [db eid {:keys [pattern as-of] :or {pattern '[*]}}]
  (let [db (pin-db db {:as-of as-of})
        doc (api/pull db pattern eid)]
    (when doc
      (let [size (count (pr-str doc))]
        (when (> size max-pull-chars)
          (core/err :memory/result-too-large
                    "The pulled entity exceeds the size cap; narrow the pattern"
                    {:size size :cap max-pull-chars
                     :pattern-hint "name attributes instead of *"}))
        doc))))

(defn- norm-datom
  "One shape for trails across both access modes: {:e :a :v :t :added} —
  the datom's own coordinates in the memory vocabulary, :t the counter
  (datoms carry the tx entity id; the two are one mapping apart)."
  [d]
  {:e (:e d) :a (:a d) :v (:v d) :t (eid/eid->t (:tx d)) :added (:added d)})

(defn history
  "The trail of one scope, in t order:

     (history db {:scope :entity :entity eid-or-ident :attrs #{:proj/name}})
     (history db {:scope :session :session \"run-42\"})

  Entity scope is the correction trail — every assertion and retraction
  of one entity (integer eid or ident keyword, matching the MCP history
  tool and pull), optionally narrowed to attributes. Session scope is the
  provenance trail — every datom the session's turns wrote, joined
  through the spine. Entries are {:e :a :v :t :added}, optionally bounded
  by the pin and inclusive :from-t/:to-t — the pin bounds the trail
  itself, in both access modes. Capped like query."
  [db {:keys [scope entity session attrs from-t to-t as-of limit]}]
  (let [db (pin-db db {:as-of as-of})
        limit (opt-int! :limit limit default-limit max-limit)
        _ (opt-t! :from-t from-t)
        _ (opt-t! :to-t to-t)
        as-of-t (when (some? as-of)
                  (if (and (int? as-of) (eid/tx-eid? as-of))
                    (eid/eid->t as-of)
                    as-of))
        entries (->> (case scope
                       :entity
                       (let [eid (cond
                                   (int? entity) entity
                                   (keyword? entity)
                                   (or (api/entid db entity)
                                       (core/err :transact/unknown-ident
                                                 "No entity with ident"
                                                 {:ident entity}))
                                   :else
                                   (core/err :memory/bad-option
                                             ":entity scope needs an entity id or ident keyword"
                                             {:entity entity}))]
                         (api/datoms (api/history db) :eavt [eid]))

                       :session
                       (let [s-eid (require-session! db session)
                             txs (into #{}
                                       (map first)
                                       (api/q '[:find ?tx :in $ ?s
                                                :where [?tx :memory/session ?s]]
                                              db s-eid))]
                         (filter (fn [d] (contains? txs (:tx d)))
                                 (api/datoms (api/history db) :aevt [])))

                       (core/err :memory/bad-scope
                                 "History scope is :entity or :session"
                                 {:scope scope}))
                     (map norm-datom)
                     (filter (fn [{:keys [t]}]
                               (and (or (nil? as-of-t) (<= t as-of-t))
                                    (or (nil? from-t) (>= t from-t))
                                    (or (nil? to-t) (<= t to-t)))))
                     (filter (fn [{:keys [a]}]
                               (or (nil? attrs) (contains? (set attrs) a))))
                     (sort-by :t)
                     vec)]
    (cap-list entries limit)))

(defn turns
  "The step index of a session — the way \"step 12\" becomes a t:

     (turns db \"run-42\" {:as-of 43})

  {:session <id> :turns [[t ordinal txInstant] ...]} — one triple per
  turn in t order, bounded by :as-of, capped like query. The wall clock
  rides here, honestly: the context document keeps it out, this door
  does not."
  [db session {:keys [as-of limit]}]
  (let [db (pin-db db {:as-of as-of})
        limit (opt-int! :limit limit default-limit max-limit)
        s-eid (require-session! db session)
        sid (or (:memory.session/id (api/pull db '[:memory.session/id] s-eid)) session)
        {:keys [result truncated]}
        (cap-list (->> (api/q '[:find ?tx ?inst :in $ ?s
                                :where [?tx :memory/session ?s]
                                       [?tx :db/txInstant ?inst]]
                              db s-eid)
                       (map (fn [[tx inst]] [(eid/eid->t tx) inst]))
                       (sort-by first)
                       (into [])
                       (map-indexed (fn [i [t inst]] [t (inc i) inst]))
                       vec)
                  limit)]
    {:session sid :turns result :truncated truncated}))

;; ---- the context document ------------------------------------------------------

(def ^:private default-cap 50)
(def ^:private max-cap "The hard ceiling a caller's :cap clamps to." 500)

(defn- reserved-attr-ns?
  "The db and memory namespaces belong to the machinery; memory's content
  is the developer's vocabulary — this predicate names the boundary, the
  glossary names the content."
  [a]
  (let [ns (namespace a)]
    (or (= ns "db")
        (= ns "memory")
        (str/starts-with? (or ns "") "memory."))))

(defn- derive-schema-from-datoms
  "Derive ident-map, ref-attrs, and many-attrs in a single pass over :eavt
  datoms — avoiding 4–10 redundant Datalog queries per context call."
  [all-datoms]
  (let [ident-m (reduce (fn [m d]
                          (if (= :db/ident (:a d))
                            (assoc m (:e d) (:v d))
                            m))
                        {}
                        all-datoms)
        ref-eid (some (fn [[e i]] (when (= i :db.type/ref) e)) ident-m)
        many-eid (some (fn [[e i]] (when (= i :db.cardinality/many) e)) ident-m)
        [ref-ids many-ids]
        (reduce (fn [[rs ms] d]
                  (let [a (:a d) v (:v d)]
                    (cond
                      (and (= a :db/valueType) (or (= v ref-eid) (= v :db.type/ref)))
                      [(conj rs (:e d)) ms]
                      (and (= a :db/cardinality) (or (= v many-eid) (= v :db.cardinality/many)))
                      [rs (conj ms (:e d))]
                      :else [rs ms])))
                [#{} #{}]
                all-datoms)
        ref-attrs (into #{} (keep ident-m) ref-ids)
        many-attrs (into #{} (keep ident-m) many-ids)]
    {:ident-map ident-m
     :ref-attrs ref-attrs
     :many-attrs many-attrs}))

(defn- doc-turns-from-datoms
  "Every session's [t turn] pairs derived directly from :eavt datoms —
  the step index without the wall clock."
  [all-datoms]
  (let [sid-by-e (reduce (fn [m d]
                           (if (= :memory.session/id (:a d))
                             (assoc m (:e d) (:v d))
                             m))
                         {}
                         all-datoms)
        txs-by-sid (reduce (fn [m d]
                             (if (= :memory/session (:a d))
                               (if-some [sid (get sid-by-e (:v d))]
                                 (update m sid (fnil conj []) (eid/eid->t (:e d)))
                                 m)
                               m))
                           {}
                           all-datoms)]
    (into {}
          (map (fn [[sid ts]]
                 [sid (->> ts
                           sort
                           (map-indexed (fn [i t] [t (inc i)]))
                           vec)]))
          txs-by-sid)))

(defn- head-t
  "The db's t, read off its datoms so the document can state its own pin
  in both access modes (a client db is a lazy marker; its datoms are not)."
  [datoms]
  (reduce (fn [acc d] (max acc (eid/eid->t (:tx d)))) core/bootstrap-t datoms))

(defn- render-entity [ident-map e] (get ident-map e e))

(defn- render-value
  [ref-attrs ident-map a v]
  (if (contains? ref-attrs a)
    (cond
      (set? v) (into #{} (map #(get ident-map % %)) v)
      (contains? ident-map v) (get ident-map v)
      :else v)
    v))

(defn- correction-entries
  "The full trail of the shown entities: for every retracted value, where
  it came from and what holds now. :asserted/:until are log coordinates —
  the assertion's t and the retraction's t; :now is the attribute's
  current value (a set for cardinality-many, nil when nothing holds)."
  [db t ident-map ref-attrs many-attrs current-datoms shown-entities]
  (if (empty? shown-entities)
    []
    (let [;; Hoist history db handle once instead of calling (api/history db) per entity.
          hdb (api/history db)
          shown-set (set shown-entities)
          ;; Index current values of shown entities by [e a] once (O(N) vs O(R*N)).
          cur-by-ea (reduce (fn [m d]
                              (if (contains? shown-set (:e d))
                                (update m [(:e d) (:a d)] (fnil conj []) (:v d))
                                m))
                            {}
                            current-datoms)]
      (->> shown-entities
           (sort)
           (mapcat (fn [e]
                     (let [hist (->> (api/datoms hdb :eavt [e])
                                     (filter (fn [d] (<= (eid/eid->t (:tx d)) t)))
                                     vec)
                           retracts (->> hist
                                         (filter (fn [d] (false? (:added d))))
                                         (sort-by (comp eid/eid->t :tx)))]
                       (when (seq retracts)
                         (let [assert-ts (reduce (fn [m d]
                                                   (if (:added d)
                                                     (update m [(:a d) (:v d)]
                                                             (fnil conj [])
                                                             (eid/eid->t (:tx d)))
                                                     m))
                                                 {}
                                                 hist)]
                           (map (fn [r]
                                  (let [a (:a r)
                                        v (:v r)
                                        until (eid/eid->t (:tx r))
                                        asserted (reduce max 0
                                                         (filter #(<= % until)
                                                                 (get assert-ts [a v])))
                                        vs (distinct (get cur-by-ea [e a]))
                                        now (cond
                                              (empty? vs) nil
                                              (contains? many-attrs a) (set vs)
                                              :else (first vs))]
                                    {:entity (render-entity ident-map e)
                                     :attr a
                                     :was (render-value ref-attrs ident-map a v)
                                     :asserted asserted
                                     :until until
                                     :now (render-value ref-attrs ident-map a now)}))
                                retracts))))))
           (sort-by (juxt (comp str :entity) :attr :until))
           vec))))

(defn context
  "The context document — one readable-EDN belief-state map, the thing a
  harness stuffs into a prompt:

     (context db {:cap 5 :as-of 43})

  :current is memory's content, newest first, capped in facts (:cap,
  default 50, ceiling 500); over cap, :truncated names the dropped
  attributes and never re-lists their values. :with-t stamps every
  :current tuple with its asserting t ([e a v t] — a t, never a wall
  clock); :min-t bounds :current to facts asserted at or after it, before
  the cap applies. :corrections is the full trail of the entities shown —
  superseded values and retractions, :now nil when retraction resolved
  them; :corrections? false omits the section. :turns is every session's
  [t turn] pairs, bounded at the pin. The document is store-wide
  (sessions are provenance, not partitions) and never carries a wall
  clock."
  [db {:keys [as-of cap corrections? with-t min-t] :or {corrections? true}}]
  (let [db (pin-db db {:as-of as-of})
        cap (opt-int! :cap cap default-cap max-cap)
        min-t (opt-int! :min-t min-t 1 Long/MAX_VALUE)
        all (api/datoms db :eavt [])
        t (head-t all)
        {:keys [ident-map ref-attrs many-attrs]} (derive-schema-from-datoms all)
        all-content (->> all
                         (remove (fn [d] (reserved-attr-ns? (:a d))))
                         (remove (fn [d] (eid/tx-eid? (:e d))))
                         vec)
        content (->> all-content
                     (filter (fn [d] (>= (eid/eid->t (:tx d)) min-t)))
                     (sort-by (fn [d] (- (eid/eid->t (:tx d)))))
                     vec)
        shown (vec (take cap content))
        dropped (- (count content) (count shown))
        shown-entities (vec (distinct (map :e shown)))
        current-datoms all-content]
    (cond-> {:as-of t
             :truncated (if (pos? dropped)
                          {:capped? true :shown (count shown) :dropped dropped :cap cap
                           :dropped-attrs (vec (distinct (map :a (drop cap content))))}
                          {:capped? false})
             :current (mapv (fn [d]
                              (let [tuple [(render-entity ident-map (:e d))
                                           (:a d)
                                           (render-value ref-attrs ident-map (:a d) (:v d))]]
                                (if with-t (conj tuple (eid/eid->t (:tx d))) tuple)))
                            shown)
             :turns (doc-turns-from-datoms all)}
      corrections? (assoc :corrections
                          (correction-entries db t ident-map ref-attrs many-attrs
                                              current-datoms shown-entities)))))
