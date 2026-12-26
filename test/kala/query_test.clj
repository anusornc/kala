(ns kala.query-test
  "Behavioral seam: Datalog queries — pattern clauses, joins incl. reverse
  refs, :in bindings (scalar/tuple/collection/relation/db), find specs,
  EDN string and data forms."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kala.api :as api]
            [kala.core :as core]
            [kala.test-util :as test-util :refer [assert-error define! fresh-conn]]))

(defn load-fixture! []
  (let [conn (fresh-conn)]
    (define! conn "n" :person/name :db.type/string)
    (define! conn "a" :person/age :db.type/long)
    (define! conn "e" :person/email :db.type/string {:unique :db.unique/identity})
    (define! conn "f" :person/friend :db.type/ref)
    (define! conn "on" :order/number :db.type/long)
    (define! conn "oo" :order/owner :db.type/ref)
    (api/transact conn
                  [[:db/add "alice" :person/name "Alice"]
                   [:db/add "alice" :person/age 30]
                   [:db/add "alice" :person/email "a@x.io"]
                   [:db/add "bob" :person/name "Bob"]
                   [:db/add "bob" :person/age 25]
                   [:db/add "bob" :person/email "b@x.io"]
                   [:db/add "carol" :person/name "Carol"]
                   [:db/add "carol" :person/age 30]
                   [:db/add "carol" :person/email "c@x.io"]
                   [:db/add "alice" :person/friend "bob"]
                   [:db/add "o1" :order/number 1]
                   [:db/add "o1" :order/owner "alice"]
                   [:db/add "o2" :order/number 2]
                   [:db/add "o2" :order/owner "bob"]])
    conn))

(defn q-one [conn query & inputs]
  (apply api/q query (api/db conn) inputs))

