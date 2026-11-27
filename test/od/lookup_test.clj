(ns od.lookup-test
  "Lookup sources, tested with the bundled Brønnøysund example against a local
  imitation of the brreg API."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [od.examples :as examples]
            [od.registry :as reg]
            [od.source :as source]
            [od.source.engine :as engine]
            [od.store :as store]
            [od.web :as web])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.net InetSocketAddress URLDecoder]))

(def companies
  [{"organisasjonsnummer" "911111111" "navn" "REMA 1000 AS"
    "organisasjonsform" {"kode" "AS" "beskrivelse" "Aksjeselskap"}
    "forretningsadresse" {"adresse" ["Eksempelveien 1"] "postnummer" "0001" "poststed" "OSLO"}
    "naeringskode1" {"kode" "47.111" "beskrivelse" "Butikkhandel med bredt varesortiment"}
    "hjemmeside" "www.rema.example"}
   {"organisasjonsnummer" "922222222" "navn" "REMA 1000 NORGE AS"
    "organisasjonsform" {"kode" "AS" "beskrivelse" "Aksjeselskap"}
    "forretningsadresse" {"adresse" ["Eksempelveien 2"] "postnummer" "0002" "poststed" "OSLO"}}
   {"organisasjonsnummer" "933333333" "navn" "ELFA DISTRELEC AS"
    "organisasjonsform" {"kode" "AS" "beskrivelse" "Aksjeselskap"}
    "forretningsadresse" {"adresse" ["Industriveien 3"] "postnummer" "1400" "poststed" "SKI"}}])

