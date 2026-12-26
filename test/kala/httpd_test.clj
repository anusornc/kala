(ns kala.httpd-test
  "The shared HTTP plumbing's contract, tested at its interface: the
   EDN→JSON mapping, the query-param decoding, the endpoint wrapper's
   envelopes (success :ok injection, ex-info error kinds, the Throwable
   fallback), and one composition slice — the monitor's real endpoint
   table driven over a real loopback HTTP server and a real client
   connection to an owned transactor (ADR-0012's client-only posture
   holds in tests too). Full-app journeys stay with the bash e2e
   scripts."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kala.client :as client]
            [kala.httpd :as httpd]
            [kala.monitor :as monitor]
            [kala.transactor :as tx])
  (:import [com.sun.net.httpserver HttpServer]
           [java.net InetSocketAddress URI]
           [java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- tmp-dir []
  (str (Files/createTempDirectory
        (str "kala-httpd-" (java.util.UUID/randomUUID))
        (make-array FileAttribute 0))))

(defn- with-server
  "Boots a real JDK HttpServer on an ephemeral loopback port around
   handler-map (path → HttpHandler), runs f with the port, stops."
  [handlers f]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (doseq [[path h] handlers]
      (.createContext server path h))
    (.start server)
    (try (f (.getPort (.getAddress server)))
         (finally (.stop server 0)))))

(defn- with-monitor-state
  "The monitor's real state {:conn conn :head head} where conn is a wire
   client of an owned transactor — the only conn shape the monitor ever
   holds. Stops the transactor when the test ends."
  [f]
  (let [t (tx/start! {:storage :file :path (tmp-dir) :port 0})
        conn (client/connect {:host "127.0.0.1" :port (:port t)})]
    (try (f (atom {:conn conn :head (atom 5)}))
         (finally ((:stop! t))))))

(defn- get!
  "GET http://127.0.0.1:<port><path>?<query> -> {:status s :body str}."
  [port path query]
  (let [client (HttpClient/newHttpClient)
        req (.. HttpRequest
                newBuilder
                (uri (URI. (str "http://127.0.0.1:" port path
                                (when (seq query) (str "?" query)))))
                GET
                build)
        resp (.send client req (HttpResponse$BodyHandlers/ofString))]
    {:status (.statusCode resp)
     :body (.body resp)}))

