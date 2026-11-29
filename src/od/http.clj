(ns od.http
  "Every HTTP request Object Desktop makes goes through here, so it behaves
  as a well-mannered client everywhere, and meets the terms of services
  like MET Norway's api.met.no (https://api.met.no/doc/TermsOfService):

  - an identifying User-Agent with the application, its version, and a
    contact address (the project page, plus OD_CONTACT if set);
  - gzip and deflate accepted and decoded;
  - redirects followed, but only to hosts the caller allows;
  - at most one request every 100 ms per host (well under MET's 20/s);
  - after a 429 (too many requests), no more requests to that host until
    Retry-After has passed (10 minutes if not given);
  - responses cached on disk: nothing is fetched again before its Expires
    (or Cache-Control max-age) time, and after that the request is
    conditional (If-Modified-Since / If-None-Match), so unchanged data
    isn't downloaded again; requests carrying credentials are cached in
    memory only, never written to disk;
  - 203 (a deprecated API version) is reported as a warning;
  - for MET Norway hosts, lat and lon are truncated to 4 decimals and
    altitude to whole metres, as their terms require."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [od.registry :as reg])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [java.net URI URLDecoder URLEncoder]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.security MessageDigest]
           [java.time Duration ZonedDateTime]
           [java.time.format DateTimeFormatter]
           [java.util.zip GZIPInputStream InflaterInputStream]))

(def app-name "ObjectDesktop")
(def app-version "0.8.0")
(def project-url "https://github.com/Mammux/objdesktop")

(def ^:dynamic *cache-dir*
  "Where cached responses are kept. main sets it next to the store file."
  (io/file (or (System/getProperty "od.data-dir")
               (str (io/file (System/getProperty "user.home") ".object-desktop")))
           "http-cache"))

(def ^:dynamic *contact*
  "Extra contact details for the User-Agent (an email address), from OD_CONTACT."
  nil)

(def min-interval-ms 100)
(def default-backoff-s 600)
(def max-redirects 5)

(defn- refuse [msg] (throw (reg/user-error msg)))

(defn user-agent []
  (let [contact (or *contact* (System/getenv "OD_CONTACT"))]
    (str app-name "/" app-version " (+" project-url
         (when-not (str/blank? contact) (str "; " (str/trim contact)))
         ")")))

;; ---------------------------------------------------------------- host policies

