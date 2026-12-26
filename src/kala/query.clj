(ns kala.query
  "Datalog query engine: pattern clauses with constants and variables, joins
  through ref attributes (forward and reverse), predicates and function
  expressions in :where, user-defined rules (including recursion) supplied
  through the % input, :in bindings (scalar, tuple, collection, relation,
  database), find specs (relation, collection, scalar, single string), and
  aggregates with :with-aware grouping."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [kala.core :as core]
            [kala.pull :as pull])
  (:import [java.util ArrayList Arrays]
           [kala.core Datom]))

(def ^:private unbound ::unbound)
(def ^:private empty-row (object-array 0))
(def ^:private not-found (Object.))
(def ^:private bytes-slot (Object.))

;; ---- dense slot row primitives -----------------------------------------------

(defn- make-row ^objects [^long n]
  (if (zero? n)
    empty-row
    (let [^objects a (object-array n)]
      (Arrays/fill a unbound)
      a)))

(defn- copy-set1 ^objects [^objects row ^long n ^long i v]
  (let [^objects out (Arrays/copyOf row (int n))]
    (aset out (int i) v)
    out))

(defn- copy-set2 ^objects [^objects row n i1 v1 i2 v2]
  (let [^objects out (Arrays/copyOf row (int n))]
    (aset out (int i1) v1)
    (aset out (int i2) v2)
    out))

(defn- slot-val [^objects row ^long idx]
  (let [v (aget row (int idx))]
    (if (identical? v unbound) nil v)))

;; ---- built-ins for predicates and function expressions ------------------------

(defn- builtin-=
  ([_] true)
  ([a b] (core/value-eq a b))
  ([a b & more]
   (and (core/value-eq a b)
        (loop [prev b, xs more]
          (if-let [s (seq xs)]
            (let [cur (first s)]
              (if (core/value-eq prev cur)
                (recur cur (rest s))
                false))
            true)))))

(defn- builtin-not=
  ([_] false)
  ([a b] (not (core/value-eq a b)))
  ([a b & more] (not (apply builtin-= a b more))))