(deftest the-json-mapping-is-edn-on-the-wire
  (testing "keywords keep their colon; booleans are lowercase; nil is null;
            leaf values fall through to pr-str"
    (is (= (str "{\"ok\":true,\"kw\":\":assert\",\"s\":\"hi\",\"n\":3,\"none\":null,"
                "\"vec\":[1,2],\"map\":{\"inner\":true},\"ms\":1.5}")
           (httpd/jobj {:ok true :kw :assert :s "hi" :n 3 :none nil
                        :vec [1 2] :map {:inner true} :ms 1.5}))))
  (testing "a set serializes as an array in pr-str order; a map key that
            is neither keyword nor string renders as its pr-str instead
            of throwing"
    (is (= "{\"tags\":[\":alpha\",\":beta\"],\"42\":1}"
           (httpd/jobj {:tags #{:beta :alpha} 42 1})))))

(deftest params-decode-the-query-string
  (is (= {:a "1" :b "run&x" :c "two words" :d ""}
         (httpd/parse-params "a=1&b=run%26x&c=two+words&d")))
  (is (= {} (httpd/parse-params nil)))
  (is (= {} (httpd/parse-params "")))
  (is (= {} (httpd/parse-params "=x")) "a pair with an empty key drops"))

(deftest the-success-envelope-gets-ok-injected
  (with-server {"/x" (httpd/handler (fn [_deps _ex _params] {:m {:t 7}}) ::deps)}
    (fn [port]
      (testing "the success envelope gets {:ok true} injected ahead of the
                endpoint's own keys — endpoints never write it"
        (is (= {:status 200 :body "{\"ok\":true,\"t\":7}"}
               (get! port "/x" "")))))))

(deftest an-ex-info-becomes-the-error-envelope
  (with-server {"/x" (httpd/handler
                      (fn [_deps _ex _params]
                        (throw (ex-info "t must be an integer"
                                        {:kala/error :monitor/bad-param
                                         :t "abc"})))
                      ::deps)}
    (fn [port]
      (testing "the project's error envelope, kind and all"
        (is (= {:status 400
                :body (str "{\"ok\":false,\"kind\":\":monitor/bad-param\","
                           "\"message\":\"t must be an integer\",\"data\":{\"t\":\"abc\"}}")}
               (get! port "/x" "")))))))

(deftest a-plain-throwable-falls-back-to-the-fallback-kind
  (with-server {"/x" (httpd/handler
                      (fn [_deps _ex _params]
                        (throw (RuntimeException. "boom")))
                      ::deps
                      {:fallback-kind :web/bad-input})}
    (fn [port]
      (testing "the message only — stack-trace noise stays off the wire"
        (is (str/starts-with? (:body (get! port "/x" ""))
                              "{\"ok\":false,\"kind\":\":web/bad-input\",\"message\":\"boom\"}"))))))

(deftest the-monitor-endpoint-table-runs-on-a-real-client-conn
  ;; the composition slice: the real endpoint table over a real client
  ;; connection to an owned transactor — coercion, deps wiring,
  ;; drilldowns, envelope order — no seeded store. Live statics and full
  ;; journeys stay in monitor-e2e.sh.
  (with-monitor-state
    (fn [state]
      (let [handlers (apply hash-map (monitor/endpoint-table state))]
        (with-server handlers
          (fn [port]
            (testing "head reads the injected state, not a global"
              (is (= {:status 200 :body "{\"ok\":true,\"t\":5}"}
                     (get! port "/api/head" ""))))
            (testing "the handler's :ok injection is the envelope's first
                      key, uniformly — /api/graph used to carry it last"
              (is (str/starts-with? (:body (get! port "/api/graph" ""))
                                    "{\"ok\":true,")))
            (testing "the drilldowns answer on the same conn"
              (is (= {:status 200 :body "{\"ok\":true,\"t\":999,\"datoms\":[]}"}
                     (get! port "/api/turn" "t=999")))
              (is (= {:status 200 :body "{\"ok\":true,\"id\":999,\"trail\":[]}"}
                     (get! port "/api/entity" "id=999"))))
            (testing "bad params raise the app's kind over the wire"
              (let [{:keys [status body]} (get! port "/api/turn" "t=abc")]
                (is (= 400 status))
                (is (str/starts-with? body "{\"ok\":false,\"kind\":\":monitor/bad-param\"")))
              (is (= (str "{\"ok\":false,\"kind\":\":monitor/bad-param\","
                          "\"message\":\"id must be an entity id\",\"data\":{\"id\":\"zzz\"}}")
                     (:body (get! port "/api/entity" "id=zzz")))))
            (testing "a malformed escape in a param raises in the decode —
                      the wrapper maps any such Throwable to the fallback
                      kind's 400 envelope, pinned one deftest up"
              (is (thrown? IllegalArgumentException
                           (httpd/parse-params "t=%zz"))))))))))

(deftest parse-attach-parses-host-port-ipv6-and-colon-tokens
  (testing "valid HOST:PORT and HOST:PORT:TOKEN including colons in token"
    (let [r (monitor/parse-attach "127.0.0.1:4334")]
      (is (= {:host "127.0.0.1" :port 4334} r))
      (is (not (contains? r :token))))
    (is (= {:host "localhost" :port 1}
           (monitor/parse-attach "localhost:1")))
    (is (= {:host "tx.example.com" :port 65535}
           (monitor/parse-attach "tx.example.com:65535")))
    (is (= {:host "127.0.0.1" :port 4334 :token "secret"}
           (monitor/parse-attach "127.0.0.1:4334:secret")))
    (is (= {:host "127.0.0.1" :port 4334 :token "tok:with:colons"}
           (monitor/parse-attach "127.0.0.1:4334:tok:with:colons")))
    (is (= {:host "127.0.0.1" :port 4334 :token "a::b"}
           (monitor/parse-attach "127.0.0.1:4334:a::b")))
    (is (= {:host "127.0.0.1" :port 4334 :token ":"}
           (monitor/parse-attach "127.0.0.1:4334::"))))
  (testing "valid [IPv6]:PORT and [IPv6]:PORT:TOKEN"
    (let [r (monitor/parse-attach "[::1]:4334")]
      (is (= {:host "::1" :port 4334} r))
      (is (not (contains? r :token))))
    (is (= {:host "2001:db8::1" :port 4334 :token "secret"}
           (monitor/parse-attach "[2001:db8::1]:4334:secret")))
    (is (= {:host "::1" :port 4334 :token "tok:with:colons"}
           (monitor/parse-attach "[::1]:4334:tok:with:colons")))
    (is (= {:host "::1" :port 4334 :token "a::b"}
           (monitor/parse-attach "[::1]:4334:a::b"))))
  (testing "malformed attach targets raise :monitor/bad-arg instead of NPE"
    (doseq [bad [nil "" "   "
                 "127.0.0.1" "[::1]"
                 ":4334" " :4334" "[]:4334" "[   ]:4334" "[ ::1]:4334" "127.0.0.1 :4334"
                 "::1:4334" "fe80::1:4334" "2001:db8::1:4334"
                 "[::1:4334" "::1]:4334" "foo]:4334" "[::1]4334"
                 "127.0.0.1:0" "127.0.0.1:-1" "127.0.0.1:65536" "127.0.0.1:abc"
                 "127.0.0.1:" "127.0.0.1:+4334"
                 "[::1]:0" "[::1]:65536" "[::1]:abc" "[::1]:"
                 "127.0.0.1:4334:" "[::1]:4334:"]]
      (let [ex (try (monitor/parse-attach bad) nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "expected ex-info for " (pr-str bad)))
        (is (= :monitor/bad-arg (:kala/error (ex-data ex)))
            (str "expected :monitor/bad-arg for " (pr-str bad)))))))

(deftest attach-with-colon-token-connects-to-live-transactor
  (let [token "tok:with:colons"
        t (tx/start! {:storage :memory :port 0 :token token})]
    (try
      (let [opts (monitor/parse-attach (str "127.0.0.1:" (:port t) ":" token))
            conn (client/connect opts)]
        (try
          (is (= token (:token opts)))
          (let [state (atom {:conn conn :head (atom 1)})
                handlers (apply hash-map (monitor/endpoint-table state))]
            (with-server handlers
              (fn [port]
                (let [{:keys [status body]} (get! port "/api/graph" "")]
                  (is (= 200 status))
                  (is (str/starts-with? body "{\"ok\":true,"))))))
          (finally
            (client/close conn))))
      (let [bad-opts (monitor/parse-attach (str "127.0.0.1:" (:port t) ":tok"))
            ex (try (client/connect bad-opts) nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex))
        (is (= :protocol/unauthorized (:kala/error (ex-data ex)))))
      (finally
        ((:stop! t))))))

(deftest json-escaping-handles-control-chars-ratios-and-non-finite-floats
  (is (= "{\"s\":\"a\\u001bb\\u0000\\b\\f\",\"r\":0.5,\"nan\":null,\"inf\":null}"
         (httpd/jobj {:s "a\u001bb\u0000\b\f" :r 1/2 :nan Double/NaN :inf Double/POSITIVE_INFINITY}))))

(deftest httpd-blocks-cross-origin-csrf-dns-rebinding-and-wrong-methods
  (with-server {"/mut" (httpd/handler (fn [_ _ _] {:m {:done true}}) ::deps {:methods #{"POST"}})}
    (fn [port]
      (let [client (HttpClient/newHttpClient)
            send! (fn [method headers]
                    (let [b (.. HttpRequest newBuilder
                                (uri (URI. (str "http://127.0.0.1:" port "/mut"))))]
                      (doseq [[k v] headers]
                        (.header b k v))
                      (if (= method "POST")
                        (.POST b (java.net.http.HttpRequest$BodyPublishers/ofString "[]"))
                        (.GET b))
                      (.send client (.build b) (HttpResponse$BodyHandlers/ofString))))]
        (testing "wrong HTTP method returns 405"
          (is (= 405 (.statusCode (send! "GET" [])))))
        (testing "cross-origin Origin header returns 403"
          (is (= 403 (.statusCode (send! "POST" [["Origin" "https://evil.example"]])))))
        (testing "cross-site Sec-Fetch-Site header returns 403"
          (is (= 403 (.statusCode (send! "POST" [["Sec-Fetch-Site" "cross-site"]])))))
        (testing "same-origin loopback POST succeeds"
          (is (= 200 (.statusCode (send! "POST" [["Origin" (str "http://127.0.0.1:" port)]
                                                 ["Sec-Fetch-Site" "same-origin"]])))))))))

(deftest monitor-cli-and-missing-param-validation
  (testing "parse-args rejects --attach --seed, both --store and --attach, and bad --port"
    (doseq [bad [["--attach" "127.0.0.1:4334" "--seed"]
                 ["--store" "/tmp/x" "--attach" "127.0.0.1:4334"]
                 ["--store" "/tmp/x" "--port" "abc"]
                 ["--store" "/tmp/x" "--port" "0"]]]
      (let [ex (try (#'monitor/parse-args bad) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (pr-str bad))
        (is (= :monitor/bad-arg (:kala/error (ex-data ex))) (pr-str bad)))))
  (testing "missing ?id or ?t returns 400 :monitor/bad-param instead of NPE"
    (with-monitor-state
      (fn [state]
        (let [handlers (apply hash-map (monitor/endpoint-table state))]
          (with-server handlers
            (fn [port]
              (let [r1 (get! port "/api/entity" "")
                    r2 (get! port "/api/turn" "")]
                (is (= 400 (:status r1)))
                (is (str/includes? (:body r1) ":monitor/bad-param"))
                (is (= 400 (:status r2)))
                (is (str/includes? (:body r2) ":monitor/bad-param"))))))))))
