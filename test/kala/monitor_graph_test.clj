(ns kala.monitor-graph-test
  "Behavioral seam: the monitor's graph derivation driven through its
   public fn — exactly as the monitor's HTTP layer would call it. Runs in
   the full {peer, client} x {memory, file} matrix, which enforces
   access-mode parity: production always reads through a client marker,
   so the derivation must be identical over both."
  (:require [clojure.test :refer [deftest is testing]]
            [kala.api :as api]
            [kala.eid :as eid]
            [kala.memory :as memory]
            [kala.monitor.graph :as graph]
            [kala.test-util :as test-util :refer [fresh-conn]])
  (:import (kala.client RemoteDb)))

(defn- ready-conn
  "A conn with the monitor fixture vocabulary (:dev/title card-one string,
   :dev/note card-many string, :dev/ref card-one ref) and the memory spine."
  []
  (let [conn (fresh-conn)]
    (api/transact conn
                  [[:db/add "t" :db/ident :dev/title]
                   [:db/add "t" :db/valueType :db.type/string]
                   [:db/add "t" :db/cardinality :db.cardinality/one]
                   [:db/add "n" :db/ident :dev/note]
                   [:db/add "n" :db/valueType :db.type/string]
                   [:db/add "n" :db/cardinality :db.cardinality/many]
                   [:db/add "r" :db/ident :dev/ref]
                   [:db/add "r" :db/valueType :db.type/ref]
                   [:db/add "r" :db/cardinality :db.cardinality/one]])
    (memory/install conn)
    conn))

(defn- seeded-store!
  "A deterministic memory store: run-a records a person, corrects the
   person's card-one title, and adds a note; run-b records a second person
   with a ref to the first, then a derivation citing run-a's third turn.
   Corrections address the person by the eid the first record resolved —
   string tempids are per-transaction and would mint a fresh entity.
   Returns the turns' coordinates and resolved entity ids."
  [conn]
  (let [s-a (memory/session conn {:id "run-a"})
        s-b (memory/session conn {:id "run-b"})
        t1 (memory/record conn "run-a" [{:db/id "p1" :dev/title "Ada"}])
        p1 (get-in t1 [:tempids "p1"])
        t2 (memory/record conn "run-a" [{:db/id p1 :dev/title "Ada Lovelace"}])
        t3 (memory/record conn "run-a" [{:db/id p1 :dev/note "analytical engine"}])
        t4 (memory/record conn "run-b" [{:db/id "p2" :dev/title "Bob"}
                                        {:db/id "p2" :dev/ref p1}])
        p2 (get-in t4 [:tempids "p2"])
        t5 (memory/record conn "run-b" [{:db/id "n1" :dev/note "derived"
                                         :memory/source (:tx t3)}])
        n1 (get-in t5 [:tempids "n1"])]
    {:sessions {"run-a" s-a "run-b" s-b}
     :turns [t1 t2 t3 t4 t5]
     :eids {"p1" p1 "p2" p2 "n1" n1}}))

(defn- turn-t-by-label
  "The ts of a seeded store's turns indexed by their tempid names."
  [seeded]
  (into {} (map (fn [[i t]] [(str "t" (inc i)) (:t t)])
                (map-indexed vector (:turns seeded)))))

