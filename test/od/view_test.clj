(ns od.view-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [od.design :as design]
            [od.examples :as examples]
            [od.html :as h]
            [od.registry :as reg]
            [od.source.engine :as engine]
            [od.store :as store]
            [od.view :as view]
            [od.web :as web])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.net InetSocketAddress]))

(def metars
  ["METAR ENBR 291250Z 18012G25KT 150V210 9999 -SHRA FEW020 BKN035 05/02 Q1003 NOSIG="
   "METAR ENGM 291250Z VRB02KT CAVOK M03/M07 Q1021 NOSIG="
   "SPECI ENZV 291315Z 24030G45KT 1500 +TSRA BR SCT008 BKN012CB 08/07 Q0994 TEMPO 0800 +TSRA="
   "METAR KJFK 291251Z 00000KT 1/2SM FG VV002 12/12 A2992"])

(defn- metar-store []
  (let [s (examples/load-sample! (store/create))
        t (store/create! s :meta/Type {:type/name "Metar"})]
    ((:run (reg/action :meta/add-attribute)) s t {:name "text" :kind "string" :cardinality "one" :label "yes"})
    (doseq [m metars] (store/create! s :metar/Metar {:metar/text m}))
    s))

(defn- by-station [s icao]
  (first (filter #(str/includes? (store/value s % :metar/text) icao) (store/ids-of-type s :metar/Metar))))

(defn- rendered-text
  "A rendered view as plain text, values separated by |."
  [s id v]
  (-> (h/html (view/render s id v))
      (str/replace #"<(dt|dd|th|td|span|div|li|pre|h3)[^>]*>" "|")
      (str/replace #"<[^>]+>" "")
      (str/replace "&amp;" "&")
      (str/replace #"\s*\|[\s|]*" "|")))

(def metar-view (delay (view/read-view (examples/example-text "metar-view.edn"))))

(deftest the-example-metar-view-decodes-tac
  (let [s (metar-store)
        v @metar-view]
    (is (= [] (view/check-view v)))
    (doseq [icao ["ENBR" "ENGM" "ENZV" "KJFK"]]
      (is (= [] (view/render-errors s (by-station s icao) v)) icao))
    (let [enbr (rendered-text s (by-station s "ENBR") v)]
      (is (str/includes? enbr "ENBR  day 29, 12:50 UTC"))
      (is (str/includes? enbr "|VFR|"))
      (is (str/includes? enbr "Wind|180° at 12 kt, gusting 25 kt (varying 150°–210°)"))
      (is (str/includes? enbr "Weather|light showers of rain"))
      (is (str/includes? enbr "Ceiling|3500 ft"))
      (is (str/includes? enbr "Dew point|2 °C (spread 3 °C)"))
      (is (str/includes? enbr "Few (1–2 oktas)|2000 ft")))
    (let [engm (rendered-text s (by-station s "ENGM") v)]
      (is (str/includes? engm "|CAVOK|"))
      (is (str/includes? engm "Temperature|-3 °C"))
      (is (not (str/includes? engm "Ceiling"))))
    (let [enzv (rendered-text s (by-station s "ENZV") v)]
      (is (str/includes? enzv "|LIFR|"))
      (is (str/includes? enzv "Special report (SPECI)"))
      (is (str/includes? enzv "Weather|heavy thunderstorm with rain; mist|") "trend weather is not current weather")
      (is (str/includes? enzv "Trend|Temporarily: 0800 +TSRA"))
      (is (str/includes? enzv "Cumulonimbus")))
    (let [kjfk (rendered-text s (by-station s "KJFK") v)]
      (is (str/includes? kjfk "Wind|Calm"))
      (is (str/includes? kjfk "1/2 statute miles (about 805 m)"))
      (is (str/includes? kjfk "Pressure|29.92 inHg"))
      (is (str/includes? kjfk "|LIFR|")))))

(deftest the-language
  (let [s (metar-store)
        id (by-station s "ENBR")
        ev #(view/ev {:s s :id id :vars {}} %)]
    (testing "expressions"
      (is (= "ENBR" (ev [:re "\\b([A-Z]{4})\\b" [:attr :metar/text]])))
      (is (= ["FEW020" "BKN035"] (ev [:re-all "\\b(?:FEW|BKN)\\d{3}" [:attr :metar/text]])))
      (is (= 5 (ev [:num "05"])))
      (is (= -3 (ev [:num [:replace "M" "-" "M03"]])))
      (is (= 0.5 (ev [:/ 1 2])))
      (is (nil? (ev [:/ 1 0])))
      (is (nil? (ev [:+ nil 1])) "nil in arithmetic gives nil")
      (is (= 7 (ev [:+ 3 4])))
      (is (= 6 (ev [:+ [1 2 3]])) "a list is summed")
      (is (= 2000 (ev [:min [:each ["020" "035"] [:* [:num [:it]] 100]]])))
      (is (= "c" (ev [:cond false "a" [:> 1 2] "b" :else "c"])))
      (is (= "Rain" (ev [:lookup {"RA" "Rain"} "RA"])))
      (is (= "?" (ev [:lookup {"RA" "Rain"} "SN" "?"])))
      (is (= "a; b" (ev [:join ["a" nil "b"] "; "])))
      (is (= 3 (ev [:let [:x 1 :y [:+ [:var :x] 2]] [:var :y]])))
      (is (= "2026-11-29 13:50" (ev [:time "2026-11-29T12:50:00Z" "yyyy-MM-dd HH:mm" "Europe/Oslo"]))))
    (testing "checks"
      (is (empty? (view/check-view {:type :metar/Metar :context :detail :blocks [[:headline [:attr :metar/text]]]})))
      (is (some #(str/includes? % "Unknown expression :eval")
                (view/check-view {:type :metar/Metar :context :detail :blocks [[:text [:eval "(System/exit 0)"]]]})))
      (is (some #(str/includes? % "doesn't compile")
                (view/check-view {:type :metar/Metar :context :detail :blocks [[:text [:re "([unclosed" "x"]]]})))
      (is (some #(str/includes? % "longer than")
                (view/check-view {:type :metar/Metar :context :detail
                                  :blocks [[:text [:re (apply str (repeat 500 "a")) "x"]]]})))
      (is (some #(str/includes? % "Unknown block :html")
                (view/check-view {:type :metar/Metar :context :detail :blocks [[:html "<script>"]]})))
      (is (some #(str/includes? % ":context")
                (view/check-view {:type :metar/Metar :context :popup :blocks []}))))
    (testing "values are always escaped text"
      (store/set-attr! s id :metar/text "<script>alert(1)</script>")
      (is (not (str/includes? (h/html (view/render s id {:type :metar/Metar :context :detail :blocks [[:headline [:attr :metar/text]]]}))
                              "<script>"))))
    (testing "a failing part is contained"
      (with-redefs [view/ev (fn [& _] (throw (ex-info "boom" {})))]
        (is (str/includes? (h/html (view/render s id {:type :metar/Metar :context :detail :blocks [[:headline "x"]]}))
                           "Part of this view failed: boom"))))))

(deftest views-on-pages
  (let [s (metar-store)
        enbr (by-station s "ENBR")
        req (fn [path] (:body (web/app s {:method "GET" :path path :query {} :form {} :headers {"host" "localhost:8080"}})))]
    (is (not (str/includes? (req (str "/e/" enbr)) "class=\"view view-detail\"")) "no view yet")
    (store/create! s :meta/View {:view/name "Metar pages" :view/spec (examples/example-text "metar-view.edn")})
    (testing "the detail view is shown at the top of each page"
      (let [page (req (str "/e/" enbr))]
        (is (str/includes? page "class=\"view view-detail\""))
        (is (str/includes? page "light showers of rain"))
        (is (str/includes? page "Shown with the view"))))
    (testing "a row view changes list pages"
      (store/create! s :meta/View
                     {:view/name "Metar rows"
                      :view/spec (pr-str {:type :metar/Metar :context :row
                                          :blocks [[:headline [:re "\\b([A-Z]{4})\\b" [:attr :metar/text]]]
                                                   [:fields ["Temp" [:re "\\s(M?\\d{2})/" [:attr :metar/text]]]]]})})
      (let [list-page (req "/type/metar/Metar")]
        (is (str/includes? list-page "class=\"view view-row\""))
        (is (str/includes? list-page ">KJFK<"))))
    (testing "a broken view isn't used, and says why on its own page"
      (let [bad (store/create! s :meta/View {:view/name "Broken" :view/spec "{:type :metar/Metar :context :detail :blocks [[:nope]]}"})]
        (is (str/includes? (req (str "/e/" bad)) "because it has problems"))
        (is (str/includes? (req (str "/e/" enbr)) "light showers of rain") "the working one is still used")))))

;; ---------------------------------------------------------------- designing with Claude

(defn- fake-claude [replies]
  (let [queue (atom replies)
        seen (atom [])
        server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ ex]
                        (swap! seen conj (json/read-str (slurp (.getRequestBody ex) :encoding "UTF-8")))
                        (let [text (first @queue)
                              _ (swap! queue rest)
                              bytes (.getBytes ^String (json/write-str {"content" [{"type" "text" "text" text}]}) "UTF-8")]
                          (.sendResponseHeaders ex 200 (alength bytes))
                          (with-open [o (.getResponseBody ex)] (.write o bytes))))))
    (.start server)
    {:server server :port (.getPort (.getAddress server)) :seen seen}))

(defn- fenced [x] (str "Here you go.\n```edn\n" x "\n```"))

(deftest designing-with-claude
  (let [good (fenced (str "{:notes \"Decodes the METAR into wind, visibility, weather, clouds and temperatures.\" :view "
                          (examples/example-text "metar-view.edn") "}"))
        broken (fenced "{:notes \"\" :view {:type :metar/Metar :context :detail :blocks [[:headline [:re \"([\" [:attr :metar/text]]]]}}")
        {:keys [server port seen]} (fake-claude [broken good])
        s (metar-store)
        enbr (by-station s "ENBR")]
    (try
      (binding [engine/*getenv* {"ANTHROPIC_API_KEY" "k" "OD_ANTHROPIC_URL" (str "http://127.0.0.1:" port)}]
        (let [r ((:run (reg/action :view/design)) s enbr {:request "Decode METARs for a pilot" :context "detail"})
              [first-req second-req] @seen
              system (get first-req "system")
              msg (get-in first-req ["messages" 0 "content"])]
          (testing "Claude gets the view reference, the type, and examples as untrusted data"
            (is (str/includes? system "# View reference"))
            (is (str/includes? system "never invent values"))
            (is (str/includes? msg ":metar/text string"))
            (is (str/includes? msg "Decode METARs for a pilot"))
            (is (str/includes? msg "<untrusted_data source=\"example 1\">\n:metar/text = \"METAR ENBR"))
            (is (= 4 (count (re-seq #"<untrusted_data" msg))) "all four METARs, this one first"))
          (testing "problems go back once"
            (is (= 2 (count @seen)))
            (is (str/includes? (get-in second-req ["messages" 2 "content"]) "doesn't compile")))
          (testing "the preview renders on the user's objects, and nothing is saved yet"
            (is (str/includes? (pr-str (:view r)) "light showers of rain"))
            (is (empty? (store/ids-of-type s :meta/View)))
            (is (= :view/accept (get-in r [:next :action]))))
          (testing "accepting saves it, and the page uses it"
            (let [v (store/version s)]
              ((:run (reg/action :view/accept)) s enbr (get-in r [:next :params]))
              (is (= (inc v) (store/version s))))
            (is (= 1 (count (store/ids-of-type s :meta/View))))
            (is (some? (view/view-for s :metar/Metar :detail)))
            (is (str/starts-with? (store/value s (first (store/ids-of-type s :meta/View)) :view/spec) ";; Designed with Claude")))
          (testing "designing again offers the current view for improvement, and replaces it"
            (let [{p2 :port seen2 :seen s2 :server} (fake-claude [good])]
              (try
                (binding [engine/*getenv* {"ANTHROPIC_API_KEY" "k" "OD_ANTHROPIC_URL" (str "http://127.0.0.1:" p2)}]
                  (let [r2 ((:run (reg/action :view/design)) s enbr {:request "Bigger headline" :context "detail"})]
                    (is (str/includes? (get-in (first @seen2) ["messages" 0 "content"]) "The current view, to improve"))
                    ((:run (reg/action :view/accept)) s enbr (get-in r2 [:next :params]))
                    (is (= 1 (count (store/ids-of-type s :meta/View))))))
                (finally (.stop s2 0)))))
          (testing "a tampered view is checked again on accept"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown block"
                                  ((:run (reg/action :view/accept)) s enbr
                                   {:draft (pr-str {:type :metar/Metar :context :detail :blocks [[:html "x"]]})}))))))
      (finally (.stop server 0)))))
