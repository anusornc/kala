(ns kala.monitor
  "The monitor: kala's second web app — a client-mode UI drawing a store's
   transactions as a knowledge graph of entity and turn nodes (ADR-0012).

   The monitor speaks client mode and nothing else: every read travels the
   wire to a live transactor, and the peer path does not exist in this
   namespace. Its main either starts an owned transactor on a store
   directory (connecting to it over loopback like any other client) or
   attaches to a running transactor. A monitor without a transactor shows
   nothing — starting one on the target store is the documented
   prerequisite.

   Run:
     clojure -M:monitor --store PATH [--seed] [--port N]
     clojure -M:monitor --attach HOST:TXPORT[:TOKEN] [--port N]

   A kala.backup log export is viewed by restoring it into a fresh store
   directory first (docs/backup-and-migration.md) and pointing --store at
   that; --seed records a small deterministic memory store through the
   client connection. The serving surface is read-only: the
   HTTP endpoints are graph reads, a head ping, and the per-turn and
   per-entity drilldowns — no transacts.

   Same posture as the web demo: EDN stays the presentation language
   inside JSON envelopes, the server binds 127.0.0.1 only, and tx-data is
   not accepted here (ADR-0004's trust note a fortiori — this app reads)."
  (:require [clojure.string :as str]
            [kala.api :as api]
            [kala.client :as client]
            [kala.core :as core]
            [kala.httpd :as httpd]
            [kala.memory :as memory]
            [kala.monitor.graph :as graph]
            [kala.transactor :as transactor])
  (:import [com.sun.net.httpserver HttpServer]
           [java.net InetSocketAddress]
           [java.util.concurrent Executors]))

;; ---- state -----------------------------------------------------------------

(defonce state (atom {:conn nil :head (atom 0)}))

;; ---- param readers ---------------------------------------------------------------

(defn- opt-int
  "A numeric query parameter: absent means nil, otherwise it must satisfy
   pred — anything else raises the monitor's bad-param kind."
  [k v pred what]
  (when (some? v)
    (or (let [n (parse-long v)] (when (and n (pred n)) n))
        (core/err :monitor/bad-param
                  (str (name k) " must be " what)
                  {k v}))))

;; ---- endpoints --------------------------------------------------------------------

;; every endpoint receives the app's state atom (wired by endpoint-table
;; below) instead of reading the global, so the table is testable without
;; a booted server

(defn- endpoint-graph
  "GET /api/graph?as-of=&session=&window=&cap= — the whole graph payload,
   derived through kala.monitor.graph. :session is a :memory.session/id
   string; an as-of below the compaction base surfaces the store's own
   :db/pruned-t kind."
  [state _ {:keys [as-of session window cap]}]
  (let [scope {:as-of (opt-int :as-of as-of nat-int? "a t (non-negative integer)")
               :session (when (seq session) session)
               :window (opt-int :window window pos-int? "a positive integer")
               :cap (opt-int :cap cap pos-int? "a positive integer")}
        db (api/db (:conn @state))]
    {:m (graph/graph db scope)}))

(defn- endpoint-head
  "GET /api/head — the t the listener last saw committed. Follow polls
   this; a change means a new turn to fetch."
  [state _ _]
  {:m {:t @(:head @state)}})

(defn- endpoint-turn
  "GET /api/turn?t=&as-of= — the datoms one turn transacted, from history:
   the click-through for a turn node (derived through kala.monitor.graph)."
  [state _ {:keys [t as-of]}]
  (let [t (or (opt-int :t t nat-int? "a t (non-negative integer)")
              (core/err :monitor/bad-param "t is required" {:t t}))
        as-of (opt-int :as-of as-of nat-int? "a t (non-negative integer)")
        db (cond-> (api/db (:conn @state)) as-of (api/as-of as-of))]
    {:m {:t t :datoms (graph/turn-datoms db t)}}))

(defn- endpoint-entity
  "GET /api/entity?id=&as-of= — the correction trail of one entity: every
   assert and retract it ever received, each row [t attr value added session]
   attributed to the turn that wrote it and that turn's session (derived
   through kala.monitor.graph). The id is a raw entity id or the graph's
   node-id form (e<eid>)."
  [state _ {:keys [id as-of]}]
  (let [eid (or (when (string? id) (parse-long id))
                (when (and (string? id) (str/starts-with? id "e"))
                  (parse-long (subs id 1)))
                (core/err :monitor/bad-param
                          "id must be an entity id" {:id id}))
        as-of (opt-int :as-of as-of nat-int? "a t (non-negative integer)")
        db (cond-> (api/db (:conn @state)) as-of (api/as-of as-of))]
    {:m {:id eid :trail (graph/entity-trail db eid)}}))

