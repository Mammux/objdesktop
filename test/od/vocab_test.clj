(ns od.vocab-test
  "Names for identifiers, from a stand-in for the Wikidata API."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [od.http :as http]
            [od.registry :as reg]
            [od.store :as store]
            [od.types]
            [od.vocab :as vocab]
            [od.web :as web])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.net InetSocketAddress]))

(def entities
  {"Q476773" {"labels" {"en" {"value" "METAR"}}
              "descriptions" {"en" {"value" "format for reporting weather information"}}}
   "Q5" {"labels" {"en" {"value" "human"}} "descriptions" {"en" {"value" "any member of Homo sapiens"}}}
   "P26" {"labels" {"en" {"value" "spouse"}} "descriptions" {"en" {"value" "the subject has the object as their spouse"}}}
   "Q11" {"labels" {"nb" {"value" "bare på bokmål"}}}})

(defn- fake-wikidata []
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        seen (atom [])]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ ex]
                        (let [q (.getRawQuery (.getRequestURI ex))
                              _ (swap! seen conj {:query q :ua (.getFirst (.getRequestHeaders ex) "User-Agent")})
                              ids (str/split (java.net.URLDecoder/decode (second (re-find #"ids=([^&]+)" q)) "UTF-8") #"\|")
                              body (json/write-str {"entities" (into {} (for [id ids]
                                                                          [id (merge {"id" id} (get entities id {"missing" ""}))]))})
                              bytes (.getBytes ^String body "UTF-8")]
                          (.sendResponseHeaders ex 200 (alength bytes))
                          (with-open [o (.getResponseBody ex)] (.write o bytes))))))
    (.start server)
    {:server server :api (str "http://127.0.0.1:" (.getPort (.getAddress server)) "/w/api.php") :seen seen}))

(def ^:dynamic *api* nil)
(def ^:dynamic *seen* nil)

(use-fixtures :each
  (fn [t]
    (let [{:keys [server api seen]} (fake-wikidata)
          dir (io/file (System/getProperty "java.io.tmpdir") (str "od-vocab-" (random-uuid)))]
      (vocab/reset-labels!)
      (http/reset-pacing!)
      (try
        (binding [vocab/*wikidata-api* api
                  vocab/*labels-file* (io/file dir "labels.edn")
                  http/*cache-dir* (io/file dir "http-cache")
                  *seen* seen]
          (t))
        (finally (.stop server 0))))))

(deftest wikidata-ids
  (is (= "Q476773" (vocab/wikidata-id "wd:Q476773")))
  (is (= "P26" (vocab/wikidata-id "wdt:P26")))
  (is (= "Q5" (vocab/wikidata-id "http://www.wikidata.org/entity/Q5")))
  (is (= "Q5" (vocab/wikidata-id "https://www.wikidata.org/wiki/Q5")))
  (is (nil? (vocab/wikidata-id "schema:Person"))))

(deftest names
  (testing "fetched in one request, with an identifying User-Agent"
    (is (= {"Q476773" {:label "METAR" :description "format for reporting weather information"}
            "Q5" {:label "human" :description "any member of Homo sapiens"}}
           (vocab/fetch-labels! ["Q476773" "Q5"])))
    (is (= 1 (count @*seen*)))
    (is (str/starts-with? (:ua (first @*seen*)) "ObjectDesktop/")))
  (testing "hover text"
    (is (= "METAR — format for reporting weather information (Wikidata Q476773)" (vocab/describe "wd:Q476773")))
    (is (= "Person (schema.org)" (vocab/describe "schema:Person")))
    (is (= "bare på bokmål (Wikidata Q11)" (do (vocab/fetch-labels! ["Q11"]) (vocab/describe "wd:Q11"))) "another language when English is missing"))
  (testing "kept on disk, so a restart doesn't ask again"
    (vocab/reset-labels!)
    (let [n (count @*seen*)]
      (is (= "METAR" (:label (vocab/info "wd:Q476773"))))
      (is (= n (count @*seen*)))))
  (testing "unknown names are fetched in the background, not while showing the page"
    (is (nil? (:label (vocab/info "wdt:P26"))))
    (loop [i 0] (when (and (< i 50) (nil? (:label (vocab/info "wdt:P26")))) (Thread/sleep 50) (recur (inc i))))
    (is (= "spouse" (:label (vocab/info "wdt:P26")))))
  (testing "ids that don't exist"
    (is (= ["wd:Q99999999 doesn't exist on Wikidata."] (vocab/check-exist ["schema:Book" "wd:Q99999999" "wd:Q5"])))
    (is (str/includes? (vocab/describe "wd:Q99999999") "not found"))))

(deftest when-wikidata-cant-be-reached
  (binding [vocab/*wikidata-api* "http://127.0.0.1:9/w/api.php"]
    (is (= [] (vocab/check-exist ["wd:Q12345"])) "identifiers are kept rather than refused")
    (is (str/includes? (vocab/describe "wd:Q12345") "name not fetched yet"))))

(deftest in-the-app
  (let [s (store/create)
        t (store/create! s :meta/Type {:type/name "Metar"})
        run (fn [action params] ((:run (reg/action action)) s t params))
        page (fn [path] (:body (web/app s {:method "GET" :path path :query {} :form {} :headers {"host" "localhost:8080"}})))]
    (testing "a typo is caught when adding"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"wd:Q99999999 doesn't exist on Wikidata"
                            (run :meta/add-same-as {:ids "wd:Q99999999"}))))
    (run :meta/add-same-as {:ids "wd:Q476773"})
    (testing "on the Type object, the identifier links to its definition with its name"
      (let [body (page (str "/e/" t))]
        (is (str/includes? body "href=\"http://www.wikidata.org/entity/Q476773\""))
        (is (str/includes? body "title=\"METAR — format for reporting weather information (Wikidata Q476773)\""))
        (is (str/includes? body "<span class=\"muted\"> METAR</span>"))))
    (testing "and on the type's page"
      (is (str/includes? (page "/type/metar/Metar") "title=\"METAR — format for reporting weather information (Wikidata Q476773)\"")))))
