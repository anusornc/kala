(ns kala.query-rules-test
  "Behavioral seam: query expressiveness — predicates and function
  expressions in :where, rules (including recursion) via the % input,
  aggregates in :find with grouping and :with."
  (:require [clojure.test :refer [deftest is testing]]
            [kala.api :as api]
            [kala.test-util :refer [assert-error define! fresh-conn]]))

(defn load-fixture! []
  (let [conn (fresh-conn)]
    (define! conn "n" :person/name :db.type/string)
    (define! conn "a" :person/age :db.type/long)
    (define! conn "p" :person/parent :db.type/ref)
    (define! conn "f" :person/friend :db.type/ref)
    (define! conn "l" :person/like :db.type/string {:cardinality :db.cardinality/many})
    (define! conn "on" :order/number :db.type/long)
    (define! conn "oo" :order/owner :db.type/ref)
    (api/transact conn
                  [[:db/add "alice" :person/name "Alice"]
                   [:db/add "alice" :person/age 30]
                   [:db/add "alice" :person/like "chess"]
                   [:db/add "alice" :person/like "go"]
                   [:db/add "bob" :person/name "Bob"]
                   [:db/add "bob" :person/age 25]
                   [:db/add "bob" :person/like "chess"]
                   [:db/add "carol" :person/name "Carol"]
                   [:db/add "carol" :person/age 30]
                   ;; parent chain: alice -> bob -> carol (alice parent of bob, etc.)
                   [:db/add "bob" :person/parent "alice"]
                   [:db/add "carol" :person/parent "bob"]
                   [:db/add "alice" :person/friend "carol"]
                   [:db/add "o1" :order/number 1]
                   [:db/add "o1" :order/owner "alice"]
                   [:db/add "o2" :order/number 2]
                   [:db/add "o2" :order/owner "bob"]
                   [:db/add "o3" :order/number 3]
                   [:db/add "o3" :order/owner "alice"]])
    conn))

(defn q-one [conn query & inputs]
  (apply api/q query (api/db conn) inputs))

;; ---- predicates and function expressions ------------------------------------

(deftest predicates-filter-solutions
  (let [conn (load-fixture!)]
    (testing "comparison against a constant"
      (is (= #{"Bob"}
             (set (map first (q-one conn '[:find ?n
                                           :where [?p :person/age ?a]
                                                  [(< ?a 30)]
                                                  [?p :person/name ?n]])))))
      (is (= #{"Alice" "Carol"}
             (set (map first (q-one conn '[:find ?n
                                           :where [?p :person/age ?a]
                                                  [(>= ?a 30)]
                                                  [?p :person/name ?n]]))))))
    (testing "equality between a var and a constant"
      (is (= #{"Alice"}
             (set (map first (q-one conn '[:find ?n
                                           :where [?p :person/name ?n]
                                                  [(= ?n "Alice")]]))))))
    (testing "comparison between two vars"
      (is (= #{"Alice" "Carol"}
             (set (map first (q-one conn '[:find ?n1
                                           :where [?p1 :person/age ?a]
                                                  [?p2 :person/age ?a]
                                                  [?p1 :person/name ?n1]
                                                  [?p2 :person/name ?n2]
                                                  [(not= ?n1 ?n2)]]))))))))

(deftest function-expressions-bind-results
  (let [conn (load-fixture!)]
    (testing "arithmetic on a bound input"
      (is (= [35]
             (mapv first (q-one conn '[:find ?y
                                       :in $ ?x
                                       :where [(+ ?x 5) ?y]]
                                30)))))
    (testing "string built-in over bound data"
      (is (= #{"ALICE"}
             (set (map first (q-one conn '[:find ?u
                                           :in $ ?n
                                           :where [?p :person/name ?n]
                                                  [(upper-case ?n) ?u]]
                                    "Alice"))))))))

;; ---- rules ------------------------------------------------------------------

(def ^:private friend-rules
  '[[(friend ?a ?b) [?a :person/friend ?b]]])

(def ^:private ancestor-rules
  '[[(ancestor ?a ?d) [?d :person/parent ?a]]
    [(ancestor ?a ?d) [?d :person/parent ?p] (ancestor ?a ?p)]])