(deftest basic-pattern-relation
  (let [conn (load-fixture!)]
    (is (= #{"Alice" "Bob" "Carol"}
           (set (map first (q-one conn '[:find ?n :where [_ :person/name ?n]])))))))

(deftest entity-reference-in-pattern-e-slot
  ;; #34: a keyword constant in a forward pattern's :e slot is the same
  ;; entity reference form datoms/pull/entity take
  (let [conn (load-fixture!)]
    (api/transact conn [[:db/add "ai" :db/ident :t/alice]
                        [:db/add "ai" :person/name "Alice Ident"]])
    (let [db (api/db conn)]
      (testing "a keyword entity ref resolves"
        (is (= #{["Alice Ident"]}
               (set (api/q '[:find ?n :where [:t/alice :person/name ?n]] db)))))
      (testing "an unresolvable one raises :query/unknown-ident — the :v slot's rule"
        (try (api/q '[:find ?n :where [:t/typo :person/name ?n]] db)
             (is false "expected ex-info")
             (catch clojure.lang.ExceptionInfo e
               (is (= :query/unknown-ident (:kala/error (ex-data e))))
               (is (= [:ident] (sort (disj (into #{} (keys (ex-data e))) :kala/error)))))))
      (testing "a keyword bound through :in stays a value, not a reference form — parity with the references, which do not resolve query arguments either"
        (is (= [] (api/q '[:find ?n :in $ ?e :where [?e :person/name ?n]] db :t/alice)))))))

(deftest joins-across-ref-attributes
  (let [conn (load-fixture!)]
    (testing "two-hop join through a ref"
      (is (= ["Bob"]
             (mapv first (q-one conn '[:find ?fn
                                       :in $ ?name
                                       :where [?p :person/name ?name]
                                              [?p :person/friend ?f]
                                              [?f :person/name ?fn]]
                                "Alice")))))
    (testing "join in both directions of the same attribute"
      (is (= #{"Alice"}
             (set (map first (q-one conn '[:find ?fn
                                           :in $ ?name
                                           :where [?p :person/name ?name]
                                                  [?f :person/friend ?p]
                                                  [?f :person/name ?fn]]
                                    "Bob"))))))))

(deftest reverse-ref-syntax
  (let [conn (load-fixture!)]
    (testing ":person/_friend finds who references the entity"
      (is (= #{"Alice"}
             (set (map first (q-one conn '[:find ?who
                                           :in $ ?name
                                           :where [?p :person/name ?name]
                                                  [?p :person/_friend ?who2]
                                                  [?who2 :person/name ?who]]
                                    "Bob"))))))))

(deftest constants-constrain-patterns
  (let [conn (load-fixture!)]
    (is (= #{"Alice" "Carol"}
           (set (map first (q-one conn '[:find ?n :where [?p :person/age 30]
                                                    [?p :person/name ?n]])))))))

(deftest ground-clause-constrains-solutions
  (let [conn (load-fixture!)
        {:keys [tempids]} (api/transact conn [[:db/add "dave" :person/name "Dave"]
                                              [:db/add "dave" :person/age 40]])
        dave (get tempids "dave")]
    ;; the ground clause pins dave's name; only matching solutions survive
    (is (= [40] (mapv first (q-one conn '[:find ?a
                                          :in $ ?p
                                          :where [?p :person/name "Dave"]
                                                 [?p :person/age ?a]]
                                   dave))))
    (is (empty? (q-one conn '[:find ?a
                              :in $ ?p
                              :where [?p :person/name "Nobody"]
                                     [?p :person/age ?a]]
                       dave)))))

(deftest avet-style-value-lookup
  (let [conn (load-fixture!)]
    (is (= 1 (count (q-one conn '[:find ?p :where [?p :person/email "b@x.io"]]))))))

(deftest scalar-tuple-collection-and-relation-inputs
  (let [conn (load-fixture!)]
    (testing "tuple binding"
      (is (= ["Alice"]
             (mapv first (q-one conn '[:find ?name
                                       :in $ [?name ?age]
                                       :where [?p :person/name ?name]
                                              [?p :person/age ?age]]
                                ["Alice" 30])))))
    (testing "collection binding"
      (is (= #{"Alice" "Bob"}
             (set (map first (q-one conn '[:find ?name
                                           :in $ [?name ...]
                                           :where [?p :person/name ?name]]
                                    ["Alice" "Bob"]))))))
    (testing "relation binding"
      (is (= #{"Alice" "Carol"}
             (set (map first (q-one conn '[:find ?name
                                           :in $ [[?name ?age]]
                                           :where [?p :person/name ?name]
                                                  [?p :person/age ?age]]
                                    [["Alice" 30] ["Carol" 30]]))))))))

;; ADR-0001: clauses execute in analyzed order; the result set is the
;; contract, row order is unspecified.
(deftest clauses-run-in-analyzed-order
  (let [conn (load-fixture!)]
    (testing "a function expression may consume a variable bound by a later-written clause"
      (is (= #{["Alice" 31] ["Bob" 26] ["Carol" 31]}
             (set (q-one conn '[:find ?n ?d
                                :where [(inc ?a) ?d]
                                       [?p :person/age ?a]
                                       [?p :person/name ?n]])))))
    (testing "an argument bound by no clause still raises :query/unbound-var"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Argument not bound"
                            (q-one conn '[:find ?n :where [(> ?a 3)] [_ :person/name ?n]]))))
    (testing "written order does not change the result set"
      (is (= (set (q-one conn '[:find ?fn :where [?p :person/name "Alice"]
                                               [?p :person/friend ?f]
                                               [?f :person/name ?fn]]))
             (set (q-one conn '[:find ?fn :where [?f :person/name ?fn]
                                                [?p :person/friend ?f]
                                                [?p :person/name "Alice"]]))))
      (is (= (set (q-one conn '[:find ?n :where [?p :person/age 30]
                                                [?p :person/name ?n]]))
             (set (q-one conn '[:find ?n :where [?p :person/name ?n]
                                                [?p :person/age 30]])))))
    (testing "reverse-attribute patterns reorder"
      (is (= (set (q-one conn '[:find ?who :where [?p :person/name "Bob"]
                                                  [?p :person/_friend ?who]]))
             (set (q-one conn '[:find ?who :where [?p :person/_friend ?who]
                                                  [?p :person/name "Bob"]])))))
    (testing "aggregates with :with reorder"
      (is (= (q-one conn '[:find (sum ?age) :with ?p :where [?p :person/age ?age]
                                                            [?p :person/email ?e]])
             (q-one conn '[:find (sum ?age) :with ?p :where [?p :person/email ?e]
                                                            [?p :person/age ?age]]))))
    (testing "a leading predicate over an :in-bound variable"
      (is (= #{["Alice"] ["Carol"]}
             (set (q-one conn '[:find ?n :in $ ?age :where [(< 0 ?age)]
                                                              [?p :person/age ?age]
                                                              [?p :person/name ?n]]
                         30))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No rule defined"
                            (q-one conn '[:find ?x :in $ % :where [?p :person/age 30] (missing ?x)]
                                   '[[(other ?x) [_ :person/age ?x]]]))))))

(deftest lexical-builtins-recall
  ;; includes?/starts-with?/ends-with?: the lexical-recall slice of the
  ;; data-only allowlist — regex stays out (agent-written patterns would
  ;; be a ReDoS surface on the transactor)
  (let [conn (load-fixture!)]
    (testing "includes? matches a fragment"
      (is (= #{"Alice"}
             (set (map first (q-one conn '[:find ?n :where [?p :person/name ?n]
                                                      [(includes? ?n "li")]]))))))
    (testing "starts-with? and ends-with? anchor the two ends"
      (is (= #{"Bob"}
             (set (map first (q-one conn '[:find ?n :where [?p :person/name ?n]
                                                      [(starts-with? ?n "B")]])))))
      (is (= #{"Alice"}
             (set (map first (q-one conn '[:find ?n :where [?p :person/name ?n]
                                                      [(ends-with? ?n "ce")]]))))))
    (testing "composed with lower-case for case-insensitive recall"
      (is (= #{"Alice" "Carol"}
             (set (map first (q-one conn '[:find ?n :where [?p :person/name ?n]
                                                      [(lower-case ?n) ?lc]
                                                      [(includes? ?lc "a")]]))))))))

(deftest find-specs-shape-the-result
  (let [conn (load-fixture!)
        names-relation (q-one conn '[:find ?n :where [_ :person/name ?n]])]
    (testing "collection spec"
      (is (sequential? (q-one conn '[:find [?n ...] :where [_ :person/name ?n]])))
      (is (= 3 (count (q-one conn '[:find [?n ...] :where [_ :person/name ?n]])))))
    (testing "scalar spec"
      (is (string? (q-one conn '[:find [?n] :where [_ :person/name ?n]])))
      (is (nil? (q-one conn '[:find [?n] :where [_ :person/name "Nobody"]]))))
    (testing "string spec joins with spaces"
      (is (string? (q-one conn '[:find [(str ?n)] :where [_ :person/name ?n]])))
      (is (= 3 (count (str/split
                        (q-one conn '[:find [(str ?n)] :where [_ :person/name ?n]])
                        #" ")))))
    (testing "relation spec is the default"
      (is (= 1 (count (first names-relation)))))))

(deftest with-clause-includes-but-does-not-project
  (let [conn (load-fixture!)]
    (is (= #{25 30}
           (set (q-one conn '[:find [?age ...] :with ?p
                              :where [?p :person/age ?age]]))))))

(deftest with-clause-affects-cardinality
  (let [conn (load-fixture!)]
    (api/transact conn [[:db/add "sam1" :person/name "Sam"]
                        [:db/add "sam2" :person/name "Sam"]])
    (testing "without :with, duplicate find values collapse"
      (is (= 4 (count (q-one conn '[:find ?name
                                    :where [?p :person/name ?name]])))))
    (testing "with :with, dedupe happens on find+with, then with columns drop"
      (is (= 5 (count (q-one conn '[:find ?name :with ?p
                                    :where [?p :person/name ?name]])))))
    (testing "collection spec keeps duplicates across distinct with-values"
      (let [names (q-one conn '[:find [?name ...] :with ?p
                                :where [?p :person/name ?name]])]
        (is (= 5 (count names)))
        (is (= 2 (count (filter #{"Sam"} names))))))))

(deftest edn-string-queries-match-data-form
  (let [conn (load-fixture!)
        via-data (q-one conn '[:find ?n :where [_ :person/name ?n]])
        via-string (q-one conn "[:find ?n :where [_ :person/name ?n]]")]
    (is (= via-data via-string))))

(deftest identical-results-when-rerun
  (let [conn (load-fixture!)
        q '[:find ?n ?a :where [?p :person/name ?n] [?p :person/age ?a]]]
    (is (= (q-one conn q) (q-one conn q)))))

(deftest structured-query-errors
  (let [conn (load-fixture!)]
    (testing "unknown attribute in pattern"
      (try (q-one conn '[:find ?e :where [?e :person/nope ?x]])
           (is false "expected ex-info")
           (catch clojure.lang.ExceptionInfo e
             (is (= :query/unknown-attribute (:kala/error (ex-data e)))))))
    (testing "wrong number of inputs for :in"
      (try (q-one conn '[:find ?n :in $ ?name :where [?p :person/name ?name]])
           (is false "expected ex-info")
           (catch clojure.lang.ExceptionInfo e
             (is (= :query/arity (:kala/error (ex-data e)))))))))

(deftest unknown-ident-as-constant-still-errors-in-query
  (let [conn (load-fixture!)]
    (try (q-one conn '[:find ?x :where [?p :person/friend :no/such]])
         (is false "expected ex-info")
         (catch clojure.lang.ExceptionInfo e
           (is (= :query/unknown-ident (:kala/error (ex-data e))))))))

;; ---- M3 (A4.4) selectivity planning & dense-slot edge cases -----------------

(deftest skewed-cardinality-join-plans-selective-first
  (let [conn (fresh-conn)]
    (define! conn "n" :person/name :db.type/string)
    (define! conn "a" :person/age :db.type/long)
    (define! conn "v" :person/vip :db.type/boolean)
    (define! conn "nk" :person/nick :db.type/string)
    (api/transact conn
                  (into [[:db/add "e0" :person/vip true]
                         [:db/add "e1999" :person/vip true]]
                        (mapcat (fn [i]
                                  [[:db/add (str "e" i) :person/name (str "Person " i)]
                                   [:db/add (str "e" i) :person/age (mod i 80)]])
                                (range 2000))))
    (let [expected #{["Person 0"] ["Person 1999"]}]
      (is (= expected
             (set (q-one conn '[:find ?n :where [?p :person/name ?n] [?p :person/vip ?v]]))))
      (is (= expected
             (set (q-one conn '[:find ?n :where [?p :person/vip ?v] [?p :person/name ?n]]))))
      (is (= #{["Person 0" 0] ["Person 1999" 79]}
             (set (q-one conn '[:find ?n ?a
                                :where [?p :person/name ?n]
                                       [?p :person/age ?a]
                                       [?p :person/vip true]]))))
      (is (= []
             (q-one conn '[:find ?n :where [?p :person/name ?n] [?p :person/nick ?nk]])))
      (is (= []
             (q-one conn '[:find ?n :in $ ?age
                           :where [?p :person/name ?n] [?p :person/age ?age]]
                    999)))
      (is (= 25
             (count (q-one conn '[:find ?n :in $ ?age
                                  :where [?p :person/name ?n] [?p :person/age ?age]]
                           30)))))
    (when (= :peer test-util/*access-mode*)
      (let [calls (atom 0)
            orig-entity-datoms core/entity-datoms]
        (with-redefs [core/entity-datoms (fn [db a e]
                                           (swap! calls inc)
                                           (orig-entity-datoms db a e))]
          (let [res (q-one conn '[:find ?n :where [?p :person/name ?n] [?p :person/vip ?v]])]
            (is (= #{["Person 0"] ["Person 1999"]} (set res)))
            (is (<= @calls 4)))
          (reset! calls 0)
          (is (= [] (q-one conn '[:find ?n :in $ ?age
                                  :where [?p :person/name ?n] [?p :person/age ?age]]
                           999)))
          (is (zero? @calls)))
        (let [db (api/db conn)
              t0 (System/nanoTime)]
          (dotimes [_ 50]
            (api/q '[:find ?n :where [?p :person/name ?n] [?p :person/vip ?v]] db))
          (let [elapsed-ms (/ (- (System/nanoTime) t0) 1e6)]
            (is (< elapsed-ms 500.0) (str "broad-first 50 runs took " elapsed-ms " ms"))))))))

(deftest multi-clause-and-self-joins
  (let [conn (load-fixture!)
        alice-id (ffirst (q-one conn '[:find ?p :where [?p :person/name "Alice"]]))
        bob-id (ffirst (q-one conn '[:find ?p :where [?p :person/name "Bob"]]))
        carol-id (ffirst (q-one conn '[:find ?p :where [?p :person/name "Carol"]]))]
    (api/transact conn [[:db/add bob-id :person/friend carol-id]
                        [:db/add "self" :person/name "Self"]
                        [:db/add "self" :person/age 40]
                        [:db/add "self" :person/friend "self"]
                        [:db/add carol-id :person/friend alice-id]])
    (testing "3-hop chain join in forward and reverse clause orders"
      (let [q-fwd '[:find ?cn :where [?a :person/name "Alice"]
                                     [?a :person/friend ?b]
                                     [?b :person/friend ?c]
                                     [?c :person/name ?cn]]
            q-rev '[:find ?cn :where [?c :person/name ?cn]
                                     [?b :person/friend ?c]
                                     [?a :person/friend ?b]
                                     [?a :person/name "Alice"]]]
        (is (= #{["Carol"]} (set (q-one conn q-fwd))))
        (is (= #{["Carol"]} (set (q-one conn q-rev))))))
    (testing "self-join [?x :person/friend ?x] unbound and pre-bound"
      (is (= #{["Self"]}
             (set (q-one conn '[:find ?n :where [?x :person/friend ?x] [?x :person/name ?n]]))))
      (is (= #{["Self"]}
             (set (q-one conn '[:find ?n :where [?x :person/name ?n] [?x :person/friend ?x]]))))
      (is (= #{["Self"]}
             (set (q-one conn '[:find ?n :where [?x :person/name "Self"]
                                                [?x :person/friend ?x]
                                                [?x :person/name ?n]])))))
    (testing "multi-clause unification across two bound variables"
      (is (= #{["Carol" "Alice"] ["Self" "Self"]}
             (set (q-one conn '[:find ?n1 ?n2
                                :where [?p :person/friend ?f]
                                       [?p :person/age ?a]
                                       [?f :person/age ?a]
                                       [?p :person/name ?n1]
                                       [?f :person/name ?n2]])))))
    (testing "empty intermediate short-circuit"
      (is (= [] (q-one conn '[:find ?a :where [?p :person/name "Nobody"] [?p :person/age ?a]]))))))

(deftest wildcards-and-two-element-patterns
  (let [conn (load-fixture!)
        alice-id (ffirst (q-one conn '[:find ?p :where [?p :person/name "Alice"]]))]
    (define! conn "flag" :person/flag :db.type/boolean)
    (define! conn "score" :person/score :db.type/long)
    (api/transact conn [[:db/add alice-id :person/flag false]
                        [:db/add alice-id :person/score 0]])
    (testing "2-element pattern"
      (is (= 3 (count (q-one conn '[:find ?p :where [?p :person/name]])))))
    (testing "wildcard attribute _ with bound :e and constant :v"
      (is (= #{["Alice"]}
             (set (q-one conn '[:find ?n :where [?p :person/name ?n] [?p _ 30] [?p :person/name "Alice"]])))))
    (testing "wildcard attribute _ with unbound :e and constant :v"
      (is (= 1 (count (q-one conn '[:find ?p :where [?p _ "Alice"]])))))
    (testing "all-wildcard pattern"
      (is (= #{["ok"]}
             (set (q-one conn '[:find ?x :in $ ?x :where [_ _ _]] "ok"))))
      (is (= #{["ok"]}
             (set (q-one conn '[:find ?x :in $ ?x :where [_ :person/age _]] "ok")))))
    (testing "false and 0 constants are not confused with nil or unbound"
      (is (= #{["Alice"]}
             (set (q-one conn '[:find ?n :where [?p :person/flag false] [?p :person/name ?n]]))))
      (is (= #{["Alice"]}
             (set (q-one conn '[:find ?n :where [?p :person/score 0] [?p :person/name ?n]])))))))

(deftest with-and-in-binding-edge-cases
  (let [conn (load-fixture!)
        alice-id (ffirst (q-one conn '[:find ?p :where [?p :person/name "Alice"]]))
        carol-id (ffirst (q-one conn '[:find ?p :where [?p :person/name "Carol"]]))]
    (define! conn "l" :person/like :db.type/string {:cardinality :db.cardinality/many})
    (api/transact conn [[:db/add alice-id :person/like "chess"]
                        [:db/add alice-id :person/like "go"]
                        [:db/add carol-id :person/like "chess"]])
    (testing ":with multiple vars"
      (is (= [30 30 30]
             (q-one conn '[:find [?age ...] :with ?p ?like
                           :where [?p :person/age ?age] [?p :person/like ?like]]))))
    (testing ":in combining scalar, collection, and relation"
      (is (= #{["Alice" "vip" 30]}
             (set (q-one conn '[:find ?name ?tag ?age
                                :in $ ?min-age [?name ...] [[?tag ?limit]]
                                :where [?p :person/name ?name]
                                       [?p :person/age ?age]
                                       [(>= ?age ?min-age)]
                                       [(<= ?age ?limit)]]
                         28 ["Alice" "Bob"] [["vip" 30]])))))
    (testing "empty collection and empty relation in :in"
      (is (= [] (q-one conn '[:find ?n :in $ [?n ...] :where [_ :person/name ?n]] [])))
      (is (= [] (q-one conn '[:find ?n :in $ [[?n ?a]] :where [?p :person/name ?n] [?p :person/age ?a]] []))))
    (testing ":in variable projected directly without appearing in :where"
      (is (= #{["tag"]}
             (set (q-one conn '[:find ?x :in $ ?x :where [_ :person/name "Alice"]] "tag")))))
    (testing ":in bound nil is distinct from unbound and integer equiv works"
      (is (= [[nil]]
             (vec (q-one conn '[:find ?x :in $ ?x :where [_ :person/name "Alice"]] nil))))
      (is (= #{["Alice"] ["Carol"]}
             (set (q-one conn '[:find ?n :in $ ?age :where [?p :person/age ?age] [?p :person/name ?n]]
                         (int 30))))))))

(deftest fn-expr-chaining-unification-and-errors
  (let [conn (load-fixture!)]
    (testing "chained fn-exprs written out of dependency order"
      (is (= #{["Alice" 62] ["Bob" 52] ["Carol" 62]}
             (set (q-one conn '[:find ?n ?c
                                :where [(* ?b 2) ?c]
                                       [(+ ?a 1) ?b]
                                       [?p :person/age ?a]
                                       [?p :person/name ?n]])))))
    (testing "fn-expr unifying with already-bound variable"
      (is (= #{["Alice"] ["Carol"]}
             (set (q-one conn '[:find ?n
                                :where [?p :person/name ?n]
                                       [?p :person/age ?a]
                                       [(+ 20 10) ?a]])))))
    (testing "fn-expr with _ result slot"
      (is (= #{["Alice"] ["Bob"] ["Carol"]}
             (set (q-one conn '[:find ?n :where [?p :person/name ?n] [?p :person/age ?a] [(+ ?a 1) _]])))))
    (testing ":query/unbound-var variants"
      (assert-error :query/unbound-var
                    (q-one conn '[:find ?n :where [?p :person/name ?n] [(< ?missing 10)]]))
      (assert-error :query/unbound-var
                    (q-one conn '[:find ?y :where [?p :person/name _] [(+ ?missing 1) ?y]]))
      (assert-error :query/unbound-var
                    (q-one conn '[:find ?a :where [(inc ?a) ?b] [(inc ?b) ?a]])))
    (testing ":query/bad-binding variants"
      (assert-error :query/bad-binding
                    (q-one conn '[:find ?y :where [?p :person/name _] [(+ _ 1) ?y]]))
      (assert-error :query/bad-binding
                    (q-one conn '[:find ?n :where [?p :person/name ?n] [(+ 1 2) 3]])))
    (testing "projected rows are persistent vectors, never Object[]"
      (let [rows (q-one conn '[:find ?n ?a :where [?p :person/name ?n] [?p :person/age ?a]])]
        (is (every? vector? rows))))))

(deftest attribute-slot-rejects-variables-and-non-keywords
  (let [conn (load-fixture!)]
    (testing "A4.2 variable in attribute slot stays :query/bad-attribute"
      (try (q-one conn '[:find ?a ?v :where [?e ?a ?v]])
           (is false "expected ex-info")
           (catch clojure.lang.ExceptionInfo e
             (is (= :query/bad-attribute (:kala/error (ex-data e))))
             (is (= '?a (:attribute (ex-data e)))))))
    (testing "non-keyword attribute stays :query/bad-attribute"
      (try (q-one conn '[:find ?x :where [?x 5 ?v]])
           (is false "expected ex-info")
           (catch clojure.lang.ExceptionInfo e
             (is (= :query/bad-attribute (:kala/error (ex-data e))))
             (is (= 5 (:attribute (ex-data e)))))))))

(deftest projection-and-with-dedupe-canonicalize-float-double-and-neg-zero
  (let [conn (load-fixture!)
        db (api/db conn)
        floats (mapv float (range 1 13))]
    (testing "relation projection collapses (float i) and (double 1.0) while keeping original Float"
      (let [rows (api/q '[:find ?v
                          :in $ [?v ...]
                          :where [_ :person/name "Alice"]]
                        db (into floats [1.0 (float -0.0) -0.0 0.0]))]
        (is (= 13 (count rows)))
        (is (instance? Float (first (some #(when (== 2.0 (first %)) %) rows))))))
    (testing ":with dedupe-by-idxs collapses equivalent Float/Double and -0.0/+0.0 rows"
      (let [rows (api/q '[:find ?v :with ?n
                          :in $ [[?v ?n]]
                          :where [_ :person/name "Alice"]]
                        db (into (mapv (fn [f] [f "k"]) floats)
                                 [[1.0 "k"] [-0.0 "z"] [0.0 "z"]]))]
        (is (= 13 (count rows)))))))

(deftest float-and-double-value-lookup-across-hash-threshold
  (let [conn (fresh-conn)]
    (define! conn "in" :item/name :db.type/string)
    (define! conn "if" :item/fscore :db.type/float)
    (define! conn "id" :item/dscore :db.type/double)
    (define! conn "im" :item/mscore :db.type/float {:cardinality :db.cardinality/many})
    (define! conn "ie" :item/empty-float :db.type/float)
    (let [base-tx (into [[:db/add "zneg" :item/name "zneg"]
                         [:db/add "zneg" :item/fscore (float -0.0)]
                         [:db/add "zneg" :item/dscore -0.0]
                         [:db/add "nonex" :item/name "nonex"]
                         [:db/add "nonex" :item/fscore (float 0.1)]
                         [:db/add "nonex" :item/dscore 0.1]]
                        (mapcat (fn [i]
                                  [[:db/add (str "i" i) :item/name (str "name-" i)]
                                   [:db/add (str "i" i) :item/fscore (float i)]
                                   [:db/add (str "i" i) :item/dscore (double i)]
                                   [:db/add (str "i" i) :item/mscore (float i)]
                                   [:db/add (str "i" i) :item/mscore (float (+ i 100))]])
                                (range 1 13)))
          rep (api/transact conn base-tx)
          i1 (get-in rep [:tempids "i1"])
          zneg (get-in rep [:tempids "zneg"])
          nonex (get-in rep [:tempids "nonex"])
          db (api/db conn)]
      (testing ":db.type/float (>8 distinct values) matches Double constant in single and multi-clause queries"
        (is (= [[i1]] (api/q '[:find ?e :where [?e :item/fscore 1.0]] db)))
        (is (= [[i1]] (api/q '[:find ?e :where [?e :item/name "name-1"] [?e :item/fscore 1.0]] db)))
        (is (= [[i1]] (api/q '[:find ?e :where [?e :item/fscore 1.0] [?e :item/name "name-1"]] db)))
        (is (= [["name-1"]]
               (api/q '[:find ?n :in $ [?s ...] :where [?e :item/name ?n] [?e :item/fscore ?s]]
                      db [1.0])))
        (is (= [[i1]] (api/q '[:find ?e :where [?e :item/mscore 1.0]] db))))
      (testing ":db.type/double (>8 distinct values) matches Float :in binding"
        (is (= [[i1]] (api/q '[:find ?e :in $ ?s :where [?e :item/dscore ?s]] db (float 1.0))))
        (is (= [[i1]] (api/q '[:find ?e :in $ ?s
                               :where [?e :item/name "name-1"] [?e :item/dscore ?s]]
                             db (float 1.0)))))
      (testing "non-exact Double 0.1 does not match stored (float 0.1), while (float 0.1) does"
        (is (= [] (api/q '[:find ?e :where [?e :item/fscore 0.1]] db)))
        (is (= [] (api/q '[:find ?e :where [?e :item/name "nonex"] [?e :item/fscore 0.1]] db)))
        (is (= [[nonex]] (api/q '[:find ?e :in $ ?s :where [?e :item/fscore ?s]] db (float 0.1))))
        (is (= [[nonex]] (api/q '[:find ?e :where [?e :item/dscore 0.1]] db)))
        (is (= [] (api/q '[:find ?e :in $ ?s :where [?e :item/dscore ?s]] db (float 0.1)))))
      (testing "signed zero, NaN, and empty float attribute edge cases"
        (is (= [[zneg]] (api/q '[:find ?e :where [?e :item/fscore 0.0]] db)))
        (is (= [[zneg]] (api/q '[:find ?e :where [?e :item/fscore -0.0]] db)))
        (is (= [[zneg]] (api/q '[:find ?e :in $ ?s :where [?e :item/dscore ?s]] db (float 0.0))))
        (is (= [[zneg]] (api/q '[:find ?e :in $ ?s :where [?e :item/dscore ?s]] db (float -0.0))))
        (is (= [] (api/q '[:find ?e :in $ ?s :where [?e :item/fscore ?s]] db Double/NaN)))
        (is (= [] (api/q '[:find ?e :where [?e :item/fscore 1.0E300]] db)))
        (is (= [] (api/q '[:find ?e :where [?e :item/empty-float 1.0]] db))))
      (when (= :peer test-util/*access-mode*)
        (testing "Infinity and NaN cross-type lookup and selectivity planner behavior in peer mode"
          (let [inf-rep (api/transact conn [[:db/add "inf" :item/name "inf"]
                                            [:db/add "inf" :item/fscore Float/POSITIVE_INFINITY]
                                            [:db/add "inf" :item/dscore Double/POSITIVE_INFINITY]
                                            [:db/add "nan" :item/name "nan"]
                                            [:db/add "nan" :item/fscore Float/NaN]
                                            [:db/add "nan" :item/dscore Double/NaN]])
                inf-e (get-in inf-rep [:tempids "inf"])
                db2 (api/db conn)
                calls (atom 0)
                orig-entity-datoms core/entity-datoms]
            (is (= [[inf-e]] (api/q '[:find ?e :where [?e :item/fscore ##Inf]] db2)))
            (is (= [[inf-e]] (api/q '[:find ?e :in $ ?s :where [?e :item/dscore ?s]]
                                    db2 Float/POSITIVE_INFINITY)))
            (is (= [] (api/q '[:find ?e :in $ ?s :where [?e :item/fscore ?s]] db2 Double/NaN)))
            (is (= [] (api/q '[:find ?e :in $ ?s :where [?e :item/dscore ?s]] db2 Float/NaN)))
            (with-redefs [core/entity-datoms (fn [d a e]
                                               (swap! calls inc)
                                               (orig-entity-datoms d a e))]
              (is (= [] (api/q '[:find ?e :where [?e :item/name "nonex"] [?e :item/fscore 0.1]] db2)))
              (is (zero? @calls)))))))))

(deftest query-correctness-regressions
  (let [conn (fresh-conn)]
    (define! conn "n" :item/name :db.type/string)
    (define! conn "r" :item/ref :db.type/ref)
    (define! conn "b" :item/bytes :db.type/bytes)
    (define! conn "a" :item/num :db.type/long)
    (let [rep (api/transact conn [[:db/add "a" :item/name "dup"]
                                  [:db/add "a" :item/bytes (byte-array [1 2 3])]
                                  [:db/add "b" :item/name "dup"]
                                  [:db/add "b" :item/bytes (byte-array [1 2 3])]
                                  [:db/add "a" :item/ref "b"]
                                  [:db/add "k" :db/ident :tag/a]
                                  [:db/add "b" :item/ref :tag/a]])
          a-eid (get-in rep [:tempids "a"])
          b-eid (get-in rep [:tempids "b"])
          db (api/db conn)]
      (testing "unbound var still raises even alongside a 0-row selective clause"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Argument not bound"
                              (q-one conn '[:find ?n :where [(< ?missing 10)] [?p :item/name "Nobody"]]))))
      (testing ":coll and :string find specs deduplicate without :with"
        (is (= ["dup"] (q-one conn '[:find [?n ...] :where [?e :item/name ?n]])))
        (is (= "dup" (q-one conn '[:find [(str ?n)] :where [?e :item/name ?n]]))))
      (testing "wildcard in :find raises :query/bad-find / :query/bad-aggregate instead of NPE"
        (doseq [bad-q ['[:find _ :where [_ :item/name _]]
                       '[:find [_ ...] :where [_ :item/name _]]
                       '[:find (count _) :where [_ :item/name _]]]]
          (let [e (try (q-one conn bad-q) nil (catch clojure.lang.ExceptionInfo ex ex))]
            (is (some? e))
            (is (contains? #{:query/bad-find :query/bad-aggregate} (:kala/error (ex-data e)))))))
      (testing "byte-array content equality holds in :find, count-distinct, and :with"
        (is (= 1 (count (q-one conn '[:find ?b :where [_ :item/bytes ?b]]))))
        (is (= [[1]] (q-one conn '[:find (count-distinct ?b) :where [_ :item/bytes ?b]])))
        (is (= 2 (count (q-one conn '[:find ?b :with ?e :where [?e :item/bytes ?b]])))))
      (testing "reverse pattern resolves keyword entity ref in written :e slot"
        (is (= [[b-eid]] (api/q '[:find ?who :where [:tag/a :item/_ref ?who]] db)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown ident"
                              (api/q '[:find ?who :where [:tag/missing :item/_ref ?who]] db))))
      (testing "aggregates over empty/all-nil groups do not crash or emit NaN"
        (is (= [[nil nil nil nil nil nil]]
               (api/q '[:find (min ?x) (max ?x) (avg ?x) (median ?x) (variance ?x) (std-dev ?x)
                        :in $ ?x :where [?e :item/name "dup"]]
                      db nil))))
      (is (= a-eid (ffirst (api/q '[:find ?e :where [?e :item/ref ?b] [?b :item/ref :tag/a]] db)))))))

(deftest aggregate-preserves-find-column-order-and-builtins-handle-bytes-and-in-unification
  (let [conn (fresh-conn)]
    (define! conn "n" :emp/name :db.type/string)
    (define! conn "d" :emp/dept :db.type/string)
    (define! conn "b" :emp/blob :db.type/bytes)
    (api/transact conn [[:db/add "a" :emp/name "A"] [:db/add "a" :emp/dept "eng"] [:db/add "a" :emp/blob (byte-array [1 2])]
                        [:db/add "b" :emp/name "B"] [:db/add "b" :emp/dept "eng"] [:db/add "b" :emp/blob (byte-array [1 2])]
                        [:db/add "c" :emp/name "C"] [:db/add "c" :emp/dept "ops"] [:db/add "c" :emp/blob (byte-array [3 4])]])
    (let [db (api/db conn)]
      (testing "aggregates before or between grouping vars keep exact :find order"
        (is (= #{[2 "eng"] [1 "ops"]}
               (set (api/q '[:find (count ?e) ?dept :where [?e :emp/dept ?dept]] db))))
        (is (= #{["eng" 2 "eng"] ["ops" 1 "ops"]}
               (set (api/q '[:find ?dept (count ?e) ?dept :where [?e :emp/dept ?dept]] db)))))
      (testing "= and not= compare byte arrays by content"
        (is (= #{["A" "B"] ["B" "A"]}
               (set (api/q '[:find ?n1 ?n2
                             :where [?e1 :emp/name ?n1] [?e1 :emp/blob ?b1]
                                    [?e2 :emp/name ?n2] [?e2 :emp/blob ?b2]
                                    [(= ?b1 ?b2)] [(not= ?e1 ?e2)]]
                           db)))))
      (testing "duplicate :in var unifies instead of overwriting"
        (is (= #{["eng"]}
               (set (api/q '[:find ?d :in $ ?d [?d ...] :where [_ :emp/dept ?d]]
                           db "eng" ["ops" "eng"]))))
        (is (= #{}
               (set (api/q '[:find ?d :in $ ?d [?d ...] :where [_ :emp/dept ?d]]
                           db "eng" ["ops"])))))
      (testing "non-symbol collection binding raises :query/bad-binding"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Collection binding"
                              (api/q '[:find ?n :in $ [123 ...] :where [_ :emp/name ?n]] db [1 2])))))))