(defn- endpoint-sessions
  "GET /api/sessions — the session menu: every memory session of the
   store with its turn count."
  [state _ _]
  (let [db (api/db (:conn @state))
        sessions (->> (api/q '[:find ?s ?id (count ?tx)
                               :where
                               [?tx :memory/session ?s]
                               [?s :memory.session/id ?id]]
                             db)
                      (mapv (fn [[s id n]] {:id s :label id :turns n}))
                      (sort-by :label))]
    {:m {:sessions sessions}}))

(defn endpoint-table
  "The monitor's routing table over its state atom {:conn conn :head head}
   — path → HttpHandler. -main wires these onto the server; tests drive
   them directly over a plain conn — no booted store. The static
   whitelist lives here too (web/monitor is a classpath root, so
   resource names are bare)."
  [state]
  ["/" (httpd/static-handler {"/" ["index.html" "text/html; charset=utf-8"]
                              "/index.html" ["index.html" "text/html; charset=utf-8"]
                              "/monitor.js" ["monitor.js" "application/javascript; charset=utf-8"]
                              "/monitor.css" ["monitor.css" "text/css; charset=utf-8"]
                              "/graph-view.js" ["graph-view.js" "application/javascript; charset=utf-8"]
                              "/graph-view.css" ["graph-view.css" "text/css; charset=utf-8"]})
   "/api/graph" (httpd/handler endpoint-graph state {:methods #{"GET"}})
   "/api/head" (httpd/handler endpoint-head state {:methods #{"GET"}})
   "/api/turn" (httpd/handler endpoint-turn state {:methods #{"GET"}})
   "/api/entity" (httpd/handler endpoint-entity state {:methods #{"GET"}})
   "/api/sessions" (httpd/handler endpoint-sessions state {:methods #{"GET"}})])

;; ---- main ---------------------------------------------------------------------------

(defn- seed!
  "A deterministic memory store recorded THROUGH THE CLIENT CONNECTION —
   the monitor's own posture (client mode, one writer) even while seeding:
   a vocabulary, two sessions, five turns with a correction, a ref, and a
   citation. Lands at t=10 on a fresh store."
  [conn]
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
  (memory/session conn {:id "run-a"})
  (memory/session conn {:id "run-b"})
  (let [t1 (memory/record conn "run-a" [{:db/id "p1" :dev/title "Ada"
                                         :dev/note "analytical engine"}])
        p1 (get-in t1 [:tempids "p1"])
        _ (memory/record conn "run-a" [{:db/id p1 :dev/title "Ada Lovelace"}])
        t3 (memory/record conn "run-a" [{:db/id p1 :dev/note "difference engine"}])
        _ (memory/record conn "run-b" [{:db/id "p2" :dev/title "Bob"}
                                       {:db/id "p2" :dev/ref p1}])
        _ (memory/record conn "run-b" [{:db/id "n1" :dev/note "derived"
                                        :memory/source (:tx t3)}])])
  :seeded)

(defn- parse-args
  "The two connection postures plus the knobs:
     --store PATH    start an owned transactor on this store directory
     --attach H:P:T  attach to a running transactor (token optional)
     --seed          record the deterministic fixture (with --store only)
     --port N        the monitor's UI port (default 8091)"
  [args]
  (let [m (loop [args args
                 m {:port 8091}]
            (if-let [a (first args)]
              (cond
                (= a "--store")
                (let [v (second args)]
                  (when-not (and (string? v) (not (str/blank? v)))
                    (core/err :monitor/bad-arg "--store requires a path" {}))
                  (recur (nnext args) (assoc m :store v)))

                (= a "--attach")
                (let [v (second args)]
                  (when-not (and (string? v) (not (str/blank? v)))
                    (core/err :monitor/bad-arg "--attach requires HOST:PORT[:TOKEN]" {}))
                  (recur (nnext args) (assoc m :attach v)))

                (= a "--seed")
                (recur (next args) (assoc m :seed true))

                (= a "--port")
                (let [raw (second args)
                      p (when (string? raw) (parse-long raw))]
                  (when-not (and p (<= 1 p 65535))
                    (core/err :monitor/bad-arg "--port must be an integer between 1 and 65535" {:port raw}))
                  (recur (nnext args) (assoc m :port p)))

                :else
                (core/err :monitor/bad-arg (str "unknown argument " a) {:arg a}))
              m))]
    (when (and (:store m) (:attach m))
      (core/err :monitor/bad-arg "pass either --store or --attach, not both" {}))
    (when (and (:seed m) (:attach m))
      (core/err :monitor/bad-arg "--seed is only allowed with --store, never with --attach" {}))
    m))

(defn parse-attach
  "Parse an --attach target of the form HOST:PORT, HOST:PORT:TOKEN,
   [IPv6]:PORT, or [IPv6]:PORT:TOKEN into {:host host :port port} (plus
   :token when present). Tokens may contain ':'; host must be non-blank
   without whitespace, port must be 1..65535, and a ':' token separator
   must be followed by a non-empty token."
  [s]
  (when-not (and (string? s) (not (str/blank? s)))
    (core/err :monitor/bad-arg
              "attach must be HOST:PORT[:TOKEN] or [IPv6]:PORT[:TOKEN]"
              {:attach s}))
  (let [s ^String s
        [host port-str token]
        (if (str/starts-with? s "[")
          (if-let [[_ h p tok] (re-matches #"\[([^\[\]]+)\]:([^:]+)(?::(.*))?" s)]
            [h p tok]
            (core/err :monitor/bad-arg
                      "malformed bracketed attach target; expected [IPv6]:PORT[:TOKEN]"
                      {:attach s}))
          (if-let [[_ h p tok] (re-matches #"([^:\[\]]+):([^:]+)(?::(.*))?" s)]
            [h p tok]
            (core/err :monitor/bad-arg
                      "attach must be HOST:PORT[:TOKEN] or [IPv6]:PORT[:TOKEN]"
                      {:attach s})))]
    (when (or (str/blank? host) (re-find #"\s" host))
      (core/err :monitor/bad-arg
                "attach host must not be blank or contain whitespace"
                {:attach s}))
    (let [port (when (re-matches #"\d+" port-str)
                 (parse-long port-str))]
      (when-not (and port (<= 1 port 65535))
        (core/err :monitor/bad-arg
                  "attach port must be an integer between 1 and 65535"
                  {:attach s :port port-str}))
      (when (and (some? token) (empty? token))
        (core/err :monitor/bad-arg
                  "attach token after ':' must not be empty"
                  {:attach s}))
      (cond-> {:host host :port port}
        (some? token) (assoc :token token)))))

(defn -main [& args]
  (let [{:keys [store attach seed port]} (parse-args args)
        ;; connect: own a transactor over the store, or ride a running one
        [conn tx-host tx-port stop-transactor]
        (cond
          store
          (let [t (transactor/start! {:storage :file :path store :port 0})]
            [(client/connect {:host "127.0.0.1" :port (:port t)})
             "127.0.0.1"
             (:port t)
             (:stop! t)])
          attach
          (let [{:keys [host port] :as opts} (parse-attach attach)]
            [(client/connect opts)
             host
             port
             nil])
          :else
          (throw (ex-info "give the monitor a store (--store PATH) or a transactor (--attach HOST:PORT[:TOKEN])"
                          {:kala/error :monitor/bad-arg})))
        head (atom (:t (client/db conn)))
        listener (client/listen conn
                                (fn [{:keys [notification t]}]
                                  (when (= :tx-completed notification)
                                    (reset! head t))))]
    (when seed (seed! conn) (reset! head (:t (client/db conn))))
    (reset! state {:conn conn :head head})
    (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" (int port)) 0)
          pool (Executors/newFixedThreadPool 16)
          table (partition 2 (endpoint-table state))]
      (doseq [[path h] table]
        (.createContext server path h))
      (.setExecutor server pool)
      (.addShutdownHook (Runtime/getRuntime)
                        (Thread. ^Runnable
                                 #(do
                                    (try (.stop server 0) (catch Throwable _))
                                    (try (.shutdownNow pool) (catch Throwable _))
                                    (try ((:stop! listener)) (catch Throwable _))
                                    (try (client/close conn) (catch Throwable _))
                                    (when stop-transactor
                                      (try (stop-transactor) (catch Throwable _))))))
      (.start server)
      (println "Kala monitor → http://127.0.0.1:" port)
      (println "transactor →" (str tx-host ":") tx-port (when stop-transactor "(owned)"))
      @(promise))))
