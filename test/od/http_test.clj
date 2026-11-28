(ns od.http-test
  "How requests behave on the wire, tested against local servers that record
  what they receive. The rules follow MET Norway's terms for api.met.no."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [od.examples :as examples]
            [od.http :as http]
            [od.registry :as reg]
            [od.source.engine :as engine]
            [od.store :as store]
            [od.web :as web])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.io ByteArrayOutputStream]
           [java.net InetSocketAddress URI]
           [java.util.zip GZIPOutputStream]))

(defn- temp-dir [] (doto (io/file (System/getProperty "java.io.tmpdir") (str "od-http-" (random-uuid))) .mkdirs))

(use-fixtures :each
  (fn [t]
    (http/reset-pacing!)
    (http/clear-memory-cache!)
    (binding [http/*cache-dir* (temp-dir)] (t))))

(defn- serve
  "handler: (fn [request] {:status :headers :body (string or bytes)}); request
  has :path :query :headers. Returns {:url :seen (atom of requests) :stop}."
  [handler]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        seen (atom [])]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ ex]
                        (let [req {:path (.getPath (.getRequestURI ex))
                                   :query (.getRawQuery (.getRequestURI ex))
                                   :headers (into {} (for [[k vs] (.getRequestHeaders ex)] [(str/lower-case k) (first vs)]))
                                   :at (System/currentTimeMillis)}
                              _ (swap! seen conj req)
                              {:keys [status headers body]} (handler req)
                              bytes (if (string? body) (.getBytes ^String body "UTF-8") (or body (byte-array 0)))]
                          (doseq [[k v] headers] (.set (.getResponseHeaders ex) k v))
                          (.sendResponseHeaders ex status (if (zero? (alength ^bytes bytes)) -1 (alength ^bytes bytes)))
                          (when (pos? (alength ^bytes bytes)) (with-open [o (.getResponseBody ex)] (.write o ^bytes bytes)))
                          (.close ex)))))
    (.start server)
    {:url (str "http://127.0.0.1:" (.getPort (.getAddress server))) :seen seen :stop #(.stop server 0)}))

(defn- allow-local [u]
  (let [uri (URI. u)]
    (when-not (= "127.0.0.1" (.getHost uri)) (throw (reg/user-error (str "not allowed: " u))))
    uri))

(defn- http-date [ms]
  (.format java.time.format.DateTimeFormatter/RFC_1123_DATE_TIME
           (java.time.ZonedDateTime/ofInstant (java.time.Instant/ofEpochMilli ms) java.time.ZoneOffset/UTC)))

(defn- gzip [^String s]
  (let [out (ByteArrayOutputStream.)]
    (with-open [z (GZIPOutputStream. out)] (.write z (.getBytes s "UTF-8")))
    (.toByteArray out)))

(deftest identification-and-compression
  (let [{:keys [url seen stop]} (serve (fn [_] {:status 200 :headers {"Content-Encoding" "gzip" "Content-Type" "application/json; charset=utf-8"}
                                                :body (gzip "{\"temp\": 4.2, \"place\": \"Tromsø\"}")}))]
    (try
      (let [r (http/request (str url "/a") allow-local {})
            h (:headers (first @seen))]
        (testing "an identifying User-Agent: application, version, project page"
          (is (= (str "ObjectDesktop/" http/app-version " (+https://github.com/Mammux/objdesktop)") (get h "user-agent")))
          (is (not (re-find #"(?i)java|okhttp|mozilla" (get h "user-agent")))))
        (testing "gzip offered and decoded"
          (is (= "gzip, deflate" (get h "accept-encoding")))
          (is (= "{\"temp\": 4.2, \"place\": \"Tromsø\"}" (:body r)))))
      (testing "a contact address is added when given"
        (binding [http/*contact* "magnus@example.no"]
          (http/request (str url "/b") allow-local {})
          (is (str/ends-with? (get-in (last @seen) [:headers "user-agent"]) "; magnus@example.no)"))))
      (testing "a spec can't replace the User-Agent"
        (http/request (str url "/c") allow-local {:headers {"User-Agent" "Mozilla/5.0"}})
        (is (str/starts-with? (get-in (last @seen) [:headers "user-agent"]) "ObjectDesktop/")))
      (finally (stop)))))

(deftest caching
  (let [hits (atom 0)
        {:keys [url seen stop]}
        (serve (fn [{:keys [path headers]}]
                 (swap! hits inc)
                 (case path
                   "/expires" {:status 200 :headers {"Expires" (http-date (+ (System/currentTimeMillis) 60000))} :body "fresh"}
                   "/expired" {:status 200 :headers {"Expires" (http-date (- (System/currentTimeMillis) 1000))
                                                     "Last-Modified" "Sat, 28 Nov 2026 10:00:00 GMT"}
                               :body "data"}
                   "/modified" (if (= "Sat, 28 Nov 2026 10:00:00 GMT" (get headers "if-modified-since"))
                                 {:status 304 :headers {"Expires" (http-date (+ (System/currentTimeMillis) 60000))}}
                                 {:status 200 :headers {"Last-Modified" "Sat, 28 Nov 2026 10:00:00 GMT"} :body "v1"})
                   "/etag" (if (= "\"abc\"" (get headers "if-none-match"))
                             {:status 304 :headers {}}
                             {:status 200 :headers {"ETag" "\"abc\""} :body "tagged"})
                   "/no-store" {:status 200 :headers {"Cache-Control" "no-store" "Expires" (http-date (+ (System/currentTimeMillis) 60000))} :body "x"}
                   "/max-age" {:status 200 :headers {"Cache-Control" "public, max-age=60"} :body "m"}
                   "/secret" {:status 200 :headers {"Expires" (http-date (+ (System/currentTimeMillis) 60000))} :body "private"})))]
    (try
      (testing "nothing is requested again before Expires"
        (http/request (str url "/expires") allow-local {})
        (let [r (http/request (str url "/expires") allow-local {})]
          (is (:cached? r))
          (is (= "fresh" (:body r)))
          (is (= 1 (count (filter #(= "/expires" (:path %)) @seen))))))
      (testing "the cache survives a restart (it is on disk)"
        (http/clear-memory-cache!)
        (is (:cached? (http/request (str url "/expires") allow-local {}))))
      (testing "once expired, the request is conditional, and 304 reuses the cached body"
        (http/request (str url "/modified") allow-local {})
        (let [r (http/request (str url "/modified") allow-local {})]
          (is (= "Sat, 28 Nov 2026 10:00:00 GMT" (get-in (last @seen) [:headers "if-modified-since"])))
          (is (= "v1" (:body r)))
          (is (:cached? r)))
        (testing "and the 304's new Expires is honoured"
          (let [n (count @seen)]
            (http/request (str url "/modified") allow-local {})
            (is (= n (count @seen))))))
      (testing "ETag works the same way"
        (http/request (str url "/etag") allow-local {})
        (is (= "tagged" (:body (http/request (str url "/etag") allow-local {}))))
        (is (= "\"abc\"" (get-in (last @seen) [:headers "if-none-match"]))))
      (testing "Cache-Control max-age counts as Expires"
        (http/request (str url "/max-age") allow-local {})
        (is (:cached? (http/request (str url "/max-age") allow-local {}))))
      (testing "no-store is never cached"
        (http/request (str url "/no-store") allow-local {})
        (is (not (:cached? (http/request (str url "/no-store") allow-local {})))))
      (testing "answers to requests with credentials stay in memory, never on disk"
        (let [files-before (set (.list ^java.io.File http/*cache-dir*))]
          (http/request (str url "/secret") allow-local {:headers {"Authorization" "Bearer s3cret"}})
          (is (= files-before (set (.list ^java.io.File http/*cache-dir*))))
          (is (:cached? (http/request (str url "/secret") allow-local {:headers {"Authorization" "Bearer s3cret"}})))
          (is (not (:cached? (http/request (str url "/secret") allow-local {:headers {"Authorization" "Bearer other"}})))
              "another account doesn't get the first one's answer")
          (is (not (some #(str/includes? (slurp (io/file http/*cache-dir* %)) "s3cret")
                         (.list ^java.io.File http/*cache-dir*))))))
      (finally (stop)))))

(deftest pacing-and-backoff
  (let [{:keys [url seen stop]}
        (serve (fn [{:keys [path]}]
                 (case path
                   "/busy" {:status 429 :headers {"Retry-After" "120"} :body "slow down"}
                   {:status 200 :body "ok"})))]
    (try
      (testing "requests to one host are spaced out"
        (http/request (str url "/1") allow-local {})
        (http/request (str url "/2") allow-local {})
        (http/request (str url "/3") allow-local {})
        (let [times (map :at @seen)]
          (is (every? #(>= % (- http/min-interval-ms 5)) (map - (rest times) times)))))
      (testing "after a 429, nothing more is sent to that host until Retry-After"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"too many requests \(429\).*2 minute"
                              (http/request (str url "/busy") allow-local {})))
        (let [n (count @seen)]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"asked us to slow down"
                                (http/request (str url "/fine") allow-local {})))
          (is (= n (count @seen)) "the request wasn't sent")))
      (finally (stop)))))

(deftest redirects-and-deprecation
  (let [{:keys [url seen stop]}
        (serve (fn [{:keys [path]}]
                 (case path
                   "/old" {:status 301 :headers {"Location" "/new"}}
                   "/new" {:status 200 :body "moved here"}
                   "/away" {:status 302 :headers {"Location" "https://elsewhere.example/x"}}
                   "/loop" {:status 302 :headers {"Location" "/loop"}}
                   "/deprecated" {:status 203 :body "[]"})))]
    (try
      (testing "redirects are followed within the allowed hosts"
        (is (= "moved here" (:body (http/request (str url "/old") allow-local {})))))
      (testing "but not to other hosts"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not allowed: https://elsewhere.example"
                              (http/request (str url "/away") allow-local {}))))
      (testing "and not forever"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Too many redirects"
                              (http/request (str url "/loop") allow-local {}))))
      (testing "203 gives a warning"
        (is (re-find #"deprecated \(203\)" (first (:warnings (http/request (str url "/deprecated") allow-local {}))))))
      (finally (stop)))))

(deftest met-norway-rules
  (testing "coordinates are truncated to 4 decimals and altitude to whole metres, only for MET"
    (is (= "https://api.met.no/weatherapi/locationforecast/2.0/compact?lat=60.3913&lon=-5.3221&altitude=12"
           (str (http/normalize (URI. "https://api.met.no/weatherapi/locationforecast/2.0/compact?lat=60.391349&lon=-5.322199&altitude=12.7")))))
    (is (= "https://api.met.no/x?lat=60.39&lon=5" (str (http/normalize (URI. "https://api.met.no/x?lat=60.39&lon=5")))))
    (is (= "https://example.org/x?lat=60.391349" (str (http/normalize (URI. "https://example.org/x?lat=60.391349"))))))
  (testing "a MET source must credit MET Norway"
    (is (some #(str/includes? % "MET Norway's terms require crediting")
              (engine/check-spec {:kind :http-json
                                  :http {:url "https://api.met.no/weatherapi/locationforecast/2.0/compact?lat=60&lon=5"
                                         :allow-hosts #{"api.met.no"}}
                                  :items [] :map {:type :person/Person :attrs {}}})))
    (is (some #(str/includes? % ":attribution should be a map")
              (engine/check-spec {:kind :csv :attribution "MET" :map {:type :person/Person :attrs {}}}))))
  (testing "the bundled weather example passes its checks"
    (let [s (examples/load-weather-example! (store/create))]
      (is (= [] (engine/check-spec (engine/read-spec (examples/example-text "met-weather.edn")))))
      (is (= "Forecast" (reg/type-name :forecast/Forecast))))))

(def forecast-json
  "{\"type\":\"Feature\",\"properties\":{\"timeseries\":[
     {\"time\":\"2026-11-29T12:00:00Z\",\"data\":{\"instant\":{\"details\":{\"air_temperature\":4.2,\"wind_speed\":6.1}},
      \"next_1_hours\":{\"summary\":{\"symbol_code\":\"rain\"},\"details\":{\"precipitation_amount\":0.8}}}},
     {\"time\":\"2026-11-29T13:00:00Z\",\"data\":{\"instant\":{\"details\":{\"air_temperature\":4.0,\"wind_speed\":5.5}},
      \"next_1_hours\":{\"summary\":{\"symbol_code\":\"cloudy\"},\"details\":{\"precipitation_amount\":0.0}}}}]}}")

(deftest weather-import-with-credit
  (let [{:keys [url seen stop]}
        (serve (fn [_] {:status 200
                        :headers {"Content-Type" "application/json"
                                  "Expires" (http-date (+ (System/currentTimeMillis) 1800000))
                                  "Last-Modified" (http-date (System/currentTimeMillis))}
                        :body forecast-json}))
        s (examples/load-weather-example! (store/create))
        src (first (store/ids-of-type s :meta/Source))
        spec (-> (store/value s src :source/spec)
                 (str/replace "https://api.met.no" url)
                 (str/replace "#{\"api.met.no\"}" "#{\"127.0.0.1\"}"))]
    (try
      (store/set-attr! s src :source/spec spec)
      ((:run (reg/action :source/import)) s src {})
      (let [forecasts (store/ids-of-type s :forecast/Forecast)
            noon (first (filter #(= "2026-11-29T12:00:00Z" (store/label s %)) forecasts))]
        (is (= 2 (count forecasts)))
        (is (= 4.2 (store/value s noon :forecast/temperature)))
        (is (= "rain" (store/value s noon :forecast/symbol)))
        (testing "importing again right away uses the cached answer: MET sees one request"
          ((:run (reg/action :source/import)) s src {})
          (is (= 1 (count @seen))))
        (testing "the credit is shown on the source and on each forecast, saying the data was changed"
          (let [page (fn [id] (:body (web/app s {:method "GET" :path (str "/e/" id) :query {} :form {}
                                                 :headers {"host" "localhost:8080"}})))]
            (is (str/includes? (page src) "Data from MET Norway"))
            (is (str/includes? (page src) "https://creativecommons.org/licenses/by/4.0/"))
            (is (str/includes? (page noon) "Data from MET Norway"))
            (is (str/includes? (page noon) "MET Norway is not responsible for these changes"))
            (is (str/includes? (page noon) (str "/e/" src)))))
        (testing "and in the preview"
          (let [r ((:run (reg/action :source/preview)) s src {})]
            (is (str/includes? (pr-str (:view r)) "Data from MET Norway")))))
      (finally (stop)))))