(deftest recorded-store-derives-the-graph-shape
  (let [conn (ready-conn)
        seeded (seeded-store! conn)
        {:keys [sessions eids]} seeded
        ts (turn-t-by-label seeded)
        g (graph/graph (api/db conn) {})]
    (testing "the payload carries the viewed t — head, when no as-of"
      (is (= (:t (last (:turns seeded))) (:t g))))
    (testing "sessions list every session with its id label and turn count"
      (is (= [{"id" "run-a" "turns" 3} {"id" "run-b" "turns" 2}]
             (->> (:sessions g)
                  (map (fn [s] {"id" (:label s) "turns" (:turns s)}))
                  (sort-by #(get % "id"))))))
    (testing "every transaction is a turn node in the total order —
              the fixture made 10: the db's bootstrap, vocab, spine, two
              session creations, five records"
      (is (= 10 (count (:turns g))))
      (doseq [t (vals ts)]
        (is (some #(= t (:t %)) (:turns g))
            (str "recorded turn t" t " is drawn"))))
    (testing "recorded turns carry their session; setup turns are unattributed"
      (is (= 3 (count (filter #(= (get sessions "run-a") (:session %)) (:turns g)))))
      (is (= 2 (count (filter #(= (get sessions "run-b") (:session %)) (:turns g)))))
      (is (= 5 (count (filter nil? (map :session (:turns g)))))))
    (testing "entities are the memory's user entities — session entities
              are scope, not content"
      (is (= #{(str "e" (get eids "p1"))
               (str "e" (get eids "p2"))
               (str "e" (get eids "n1"))}
             (set (map :id (:entities g))))))
    (testing "entity labels read the current string value; kind is the
              attribute namespace"
      (let [by-id (into {} (map (juxt :id identity)) (:entities g))]
        (is (= "Ada Lovelace" (:label (get by-id (str "e" (get eids "p1"))))))
        (is (= "Bob" (:label (get by-id (str "e" (get eids "p2"))))))
        (is (= "derived" (:label (get by-id (str "e" (get eids "n1"))))))
        (is (= "dev" (:kind (get by-id (str "e" (get eids "p1"))))))))))

(deftest edges-carry-the-four-kinds
  (let [conn (ready-conn)
        {:keys [turns eids]} (seeded-store! conn)
        [t1 t2 t3 t4 t5] (map :t turns)
        e-p1 (str "e" (get eids "p1"))
        e-p2 (str "e" (get eids "p2"))
        e-n1 (str "e" (get eids "n1"))
        g (graph/graph (api/db conn) {})
        edges (set (:edges g))]
    (testing "assert edges: what each drawn turn asserted on a drawn entity"
      (is (= #{(str "t" t1) (str "t" t2) (str "t" t3) (str "t" t4) (str "t" t5)}
             (into #{} (map :from) (filter #(= :assert (:kind %)) edges))))
      (is (contains? edges {:kind :assert :from (str "t" t1) :to e-p1 :attr :dev/title}))
      (is (contains? edges {:kind :assert :from (str "t" t2) :to e-p1 :attr :dev/title}))
      (is (contains? edges {:kind :assert :from (str "t" t3) :to e-p1 :attr :dev/note}))
      (is (contains? edges {:kind :assert :from (str "t" t4) :to e-p2 :attr :dev/title}))
      (is (contains? edges {:kind :assert :from (str "t" t5) :to e-n1 :attr :dev/note})))
    (testing "the card-one correction leaves a retract edge on the trail"
      (is (contains? edges {:kind :retract :from (str "t" t2) :to e-p1 :attr :dev/title})))
    (testing "a derivation's citation is a turn-to-turn edge"
      (is (contains? edges {:kind :cite :from (str "t" t5) :to (str "t" t3)
                            :attr :memory/source})))
    (testing "ref attributes are entity-to-entity edges, not asserts"
      (is (contains? edges {:kind :ref :from e-p2 :to e-p1 :attr :dev/ref})))
    (testing "the spine's attribution never masquerades as an edge"
      (is (not-any? #(contains? #{:memory/session :memory.session/id} (:attr %)) edges))
      (is (= 8 (count edges)) "five asserts, one retract, one cite, one ref"))))

(deftest a-fresh-store-draws-its-bootstrap-turn-only
  (let [conn (fresh-conn)
        g (graph/graph (api/db conn) {})]
    (is (= 1 (:t g)) "the db's own bootstrap transaction is t=1")
    (is (= 1 (count (:turns g))) "one turn: the bootstrap, unattributed")
    (is (nil? (:session (first (:turns g)))))
    (is (= [] (:entities g) (:edges g) (:sessions g)))))

(deftest scope-narrows-the-drawing
  (let [conn (ready-conn)
        {:keys [turns eids sessions]} (seeded-store! conn)
        [t1 _t2 _t3 t4 t5] (map :t turns)]
    (testing "as-of pins the whole derivation to a belief state"
      (let [g (graph/graph (api/db conn) {:as-of t1})]
        (is (= t1 (:t g)))
        (is (= #{(str "t" t1)} (set (map :id (filter #(= (get sessions "run-a") (:session %)) (:turns g))))))
        (is (= #{(str "e" (get eids "p1"))} (set (map :id (:entities g)))))
        (is (= "Ada" (:label (first (:entities g)))) "the belief state before the correction")
        (is (not-any? #(contains? #{:retract :cite :ref} (:kind %)) (:edges g)))))
    (testing "session filter: only that session's turns and what they touch —
              the session menu still lists every session"
      (let [g (graph/graph (api/db conn) {:session "run-a"})]
        (is (= 3 (count (:turns g))))
        (is (every? #(= (get sessions "run-a") (:session %)) (:turns g)))
        (is (= #{(str "e" (get eids "p1"))} (set (map :id (:entities g)))))
        (is (= #{"run-a" "run-b"} (into #{} (map :label) (:sessions g))))))
    (testing "window: the recent-t tail"
      (let [g (graph/graph (api/db conn) {:window 2})]
        (is (= #{t4 t5} (into #{} (map :t) (:turns g))))
        (is (= #{(str "e" (get eids "p2")) (str "e" (get eids "n1"))}
               (set (map :id (:entities g)))))))
    (testing "cap: the newest turns keep their entities until the budget is spent"
      (let [conn2 (ready-conn)
            _s (memory/session conn2 {:id "run-many"})
            ts (doall (for [i (range 10)]
                        (memory/record conn2 "run-many"
                                       [{:db/id (str "x" i) :dev/title (str "entity " i)}])))
            g (graph/graph (api/db conn2) {:cap 8})]
        (is (= 8 (+ (count (:turns g)) (count (:entities g)))))
        (is (= 4 (count (:turns g))) "newest four turns fit with their entities")
        (is (= (set (map :t (take-last 4 ts))) (into #{} (map :t) (:turns g))))
        (is (= #{"entity 6" "entity 7" "entity 8" "entity 9"}
               (into #{} (map :label) (:entities g))))))))

(deftest turn-datoms-are-one-turns-transacted-datoms
  (let [conn (ready-conn)
        {:keys [turns eids sessions]} (seeded-store! conn)
        [t1 t2] (map :t turns)
        db (api/db conn)]
    (testing "a record turn's rows are [entity attr value added] over the
              whole transaction — its spine attribution and txInstant included"
      (let [rows (set (graph/turn-datoms db t1))]
        (is (= 3 (count rows)))
        (is (contains? rows [(get eids "p1") ":dev/title" "\"Ada\"" true]))
        (is (contains? rows [(eid/tx-eid t1) ":memory/session"
                             (pr-str (get sessions "run-a")) true]))
        (is (some #(and (= (eid/tx-eid t1) (nth % 0))
                        (= ":db/txInstant" (nth % 1))
                        (true? (nth % 3)))
                  rows))))
    (testing "the correction turn carries its assert and the retraction
              the card-one replacement wrote"
      (let [rows (set (graph/turn-datoms db t2))]
        (is (contains? rows [(get eids "p1") ":dev/title" "\"Ada Lovelace\"" true]))
        (is (contains? rows [(get eids "p1") ":dev/title" "\"Ada\"" false]))))
    (testing "a t no turn owns lists nothing"
      (is (= [] (graph/turn-datoms db 999))))
    (testing "as-of bounds the read like every derivation — a turn the
              view predates lists nothing"
      (is (= [] (graph/turn-datoms (api/as-of db t1) t2))))))

(deftest entity-trail-is-the-correction-trail-with-sessions
  (let [conn (ready-conn)
        {:keys [turns eids sessions]} (seeded-store! conn)
        [t1 t2 t3 t4] (map :t turns)
        db (api/db conn)
        trail (graph/entity-trail db (get eids "p1"))]
    (testing "rows are [t attr value added session], sorted by t —
              the card-one correction's retract on the trail with its session"
      (is (= 4 (count trail)))
      (is (apply <= (map first trail)) "in t order")
      (is (= #{[t1 ":dev/title" "\"Ada\"" true (get sessions "run-a")]
               [t2 ":dev/title" "\"Ada Lovelace\"" true (get sessions "run-a")]
               [t2 ":dev/title" "\"Ada\"" false (get sessions "run-a")]
               [t3 ":dev/note" "\"analytical engine\"" true (get sessions "run-a")]}
             (set trail))))
    (testing "a ref's target does not inherit the ref row — p2's trail is
              its own two rows, run-b's"
      (is (= #{[t4 ":dev/title" "\"Bob\"" true (get sessions "run-b")]
               [t4 ":dev/ref" (pr-str (get eids "p1")) true (get sessions "run-b")]}
             (set (graph/entity-trail db (get eids "p2"))))))
    (testing "schema entities have a trail too — their turns carry no session"
      (let [vtrail (graph/entity-trail db (api/entid db :dev/title))]
        (is (= 3 (count vtrail)) "ident, valueType, cardinality at the vocab turn")
        (is (every? #(nil? (nth % 4)) vtrail))
        (is (= 1 (count (distinct (map first vtrail)))) "one vocab turn wrote it all")))
    (testing "as-of bounds the trail to the belief state"
      (is (= #{[t1 ":dev/title" "\"Ada\"" true (get sessions "run-a")]
               [t2 ":dev/title" "\"Ada Lovelace\"" true (get sessions "run-a")]
               [t2 ":dev/title" "\"Ada\"" false (get sessions "run-a")]}
             (set (graph/entity-trail (api/as-of db t2) (get eids "p1"))))))
    (testing "an entity that never was has no trail"
      (is (= [] (graph/entity-trail db 12345))))))

(deftest the-trail-and-the-graph-tell-one-story
  (let [conn (ready-conn)
        {:keys [eids]} (seeded-store! conn)
        db (api/db conn)
        g (graph/graph db {})
        e-p1 (str "e" (get eids "p1"))
        trail (graph/entity-trail db (get eids "p1"))
        session-of-turn (into {} (map (juxt :t :session)) (:turns g))]
    (testing "every trail row is a drawn edge on the entity, same t, same attr
              — assert/retract edges only; the ref INTO p1 draws as a ref edge,
              not a trail step"
      (is (= (count trail)
             (count (filter #(and (#{:assert :retract} (:kind %)) (= e-p1 (:to %)))
                            (:edges g)))))
      (doseq [[t a _v added _s] trail]
        (is (some #(and (= (str "t" t) (:from %))
                        (= e-p1 (:to %))
                        (= a (pr-str (:attr %)))
                        (= added (= :assert (:kind %))))
                  (:edges g)))))
    (testing "the trail's session column is the turn node's session"
      (doseq [[t _a _v _added s] trail]
        (is (= s (session-of-turn t)))))))

;; ---- A5.1 wire-read narrowing & parity --------------------------------------

(defn- with-caller-reads
  [f]
  (let [caller-thread (Thread/currentThread)
        caller-db? (fn [d]
                     (and (identical? caller-thread (Thread/currentThread))
                          (= (= :client test-util/*access-mode*)
                             (instance? RemoteDb d))))
        reads (atom [])
        history-dbs (atom [])
        orig-datoms api/datoms
        orig-entid api/entid
        orig-q api/q
        orig-history api/history]
    (with-redefs [api/history (fn [d]
                                (let [h (orig-history d)]
                                  (when (caller-db? d)
                                    (swap! history-dbs conj h))
                                  h))
                  api/datoms (fn [d index components]
                               (when (caller-db? d)
                                 (let [hist? (if (instance? RemoteDb d)
                                               (= :history (:mode d))
                                               (boolean (some #(identical? d %) @history-dbs)))]
                                   (swap! reads conj {:op :datoms
                                                      :history? hist?
                                                      :index index
                                                      :components components})))
                               (orig-datoms d index components))
                  api/entid (fn [d ident]
                              (when (caller-db? d)
                                (swap! reads conj {:op :entid :ident ident}))
                              (orig-entid d ident))
                  api/q (fn [q & inputs]
                          (let [d (first inputs)]
                            (when (caller-db? d)
                              (swap! reads conj {:op :q :query q :inputs (rest inputs)})))
                          (apply orig-q q inputs))]
      (let [res (f)]
        {:result res :reads @reads}))))

(deftest entity-trail-narrows-wire-reads-and-preserves-parity
  (testing "seeded memory store: targeted :eavt [eid] + targeted :memory/session q"
    (let [conn (ready-conn)
          {:keys [turns eids sessions]} (seeded-store! conn)
          [t1 t2 t3] (map :t turns)
          p1 (get eids "p1")
          db (api/db conn)]
      (let [{:keys [result reads]} (with-caller-reads #(graph/entity-trail db p1))
            datom-reads (filter #(= :datoms (:op %)) reads)
            entid-reads (filter #(= :entid (:op %)) reads)
            q-reads (filter #(= :q (:op %)) reads)]
        (is (= #{[t1 ":dev/title" "\"Ada\"" true (get sessions "run-a")]
                 [t2 ":dev/title" "\"Ada Lovelace\"" true (get sessions "run-a")]
                 [t2 ":dev/title" "\"Ada\"" false (get sessions "run-a")]
                 [t3 ":dev/note" "\"analytical engine\"" true (get sessions "run-a")]}
               (set result)))
        (is (= [{:op :datoms :history? true :index :eavt :components [p1]}] datom-reads))
        (is (= [{:op :entid :ident :memory/session}] entid-reads))
        (is (= 1 (count q-reads)))
        (is (= [(into #{} (map #(eid/tx-eid (first %))) result)]
               (mapv set (:inputs (first q-reads))))
            "only the tx eids present in p1's trail are queried for :memory/session")
        (is (not-any? #(= [] (:components %)) datom-reads)))
      (let [{:keys [result reads]} (with-caller-reads #(graph/entity-trail (api/as-of db t2) p1))
            datom-reads (filter #(= :datoms (:op %)) reads)]
        (is (= #{[t1 ":dev/title" "\"Ada\"" true (get sessions "run-a")]
                 [t2 ":dev/title" "\"Ada Lovelace\"" true (get sessions "run-a")]
                 [t2 ":dev/title" "\"Ada\"" false (get sessions "run-a")]}
               (set result)))
        (is (= [{:op :datoms :history? true :index :eavt :components [p1]}] datom-reads)))
      (let [{:keys [result reads]} (with-caller-reads #(graph/entity-trail db 999999))]
        (is (= [] result))
        (is (= [{:op :datoms :history? true :index :eavt :components [999999]}] reads)
            "nonexistent eid issues no entid or q calls"))
      (let [{:keys [result reads]} (with-caller-reads #(graph/entity-trail db nil))]
        (is (= [] result))
        (is (= [] reads) "non-int eid short-circuits before any wire call"))))
  (testing "empty store: no :eavt [] and no entid/q"
    (let [conn (fresh-conn)
          {:keys [result reads]} (with-caller-reads #(graph/entity-trail (api/db conn) 12345))]
      (is (= [] result))
      (is (= [{:op :datoms :history? true :index :eavt :components [12345]}] reads))))
  (testing "non-memory store with retractions: short-circuits at entid => nil with 0 q calls"
    (let [conn (fresh-conn)]
      (api/transact conn [[:db/add "a" :db/ident :item/name]
                          [:db/add "a" :db/valueType :db.type/string]
                          [:db/add "a" :db/cardinality :db.cardinality/one]
                          [:db/add "b" :db/ident :item/tag]
                          [:db/add "b" :db/valueType :db.type/string]
                          [:db/add "b" :db/cardinality :db.cardinality/many]])
      (let [r1 (api/transact conn [{:db/id "x" :item/name "alpha" :item/tag ["one" "two"]}])
            x (get-in r1 [:tempids "x"])
            r2 (api/transact conn [[:db/retract x :item/tag "one"]])
            db (api/db conn)]
        (let [{:keys [result reads]} (with-caller-reads #(graph/entity-trail db x))]
          (is (= #{[(:t r1) ":item/name" "\"alpha\"" true nil]
                   [(:t r1) ":item/tag" "\"one\"" true nil]
                   [(:t r1) ":item/tag" "\"two\"" true nil]
                   [(:t r2) ":item/tag" "\"one\"" false nil]}
                 (set result)))
          (is (= [{:op :datoms :history? true :index :eavt :components [x]}
                  {:op :entid :ident :memory/session}]
                 reads)))
        (let [{:keys [result reads]} (with-caller-reads #(graph/entity-trail (api/as-of db (:t r1)) x))]
          (is (= #{[(:t r1) ":item/name" "\"alpha\"" true nil]
                   [(:t r1) ":item/tag" "\"one\"" true nil]
                   [(:t r1) ":item/tag" "\"two\"" true nil]}
                 (set result)))
          (is (zero? (count (filter #(= :q (:op %)) reads)))))))))

(deftest graph-narrows-wire-reads-and-preserves-parity
  (testing "seeded memory store: zero live :eavt [], zero q, targeted entity :eavt [e]"
    (let [conn (ready-conn)
          seeded (seeded-store! conn)
          {:keys [turns]} seeded
          [t1 t2] (map :t turns)
          _ (memory/session conn {:id "run-empty"})
          db (api/db conn)]
      (doseq [scope [{} {:as-of t2} {:session "run-a"} {:window 2} {:cap 6}]]
        (let [{:keys [result reads]} (with-caller-reads #(graph/graph db scope))
              datom-reads (filter #(= :datoms (:op %)) reads)
              live-eavt (filter #(and (not (:history? %)) (= :eavt (:index %))) datom-reads)
              expected-eids (into #{} (map #(parse-long (subs (:id %) 1))) (:entities result))]
          (is (zero? (count (filter #(= :q (:op %)) reads)))
              (str "no api/q calls for scope " scope))
          (is (not-any? #(= [] (:components %)) live-eavt)
              (str "no live :eavt [] scan for scope " scope))
          (is (= expected-eids (into #{} (map (comp first :components)) live-eavt))
              (str "only drawn entities read via :eavt [e] for scope " scope))
          (is (every? #(and (= :aevt (:index %)) (= 1 (count (:components %))))
                      (filter #(and (not (:history? %)) (= :aevt (:index %))) datom-reads)))))
      (testing "empty session short-circuits before history and per-entity :eavt reads"
        (let [{:keys [result reads]} (with-caller-reads #(graph/graph db {:session "run-empty"}))]
          (is (= [] (:turns result) (:entities result) (:edges result)))
          (is (not-any? #(= :eavt (:index %)) (filter #(= :datoms (:op %)) reads)))))
      (testing "as-of before memory/install succeeds without querying :memory.* attributes"
        (let [t-vocab (dec (:t (first turns)))
              ;; find bootstrap or vocab t (t <= 2 has no :memory/* attributes)
              {:keys [result reads]} (with-caller-reads #(graph/graph db {:as-of 2}))
              aevt-attrs (into #{} (comp (filter #(= :aevt (:index %)))
                                         (map (comp first :components)))
                               reads)]
          (is (= [] (:sessions result) (:entities result) (:edges result)))
          (is (not-any? #(= "memory" (namespace %)) aevt-attrs))
          (is (< t-vocab t1) "sanity check")))))
  (testing "empty store and non-memory store with fully-retracted entity"
    (let [empty-conn (fresh-conn)
          {:keys [result reads]} (with-caller-reads #(graph/graph (api/db empty-conn) {}))]
      (is (= 1 (:t result)))
      (is (= [] (:sessions result) (:entities result) (:edges result)))
      (is (not-any? #(and (not (:history? %)) (= :eavt (:index %)))
                    (filter #(= :datoms (:op %)) reads))))
    (let [conn (fresh-conn)]
      (api/transact conn [[:db/add "a" :db/ident :item/name]
                          [:db/add "a" :db/valueType :db.type/string]
                          [:db/add "a" :db/cardinality :db.cardinality/one]])
      (let [r1 (api/transact conn [{:db/id "x" :item/name "ephemeral"}])
            x (get-in r1 [:tempids "x"])
            _ (api/transact conn [[:db/retract x :item/name "ephemeral"]])
            {:keys [result reads]} (with-caller-reads #(graph/graph (api/db conn) {}))
            aevt-attrs (into #{} (comp (filter #(= :aevt (:index %)))
                                       (map (comp first :components)))
                             reads)]
        (is (= [] (:sessions result)))
        (is (every? #(nil? (:session %)) (:turns result)))
        (is (= [{:id (str "e" x) :label (str "e" x) :kind nil}] (:entities result)))
        (is (not-any? #(= "memory" (namespace %)) aevt-attrs))
        (is (not-any? #(and (not (:history? %)) (= :eavt (:index %)) (= [] (:components %)))
                      (filter #(= :datoms (:op %)) reads)))))))

(deftest cap-counts-distinct-entities-not-datom-multiplicity
  (let [conn (fresh-conn)]
    (api/transact conn [[:db/add "a" :db/ident :item/tag]
                        [:db/add "a" :db/valueType :db.type/string]
                        [:db/add "a" :db/cardinality :db.cardinality/many]])
    ;; 1 turn + 2 entities (3 nodes total), but 20 datoms across them
    (api/transact conn (into []
                             (for [e ["e1" "e2"]
                                   i (range 10)]
                               [:db/add e :item/tag (str "tag-" i)])))
    (let [g (graph/graph (api/db conn) {:cap 5})]
      (is (= 2 (count (:entities g))))
      (is (pos? (count (:turns g)))))))