(deftest non-recursive-rules-behave-like-views
  (let [conn (load-fixture!)]
    (is (= #{"Carol"}
           (set (map first (q-one conn '[:find ?fn
                                         :in $ %
                                         :where (friend ?a ?b)
                                                 [?a :person/name "Alice"]
                                                 [?b :person/name ?fn]]
                                  friend-rules)))))))

(deftest recursive-rules-terminate-with-complete-closure
  (let [conn (load-fixture!)]
    (testing "all ancestor pairs over the three-link chain"
      ;; alice->bob, bob->carol, plus transitive alice->carol = 3 pairs
      (is (= 3
             (count (q-one conn '[:find ?a ?d
                                  :in $ %
                                  :where (ancestor ?a ?d)]
                           ancestor-rules)))))
    (testing "transitive descendants of alice"
      (is (= #{"Bob" "Carol"}
             (set (map first (q-one conn '[:find ?dn
                                           :in $ %
                                           :where (ancestor ?a ?d)
                                                  [?a :person/name "Alice"]
                                                  [?d :person/name ?dn]]
                                    ancestor-rules))))))))

;; ---- aggregates ---------------------------------------------------------------

(deftest single-value-aggregates-over-order-numbers
  (let [conn (load-fixture!)]
    (is (= [3] (mapv first (q-one conn '[:find (count ?n) :where [?o :order/number ?n]]))))
    (is (= [1] (mapv first (q-one conn '[:find (min ?n) :where [?o :order/number ?n]]))))
    (is (= [3] (mapv first (q-one conn '[:find (max ?n) :where [?o :order/number ?n]]))))
    (is (= [6] (mapv first (q-one conn '[:find (sum ?n) :where [?o :order/number ?n]]))))
    (is (= [2.0] (mapv first (q-one conn '[:find (avg ?n) :where [?o :order/number ?n]]))))
    (is (= [2] (mapv first (q-one conn '[:find (median ?n) :where [?o :order/number ?n]]))))
    (is (= [0.6666666666666666]
           (mapv first (q-one conn '[:find (variance ?n) :where [?o :order/number ?n]]))))
    (is (= [0.816496580927726]
           (mapv first (q-one conn '[:find (std-dev ?n) :where [?o :order/number ?n]]))))))

(deftest count-distinct-and-with-n-aggregates
  (let [conn (load-fixture!)]
    (is (= [2]
           (mapv first (q-one conn '[:find (count-distinct ?a) :where [?p :person/age ?a]]))))
    (testing "min/max with n return sorted collections"
      (is (= [[25 30]]
             (mapv first (q-one conn '[:find (min 2 ?a) :where [?p :person/age ?a]]))))
      (is (= [[30 25]]
             (mapv first (q-one conn '[:find (max 2 ?a) :where [?p :person/age ?a]])))))
    (testing "rand and sample return n values"
      (is (= 2 (count (ffirst (q-one conn '[:find (rand 2 ?a) :where [?p :person/age ?a]])))))
      (is (= 2 (count (ffirst (q-one conn '[:find (sample 2 ?a) :where [?p :person/age ?a]]))))))))

(deftest aggregates-group-by-plain-find-vars
  (let [conn (load-fixture!)]
    (is (= {"Alice" 2 "Bob" 1}
           (into {} (q-one conn '[:find ?name (count ?o)
                                  :where [?p :person/name ?name]
                                         [?o :order/owner ?p]]))))))

(deftest aggregates-compose-with-with-clause
  (let [conn (load-fixture!)]
    (testing "without :with, the aggregate var dedupes"
      ;; distinct likes across everyone: chess, go
      (is (= [2]
             (mapv first (q-one conn '[:find (count ?like)
                                       :where [?p :person/like ?like]])))))
    (testing "with :with, dedupe covers the with vars too (per-person pairs)"
      ;; (chess alice) (go alice) (chess bob) = 3
      (is (= [3]
             (mapv first (q-one conn '[:find (count ?like) :with ?p
                                       :where [?p :person/like ?like]])))))))

;; ---- typed errors -------------------------------------------------------------

(deftest expressiveness-errors-are-typed
  (let [conn (load-fixture!)]
    (testing "unknown builtin"
      (try (q-one conn '[:find ?y :in $ ?x :where [(frobnicate ?x) ?y]] 1)
           (is false "expected ex-info")
           (catch clojure.lang.ExceptionInfo e
             (is (= :query/unknown-builtin (:kala/error (ex-data e)))))))
    (testing "unbound var in predicate"
      (try (q-one conn '[:find ?p :where [?p :person/name _] [(< ?never 3)]])
           (is false "expected ex-info")
           (catch clojure.lang.ExceptionInfo e
             (is (= :query/unbound-var (:kala/error (ex-data e)))))))
    (testing "unknown rule"
      (try (q-one conn '[:find ?a ?b :in $ % :where (no-such-rule ?a ?b)] friend-rules)
           (is false "expected ex-info")
           (catch clojure.lang.ExceptionInfo e
             (is (= :query/unknown-rule (:kala/error (ex-data e)))))))
    (testing "unknown aggregate"
      (try (q-one conn '[:find (wibble ?n) :where [?o :order/number ?n]])
           (is false "expected ex-info")
           (catch clojure.lang.ExceptionInfo e
             (is (= :query/unknown-aggregate (:kala/error (ex-data e)))))))
    (testing "rand without count argument"
      (try (q-one conn '[:find (rand ?n) :where [?o :order/number ?n]])
           (is false "expected ex-info")
           (catch clojure.lang.ExceptionInfo e
             (is (= :query/bad-aggregate (:kala/error (ex-data e)))))))
    (testing "aggregate in scalar find spec"
      (try (q-one conn '[:find [(count ?n) .] :where [?o :order/number ?n]])
           (is false "expected ex-info")
           (catch clojure.lang.ExceptionInfo e
             (is (= :query/bad-find (:kala/error (ex-data e)))))))))

(deftest wildcards-are-anonymous-in-rule-calls
  (let [conn (load-fixture!)]
    (testing "(ancestor _ ?d) matches every derived descendant"
      (is (= #{"Bob" "Carol"}
             (set (map first (q-one conn '[:find ?dn
                                           :in $ %
                                           :where (ancestor _ ?d)
                                                  [?d :person/name ?dn]]
                                    ancestor-rules))))))))

;; ---- M3 (A4.3) semi-naive rules, SCC stratification & tuple indexing --------

(def ^:private reach-rules
  '[[(reach ?a ?b) [?a :node/next ?b]]
    [(reach ?a ?b) [?a :node/next ?m] (reach ?m ?b)]])

(deftest deep-chain-reachability-completes-fast-with-exact-closure
  (let [conn (fresh-conn)]
    (define! conn "nid" :node/id :db.type/long)
    (define! conn "nnext" :node/next :db.type/ref)
    (let [node-tx (mapv (fn [i] [:db/add (str "n" i) :node/id i]) (range 150))
          edge-tx (mapv (fn [i] [:db/add (str "n" i) :node/next (str "n" (inc i))]) (range 149))
          rep (api/transact conn (into node-tx edge-tx))
          n0 (get-in rep [:tempids "n0"])
          n148 (get-in rep [:tempids "n148"])
          n149 (get-in rep [:tempids "n149"])
          db (api/db conn)
          t0 (System/nanoTime)
          all-pairs (api/q '[:find ?a ?b :in $ % :where (reach ?a ?b)] db reach-rules)
          elapsed-ms (/ (- (System/nanoTime) t0) 1e6)]
      (is (= 11175 (count all-pairs)))
      (is (< elapsed-ms 1000.0) (str "150-node closure took " elapsed-ms " ms"))
      (is (= 149 (count (api/q '[:find ?b :in $ % ?start :where (reach ?start ?b)]
                               db reach-rules n0))))
      (is (= #{[n149]}
             (set (api/q '[:find ?b :in $ % ?start :where (reach ?start ?b)]
                         db reach-rules n148)))))))

(deftest cyclic-diamond-and-mutual-recursion
  (let [conn (fresh-conn)]
    (define! conn "nl" :node/label :db.type/string)
    (define! conn "nt" :node/tag :db.type/string)
    (define! conn "nn" :node/next :db.type/ref)
    (define! conn "nb" :node/blob :db.type/bytes)
    (testing "3-node cycle + self-loop terminates and supports (reach ?x ?x)"
      (let [c-conn (fresh-conn)]
        (define! c-conn "nl" :node/label :db.type/string)
        (define! c-conn "nn" :node/next :db.type/ref)
        (api/transact c-conn [[:db/add "a" :node/label "A"]
                              [:db/add "b" :node/label "B"]
                              [:db/add "c" :node/label "C"]
                              [:db/add "a" :node/next "b"]
                              [:db/add "b" :node/next "c"]
                              [:db/add "c" :node/next "a"]])
        (is (= 9 (count (q-one c-conn '[:find ?x ?y :in $ % :where (reach ?x ?y)] reach-rules))))
        (is (= #{["A"] ["B"] ["C"]}
               (set (q-one c-conn '[:find ?lbl :in $ %
                                    :where (reach ?x ?x) [?x :node/label ?lbl]]
                           reach-rules))))))
    (testing "diamond DAG deduplicates multi-path derivations"
      (let [d-conn (fresh-conn)]
        (define! d-conn "nl" :node/label :db.type/string)
        (define! d-conn "nn" :node/next :db.type/ref {:cardinality :db.cardinality/many})
        (api/transact d-conn [[:db/add "a" :node/label "A"]
                              [:db/add "b" :node/label "B"]
                              [:db/add "c" :node/label "C"]
                              [:db/add "d" :node/label "D"]
                              [:db/add "a" :node/next "b"]
                              [:db/add "a" :node/next "c"]
                              [:db/add "b" :node/next "d"]
                              [:db/add "c" :node/next "d"]])
        (is (= 5 (count (q-one d-conn '[:find ?x ?y :in $ % :where (reach ?x ?y)] reach-rules))))))
    (testing "mutual recursion, stratified dependent rules, non-linear recursion, multi-arity & rule-call variants"
      (let [rep (api/transact conn [[:db/add "n0" :node/label "n0"]
                                    [:db/add "n0" :node/tag "hub"]
                                    [:db/add "n0" :node/blob (.getBytes "k0" "UTF-8")]
                                    [:db/add "n1" :node/label "n1"]
                                    [:db/add "n2" :node/label "n2"]
                                    [:db/add "n3" :node/label "n3"]
                                    [:db/add "n4" :node/label "n4"]
                                    [:db/add "n5" :node/label "n5"]
                                    [:db/add "n0" :node/next "n1"]
                                    [:db/add "n1" :node/next "n2"]
                                    [:db/add "n2" :node/next "n3"]
                                    [:db/add "n3" :node/next "n4"]
                                    [:db/add "n4" :node/next "n5"]])
            n0 (get-in rep [:tempids "n0"])
            db (api/db conn)
            rules '[[(even-from-n0 ?lbl) (even-hop ?a ?b) [?a :node/label "n0"] [?b :node/label ?lbl]]
                    [(odd-hop ?a ?b) [?a :node/next ?b]]
                    [(odd-hop ?a ?b) [?a :node/next ?m] (even-hop ?m ?b)]
                    [(even-hop ?a ?b) [?a :node/next ?m] (odd-hop ?m ?b)]
                    [(tc ?x ?y) [?x :node/next ?y]]
                    [(tc ?x ?y) (tc ?x ?z) (tc ?z ?y)]
                    [(tagged ?n ?t) [?n :node/tag ?t]]
                    [(has-hub) [?n :node/tag "hub"]]
                    [(empty-r ?x) [?x :node/tag "nope"]]
                    [(arity-r ?x) [?x :node/tag "hub"]]
                    [(arity-r ?x ?y) [?x :node/next ?y]]
                    [(blob-r ?n ?b) [?n :node/blob ?b]]]]
        (is (= #{["n1"] ["n3"] ["n5"]}
               (set (api/q '[:find ?lbl :in $ % ?start
                             :where (odd-hop ?start ?b) [?b :node/label ?lbl]]
                           db rules n0))))
        (is (= #{["n2"] ["n4"]}
               (set (api/q '[:find ?lbl :in $ % :where (even-from-n0 ?lbl)] db rules))))
        (is (= 15 (count (api/q '[:find ?x ?y :in $ % :where (tc ?x ?y)] db rules))))
        (is (= #{["n0"]}
               (set (api/q '[:find ?lbl :in $ %
                             :where (tagged ?n "hub") [?n :node/label ?lbl]]
                           db rules))))
        (is (= #{["n0"]}
               (set (api/q '[:find ?lbl :in $ %
                             :where (has-hub) [?n :node/tag "hub"] [?n :node/label ?lbl]]
                           db rules))))
        (is (= [] (api/q '[:find ?x :in $ % :where (empty-r ?x)] db rules)))
        (is (= #{[n0]} (set (api/q '[:find ?x :in $ % :where (arity-r ?x)] db rules))))
        (is (= 5 (count (api/q '[:find ?x ?y :in $ % :where (arity-r ?x ?y)] db rules))))
        (is (= #{[n0]}
               (set (api/q '[:find ?n :in $ % ?b :where (blob-r ?n ?b)]
                           db rules (.getBytes "k0" "UTF-8")))))
        (is (= 15 (count (api/q '[:find ?x ?y :in $ % :where (tc ?x ?y) (tc ?x ?y)] db rules))))
        (is (= 5 (count (api/q '[:find ?x :in $ % :where (arity-r ?x _)] db rules))))
        (is (= #{["ok"]} (set (api/q '[:find ?v :in $ % ?v :where (arity-r _ _)] db rules "ok"))))))))

(deftest aggregates-multiple-empty-and-with-duplicates
  (let [conn (load-fixture!)
        carol-id (ffirst (q-one conn '[:find ?p :where [?p :person/name "Carol"]]))]
    (api/transact conn [[:db/add "o4" :order/number 10]
                        [:db/add "o4" :order/owner carol-id]
                        [:db/add "o5" :order/number 10]
                        [:db/add "o5" :order/owner carol-id]])
    (testing "empty result set returns []"
      (is (= [] (q-one conn '[:find (count ?n) :where [?o :order/number ?n] [(> ?n 999)]]))))
    (testing "multiple aggregates in one :find with grouping"
      (is (= #{["Alice" 2 4 1 3 2.0] ["Bob" 1 2 2 2 2.0]}
             (set (q-one conn '[:find ?name (count ?o) (sum ?n) (min ?n) (max ?n) (avg ?n)
                                :where [?p :person/name ?name]
                                       [?o :order/owner ?p]
                                       [?o :order/number ?n]
                                       [(< ?n 10)]])))))
    (testing "aggregate + :with preserves duplicate values across distinct entities"
      (is (= [10]
             (mapv first (q-one conn '[:find (sum ?n)
                                       :where [?p :person/name "Carol"]
                                              [?o :order/owner ?p]
                                              [?o :order/number ?n]]))))
      (is (= [20]
             (mapv first (q-one conn '[:find (sum ?n) :with ?o
                                       :where [?p :person/name "Carol"]
                                              [?o :order/owner ?p]
                                              [?o :order/number ?n]])))))
    (testing "median with even count"
      (is (= [2.5]
             (mapv first (q-one conn '[:find (median ?n) :with ?o
                                       :in $ [?n ...]
                                       :where [?o :order/number 1]]
                                [1 2 3 4])))))))

(deftest rule-error-contracts-and-unimplemented-preservation
  (let [conn (load-fixture!)]
    (testing ":query/rule-overflow on non-converging generative rule"
      (try (q-one conn '[:find ?y :in $ % :where (r ?y)]
                  '[[(r ?y) [(+ 1 1) ?y]]
                    [(r ?y) (r ?x) [(+ ?x 1) ?y]]])
           (is false "expected ex-info")
           (catch clojure.lang.ExceptionInfo e
             (is (= :query/rule-overflow (:kala/error (ex-data e))))
             (is (= 1000 (:iterations (ex-data e))))
             (is (= ['r] (:rules (ex-data e)))))))
    (testing "A4.1 unimplemented not/not-join/or/or-join preserve :query/unknown-rule"
      (doseq [[clause rsym ar] [['(not [?p :person/age 30]) 'not 1]
                                ['(not-join [?p] [?p :person/age 30]) 'not-join 2]
                                ['(or [?p :person/age 30] [?p :person/age 25]) 'or 2]
                                ['(or-join [?p] [?p :person/age 30]) 'or-join 2]]]
        (try (q-one conn [:find '?p :where '[?p :person/name _] clause])
             (is false (str "expected ex-info for " rsym))
             (catch clojure.lang.ExceptionInfo e
               (is (= :query/unknown-rule (:kala/error (ex-data e))))
               (is (= rsym (:rule (ex-data e))))
               (is (= ar (:arity (ex-data e))))))
        (assert-error :query/unknown-rule
                      (q-one conn [:find '?p :in '$ '% :where '[?p :person/name _] clause]
                             friend-rules))))
    (testing "wrong arity rule call raises :query/unknown-rule"
      (assert-error :query/unknown-rule
                    (q-one conn '[:find ?a :in $ % :where (friend ?a)] friend-rules)))
    (testing ":query/bad-rules on unbound head var"
      (assert-error :query/bad-rules
                    (q-one conn '[:find ?x ?y :in $ % :where (bad ?x ?y)]
                           '[[(bad ?x ?missing) [?x :person/name _]]])))
    (testing ":query/unbound-var inside rule body"
      (assert-error :query/unbound-var
                    (q-one conn '[:find ?x :in $ % :where (bad ?x)]
                           '[[(bad ?x) [(< ?missing 3)] [?x :person/name _]]])))))

(deftest rule-rel-float-double-and-negative-zero-equivalence
  (let [conn (fresh-conn)]
    (define! conn "nf" :num/float :db.type/float)
    (define! conn "nd" :num/double :db.type/double)
    (let [rep (api/transact
               conn
               (into [[:db/add "d1" :num/double 1.0]
                      [:db/add "dneg0" :num/double -0.0]
                      [:db/add "both" :num/double 1.0]
                      [:db/add "both" :num/float (float 1.0)]
                      [:db/add "both0" :num/double 0.0]
                      [:db/add "both0" :num/float (float -0.0)]]
                     (for [i (range 1 13)]
                       [:db/add (str "f" i) :num/float (float i)])))
          d1 (get-in rep [:tempids "d1"])
          dneg0 (get-in rep [:tempids "dneg0"])
          both (get-in rep [:tempids "both"])
          both0 (get-in rep [:tempids "both0"])
          f1 (get-in rep [:tempids "f1"])
          f2 (get-in rep [:tempids "f2"])
          db (api/db conn)
          rules '[[(rf ?e ?v) [?e :num/float ?v]]
                  [(rd ?e ?v) [?e :num/double ?v]]
                  [(rf-val ?v) [_ :num/float ?v]]
                  [(rd-val ?v) [_ :num/double ?v]]
                  [(fd ?e ?v) [?e :num/double ?v]]
                  [(fd ?e ?v) [?e :num/float ?v]]
                  [(fd-val ?v) [_ :num/double ?v]]
                  [(fd-val ?v) [_ :num/float ?v]]]]
      (testing "Fast Path A: 1-arity and all-bound 2-arity cross-type probes"
        (is (= [[1.0]] (api/q '[:find ?v :in $ % ?v :where (rf-val ?v)] db rules 1.0)))
        (is (= [[1.0]] (api/q '[:find ?v :in $ % ?v :where (rd-val ?v)] db rules (float 1.0))))
        (is (= [[f1]] (api/q '[:find ?e :in $ % ?e ?v :where (rf ?e ?v)] db rules f1 1.0)))
        (is (= [[d1]] (api/q '[:find ?e :in $ % ?e ?v :where (rd ?e ?v)] db rules d1 (float 1.0))))
        (is (= [[dneg0]] (api/q '[:find ?e :in $ % ?e ?v :where (rd ?e ?v)] db rules dneg0 0.0)))
        (is (= [[dneg0]] (api/q '[:find ?e :in $ % ?e ?v :where (rd ?e ?v)] db rules dneg0 (float 0.0)))))
      (testing "Fast Path B: >8 distinct float keys in col-maps match Double input, constant, and join"
        (is (= #{[f1] [both]}
               (set (api/q '[:find ?e :in $ % ?v :where (rf ?e ?v)] db rules 1.0))))
        (is (= #{[f1] [both]}
               (set (api/q '[:find ?e :in $ % :where (rf ?e 1.0)] db rules))))
        (is (= #{[f1 d1] [f1 both] [both d1] [both both] [both0 dneg0] [both0 both0]}
               (set (api/q '[:find ?e ?e2 :in $ % :where (rf ?e ?v) (rd ?e2 ?v)] db rules))))
        (is (= #{[both0]}
               (set (api/q '[:find ?e :in $ % ?v :where (rf ?e ?v)] db rules 0.0))))
        (is (= #{[both0]}
               (set (api/q '[:find ?e :in $ % :where (rf ?e 0.0)] db rules)))))
      (testing "deduplication in RuleRel across Float/Double and -0.0/+0.0"
        (let [pair-rows (api/q '[:find ?e ?v :in $ % ?e :where (fd ?e ?v)] db rules both)]
          (is (= 1 (count pair-rows)))
          (is (= [[both 1.0]] pair-rows)))
        (let [single-rows (api/q '[:find ?v :in $ % ?e :where (fd ?e ?v)] db rules both)]
          (is (= 1 (count single-rows)))
          (is (= [[1.0]] single-rows)))
        (let [zero-rows (api/q '[:find ?e ?v :in $ % ?e :where (fd ?e ?v)] db rules both0)]
          (is (= 1 (count zero-rows)))
          (is (= [[both0 0.0]] zero-rows)))
        (let [all-fd-vals (api/q '[:find ?v :in $ % :where (fd-val ?v)] db rules)]
          (is (= 13 (count all-fd-vals)))))
      (testing "original Float values are preserved when emitted by rules"
        (let [res (api/q '[:find ?v :in $ % ?e :where (rf ?e ?v)] db rules f2)]
          (is (= [[2.0]] res))
          (is (instance? Float (ffirst res)))))
      (testing "count-distinct and aggregate grouping collapse Float/Double and -0.0/+0.0"
        (is (= [[13]]
               (api/q '[:find (count-distinct ?v) :in $ % :where (fd ?e ?v)] db rules)))
        (is (= #{[1.0 3]}
               (set (api/q '[:find ?v (count ?e) :in $ % :where (fd ?e ?v) [(= ?v 1.0)]] db rules)))))
      (testing "cross-type rule-to-pattern join when rule binds ?v and pattern probes >8-key attr"
        ;; rd has 4 tuples while :num/float has >12, so plan-order runs (rd ?ed ?v) first,
        ;; binding ?v to Double, then probes [?ef :num/float ?v] via lookup-value-datoms.
        (is (= #{[d1 f1] [d1 both] [both f1] [both both] [dneg0 both0] [both0 both0]}
               (set (api/q '[:find ?ed ?ef :in $ % :where (rd ?ed ?v) [?ef :num/float ?v]] db rules)))))
      (testing "symmetric rule-to-pattern join with >8 distinct Double values probed by Float"
        (let [d-conn (fresh-conn)]
          (define! d-conn "nf" :num/float :db.type/float)
          (define! d-conn "nd" :num/double :db.type/double)
          (let [d-rep (api/transact
                       d-conn
                       (into [[:db/add "f1" :num/float (float 1.0)]
                              [:db/add "fneg0" :num/float (float -0.0)]
                              [:db/add "dneg0" :num/double -0.0]]
                             (for [i (range 1 13)]
                               [:db/add (str "d" i) :num/double (double i)])))
                df1 (get-in d-rep [:tempids "f1"])
                dd1 (get-in d-rep [:tempids "d1"])
                dfneg0 (get-in d-rep [:tempids "fneg0"])
                ddneg0 (get-in d-rep [:tempids "dneg0"])
                d-db (api/db d-conn)]
            (is (= #{[df1 dd1] [dfneg0 ddneg0]}
                   (set (api/q '[:find ?ef ?ed :in $ % :where (rf ?ef ?v) [?ed :num/double ?v]]
                               d-db rules))))))))))

(deftest unbound-rule-head-raises-even-when-body-is-empty
  (let [conn (fresh-conn)]
    (define! conn "n" :person/name :db.type/string)
    (let [e (try
              (q-one conn '[:find ?x ?y :in $ % :where (bad ?x ?y)]
                     '[[(bad ?x ?missing) [?x :person/name "Nobody"]]])
              nil
              (catch clojure.lang.ExceptionInfo ex ex))]
      (is (some? e))
      (is (= :query/bad-rules (:kala/error (ex-data e)))))))