(defn met-host? [host] (boolean (re-find #"(^|\.)met\.no$" (str host))))

(defn- truncate-decimals [v n]
  (if-let [[_ int-part frac] (re-matches #"(-?\d+)\.(\d+)" v)]
    (cond (zero? n) int-part
          (> (count frac) n) (str int-part "." (subs frac 0 n))
          :else v)
    v))

(defn- rewrite-query [^URI uri f]
  (if-let [q (.getRawQuery uri)]
    (let [q2 (str/join "&" (for [pair (str/split q #"&")
                                 :let [[k v] (str/split pair #"=" 2)]]
                             (if (some? v)
                               (str k "=" (URLEncoder/encode (f (URLDecoder/decode k "UTF-8") (URLDecoder/decode v "UTF-8")) "UTF-8"))
                               pair)))]
      (URI. (str (.getScheme uri) "://" (.getRawAuthority uri) (.getRawPath uri) "?" q2
                 (when (.getRawFragment uri) (str "#" (.getRawFragment uri))))))
    uri))

(defn normalize
  "Apply host rules to a URI. MET Norway: lat/lon at most 4 decimals,
  altitude in whole metres."
  [^URI uri]
  (if (met-host? (.getHost uri))
    (rewrite-query uri (fn [k v]
                         (case k
                           ("lat" "lon") (truncate-decimals v 4)
                           "altitude" (truncate-decimals v 0)
                           v)))
    uri))

;; ---------------------------------------------------------------- pacing

(defonce ^:private last-request (atom {}))
(defonce ^:private backoff-until (atom {}))
(def ^:private pace-lock (Object.))

(defn- authority [^URI uri] (str (.getHost uri) ":" (.getPort uri)))

(defn- pace!
  "Wait so requests to one host are at least min-interval-ms apart."
  [^URI uri]
  (locking pace-lock
    (let [k (authority uri)
          wait (- (+ (get @last-request k 0) min-interval-ms) (System/currentTimeMillis))]
      (when (pos? wait) (Thread/sleep wait))
      (swap! last-request assoc k (System/currentTimeMillis)))))

(defn- check-backoff! [^URI uri]
  (when-let [until (get @backoff-until (authority uri))]
    (when (< (System/currentTimeMillis) until)
      (refuse (str (.getHost uri) " asked us to slow down (429). No requests are sent to it until "
                   (java.util.Date. (long until)) ".")))))

(defn- start-backoff! [^URI uri retry-after]
  (let [s (or (some-> retry-after str/trim not-empty parse-long) default-backoff-s)]
    (swap! backoff-until assoc (authority uri) (+ (System/currentTimeMillis) (* 1000 (max s 1))))
    s))

(defn reset-pacing!
  "Forget pacing and backoff state (for tests)."
  []
  (reset! last-request {})
  (reset! backoff-until {}))

;; ---------------------------------------------------------------- cache

(defonce ^:private memory-cache (atom {}))

(defn- sha256 [^String s]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (apply str (map #(format "%02x" %) (.digest md (.getBytes s "UTF-8"))))))

(def ^:private credential-headers #{"authorization" "x-api-key" "cookie"})

(defn- credentials? [headers]
  (some #(credential-headers (str/lower-case (key %))) headers))

(defn- cache-key [^URI uri headers]
  ;; credentials are part of the key (hashed), so different accounts don't share answers
  (sha256 (str uri "\n" (str/join "\n" (sort (for [[k v] headers :when (credential-headers (str/lower-case k))]
                                                   (str (str/lower-case k) ":" (sha256 (str v)))))))))

(defn- cache-file [k] (io/file *cache-dir* (str k ".edn")))

(defn- cache-get [k on-disk?]
  (or (get @memory-cache k)
      (when on-disk?
        (let [f (cache-file k)]
          (when (.isFile f)
            (try (edn/read-string (slurp f :encoding "UTF-8")) (catch Exception _ nil)))))))

(defn- cache-put! [k entry on-disk?]
  (swap! memory-cache assoc k entry)
  (when on-disk?
    (try
      (let [f (cache-file k) tmp (io/file (str f ".tmp"))]
        (io/make-parents f)
        (binding [*print-length* nil *print-level* nil]
          (spit tmp (pr-str entry) :encoding "UTF-8"))
        (.renameTo tmp f))
      (catch Exception _ nil))))

(defn clear-memory-cache! [] (reset! memory-cache {}))

(defn- parse-http-date [s]
  (try (.toEpochMilli (.toInstant (ZonedDateTime/parse (str/trim s) DateTimeFormatter/RFC_1123_DATE_TIME)))
       (catch Exception _ nil)))

(defn- cache-control [headers]
  (let [cc (str/lower-case (or (get headers "cache-control") ""))]
    {:no-store (boolean (re-find #"no-store" cc))
     :no-cache (boolean (re-find #"no-cache" cc))
     :max-age (some-> (re-find #"max-age=(\d+)" cc) second parse-long)}))

(defn- fresh-until
  "When a response stops being fresh, by Cache-Control max-age or Expires."
  [headers now]
  (let [{:keys [max-age no-cache]} (cache-control headers)]
    (cond
      no-cache now
      max-age (+ now (* 1000 max-age))
      (get headers "expires") (or (parse-http-date (get headers "expires")) now)
      :else now)))

(defn- cacheable? [headers]
  (let [{:keys [no-store]} (cache-control headers)]
    (and (not no-store)
         (or (get headers "expires") (get headers "last-modified") (get headers "etag")
             (:max-age (cache-control headers))))))

;; ---------------------------------------------------------------- sending

(defn- decode-body [^bytes bytes headers]
  (let [enc (str/lower-case (or (get headers "content-encoding") ""))
        raw (cond
              (str/includes? enc "gzip") (with-open [in (GZIPInputStream. (ByteArrayInputStream. bytes))]
                                           (let [out (ByteArrayOutputStream.)] (io/copy in out) (.toByteArray out)))
              (str/includes? enc "deflate") (with-open [in (InflaterInputStream. (ByteArrayInputStream. bytes))]
                                              (let [out (ByteArrayOutputStream.)] (io/copy in out) (.toByteArray out)))
              :else bytes)
        charset (or (second (re-find #"(?i)charset=\"?([A-Za-z0-9_-]+)" (or (get headers "content-type") ""))) "UTF-8")]
    (String. ^bytes raw (try (java.nio.charset.Charset/forName charset)
                             (catch Exception _ java.nio.charset.StandardCharsets/UTF_8)))))

(def ^:private client
  (delay (-> (HttpClient/newBuilder)
             (.followRedirects HttpClient$Redirect/NEVER)
             (.connectTimeout (Duration/ofSeconds 10))
             (.build))))

(defn- send! [^URI uri method headers body timeout-s]
  (let [req (-> (reduce (fn [b [k v]] (.header b k v))
                        (-> (HttpRequest/newBuilder uri)
                            (.timeout (Duration/ofSeconds (or timeout-s 120)))
                            (.method method (if body (HttpRequest$BodyPublishers/ofString body)
                                                (HttpRequest$BodyPublishers/noBody))))
                        headers)
                (.build))
        resp (.send ^HttpClient @client req (HttpResponse$BodyHandlers/ofByteArray))
        hs (into {} (for [[k vs] (.map (.headers resp))] [(str/lower-case k) (first vs)]))]
    {:status (.statusCode resp)
     :headers hs
     :body (decode-body (.body resp) hs)}))

(defn request
  "Make a request politely. url is checked with (check url) -> URI, which
  should refuse hosts that aren't allowed; redirects are checked the same
  way. opts: :method (\"GET\"), :headers, :body, :timeout-s (default 120).
  Returns {:status :headers :body :url :cached? :warnings}."
  [url check {:keys [method headers body timeout-s] :or {method "GET"}}]
  (let [get? (= "GET" method)
        headers (merge {"Accept-Encoding" "gzip, deflate"} headers {"User-Agent" (user-agent)})
        secret? (credentials? headers)]
    (loop [url url hops 0]
      (let [^URI uri (normalize (check url))
            k (cache-key uri headers)
            cached (when get? (cache-get k (not secret?)))
            now (System/currentTimeMillis)]
        (if (and cached (< now (:fresh-until cached)))
          (assoc (:response cached) :cached? true :url (str uri))
          (do
            (check-backoff! uri)
            (pace! uri)
            (let [conditional (when cached
                                (cond-> {}
                                  (get-in cached [:response :headers "last-modified"])
                                  (assoc "If-Modified-Since" (get-in cached [:response :headers "last-modified"]))
                                  (get-in cached [:response :headers "etag"])
                                  (assoc "If-None-Match" (get-in cached [:response :headers "etag"]))))
                  {:keys [status] :as resp} (try (send! uri method (merge headers conditional) body timeout-s)
                                                 (catch java.io.IOException e
                                                   (refuse (str "Couldn't reach " (.getHost uri) ": " (ex-message e)))))
                  hs (:headers resp)]
              (cond
                (= 429 status)
                (let [s (start-backoff! uri (get hs "retry-after"))]
                  (refuse (str (.getHost uri) " says there are too many requests (429). "
                               "Waiting " (quot (+ s 59) 60) " minute(s) before asking it again.")))

                (and (= 304 status) cached)
                (let [merged (update (:response cached) :headers merge
                                     (select-keys hs ["expires" "cache-control" "last-modified" "etag" "date"]))]
                  (cache-put! k {:response merged :fresh-until (fresh-until (:headers merged) now)} (not secret?))
                  (assoc merged :cached? true :url (str uri)))

                (and (#{301 302 303 307 308} status) (get hs "location"))
                (if (< hops max-redirects)
                  (recur (str (.resolve uri ^String (get hs "location"))) (inc hops))
                  (refuse (str "Too many redirects from " url)))

                :else
                (let [response {:status status :headers hs :body (:body resp)}
                      warnings (when (= 203 status)
                                 [(str (.getHost uri) " says this API version is deprecated (203) and will be "
                                       "turned off. The spec should move to the newer version.")])]
                  (when (and get? (#{200 203} status) (cacheable? hs))
                    (cache-put! k {:response response :fresh-until (fresh-until hs now)} (not secret?)))
                  (assoc response :cached? false :url (str uri) :warnings warnings))))))))))