(def ^:private builtins
  {'< < '> > '<= <= '>= >= '= builtin-= 'not= builtin-not=
   '+ + '- - '* * 'quot quot 'mod mod 'inc inc 'dec dec
   'str str 'count count
   'lower-case str/lower-case 'upper-case str/upper-case
   ;; lexical recall: pure predicates over bound values; regex stays out —
   ;; agent-written patterns would be a ReDoS surface on the transactor
   'includes? str/includes? 'starts-with? str/starts-with? 'ends-with? str/ends-with?})

;; ---- query parsing ----------------------------------------------------------

(defn- parse-vector-query [v]
  (loop [v v, cur nil, acc {}]
    (if-some [x (first v)]
      (if (keyword? x)
        (recur (next v) x (update acc x #(or % [])))
        (recur (next v) cur (update acc cur conj x)))
      acc)))

(defn- normalize-clause [c]
  (if (or (vector? c) (seq? c))
    c
    (core/err :query/bad-clause "Where clauses must be vectors or lists" {:clause c})))

(defn- sections->query [sections]
  {:find (:find sections)
   :in (:in sections)
   :with (:with sections)
   :where (mapv normalize-clause (:where sections))})

(defn- parse-query [q]
  (cond
    (string? q) (recur (edn/read-string q))
    :else (sections->query (if (map? q) q (parse-vector-query q)))))

;; ---- rules & indexed tuple relations ----------------------------------------

;; rules: [[(name ?a ?b) clause+]] keyed by [name arity]
(defn- parse-rules [rules]
  (when-not (sequential? rules)
    (core/err :query/bad-rules "Rules must be a sequence of rule definitions" {:rules rules}))
  (reduce (fn [acc rule]
            (when-not (and (vector? rule) (seq? (first rule)) (>= (count rule) 2))
              (core/err :query/bad-rules
                   "A rule is [[(name args...) clause+]]" {:rule rule}))
            (let [[rname & args] (first rule)]
              (when-not (symbol? rname)
                (core/err :query/bad-rules "Rule head must start with a name" {:rule rule}))
              ;; store the full rule [(head) clause+] so compile-rule-body can
              ;; destructure head and clauses
              (update acc [rname (count args)] (fnil conj []) rule)))
          {}
          rules))

(defrecord RuleRel [^long arity ^ArrayList tuples tuple-set-ref ^ArrayList bytes-tuples ^objects col-maps])

(defn- make-rule-rel ^RuleRel [^long arity]
  (let [^objects cmaps (object-array arity)]
    (dotimes [i arity]
      (aset cmaps i (transient {})))
    (->RuleRel arity (ArrayList.) (volatile! (transient #{})) (ArrayList.) cmaps)))

(defn- rel-count ^long [^RuleRel rel]
  (.size ^ArrayList (.-tuples rel)))

(defn- tuple-has-bytes? [tup]
  (let [n (count tup)]
    (loop [i 0]
      (if (< i n)
        (if (bytes? (nth tup i))
          true
          (recur (inc i)))
        false))))

(defn- tuple-eq? [t1 t2]
  (let [n (count t1)]
    (and (== n (count t2))
         (loop [i 0]
           (if (< i n)
             (if (core/value-eq (nth t1 i) (nth t2 i))
               (recur (inc i))
               false)
             true)))))

(defn- bytes-tuples-contains? [^ArrayList bts tup]
  (let [cnt (.size bts)]
    (loop [i 0]
      (if (< i cnt)
        (if (tuple-eq? (.get bts i) tup)
          true
          (recur (inc i)))
        false))))

(defn- canon-hash-val
  "Canonicalize Float and -0.0 values for Clojure hash-based set/map keys so
  hash matches Clojure = (Util/equiv): (= (float 1.0) (double 1.0)) and
  (= -0.0 0.0) are true, while (hash (float 1.0)) != (hash (double 1.0)).
  Recurses into vectors with an identical? fast path (zero allocation when
  nothing changes). Original values are kept in emitted tuples."
  [v]
  (cond
    (instance? java.math.BigInteger v)
    (bigint v)

    (instance? Float v)
    (let [d (.doubleValue ^Float v)]
      (if (== d 0.0) 0.0 d))

    (instance? Double v)
    (if (== (Double/doubleToRawLongBits (.doubleValue ^Double v)) Long/MIN_VALUE)
      0.0
      v)

    (vector? v)
    (let [n (count v)]
      (loop [i 0, changed? false, out nil]
        (if (< i n)
          (let [x (nth v i)
                cx (canon-hash-val x)]
            (if (identical? cx x)
              (recur (inc i) changed? (when changed? (conj! out cx)))
              (recur (inc i) true
                     (if changed?
                       (conj! out cx)
                       (let [t (transient [])]
                         (dotimes [k i] (conj! t (nth v k)))
                         (conj! t cx))))))
          (if changed? (persistent! out) v))))

    :else v))

(defn- rel-contains? [^RuleRel rel tup]
  (if (tuple-has-bytes? tup)
    (bytes-tuples-contains? (.-bytes-tuples rel) tup)
    (let [ts @(.-tuple-set-ref rel)
          k (canon-hash-val tup)]
      (not (identical? (get ts k not-found) not-found)))))

(defn- rel-add! [^RuleRel rel tup]
  (let [has-bytes? (tuple-has-bytes? tup)
        added? (if has-bytes?
                 (let [^ArrayList bts (.-bytes-tuples rel)]
                   (if (bytes-tuples-contains? bts tup)
                     false
                     (do (.add bts tup) true)))
                 (let [ts-ref (.-tuple-set-ref rel)
                       ts @ts-ref
                       k (canon-hash-val tup)]
                   (if (identical? (get ts k not-found) not-found)
                     (do (vreset! ts-ref (conj! ts k)) true)
                     false)))]
    (when added?
      (.add ^ArrayList (.-tuples rel) tup)
      (let [^objects cmaps (.-col-maps rel)
            arity (.-arity rel)]
        (dotimes [j arity]
          (let [v (nth tup j)
                k (if (bytes? v) bytes-slot (canon-hash-val v))
                m (aget cmaps j)
                ^ArrayList bucket (get m k)]
            (if bucket
              (.add bucket tup)
              (let [b (doto (ArrayList. 4) (.add tup))]
                (aset cmaps j (assoc! m k b))))))))
    added?))

(defn- freeze-rel! ^RuleRel [^RuleRel rel]
  (let [ts-ref (.-tuple-set-ref rel)
        ^objects cmaps (.-col-maps rel)
        arity (.-arity rel)]
    (vreset! ts-ref (persistent! @ts-ref))
    (dotimes [j arity]
      (aset cmaps j (persistent! (aget cmaps j))))
    rel))

;; ---- find specs ---------------------------------------------------------------

(def ^:private n-aggregates '#{min max rand sample})

(def ^:private aggregate-names
  '#{count count-distinct sum min max avg median variance std-dev rand sample})

(defn- var-sym? [x]
  (and (symbol? x) (not= x '_)))

(defn- parse-aggregate [expr]
  (let [[f & args] expr]
    (when-not (contains? aggregate-names f)
      (core/err :query/unknown-aggregate "Unknown aggregate" {:aggregate f}))
    (cond
      (and (contains? #{'rand 'sample} f) (= 1 (count args)))
      (core/err :query/bad-aggregate "Aggregate requires a count argument" {:expr expr})
      (and (contains? n-aggregates f) (= 2 (count args)))
      (let [[n v] args]
        (when-not (and (integer? n) (pos? n) (var-sym? v))
          (core/err :query/bad-aggregate "Expected (f n ?var)" {:expr expr}))
        {:agg-fn f :n n :var v})
      (and (= 1 (count args)) (var-sym? (first args)))
      {:agg-fn f :var (first args)}
      :else (core/err :query/bad-aggregate "Unsupported aggregate expression" {:expr expr}))))

(defn- parse-find [find-elems]
  (let [[x & _more] find-elems]
    (cond
      (or (nil? find-elems) (empty? find-elems))
      (core/err :query/bad-find "Query needs :find" {})

      (every? var-sym? find-elems)
      {:type :relation :vars find-elems}

      (and (= 1 (count find-elems)) (vector? x))
      (cond
        (= '... (last x))
        (if (var-sym? (first x))
          {:type :coll :var (first x)}
          (core/err :query/bad-find "Collection spec requires a variable" {:find find-elems}))

        (and (= 1 (count x)) (var-sym? (first x))) {:type :scalar :var (first x)}
        (and (= 2 (count x)) (var-sym? (first x)) (= '. (second x)))
        {:type :scalar :var (first x)}

        (and (= 1 (count x)) (seq? (first x)))
        (let [expr (first x)]
          (when-not (and (= 2 (count expr)) (= (first expr) 'str) (var-sym? (second expr)))
            (core/err :query/bad-find
                 "Only single-variable (str ?x) expressions are supported" {:find find-elems}))
          {:type :string :expr expr})

        :else (core/err :query/bad-find "Unsupported find specification" {:find find-elems}))

      (and (some list? find-elems)
           (not-any? vector? find-elems)
           (every? #(= 'pull (first %)) (filter list? find-elems)))
      {:type :pull
       :els (mapv (fn [el]
                    (if (list? el)
                      (let [[_ var pattern] el]
                        (when-not (var-sym? var)
                          (core/err :query/bad-find "(pull ?var pattern) needs a variable" {:find find-elems}))
                        {:pull var :pattern pattern})
                      (do
                        (when-not (var-sym? el)
                          (core/err :query/bad-find "Unsupported find specification" {:find find-elems}))
                        el)))
                  find-elems)}

      (and (some list? find-elems)
           (not-any? vector? find-elems))
      {:type :aggregate :els (mapv (fn [el]
                                    (if (list? el)
                                      (parse-aggregate el)
                                      (do
                                        (when-not (var-sym? el)
                                          (core/err :query/bad-find "Unsupported find specification" {:find find-elems}))
                                        el)))
                                  find-elems)}

      (some list? find-elems)
      (core/err :query/bad-aggregate
           "Aggregates require the relation find form" {:find find-elems})

      :else (core/err :query/bad-find "Unsupported find specification" {:find find-elems}))))

;; ---- patterns ------------------------------------------------------------------

(defn- resolve-attr [db a]
  (cond
    (= a '_) {:any? true}
    (keyword? a)
    (let [ident (core/reverse-attr a)
          attr (core/require-attr db ident :query/unknown-attribute)]
      {:id (:id attr)
       :reverse (core/reverse-attr? a)
       :ref? (= :db.type/ref (:value-type attr))
       :value-type (:value-type attr)})
    :else (core/err :query/bad-attribute
               "Attribute must be a keyword or _" {:attribute a})))

(defn- pad3 [clause]
  (case (count clause)
    3 clause
    2 [(clause 0) (clause 1) '_]
    (core/err :query/bad-clause "Patterns must have 2 or 3 elements" {:clause clause})))

;; One raise for an unresolvable ident constant, whichever slot it sits in —
;; the :v slot's rule since resolve-constant, the :e slot's since #34.
(defn- require-entid [db x what]
  (or (core/entid db x)
      (core/err :query/unknown-ident what {:ident x})))

(defn- resolve-constant [db attr v]
  ;; keyword constants in ref position resolve to entity ids (error if unknown)
  (if (and v (keyword? v) (:ref? attr) (not (:any? attr)))
    (require-entid db v "Unknown ident in value position")
    v))

(defn- prep-pattern [db clause]
  (let [[e a v] (pad3 clause)
        attr (resolve-attr db a)
        v (resolve-constant db attr v)
        ;; both forward and reverse patterns resolve keyword entity refs in :e
        ;; through entid (#34); reverse patterns also resolve :v above when it
        ;; holds a ref ident.
        e (if (keyword? e)
            (require-entid db e "Unknown ident in entity position")
            e)
        val-type (:value-type attr)]
    (if (:reverse attr)
      [v (:id attr) e val-type]
      [e (:id attr) v val-type])))

;; ---- dense variable table construction ----------------------------------------

(defn- clause-kind [clause]
  (cond
    (seq? clause) :rule-call
    (and (vector? clause) (seq? (first clause))) :fn-expr
    (vector? clause) :pattern
    :else :bad))

(defn- add-var [state sym]
  (if (or (not (var-sym? sym)) (contains? (:var->idx state) sym))
    state
    (let [idx (:n-vars state)]
      {:var->idx (assoc (:var->idx state) sym idx)
       :n-vars (inc idx)})))

(defn- collect-in-vars [state in-forms]
  (reduce (fn [st form]
            (cond
              (or (= form '$) (= form '%) (= form '_)) st
              (symbol? form) (add-var st form)
              (and (vector? form) (= '... (last form)))
              (reduce add-var st (butlast form))
              (and (vector? form) (= 1 (count form)) (vector? (first form)))
              (reduce add-var st (first form))
              (vector? form)
              (reduce add-var st form)
              :else st))
          state
          in-forms))

(defn- collect-clause-vars [state clauses]
  (reduce (fn [st clause]
            (case (clause-kind clause)
              :rule-call
              (reduce add-var st (rest clause))

              :fn-expr
              (let [[f-expr result-slot] clause]
                (-> (reduce add-var st (rest f-expr))
                    (add-var result-slot)))

              :pattern
              (if (#{2 3} (count clause))
                (let [[e _ v] (pad3 clause)]
                  (-> st (add-var e) (add-var v)))
                st)

              st))
          state
          clauses))

(defn- collect-find-vars [state spec]
  (when spec
    (case (:type spec)
      :relation (reduce add-var state (:vars spec))
      :coll (add-var state (:var spec))
      :scalar (add-var state (:var spec))
      :string (add-var state (second (:expr spec)))
      :pull (reduce (fn [st el]
                      (if (map? el)
                        (add-var st (:pull el))
                        (add-var st el)))
                    state
                    (:els spec))
      :aggregate (reduce (fn [st el]
                           (if (map? el)
                             (add-var st (:var el))
                             (add-var st el)))
                         state
                         (:els spec)))))

(defn- build-var-table [in-forms clauses spec with-vars head-args]
  (let [st {:var->idx {} :n-vars 0}
        st (if in-forms (collect-in-vars st in-forms) st)
        st (collect-clause-vars st clauses)
        st (if spec (collect-find-vars st spec) st)
        st (if with-vars (reduce add-var st with-vars) st)
        st (if head-args (reduce add-var st head-args) st)]
    st))

;; ---- pattern matching over Object[] rows --------------------------------------

(defn- resolve-pattern-slot [s var->idx]
  (cond
    (= s '_) {:kind :wild :idx -1 :const unbound}
    (symbol? s) {:kind :var :idx (long (var->idx s)) :const unbound}
    :else {:kind :const :idx -1 :const s}))

(defn- pattern-slot-val [^objects row kind idx const-val]
  (case kind
    :wild unbound
    :const const-val
    :var (aget row (int idx))))

(defn- lookup-value-datoms
  "Normalize Double/Float query values against the attribute's :db/valueType
  before probing core/value-datoms (whose group-by :v map switches to hasheq
  above 8 distinct values, and (hash (float 1.0)) != (hash 1.0))."
  [db aid val-type v]
  (cond
    (and (= val-type :db.type/float) (instance? Double v))
    (let [dv (.doubleValue ^Double v)
          f (unchecked-float dv)]
      (if (== (double f) dv)
        (core/value-datoms db aid f)
        []))

    (and (= val-type :db.type/double) (instance? Float v))
    (core/value-datoms db aid (double (.floatValue ^Float v)))

    :else
    (core/value-datoms db aid v)))

(defn- match-pattern!
  [db aid val-type e-kind e-idx e-const v-kind v-idx v-const same-var? n-vars ^ArrayList solutions]
  (let [cnt (.size solutions)
        acc (ArrayList. cnt)]
    (loop [i 0]
      (when (< i cnt)
        (let [^objects row (.get solutions i)
              e (pattern-slot-val row e-kind e-idx e-const)
              v (pattern-slot-val row v-kind v-idx v-const)]
          (if same-var?
            (if (identical? e unbound)
              (let [datoms (if aid
                             (core/attr-datoms-vec db aid)
                             (core/index-slice db :eavt []))]
                (reduce (fn [_ ^Datom d]
                          (let [de (.e d)]
                            (when (core/value-eq de (.v d))
                              (.add acc (copy-set1 row n-vars e-idx de)))))
                        nil
                        datoms))
              (let [datoms (if aid
                             (core/entity-datoms db aid e)
                             (if (int? e) (core/index-slice db :eavt [e]) []))]
                (reduce (fn [_ ^Datom d]
                          (when (core/value-eq (.v d) e)
                            (.add acc row)))
                        nil
                        datoms)))
            (let [e-bind? (and (= e-kind :var) (identical? e unbound))
                  v-bind? (and (= v-kind :var) (identical? v unbound))
                  e-bound? (not (identical? e unbound))
                  v-bound? (not (identical? v unbound))
                  datoms (cond
                           (and e-bound? aid) (core/entity-datoms db aid e)
                           (and aid v-bound?) (lookup-value-datoms db aid val-type v)
                           aid (core/attr-datoms-vec db aid)
                           e-bound? (if (int? e) (core/index-slice db :eavt [e]) [])
                           :else (core/index-slice db :eavt []))]
              (cond
                (and (not e-bind?) (not v-bind?))
                (if (and v-bound? (or (nil? aid) e-bound?))
                  (reduce (fn [_ ^Datom d]
                            (when (core/value-eq (.v d) v)
                              (.add acc row)))
                          nil
                          datoms)
                  (let [dc (count datoms)]
                    (dotimes [_ dc]
                      (.add acc row))))

                (and (not e-bind?) v-bind?)
                (reduce (fn [_ ^Datom d]
                          (.add acc (copy-set1 row n-vars v-idx (.v d))))
                        nil
                        datoms)

                (and e-bind? (not v-bind?))
                (if (and (nil? aid) v-bound?)
                  (reduce (fn [_ ^Datom d]
                            (when (core/value-eq (.v d) v)
                              (.add acc (copy-set1 row n-vars e-idx (.e d)))))
                          nil
                          datoms)
                  (reduce (fn [_ ^Datom d]
                            (.add acc (copy-set1 row n-vars e-idx (.e d))))
                          nil
                          datoms))

                :else
                (reduce (fn [_ ^Datom d]
                          (.add acc (copy-set2 row n-vars e-idx (.e d) v-idx (.v d))))
                        nil
                        datoms)))))
        (recur (inc i))))
    acc))

;; ---- predicates and function expressions over Object[] rows -------------------

(defn- fn-arg-val [spec ^objects row clause]
  (case (:kind spec)
    :wild (core/err :query/bad-binding
                    "Wildcard not allowed in expression arguments" {:clause clause})
    :const (:val spec)
    :var (let [v (aget row (int (:idx spec)))]
           (if (identical? v unbound)
             (core/err :query/unbound-var
                       "Argument not bound by an earlier clause"
                       {:var (:sym spec) :clause clause})
             v))))

(defn- apply-fn-expr! [f arg-specs res-kind res-idx res-slot clause n-vars ^ArrayList solutions]
  (let [cnt (.size solutions)
        acc (ArrayList. cnt)
        argc (count arg-specs)]
    (loop [i 0]
      (when (< i cnt)
        (let [^objects row (.get solutions i)
              out (case argc
                    0 (f)
                    1 (f (fn-arg-val (nth arg-specs 0) row clause))
                    2 (f (fn-arg-val (nth arg-specs 0) row clause)
                         (fn-arg-val (nth arg-specs 1) row clause))
                    3 (f (fn-arg-val (nth arg-specs 0) row clause)
                         (fn-arg-val (nth arg-specs 1) row clause)
                         (fn-arg-val (nth arg-specs 2) row clause))
                    (apply f (mapv #(fn-arg-val % row clause) arg-specs)))]
          (case res-kind
            :ignore (when out (.add acc row))
            :var (let [cur (aget row (int res-idx))]
                   (if (identical? cur unbound)
                     (.add acc (copy-set1 row n-vars res-idx out))
                     (when (core/value-eq cur out)
                       (.add acc row))))
            (core/err :query/bad-binding
                      "Expression result must bind a variable" {:slot res-slot :clause clause})))
        (recur (inc i))))
    acc))

;; ---- indexed rule-call matching over Object[] rows ----------------------------

(defn- build-call-args [args var->idx]
  (let [k (count args)
        first-pos-map (loop [j 0, m {}]
                        (if (< j k)
                          (let [a (nth args j)]
                            (if (and (var-sym? a) (not (contains? m a)))
                              (recur (inc j) (assoc m a j))
                              (recur (inc j) m)))
                          m))]
    (mapv (fn [j]
            (let [a (nth args j)]
              (cond
                (= a '_) {:kind :wild :idx -1 :first-pos -1}
                (symbol? a) {:kind :var :idx (long (var->idx a)) :first-pos (long (get first-pos-map a))}
                :else {:kind :const :val a :idx -1 :first-pos -1})))
          (range k))))

(defn- probe-tuple-vec [k ^objects probes]
  (case (int k)
    1 [(aget probes 0)]
    2 [(aget probes 0) (aget probes 1)]
    3 [(aget probes 0) (aget probes 1) (aget probes 2)]
    4 [(aget probes 0) (aget probes 1) (aget probes 2) (aget probes 3)]
    (vec probes)))

(defn- match-rule-call!
  [rule-name call-args n-vars ^RuleRel rel ^ArrayList solutions]
  (let [arity (count call-args)]
    (when (nil? rel)
      (core/err :query/unknown-rule "No rule defined" {:rule rule-name :arity arity}))
    (let [cnt (.size solutions)
          ^ArrayList all-tuples (.-tuples rel)]
      (if (or (zero? cnt) (zero? (.size all-tuples)))
        (ArrayList. 0)
        (if (zero? arity)
          solutions
          (let [acc (ArrayList. cnt)
                ^objects cmaps (.-col-maps rel)
                ^objects probes (object-array arity)
                ^ints probe-pos (int-array arity)
                ^ints bind-pos (int-array arity)
                ^ints bind-slots (int-array arity)
                ^ints self-pos (int-array arity)
                ^ints self-first (int-array arity)]
            (dotimes [si cnt]
              (let [^objects row (.get solutions si)]
                (loop [j 0, np 0, nb 0, ns 0, nw 0]
                  (if (< j arity)
                    (let [ca (nth call-args j)]
                      (case (:kind ca)
                        :wild (recur (inc j) np nb ns (inc nw))
                        :const (do
                                 (aset probes np (:val ca))
                                 (aset probe-pos np j)
                                 (recur (inc j) (inc np) nb ns nw))
                        :var (let [slot (long (:idx ca))
                                   v (aget row (int slot))]
                               (if (identical? v unbound)
                                 (let [fp (long (:first-pos ca))]
                                   (if (== fp j)
                                     (do
                                       (aset bind-pos nb j)
                                       (aset bind-slots nb (int slot))
                                       (recur (inc j) np (inc nb) ns nw))
                                     (do
                                       (aset self-pos ns j)
                                       (aset self-first ns (int fp))
                                       (recur (inc j) np nb (inc ns) nw))))
                                 (do
                                   (aset probes np v)
                                   (aset probe-pos np j)
                                   (recur (inc j) (inc np) nb ns nw))))))
                    (cond
                      ;; Fast Path A: all arity positions are bound/const
                      (and (== np arity) (zero? nb) (zero? ns) (zero? nw))
                      (when (rel-contains? rel (probe-tuple-vec arity probes))
                        (.add acc row))

                      ;; Fast Path B: >= 1 probe -> intersect via smallest bucket
                      (pos? np)
                      (let [^ArrayList best-bucket
                            (loop [p 0, ^ArrayList best nil]
                              (if (< p np)
                                (let [col (aget probe-pos p)
                                      pv (aget probes p)
                                      k (if (bytes? pv) bytes-slot (canon-hash-val pv))
                                      ^ArrayList b (get (aget cmaps col) k)]
                                  (if (or (nil? b) (zero? (.size b)))
                                    nil
                                    (if (or (nil? best) (< (.size b) (.size best)))
                                      (recur (inc p) b)
                                      (recur (inc p) best))))
                                best))]
                        (when best-bucket
                          (let [bc (.size best-bucket)]
                            (dotimes [bi bc]
                              (let [tup (.get best-bucket bi)]
                                (when (and (loop [p 0]
                                             (if (< p np)
                                               (if (core/value-eq (nth tup (aget probe-pos p))
                                                                  (aget probes p))
                                                 (recur (inc p))
                                                 false)
                                               true))
                                           (loop [s 0]
                                             (if (< s ns)
                                               (if (core/value-eq (nth tup (aget self-pos s))
                                                                  (nth tup (aget self-first s)))
                                                 (recur (inc s))
                                                 false)
                                               true)))
                                  (if (zero? nb)
                                    (.add acc row)
                                    (let [^objects out (Arrays/copyOf row (int n-vars))]
                                      (dotimes [b nb]
                                        (aset out (aget bind-slots b) (nth tup (aget bind-pos b))))
                                      (.add acc out)))))))))

                      ;; Fallback C: zero probes (all wild/unbound/self-check)
                      :else
                      (let [tc (.size all-tuples)]
                        (dotimes [ti tc]
                          (let [tup (.get all-tuples ti)]
                            (when (loop [s 0]
                                    (if (< s ns)
                                      (if (core/value-eq (nth tup (aget self-pos s))
                                                         (nth tup (aget self-first s)))
                                        (recur (inc s))
                                        false)
                                      true))
                              (if (zero? nb)
                                (.add acc row)
                                (let [^objects out (Arrays/copyOf row (int n-vars))]
                                  (dotimes [b nb]
                                    (aset out (aget bind-slots b) (nth tup (aget bind-pos b))))
                                  (.add acc out))))))))))))
            acc))))))

;; ---- clause compilation -------------------------------------------------------

(defn- compile-clause [db idx clause rule-keys var->idx n-vars]
  (case (clause-kind clause)
    :rule-call
    (let [rname (first clause)
          args (rest clause)
          arity (count args)
          key [rname arity]]
      ;; validate eagerly so :query/unknown-rule raises regardless of the
      ;; planned execution order
      (when-not (contains? rule-keys key)
        (core/err :query/unknown-rule "No rule defined"
                  {:rule rname :arity arity}))
      (let [call-args (build-call-args args var->idx)
            provides (into #{} (keep (fn [ca] (when (= :var (:kind ca)) (:idx ca)))) call-args)]
        {:idx idx
         :kind :rule-call
         :rule-key key
         :call-args call-args
         :provides provides
         :requires #{}
         :exec! (fn [rel ^ArrayList solutions]
                  (match-rule-call! rname call-args n-vars rel solutions))}))

    :fn-expr
    (let [[f-expr result-slot] clause
          [f & args] f-expr
          f' (or (get builtins f)
                 (core/err :query/unknown-builtin "Unknown function" {:fn f :clause clause}))
          arg-specs (mapv (fn [a]
                            (cond
                              (= a '_) (core/err :query/bad-binding
                                                 "Wildcard not allowed in expression arguments"
                                                 {:clause clause})
                              (symbol? a) {:kind :var :idx (long (var->idx a)) :sym a}
                              :else {:kind :const :val a}))
                          args)
          [res-kind res-idx] (cond
                               (or (nil? result-slot) (= result-slot '_)) [:ignore -1]
                               (symbol? result-slot) [:var (long (var->idx result-slot))]
                               :else (core/err :query/bad-binding
                                               "Expression result must bind a variable"
                                               {:slot result-slot :clause clause}))
          provides (if (= res-kind :var) #{res-idx} #{})
          requires (into #{} (keep (fn [as] (when (= :var (:kind as)) (:idx as)))) arg-specs)]
      {:idx idx
       :kind :fn-expr
       :clause clause
       :arg-specs arg-specs
       :provides provides
       :requires requires
       :exec! (fn [_rel ^ArrayList solutions]
                (apply-fn-expr! f' arg-specs res-kind (long res-idx) result-slot clause n-vars solutions))})

    :pattern
    (let [[es aid vs val-type] (prep-pattern db clause)
          e-slot (resolve-pattern-slot es var->idx)
          v-slot (resolve-pattern-slot vs var->idx)
          e-kind (:kind e-slot)
          e-idx (long (:idx e-slot))
          e-const (:const e-slot)
          v-kind (:kind v-slot)
          v-idx (long (:idx v-slot))
          v-const (:const v-slot)
          same-var? (and (= e-kind :var) (= v-kind :var) (== e-idx v-idx))
          provides (cond-> #{}
                     (= e-kind :var) (conj e-idx)
                     (= v-kind :var) (conj v-idx))]
      {:idx idx
       :kind :pattern
       :aid aid
       :val-type val-type
       :e-slot e-slot
       :v-slot v-slot
       :same-var? same-var?
       :provides provides
       :requires #{}
       :exec! (fn [_rel ^ArrayList solutions]
                (match-pattern! db aid val-type e-kind e-idx e-const v-kind v-idx v-const same-var? n-vars solutions))})

    (core/err :query/bad-clause "Unsupported where clause" {:clause clause})))

;; ---- selectivity-aware clause ordering (ADR-0001) ----------------------------

(defn- rule-arg-val [ca ^objects known-row]
  (case (:kind ca)
    :const (:val ca)
    :var (if known-row
           (aget known-row (int (:idx ca)))
           unbound)
    unbound))

(defn- rule-arg-bound? [ca bound ^objects known-row]
  (case (:kind ca)
    :const true
    :var (or (contains? bound (:idx ca))
             (and known-row (not (identical? (aget known-row (int (:idx ca))) unbound))))
    false))

(defn- clause-cost [db total-datoms clause bound ^objects known-row est-solutions rel]
  (let [est-solutions (double est-solutions)
        total-datoms (long total-datoms)
        provides (:provides clause)
        filter? (every? bound provides)]
    (case (:kind clause)
      :fn-expr
      (if filter?
        [1 1.0]
        [2 (+ 1.5 est-solutions)])

      :pattern
      (let [aid (:aid clause)
            val-type (:val-type clause)
            e-slot (:e-slot clause)
            v-slot (:v-slot clause)
            e-val (if (= :const (:kind e-slot))
                    (:const e-slot)
                    (if (and (= :var (:kind e-slot)) known-row)
                      (aget known-row (int (:idx e-slot)))
                      unbound))
            v-val (if (= :const (:kind v-slot))
                    (:const v-slot)
                    (if (and (= :var (:kind v-slot)) known-row)
                      (aget known-row (int (:idx v-slot)))
                      unbound))
            e-known? (not (identical? e-val unbound))
            v-known? (not (identical? v-val unbound))
            e-bound? (or e-known? (and (= :var (:kind e-slot)) (contains? bound (:idx e-slot))))
            v-bound? (or v-known? (and (= :var (:kind v-slot)) (contains? bound (:idx v-slot))))]
        (if aid
          (let [attr-cnt (count (core/attr-datoms-vec db aid))]
            (cond
              (zero? attr-cnt)
              [0 0.0]

              (and e-known? (zero? (count (core/entity-datoms db aid e-val))))
              [0 0.0]

              (and v-known? (not (bytes? v-val)) (zero? (count (lookup-value-datoms db aid val-type v-val))))
              [0 0.0]

              (and e-known? v-known?
                   (not-any? #(core/value-eq (.v ^Datom %) v-val)
                             (core/entity-datoms db aid e-val)))
              [0 0.0]

              filter?
              [1 2.0]

              e-known?
              [2 (* est-solutions (double (count (core/entity-datoms db aid e-val))))]

              v-known?
              [2 (* est-solutions (double (if (bytes? v-val)
                                             attr-cnt
                                             (count (lookup-value-datoms db aid val-type v-val)))))]

              e-bound?
              (let [selectivity (min 1.0 (/ (* 2.0 (double attr-cnt)) (double (max 1 total-datoms))))]
                [2 (+ (min (double attr-cnt) (* est-solutions selectivity))
                      (/ (double attr-cnt) (double (max 1 total-datoms)) 1000.0))])

              v-bound?
              [2 (* est-solutions (+ 1.0 (/ (double attr-cnt) (double (max 1 total-datoms)))))]

              :else
              [2 (* est-solutions (double attr-cnt))]))
          ;; wildcard attribute (`_`)
          (cond
            (zero? total-datoms)
            [0 0.0]

            (and e-known? (or (not (int? e-val))
                              (zero? (count (core/index-slice db :eavt [e-val])))))
            [0 0.0]

            filter?
            [1 3.0]

            e-known?
            [2 (* est-solutions (double (count (core/index-slice db :eavt [e-val]))))]

            e-bound?
            [2 (* est-solutions (max 10.0 (/ (double total-datoms) 10.0)))]

            :else
            [2 (* est-solutions (if v-bound? (double total-datoms) (* 2.0 (double total-datoms))))])))

      :rule-call
      (if rel
        (let [n (rel-count ^RuleRel rel)]
          (if (zero? n)
            [0 0.0]
            (let [call-args (:call-args clause)
                  arity (count call-args)
                  ^objects cmaps (.-col-maps ^RuleRel rel)]
              (loop [j 0, empty-hit? false, min-fanout (double n), bound-pos 0]
                (if (< j arity)
                  (let [ca (nth call-args j)
                        kv (rule-arg-val ca known-row)]
                    (if (not (identical? kv unbound))
                      (let [k (if (bytes? kv) bytes-slot (canon-hash-val kv))
                            ^ArrayList b (get (aget cmaps j) k)]
                        (if (or (nil? b) (zero? (.size b)))
                          (recur arity true 0.0 (inc bound-pos))
                          (recur (inc j) false (min min-fanout (double (.size b))) (inc bound-pos))))
                      (if (rule-arg-bound? ca bound known-row)
                        (let [d (max 1 (count (aget cmaps j)))
                              fan (max 1.0 (/ (double n) (double d)))]
                          (recur (inc j) false (min min-fanout fan) (inc bound-pos)))
                        (recur (inc j) false min-fanout bound-pos))))
                  (cond
                    empty-hit? [0 0.0]
                    filter? [1 4.0]
                    (pos? bound-pos) [2 (* est-solutions min-fanout)]
                    :else [2 (* est-solutions (double n))]))))))
        (if filter?
          [1 4.0]
          (let [bound-pos (count (filter #(rule-arg-bound? % bound known-row) (:call-args clause)))]
            [2 (* est-solutions (/ (double (max 100 total-datoms)) (double (inc bound-pos))))]))))))

(defn- cost< [[t1 e1] [t2 e2]]
  (let [t1 (long t1)
        t2 (long t2)]
    (or (< t1 t2)
        (and (== t1 t2) (< (double e1) (double e2))))))

(defn- plan-order [db compiled-clauses initial-vars ^objects known-row init-est rel-for-clause]
  (let [init-est (double init-est)]
  (if (<= (count compiled-clauses) 1)
    compiled-clauses
    (let [total-datoms (long (count (get db (:set (core/index-specs :eavt)))))
          n (count compiled-clauses)]
      (loop [remaining (vec (range n))
             bound initial-vars
             est-solutions init-est
             order (transient [])]
        (if-some [head (first remaining)]
          (let [eligible (filterv (fn [idx] (every? bound (:requires (nth compiled-clauses idx)))) remaining)]
            (if (empty? eligible)
              ;; nothing eligible means a predicate's arguments are bound by no
              ;; clause: keep written order and let :query/unbound-var raise
              (let [pick head
                    c (nth compiled-clauses pick)]
                (recur (filterv #(not= % pick) remaining)
                       (into bound (:provides c))
                       est-solutions
                       (conj! order c)))
              (let [ec (count eligible)
                    first-idx (nth eligible 0)
                    first-c (nth compiled-clauses first-idx)
                    first-cost (clause-cost db total-datoms first-c bound known-row est-solutions
                                            (when rel-for-clause (rel-for-clause first-c)))
                    [pick pick-cost]
                    (loop [k 1, best-idx first-idx, best-cost first-cost]
                      (if (< k ec)
                        (let [cand-idx (nth eligible k)
                              cand-c (nth compiled-clauses cand-idx)
                              cand-cost (clause-cost db total-datoms cand-c bound known-row est-solutions
                                                     (when rel-for-clause (rel-for-clause cand-c)))]
                          (if (cost< cand-cost best-cost)
                            (recur (inc k) cand-idx cand-cost)
                            (recur (inc k) best-idx best-cost)))
                        [best-idx best-cost]))
                    pick-c (nth compiled-clauses pick)
                    [ptier pest] pick-cost
                    next-est (case (long ptier)
                               0 0.0
                               1 (* 0.5 est-solutions)
                               (max 1.0 (double pest)))]
                (recur (filterv #(not= % pick) remaining)
                       (into bound (:provides pick-c))
                       next-est
                       (conj! order pick-c)))))
          (persistent! order)))))))

;; ---- pipeline execution -------------------------------------------------------

(defn- run-matches ^ArrayList [rel-for-clause planned-clauses ^ArrayList initial-solutions]
  (let [n (count planned-clauses)]
    (loop [i 0, ^ArrayList solutions initial-solutions]
      (if (or (== i n) (.isEmpty solutions))
        solutions
        (let [c (nth planned-clauses i)
              rel (when (= :rule-call (:kind c))
                    (rel-for-clause c))
              ^ArrayList next-sols ((:exec! c) rel solutions)]
          (recur (inc i) next-sols))))))

(defn- bound-slots-in-rows [^ArrayList rows ^long n-vars]
  (let [rc (.size rows)]
    (if (zero? rc)
      #{}
      (loop [slot 0, acc (transient #{})]
        (if (< slot n-vars)
          (let [bound? (loop [r 0]
                         (if (< r rc)
                           (if (identical? (aget ^objects (.get rows r) slot) unbound)
                             (recur (inc r))
                             true)
                           false))]
            (recur (inc slot) (if bound? (conj! acc slot) acc)))
          (persistent! acc))))))

(defn- validate-clause-bindings!
  "Verify every :fn-expr clause's argument vars are statically reachable
  from initial-vars and other clauses' :provides — preserving
  :query/unbound-var even when ADR-0001 reordering short-circuits on a
  zero-row clause or an empty :in collection. Returns the final bound set."
  [compiled-clauses initial-vars]
  (loop [remaining compiled-clauses
         bound initial-vars]
    (let [eligible (filterv #(every? bound (:requires %)) remaining)]
      (if (seq eligible)
        (let [rem' (filterv #(not (every? bound (:requires %))) remaining)
              bound' (reduce (fn [b c] (into b (:provides c))) bound eligible)]
          (recur rem' bound'))
        (do
          (when-let [bad (first (filter #(= :fn-expr (:kind %)) remaining))]
            (let [u (first (filter #(and (= :var (:kind %)) (not (contains? bound (:idx %))))
                                   (:arg-specs bad)))]
              (core/err :query/unbound-var
                        "Argument not bound by an earlier clause"
                        {:var (:sym u) :clause (:clause bad)})))
          bound)))))

(defn- run-where* ^ArrayList [db rule-sols clauses var->idx n-vars ^ArrayList initial-solutions static-in-vars]
  (let [rule-keys (into #{} (keys rule-sols))
        compiled (mapv (fn [i c] (compile-clause db i c rule-keys var->idx n-vars))
                       (range (count clauses))
                       clauses)
        rc (.size initial-solutions)
        initial-vars (bound-slots-in-rows initial-solutions n-vars)
        static-bound (into initial-vars static-in-vars)
        _ (validate-clause-bindings! compiled static-bound)
        known-row (when (== 1 rc) (.get initial-solutions 0))
        init-est (double (max 1 rc))
        rel-for-clause (fn [c] (get rule-sols (:rule-key c)))
        planned (plan-order db compiled initial-vars known-row init-est rel-for-clause)]
    (run-matches rel-for-clause planned initial-solutions)))

;; ---- rule SCC stratification & semi-naive fixed point -------------------------

(defn- rule-sccs
  "Tarjan's SCC over rule keys [name arity]. Returns vector of
  {:members [...] :recursive? bool} in bottom-up topological order
  (dependencies before dependents)."
  [rule-keys deps]
  (let [state (volatile! {:index 0
                          :indices {}
                          :lowlink {}
                          :stack []
                          :on-stack #{}
                          :sccs []})
        strongconnect
        (fn strongconnect [v]
          (let [idx (:index @state)]
            (vswap! state (fn [s]
                            (-> s
                                (update :index inc)
                                (assoc-in [:indices v] idx)
                                (assoc-in [:lowlink v] idx)
                                (update :stack conj v)
                                (update :on-stack conj v))))
            (doseq [w (get deps v)]
              (let [st @state]
                (cond
                  (not (contains? (:indices st) w))
                  (do (strongconnect w)
                      (let [low-v (get-in @state [:lowlink v])
                            low-w (get-in @state [:lowlink w])]
                        (when (< low-w low-v)
                          (vswap! state assoc-in [:lowlink v] low-w))))

                  (contains? (:on-stack st) w)
                  (let [low-v (get-in @state [:lowlink v])
                        idx-w (get-in @state [:indices w])]
                    (when (< idx-w low-v)
                      (vswap! state assoc-in [:lowlink v] idx-w))))))
            (let [st @state]
              (when (== (get-in st [:lowlink v]) (get-in st [:indices v]))
                (loop [stk (:stack st), on-stk (:on-stack st), members []]
                  (let [w (peek stk)
                        stk' (pop stk)
                        on-stk' (disj on-stk w)
                        members' (conj members w)]
                    (if (= w v)
                      (let [rec? (or (> (count members') 1)
                                     (contains? (get deps v) v))]
                        (vswap! state assoc
                                :stack stk'
                                :on-stack on-stk'
                                :sccs (conj (:sccs @state) {:members members' :recursive? rec?})))
                      (recur stk' on-stk' members'))))))))]
    (doseq [rk rule-keys]
      (when-not (contains? (:indices @state) rk)
        (strongconnect rk)))
    (:sccs @state)))

(defn- compile-rule-body [db body rule-keys]
  (let [[head & clauses] body
        rname (first head)
        args (vec (rest head))
        {:keys [var->idx n-vars]} (build-var-table nil clauses nil nil args)
        head-slots (mapv (fn [a]
                           (if (var-sym? a)
                             (long (var->idx a))
                             -1))
                         args)
        compiled (mapv (fn [i c] (compile-clause db i c rule-keys var->idx n-vars))
                       (range (count clauses))
                       clauses)
        bound (validate-clause-bindings! compiled #{})]
    (dotimes [j (count args)]
      (let [s (long (nth head-slots j))]
        (when (or (neg? s) (not (contains? bound s)))
          (core/err :query/bad-rules
                    "Rule head var not bound by the body"
                    {:rule rname :var (nth args j)}))))
    {:rule-name rname
     :args args
     :head-slots head-slots
     :n-vars n-vars
     :clauses compiled
     :deps (into #{} (keep (fn [c] (when (= :rule-call (:kind c)) (:rule-key c)))) compiled)}))

(defn- read-head-slot [^objects row rname args head-slots j]
  (let [s (long (nth head-slots j))]
    (if (neg? s)
      (core/err :query/bad-rules "Rule head var not bound by the body" {:rule rname :var (nth args j)})
      (let [v (aget row (int s))]
        (if (identical? v unbound)
          (core/err :query/bad-rules "Rule head var not bound by the body" {:rule rname :var (nth args j)})
          v)))))

(defn- project-head-tuple [^objects row rname args head-slots arity]
  (case (int arity)
    0 []
    1 [(read-head-slot row rname args head-slots 0)]
    2 [(read-head-slot row rname args head-slots 0)
       (read-head-slot row rname args head-slots 1)]
    3 [(read-head-slot row rname args head-slots 0)
       (read-head-slot row rname args head-slots 1)
       (read-head-slot row rname args head-slots 2)]
    4 [(read-head-slot row rname args head-slots 0)
       (read-head-slot row rname args head-slots 1)
       (read-head-slot row rname args head-slots 2)
       (read-head-slot row rname args head-slots 3)]
    (mapv (fn [j] (read-head-slot row rname args head-slots j)) (range arity))))

(defn- eval-rule-body! [db compiled-body rel-for-clause on-tuple!]
  (let [{:keys [rule-name args head-slots n-vars clauses]} compiled-body
        arity (count args)
        planned (plan-order db clauses #{} nil 1.0 rel-for-clause)
        init-sols (doto (ArrayList. 1) (.add (make-row n-vars)))
        ^ArrayList solutions (run-matches rel-for-clause planned init-sols)
        cnt (.size solutions)]
    (dotimes [i cnt]
      (let [^objects row (.get solutions i)]
        (on-tuple! (project-head-tuple row rule-name args head-slots arity))))))

;; Semi-naive fixed point over Tarjan-stratified SCCs: non-recursive SCCs
;; execute in one pass; recursive SCCs track delta tuples per iteration and
;; substitute delta into one recursive subgoal position at a time. Bodies
;; that synthesize ever-fresh values (e.g. via function expressions) exhaust
;; the iteration fuel and raise :query/rule-overflow.
(def ^:private rule-fuel 1000)

(defn- solve-rules [db rules]
  (let [rule-keys (vec (keys rules))
        rule-key-set (set rule-keys)
        compiled (into {}
                       (map (fn [[key bodies]]
                              [key (mapv #(compile-rule-body db % rule-key-set) bodies)]))
                       rules)
        deps (into {}
                   (map (fn [[key cbodies]]
                          [key (into #{} (mapcat :deps) cbodies)]))
                   compiled)
        sccs (rule-sccs rule-keys deps)]
    (reduce
     (fn [frozen-sols {:keys [members recursive?]}]
       (if (not recursive?)
         (let [rk (first members)
               rel (make-rule-rel (long (second rk)))
               rel-fn (fn [c] (get frozen-sols (:rule-key c)))]
           (doseq [cb (get compiled rk)]
             (eval-rule-body! db cb rel-fn #(rel-add! rel %)))
           (assoc frozen-sols rk (freeze-rel! rel)))
         (let [scc-set (set members)
               sols-rels (into {} (map (fn [rk] [rk (make-rule-rel (long (second rk)))])) members)
               delta-rels (into {} (map (fn [rk] [rk (make-rule-rel (long (second rk)))])) members)
               cbodies-by-rk
               (into {}
                     (map (fn [rk]
                            [rk (mapv (fn [cb]
                                        (let [scc-pos (into []
                                                            (keep (fn [c]
                                                                    (when (and (= :rule-call (:kind c))
                                                                               (contains? scc-set (:rule-key c)))
                                                                      (:idx c))))
                                                            (:clauses cb))]
                                          (assoc cb :scc-positions scc-pos)))
                                      (get compiled rk))]))
                     members)
               base-rel-fn (fn [c] (get frozen-sols (:rule-key c)))]
           ;; Base phase: evaluate non-recursive bodies in this SCC
           (doseq [rk members
                   cb (get cbodies-by-rk rk)
                   :when (empty? (:scc-positions cb))]
             (let [s-rel (get sols-rels rk)
                   d-rel (get delta-rels rk)]
               (eval-rule-body! db cb base-rel-fn
                                (fn [tup]
                                  (when (rel-add! s-rel tup)
                                    (rel-add! d-rel tup))))))
           ;; Semi-naive iteration loop
           (loop [delta-rels delta-rels, fuel rule-fuel]
             (if (every? #(zero? (rel-count ^RuleRel %)) (vals delta-rels))
               (reduce (fn [acc rk]
                         (assoc acc rk (freeze-rel! (get sols-rels rk))))
                       frozen-sols
                       members)
               (do
                 (when (zero? fuel)
                   (core/err :query/rule-overflow
                             "Rule evaluation did not converge"
                             {:iterations rule-fuel :rules (mapv first rule-keys)}))
                 (let [next-delta-rels (into {} (map (fn [rk] [rk (make-rule-rel (long (second rk)))])) members)]
                   (doseq [rk members
                           cb (get cbodies-by-rk rk)
                           :let [scc-pos (:scc-positions cb)]
                           :when (seq scc-pos)
                           delta-pos scc-pos
                           :let [delta-rk (:rule-key (nth (:clauses cb) delta-pos))
                                 delta-rel (get delta-rels delta-rk)]
                           :when (pos? (rel-count ^RuleRel delta-rel))]
                     (let [s-rel (get sols-rels rk)
                           nd-rel (get next-delta-rels rk)
                           rel-fn (fn [c]
                                    (let [trk (:rule-key c)]
                                      (if (== (long (:idx c)) (long delta-pos))
                                        delta-rel
                                        (or (get sols-rels trk)
                                            (get frozen-sols trk)))))]
                       (eval-rule-body! db cb rel-fn
                                        (fn [tup]
                                          (when-not (rel-contains? s-rel tup)
                                            (rel-add! nd-rel tup))))))
                   (doseq [rk members
                           :let [^RuleRel nd-rel (get next-delta-rels rk)
                                 ^RuleRel s-rel (get sols-rels rk)
                                 ^ArrayList ts (.-tuples nd-rel)
                                 tc (.size ts)]]
                     (dotimes [ti tc]
                       (rel-add! s-rel (.get ts ti))))
                   (recur next-delta-rels (dec fuel)))))))))
     {}
     sccs)))

;; ---- :in bindings ----------------------------------------------------------------

(defn- unify-slot! [^objects row ^long idx v]
  (let [existing (aget row (int idx))]
    (cond
      (identical? existing unbound) (do (aset row (int idx) v) true)
      (core/value-eq existing v) true
      :else false)))

(defn- bind-input! [^ArrayList sols binding-form value var->idx n-vars]
  (cond
    (symbol? binding-form)
    (if (= binding-form '_)
      sols
      (let [idx (long (var->idx binding-form))
            cnt (.size sols)
            out (ArrayList. cnt)]
        (dotimes [i cnt]
          (let [^objects row (.get sols i)
                ^objects r (Arrays/copyOf row (int n-vars))]
            (when (unify-slot! r idx value)
              (.add out r))))
        out))

    (and (vector? binding-form) (= '... (last binding-form)))
    (let [vars (vec (butlast binding-form))]
      (when-not (= 1 (count vars))
        (core/err :query/bad-binding "Only single-var collection bindings are supported" {:binding binding-form}))
      (let [sym (first vars)]
        (when-not (or (= sym '_) (var-sym? sym))
          (core/err :query/bad-binding "Collection binding must use a variable symbol or _" {:binding binding-form}))
        (cond
          (empty? value) (ArrayList. 0)
          (= sym '_) (let [cnt (.size sols)
                           vc (count value)
                           out (ArrayList. (* cnt vc))]
                       (dotimes [i cnt]
                         (let [row (.get sols i)]
                           (dotimes [_ vc]
                             (.add out row))))
                       out)
          :else (let [idx (long (var->idx sym))
                      cnt (.size sols)
                      vc (count value)
                      out (ArrayList. (* cnt vc))]
                  (dotimes [i cnt]
                    (let [^objects row (.get sols i)]
                      (doseq [x value]
                        (let [^objects r (Arrays/copyOf row (int n-vars))]
                          (when (unify-slot! r idx x)
                            (.add out r))))))
                  out))))

    (and (vector? binding-form) (= 1 (count binding-form)) (vector? (first binding-form)))
    (let [vars (first binding-form)
          vc (count vars)
          slots (int-array (map (fn [v] (if (var-sym? v) (int (var->idx v)) -1)) vars))
          cnt (.size sols)
          out (ArrayList. (* cnt (max 1 (count value))))]
      (dotimes [i cnt]
        (let [^objects row (.get sols i)]
          (doseq [tup value]
            (let [^objects r (Arrays/copyOf row (int n-vars))
                  limit (min vc (count tup))]
              (when (loop [k 0]
                      (if (< k limit)
                        (let [s (aget slots k)]
                          (if (or (< s 0) (unify-slot! r s (nth tup k)))
                            (recur (inc k))
                            false))
                        true))
                (.add out r))))))
      out)

    (and (vector? binding-form) (every? symbol? binding-form))
    (let [vc (count binding-form)
          slots (int-array (map (fn [v] (if (var-sym? v) (int (var->idx v)) -1)) binding-form))
          limit (min vc (count value))
          cnt (.size sols)
          out (ArrayList. cnt)]
      (dotimes [i cnt]
        (let [^objects row (.get sols i)
              ^objects r (Arrays/copyOf row (int n-vars))]
          (when (loop [k 0]
                  (if (< k limit)
                    (let [s (aget slots k)]
                      (if (or (< s 0) (unify-slot! r s (nth value k)))
                        (recur (inc k))
                        false))
                    true))
            (.add out r))))
      out)

    :else (core/err :query/bad-binding "Unsupported binding form" {:binding binding-form})))

(defn- bind-inputs ^ArrayList [pairs var->idx ^long n-vars]
  (let [init (doto (ArrayList. 1) (.add (make-row n-vars)))]
    (reduce (fn [^ArrayList sols [form val]]
              (if (contains? #{'$ '%} form)
                sols
                (bind-input! sols form val var->idx n-vars)))
            init
            pairs)))

;; ---- projection -------------------------------------------------------------------

(defn- row-tuple [^objects row idxs]
  (case (count idxs)
    0 []
    1 [(slot-val row (nth idxs 0))]
    2 [(slot-val row (nth idxs 0)) (slot-val row (nth idxs 1))]
    3 [(slot-val row (nth idxs 0)) (slot-val row (nth idxs 1)) (slot-val row (nth idxs 2))]
    4 [(slot-val row (nth idxs 0)) (slot-val row (nth idxs 1))
       (slot-val row (nth idxs 2)) (slot-val row (nth idxs 3))]
    (mapv #(slot-val row %) idxs)))

(defn- val-has-bytes? [v]
  (or (bytes? v)
      (and (vector? v) (tuple-has-bytes? v))))

(defn- make-seen []
  [(volatile! (transient #{})) (ArrayList.)])

(defn- seen-eq? [a b]
  (if (and (vector? a) (vector? b))
    (tuple-eq? a b)
    (core/value-eq a b)))

(defn- seen-add! [[hash-ref ^ArrayList bts] v]
  (if (val-has-bytes? v)
    (let [cnt (.size bts)]
      (loop [i 0]
        (if (< i cnt)
          (if (seen-eq? (.get bts i) v)
            false
            (recur (inc i)))
          (do (.add bts v) true))))
    (let [s @hash-ref
          k (canon-hash-val v)]
      (if (identical? (get s k not-found) not-found)
        (do (vreset! hash-ref (conj! s k)) true)
        false))))

(defn- dedupe-by-idxs ^ArrayList [idxs ^ArrayList solutions]
  (let [cnt (.size solutions)
        out (ArrayList. cnt)
        seen (make-seen)]
    (dotimes [i cnt]
      (let [^objects row (.get solutions i)]
        (when (seen-add! seen (row-tuple row idxs))
          (.add out row))))
    out))

(defn- canon-distinct [values]
  (let [seen (make-seen)]
    (into [] (filter #(seen-add! seen %)) values)))

(defn- mean-of [values]
  (/ (double (reduce + 0 values)) (count values)))

(defn- variance-of [values]
  (let [mean (mean-of values)]
    (/ (double (reduce + (map (fn [v] (let [d (- v mean)] (* d d))) values)))
       (count values))))

(defn- extreme [cmp values]
  (reduce (fn [a b] (if (cmp a b) a b)) values))

(defn- agg-apply [{:keys [agg-fn n]} values]
  (case agg-fn
    count (count values)
    count-distinct (count (canon-distinct values))
    sum (if (every? integer? values)
          (reduce + 0 values)
          (double (reduce + 0 values)))
    min (cond
          (empty? values) (if n [] nil)
          n (vec (take n (sort values)))
          :else (extreme #(neg? (compare %1 %2)) values))
    max (cond
          (empty? values) (if n [] nil)
          n (vec (take n (reverse (sort values))))
          :else (extreme #(pos? (compare %1 %2)) values))
    avg (when (seq values) (mean-of values))
    median (when (seq values)
             (let [vs (sort values) c (count vs)]
               (if (odd? c)
                 (nth vs (quot c 2))
                 (/ (double (+ (nth vs (dec (quot c 2))) (nth vs (quot c 2)))) 2))))
    variance (when (seq values) (variance-of values))
    std-dev (when (seq values) (Math/sqrt (variance-of values)))
    rand (vec (take n (shuffle (canon-distinct values))))
    sample (vec (take n (shuffle values)))))

(defn- dedupe-on-idxs ^ArrayList [idx-seqs ^ArrayList solutions]
  (dedupe-by-idxs (vec (distinct (apply concat idx-seqs))) solutions))

(defn- project-aggregate [els ^ArrayList solutions with-idxs var->idx]
  (let [group-idxs (mapv var->idx (filter symbol? els))
        agg-els (mapv (fn [el] (assoc el :idx (long (var->idx (:var el)))))
                      (filter map? els))
        agg-idxs (mapv :idx agg-els)
        deduped (dedupe-on-idxs [group-idxs agg-idxs with-idxs] solutions)
        dc (.size deduped)
        bytes-groups (ArrayList.)
        groups (loop [i 0, gm (transient {}), order (transient [])]
                 (if (< i dc)
                   (let [^objects row (.get deduped i)
                         gk (row-tuple row group-idxs)]
                     (if (val-has-bytes? gk)
                       (let [bc (.size bytes-groups)
                             pair (loop [j 0]
                                    (when (< j bc)
                                      (let [p (.get bytes-groups j)]
                                        (if (tuple-eq? (nth p 0) gk)
                                          p
                                          (recur (inc j))))))]
                         (if pair
                           (do (.add ^ArrayList (nth pair 1) row)
                               (recur (inc i) gm order))
                           (let [g (doto (ArrayList. 4) (.add row))
                                 p [gk g]]
                             (.add bytes-groups p)
                             (recur (inc i) gm (conj! order p)))))
                       (let [ck (canon-hash-val gk)
                             pair (get gm ck)]
                         (if pair
                           (do (.add ^ArrayList (nth pair 1) row)
                               (recur (inc i) gm order))
                           (let [g (doto (ArrayList. 4) (.add row))
                                 p [gk g]]
                             (recur (inc i) (assoc! gm ck p) (conj! order p)))))))
                   (persistent! order)))]
    (let [group-pos (into {} (map-indexed (fn [pos sym] [sym pos]) (filter symbol? els)))
          resolved-els (mapv (fn [el]
                               (if (symbol? el)
                                 {:kind :group :pos (group-pos el)}
                                 (assoc el :kind :agg :idx (long (var->idx (:var el))))))
                             els)]
      (mapv (fn [[group-values ^ArrayList group-rows]]
              (let [gc (.size group-rows)]
                (mapv (fn [el]
                        (case (:kind el)
                          :group (nth group-values (:pos el))
                          :agg (let [v-idx (long (:idx el))
                                     vals-vec (loop [j 0, vs (transient [])]
                                                (if (< j gc)
                                                  (let [v (aget ^objects (.get group-rows j) (int v-idx))]
                                                    (if (or (nil? v) (identical? v unbound))
                                                      (recur (inc j) vs)
                                                      (recur (inc j) (conj! vs v))))
                                                  (persistent! vs)))]
                                 (agg-apply el vals-vec))))
                      resolved-els)))
            groups))))

(defn- project-pull [db els ^ArrayList solutions with-idxs var->idx]
  (let [plain-idxs (mapv var->idx (filter symbol? els))
        pull-idxs (mapv (comp var->idx :pull) (filter map? els))
        deduped (dedupe-on-idxs [plain-idxs pull-idxs with-idxs] solutions)
        dc (.size deduped)
        resolved-els (mapv (fn [el]
                             (if (symbol? el)
                               {:kind :var :idx (long (var->idx el))}
                               {:kind :pull :idx (long (var->idx (:pull el))) :pattern (:pattern el)}))
                           els)]
    (loop [i 0, out (transient [])]
      (if (< i dc)
        (let [^objects row (.get deduped i)
              tup (mapv (fn [el]
                          (case (:kind el)
                            :var (slot-val row (:idx el))
                            :pull (pull/pull db (:pattern el) (slot-val row (:idx el)))))
                        resolved-els)]
          (recur (inc i) (conj! out tup)))
        (persistent! out)))))

(defn- project [db spec ^ArrayList solutions with-vars var->idx]
  (let [with-idxs (mapv var->idx (filter var-sym? with-vars))]
    (cond
      (= :pull (:type spec))
      (project-pull db (:els spec) solutions with-idxs var->idx)

      (= :aggregate (:type spec))
      (project-aggregate (:els spec) solutions with-idxs var->idx)

      :else
      (let [find-idxs (case (:type spec)
                        :relation (mapv var->idx (:vars spec))
                        :string [(long (var->idx (second (:expr spec))))]
                        [(long (var->idx (:var spec)))])
            ^ArrayList sols (if (seq with-idxs)
                              (dedupe-by-idxs (into find-idxs with-idxs) solutions)
                              solutions)
            cnt (.size sols)]
        (case (:type spec)
          :relation
          (if (seq with-idxs)
            (loop [i 0, out (transient [])]
              (if (< i cnt)
                (recur (inc i) (conj! out (row-tuple (.get sols i) find-idxs)))
                (persistent! out)))
            (let [seen (make-seen)]
              (loop [i 0, out (transient [])]
                (if (< i cnt)
                  (let [tup (row-tuple (.get sols i) find-idxs)]
                    (if (seen-add! seen tup)
                      (recur (inc i) (conj! out tup))
                      (recur (inc i) out)))
                  (persistent! out)))))

          :coll
          (let [v-idx (long (nth find-idxs 0))]
            (if (seq with-idxs)
              (loop [i 0, out (transient [])]
                (if (< i cnt)
                  (recur (inc i) (conj! out (slot-val (.get sols i) v-idx)))
                  (persistent! out)))
              (let [seen (make-seen)]
                (loop [i 0, out (transient [])]
                  (if (< i cnt)
                    (let [v (slot-val (.get sols i) v-idx)]
                      (if (seen-add! seen v)
                        (recur (inc i) (conj! out v))
                        (recur (inc i) out)))
                    (persistent! out))))))

          :scalar
          (when (pos? cnt)
            (slot-val (.get sols 0) (long (nth find-idxs 0))))

          :string
          (let [v-idx (long (nth find-idxs 0))]
            (str/join " "
                      (if (seq with-idxs)
                        (loop [i 0, out (transient [])]
                          (if (< i cnt)
                            (recur (inc i) (conj! out (slot-val (.get sols i) v-idx)))
                            (persistent! out)))
                        (let [seen (make-seen)]
                          (loop [i 0, out (transient [])]
                            (if (< i cnt)
                              (let [v (slot-val (.get sols i) v-idx)]
                                (if (seen-add! seen v)
                                  (recur (inc i) (conj! out v))
                                  (recur (inc i) out)))
                              (persistent! out))))))))))))

;; ---- entry point --------------------------------------------------------------------

(defn q
  "Run a Datalog query. `query` is a data-form vector/map or an EDN string;
  `inputs` supply the :in bindings in order — the database bound to $ and,
  when the :in clause names %, a sequence of rules."
  [query inputs]
  (let [{:keys [find in with where]} (parse-query query)
        _ (when (empty? find) (core/err :query/bad-query "Query needs :find" {}))
        _ (when (empty? where) (core/err :query/bad-query "Query needs :where" {}))
        spec (parse-find find)
        in (vec (or (not-empty in) ['$]))
        _ (when-not (= (count in) (count inputs))
            (core/err :query/arity
                 "Number of inputs does not match :in" {:expected (count in) :given (count inputs)}))
        pairs (map vector in inputs)
        db (or (some (fn [[f v]] (when (= f '$) v)) pairs)
               (core/err :query/no-db "Query requires a database bound to $" {}))
        _ (when-not (map? db)
            (core/err :query/no-db "$ must be a db value" {}))
        rules (when-let [rs (some (fn [[f v]] (when (= f '%) v)) pairs)]
                (parse-rules rs))
        rule-sols (if (seq rules) (solve-rules db rules) {})
        {:keys [var->idx n-vars]} (build-var-table in where spec with nil)
        static-in-vars (into #{}
                             (map var->idx)
                             (keys (:var->idx (collect-in-vars {:var->idx {} :n-vars 0} in))))
        initial-solutions (bind-inputs pairs var->idx n-vars)
        solutions (run-where* db rule-sols where var->idx n-vars initial-solutions static-in-vars)]
    (project db spec solutions (vec with) var->idx)))