(defn- fake-brreg []
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        requests (atom [])]
    (.createContext
     server "/enhetsregisteret/api/enheter"
     (reify HttpHandler
       (handle [_ ex]
         (let [uri (.getRequestURI ex)
               path (.getPath uri)
               query (into {} (for [p (str/split (or (.getRawQuery uri) "") #"&")
                                    :let [[k v] (str/split p #"=" 2)] :when k]
                                [k (URLDecoder/decode (or v "") "UTF-8")]))
               orgnr (second (re-matches #".*/enheter/(\d+)" path))
               _ (swap! requests conj (str path (when-let [q (.getRawQuery uri)] (str "?" q))))
               [status body]
               (if orgnr
                 (if-let [c (first (filter #(= orgnr (get % "organisasjonsnummer")) companies))]
                   [200 c]
                   [404 {"status" 404 "error" "Not Found"}])
                 (let [words (str/split (str/lower-case (get query "navn" "")) #"\s+")
                       hits (filter (fn [c] (every? #(str/includes? (str/lower-case (get c "navn")) %) words)) companies)]
                   [200 (cond-> {"page" {"totalElements" (count hits)}}
                          (seq hits) (assoc "_embedded" {"enheter" hits}))]))
               bytes (.getBytes ^String (json/write-str body) "UTF-8")]
           (.set (.getResponseHeaders ex) "Content-Type" "application/json")
           (.sendResponseHeaders ex status (alength bytes))
           (with-open [o (.getResponseBody ex)] (.write o bytes))))))
    (.start server)
    {:server server :port (.getPort (.getAddress server)) :requests requests}))

(defn- bank-store
  "The bank example with its CSV imported, the brreg source pointed at port."
  [port]
  (let [dir (io/file (System/getProperty "java.io.tmpdir") (str "od-lookup-" (random-uuid)))
        s (examples/load-bank-example! (store/create) (examples/write-example-csv! dir))
        by-name (fn [n] (first (filter #(= n (store/label s %)) (store/ids-of-type s :meta/Source))))
        brreg (by-name "Brønnøysund")]
    (store/set-attr! s brreg :source/spec
                     (-> (examples/example-text "brreg.edn")
                         (str/replace "https://data.brreg.no" (str "http://127.0.0.1:" port))
                         (str/replace "#{\"data.brreg.no\"}" "#{\"127.0.0.1\"}")))
    ((:run (reg/action :source/import)) s (by-name "Bank export") {})
    {:s s :brreg brreg}))

(defn- transactions [s text]
  (filter #(= text (store/value s % :transaction/text)) (store/ids-of-type s :transaction/Transaction)))

(defn- lookup-action [s brreg] (reg/action (keyword "lookup" brreg)))

(deftest the-example-specs-are-valid
  (let [{:keys [server port]} (fake-brreg)]
    (try
      (let [{:keys [s brreg]} (bank-store port)]
        (is (= [] (engine/check-spec (source/spec-of s brreg))))
        (is (= [] (engine/check-spec (engine/read-spec (examples/example-text "brreg.edn")))))
        (is (= 5 (count (store/ids-of-type s :transaction/Transaction)))))
      (finally (.stop server 0)))))

(deftest lookup-from-a-transaction
  (let [{:keys [server port requests]} (fake-brreg)]
    (try
      (let [{:keys [s brreg]} (bank-store port)
            action (lookup-action s brreg)
            [rema-1 rema-2] (transactions s "REMA 1000 BERGEN")]
        (testing "the source adds an action to transactions, and only to them"
          (is (some #(= (:id action) (:id %)) (reg/actions-for :transaction/Transaction)))
          (is (not (some #(= (:id action) (:id %)) (reg/actions-for :person/Person))))
          (is (= "Look up company (Brønnøysund)" (:label action))))
        (testing "the form is prefilled from the transaction, cleaned"
          (let [params ((:params action) s rema-1)]
            (is (= "REMA 1000" (:default (first (filter #(= :name (:name %)) params)))))
            (is (some #(= :link-similar (:name %)) params))))
        (testing "searching offers the matches as choices and writes nothing"
          (let [v (store/version s)
                r ((:run action) s rema-1 {:name "REMA 1000" :orgnr "" :link-similar "yes"})]
            (is (= v (store/version s)))
            (is (= ["REMA 1000 AS" "REMA 1000 NORGE AS"] (map :label (:choices r))))
            (is (= {:name "REMA 1000" :orgnr "" :pick "911111111" :link-similar "yes"}
                   (:params (first (:choices r)))))
            (is (str/includes? (last @requests) "navn=REMA%201000"))))
        (testing "picking one imports it and links this and the similar transaction, in one step"
          (let [v (store/version s)]
            ((:run action) s rema-1 {:name "REMA 1000" :orgnr "" :pick "911111111" :link-similar "yes"})
            (is (= (inc v) (store/version s))))
          (let [org (:id (store/value s rema-1 :transaction/counterparty))]
            (is (= "REMA 1000 AS" (store/label s org)))
            (is (= "Butikkhandel med bredt varesortiment" (store/value s org :organisation/industry)))
            (is (= "Eksempelveien 1" (store/value s org :organisation/address)))
            (is (= org (:id (store/value s rema-2 :transaction/counterparty))) "the similar one too")
            (is (str/includes? (:description (peek (store/log s))) "(and 1 similar)"))
            (testing "a second lookup of the same company reuses it"
              (let [elfa (first (transactions s "Elfa Distrelec"))
                    r ((:run action) s elfa {:name "REMA 1000" :orgnr "" :link-similar "no"})]
                (is (some #(str/includes? (str (:details %)) "already among your objects") (:choices r)))
                ((:run action) s elfa {:name "REMA 1000" :pick "911111111" :link-similar "no"})
                (is (= 1 (count (store/ids-of-type s :organisation/Organisation))))
                (is (= org (:id (store/value s elfa :transaction/counterparty))))))))
        (testing "undo removes the link"
          (store/undo-last! s)
          (is (nil? (store/value s (first (transactions s "Elfa Distrelec")) :transaction/counterparty)))))
      (finally (.stop server 0)))))

(deftest lookup-by-number-and-no-match
  (let [{:keys [server port requests]} (fake-brreg)]
    (try
      (let [{:keys [s brreg]} (bank-store port)
            action (lookup-action s brreg)
            elfa (first (transactions s "Elfa Distrelec"))]
        (testing "an organisation number uses the exact lookup"
          (let [r ((:run action) s elfa {:name "Elfa Distrelec" :orgnr "933333333"})]
            (is (str/ends-with? (last @requests) "/enheter/933333333"))
            (is (= ["ELFA DISTRELEC AS"] (map :label (:choices r))))))
        (testing "an unknown number is no match, not an error"
          (let [r ((:run action) s elfa {:name "" :orgnr "999999999"})]
            (is (empty? (:choices r)))))
        (testing "a name with no hits is no match"
          (let [r ((:run action) s elfa {:name "Nothing Like This" :orgnr ""})]
            (is (empty? (:choices r)))))
        (testing "a vanished pick is explained"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"isn't in the answer"
                                ((:run action) s elfa {:name "REMA" :pick "999999999"})))))
      (finally (.stop server 0)))))

(deftest guardrails
  (let [{:keys [server port]} (fake-brreg)]
    (try
      (let [{:keys [s brreg]} (bank-store port)
            action (lookup-action s brreg)
            tx (first (store/ids-of-type s :transaction/Transaction))]
        (testing "the link attribute must exist on the type"
          (let [spec (str/replace (store/value s brreg :source/spec) ":link :transaction/counterparty" ":link :transaction/payee")]
            (store/set-attr! s brreg :source/spec spec)
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs a reference attribute payee"
                                  ((:run (lookup-action s brreg)) s tx {:name "REMA"})))))
        (testing "spec checks cover lookups"
          (is (some #(str/includes? % "not one of the :inputs")
                    (engine/check-spec (assoc-in (engine/read-spec (examples/example-text "brreg.edn"))
                                                 [:http :url] "https://data.brreg.no/x?q={query}"))))
          (is (some #(str/includes? % "needs :map :identity")
                    (engine/check-spec (update (engine/read-spec (examples/example-text "brreg.edn")) :map dissoc :identity)))))
        (testing "deleting the source removes its action"
          (store/delete! s brreg)
          (is (nil? (reg/action (:id action))))
          (is (not (some #(= (:id action) (:id %)) (reg/actions-for :transaction/Transaction))))
          (store/undo-last! s)
          (is (some? (reg/action (:id action))))))
      (finally (.stop server 0)))))

(deftest survives-reopening
  (let [file (str (io/file (System/getProperty "java.io.tmpdir") (str "od-lookup-" (random-uuid) ".edn")))
        dir (io/file (System/getProperty "java.io.tmpdir") (str "od-lookup-" (random-uuid)))
        s (examples/load-bank-example! (store/create file) (examples/write-example-csv! dir))
        brreg (first (filter #(= "Brønnøysund" (store/label s %)) (store/ids-of-type s :meta/Source)))
        reopened (store/open file)]
    (is (some? (reg/action (keyword "lookup" brreg))))
    (is (some #(= (keyword "lookup" brreg) (:id %)) (reg/actions-for :transaction/Transaction)))
    (is (= 2 (count (store/ids-of-type reopened :meta/Source))))
    (io/delete-file file true)))

(deftest browser
  (let [{:keys [server port]} (fake-brreg)]
    (try
      (let [{:keys [s brreg]} (bank-store port)
            rema (first (transactions s "REMA 1000 BERGEN"))
            path (str "/e/" rema "/do/lookup/" brreg)
            req (fn [method path form] (web/app s {:method method :path path :query {} :form form
                                                   :headers {"host" "localhost:8080"}}))]
        (is (str/includes? (:body (req "GET" (str "/e/" rema) {})) "Look up company (Brønnøysund)"))
        (is (str/includes? (:body (req "GET" path {})) "value=\"REMA 1000\""))
        (let [r (req "POST" path {"name" "REMA 1000" "orgnr" "" "link-similar" "yes"})]
          (is (= 200 (:status r)))
          (is (str/includes? (:body r) "REMA 1000 NORGE AS"))
          (is (str/includes? (:body r) "name=\"pick\" value=\"911111111\"")))
        (is (= 303 (:status (req "POST" path {"name" "REMA 1000" "orgnr" "" "pick" "911111111" "link-similar" "yes"}))))
        (is (str/includes? (:body (req "GET" (str "/e/" rema) {})) "REMA 1000 AS")))
      (finally (.stop server 0)))))
