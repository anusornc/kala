(ns kala.httpd
  "The web apps' shared HTTP plumbing: a tiny JSON writer whose values
   render as pr-str'd EDN — the presentation language end to end — the
   response and query-param helpers, the static-file handler, and the
   endpoint wrapper that turns any ex-info into the project's error
   envelope, kinds and all. JDK's built-in HttpServer only; zero
   dependencies beyond org.clojure/clojure.

   The EDN→JSON mapping, the contract both web apps build on:

   - an endpoint returns {:m {...} :status ...}; the handler unwraps it,
     so the body IS the :m map (never a {\"m\": ...} wrapper),
   - the handler owns the success envelope's :ok flag — it injects
     {:ok true} ahead of the endpoint's own keys; endpoints never
     write it,
   - keywords serialize as strings that keep the leading colon
     (\":assert\", \":dev/title\") — EDN on the wire; booleans are JSON
     lowercase, nil is null, maps serialize as nested JSON objects, and
     every other value (keywords among them) falls through to pr-str,
   - a set serializes as a JSON array in pr-str order, and a map key
     that is neither keyword nor string renders as its pr-str — neither
     occurs in the apps' envelopes today; both render instead of
     throwing mid-response,
   - so error-envelope :data is a nested JSON object whose LEAF values
     are still pr-str'd EDN strings."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler]
           [java.io ByteArrayOutputStream]
           [java.net URI URLDecoder]
           [java.nio.charset StandardCharsets]))

(def ^:private max-body-bytes (* 1024 1024))

(defn jlit ^String [^String s]
  (let [sb (StringBuilder. (+ (.length s) 8))]
    (.append sb \")
    (dotimes [i (.length s)]
      (let [ch (.charAt s i)
            code (int ch)]
        (case ch
          \\ (.append sb "\\\\")
          \" (.append sb "\\\"")
          \backspace (.append sb "\\b")
          \formfeed (.append sb "\\f")
          \newline (.append sb "\\n")
          \return (.append sb "\\r")
          \tab (.append sb "\\t")
          (if (< code 0x20)
            (.append sb (String/format java.util.Locale/ROOT "\\u%04x" (to-array [code])))
            (.append sb ch)))))
    (.append sb \")
    (.toString sb)))

(declare jval)

(defn- ^:private key-str ^String [k]
  (cond
    (keyword? k) (name k)
    (string? k) k
    :else (pr-str k)))

(defn- ^:private jval [v]
  (cond
    (instance? Boolean v) (str v)
    (instance? Double v) (if (Double/isFinite ^double v) (str v) "null")
    (instance? Float v) (if (Float/isFinite ^float v) (str v) "null")
    (ratio? v) (str (double v))
    (number? v) (str v)
    (string? v) (jlit v)
    (sequential? v) (str "[" (str/join "," (map jval v)) "]")
    (set? v) (str "[" (str/join "," (map jval (sort-by pr-str v))) "]")
    (map? v) (str "{" (str/join "," (map (fn [[k x]]
                                           (str (jlit (key-str k)) ":" (jval x)))
                                         v)) "}")
    (nil? v) "null"
    :else (jlit (pr-str v))))

(defn jobj ^String [m]
  (str "{" (str/join "," (map (fn [[k v]] (str (jlit (key-str k)) ":" (jval v))) m)) "}"))

(defn body-text
  "Read the UTF-8 request body up to max-bytes (default 1 MiB), raising
   :httpd/body-too-large (HTTP 413) if exceeded."
  (^String [^HttpExchange ex] (body-text ex max-body-bytes))
  (^String [^HttpExchange ex max-bytes]
   (let [in (.getRequestBody ex)
         out (ByteArrayOutputStream.)
         buf (byte-array 4096)]
     (loop [total 0]
       (let [n (.read in buf)]
         (if (neg? n)
           (.toString out "UTF-8")
           (let [next-total (+ total n)]
             (when (> next-total max-bytes)
               (throw (ex-info "Request body exceeds maximum allowed size"
                               {:kala/error :httpd/body-too-large
                                :status 413
                                :max-bytes max-bytes})))
             (.write out buf 0 n)
             (recur next-total))))))))

(defn respond! [^HttpExchange ex status ^String ctype ^String body]
  (let [bytes (.getBytes body StandardCharsets/UTF_8)]
    (.add (.getResponseHeaders ex) "Content-Type" ctype)
    (.sendResponseHeaders ex status (alength bytes))
    (doto (.getResponseBody ex)
      (.write bytes)
      (.close))))

(defn respond-json! [^HttpExchange ex status m]
  (respond! ex status "application/json; charset=utf-8" (jobj m)))

(defn parse-params
  "A raw query string decoded: keyword keys, URL-decoded values (+ reads
   as a space, per the query-string convention). A pair without '=' has
   an empty value; a malformed escape raises, and the endpoint wrapper
   turns that into the 400 error envelope."
  [^String query]
  (into {}
        (for [pair (str/split (or query "") #"&")
              :when (pos? (.length pair))
              :let [[k v] (str/split pair #"=" 2)]
              :when (seq k)]
          [(keyword (URLDecoder/decode k "UTF-8"))
           (URLDecoder/decode (or v "") "UTF-8")])))

(defn params [^HttpExchange ex]
  (parse-params (.. ex getRequestURI getQuery)))

(def ^:private loopback-hosts #{"127.0.0.1" "localhost" "[::1]" "::1"})

(defn- loopback-host-header? [^String host]
  (when (string? host)
    (let [h (str/lower-case (str/trim host))]
      (cond
        (str/starts-with? h "[::1]")
        (boolean (re-matches #"\[::1\](?::\d+)?" h))
        :else
        (let [[hostname port] (str/split h #":" 2)]
          (and (contains? #{"127.0.0.1" "localhost"} hostname)
               (or (nil? port) (boolean (re-matches #"\d+" port)))))))))

(defn- loopback-origin? [^String origin]
  (try
    (let [u (URI. origin)
          scheme (some-> (.getScheme u) str/lower-case)
          host (some-> (.getHost u) str/lower-case)]
      (and (= "http" scheme)
           (contains? loopback-hosts host)))
    (catch Exception _ false)))

(defn- check-loopback-request!
  "Reject DNS rebinding (non-loopback Host) and cross-origin browser CSRF
   (non-loopback Origin or cross-site Sec-Fetch-Site)."
  [^HttpExchange ex]
  (let [hdrs (.getRequestHeaders ex)
        host (.getFirst hdrs "Host")
        origin (.getFirst hdrs "Origin")
        fetch-site (.getFirst hdrs "Sec-Fetch-Site")]
    (when (and host (not (loopback-host-header? host)))
      (throw (ex-info "Forbidden Host header"
                      {:kala/error :httpd/forbidden :status 403 :host host})))
    (when (and origin (not (loopback-origin? origin)))
      (throw (ex-info "Forbidden Origin header"
                      {:kala/error :httpd/forbidden :status 403 :origin origin})))
    (when (and fetch-site
               (not (contains? #{"same-origin" "none"} (str/lower-case (str/trim fetch-site)))))
      (throw (ex-info "Forbidden cross-site request"
                      {:kala/error :httpd/forbidden :status 403 :fetch-site fetch-site})))))

(defn static-handler
  "The root HttpHandler of a web app: serves the whitelist map
   {path [resource content-type]} off the classpath (resource names are
   bare — the app's static dir is a classpath root), 404s misses and
   absent resources, wraps read failures in the 500 plain-text
   response, and always closes the exchange."
  [served]
  (reify HttpHandler
    (handle [_ ex]
      (try
        (check-loopback-request! ex)
        (let [[resource ctype] (get served (.. ex getRequestURI getPath))
              src (some-> resource io/resource)]
          (if src
            (respond! ex 200 ctype (slurp src :encoding "UTF-8"))
            (respond! ex 404 "text/plain; charset=utf-8" "not found")))
        (catch clojure.lang.ExceptionInfo e
          (respond! ex (or (:status (ex-data e)) 403)
                    "text/plain; charset=utf-8" (.getMessage e)))
        (catch Throwable t
          (println :STATIC-ERR (.getMessage t))
          (respond! ex 500 "text/plain; charset=utf-8"
                    (str "static error: " (.getMessage t))))
        (finally (.close ex))))))

(defn handler
  "Wrap an endpoint fn: it receives [deps exchange parsed-params] — deps
   is whatever the app passes (typically its state atom), so the
   endpoint table is constructible — and testable — without a booted
   server; it returns a response map whose :m is the envelope and
   :status the optional HTTP status. The wrapper enforces loopback Host /
   same-origin CSRF checks, optional :methods allowlist, injects the
   success envelope's {:ok true} ahead of the endpoint's own keys, and
   turns any ex-info into the project's error envelope over the wire."
  ([endpoint-fn deps] (handler endpoint-fn deps nil))
  ([endpoint-fn deps {:keys [fallback-kind methods]}]
   (reify HttpHandler
    ;; no arg hints here: inside reify the compiler treats hinted args'
    ;; interop as Object and rejects it for this void method — the try/
    ;; finally shape is the one that compiles clean
    (handle [_ ex]
      (try
        (check-loopback-request! ex)
        (when (and methods (not (contains? methods (.getRequestMethod ex))))
          (throw (ex-info (str "Method not allowed: " (.getRequestMethod ex))
                          {:kala/error :httpd/method-not-allowed
                           :status 405
                           :method (.getRequestMethod ex)})))
        (let [{:keys [status m]} (endpoint-fn deps ex (params ex))]
          (respond-json! ex (or status 200) (into {:ok true} m)))
        (catch clojure.lang.ExceptionInfo e
          (let [d (ex-data e)
                http-status (or (:status d) 400)]
            (respond-json! ex http-status
                           {:ok false
                            :kind (:kala/error d)
                            :message (.getMessage e)
                            :data (dissoc d :kala/error :status)})))
        (catch Throwable e
          (println :ENDPOINT-ERR (.getMessage e))
          (.printStackTrace e)
          (respond-json! ex 400 {:ok false
                                 :kind (or fallback-kind :httpd/bad-request)
                                 :message (.getMessage e)}))
        (finally (.close ex)))))))
