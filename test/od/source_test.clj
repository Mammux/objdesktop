(ns od.source-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [od.examples :as examples]
            [od.registry :as reg]
            [od.source.engine :as engine]
            [od.store :as store]
            [od.types]
            [od.web :as web])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.net InetSocketAddress]))

(defn- run [s id action params]
  ((:run (reg/action action)) s id params))

(defn- refused [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e (when (reg/user-error? e) (ex-message e)))))

(defn- define-type! [s type-name attrs]
  (let [t (store/create! s :meta/Type {:type/name type-name})]
    (doseq [a attrs] (run s t :meta/add-attribute a))
    t))

(defn- source! [s name spec]
  (store/create! s :meta/Source {:source/name name :source/spec spec}))

;; ---------------------------------------------------------------- CSV

(def bank-csv
  "Dato;Beskrivelse;Beløp;Saldo
27.11.2026;REMA 1000 BERGEN;-123,45;10 000,00
26.11.2026;Lønn;45 000,00;10 123,45

25.11.2026;Vipps *Kari Nordmann;-250,00;-34 876,55
")

(def bank-spec
  "{:kind :csv
    :csv {:separator \";\"}
    :map {:type :transaction/Transaction
          :attrs {:transaction/date {:path [\"Dato\"] :as :date :format \"dd.MM.yyyy\"}
                  :transaction/text [\"Beskrivelse\"]
                  :transaction/amount {:path [\"Beløp\"] :as :number :decimal \",\"}}}}")

(defn- bank-store []
  (let [s (examples/load-sample! (store/create))
        file (io/file (System/getProperty "java.io.tmpdir") (str "bank-" (random-uuid) ".csv"))]
    (spit file bank-csv)
    (define-type! s "Transaction"
      [{:name "text" :kind "string" :cardinality "one" :label "yes"}
       {:name "date" :kind "inst" :cardinality "one"}
       {:name "amount" :kind "number" :cardinality "one"}])
    [s (source! s "Bank export" bank-spec) (str file)]))

(deftest csv-import
  (let [[s src file] (bank-store)]
    (testing "preview writes nothing"
      (let [v (store/version s)
            p (engine/plan s src (engine/read-spec bank-spec) file)]
        (is (= v (store/version s)))
        (is (= 3 (:count p)) "blank rows are skipped")
        (is (= [:new :new :new] (map :status (:objects p))))
        (is (= "3 records: 3 new, 0 changed, 0 unchanged" (engine/summary p)))))
    (testing "import"
      (run s src :source/import {:file file})
      (let [ids (store/ids-of-type s :transaction/Transaction)
            by-text (into {} (map (juxt #(store/value s % :transaction/text) identity)) ids)
            rema (by-text "REMA 1000 BERGEN")]
        (is (= 3 (count ids)))
        (is (= -123.45M (store/value s rema :transaction/amount)))
        (is (= 45000.00M (store/value s (by-text "Lønn") :transaction/amount)))
        (is (inst? (store/value s rema :transaction/date)))
        (is (= src (:id (store/value s rema :source/origin))) "provenance")
        (is (str/starts-with? (store/value s src :source/last-result) "3 records: 3 new"))))
    (testing "importing the same file again changes nothing"
      (let [p (engine/plan s src (engine/read-spec bank-spec) file)]
        (is (every? #(= :unchanged (:status %)) (:objects p))))
      (let [n (count (store/all-ids s))]
        (run s src :source/import {:file file})
        (is (= n (count (store/all-ids s))))))
    (testing "an import is one undoable step"
      (doseq [entry (reverse (filter #(str/starts-with? (:description %) "Import") (store/log s)))]
        (store/undo! s entry))
      (is (empty? (store/ids-of-type s :transaction/Transaction))))
    (io/delete-file file true)))

(deftest conversion-problems-are-reported-not-fatal
  (let [[s src file] (bank-store)]
    (spit file (str bank-csv "24.11.2026;Odd row;not money;0\n"))
    (let [p (engine/plan s src (engine/read-spec bank-spec) file)]
      (is (= 4 (count (:objects p))))
      (is (= [{:item 3 :attr :transaction/amount :message "not a number: not money"}] (:errors p))))
    (io/delete-file file true)))

(deftest spec-checks
  (let [[s src] (bank-store)]
    (is (str/includes? (refused #(engine/read-spec "{:kind")) "isn't valid EDN"))
    (is (str/includes? (refused #(engine/read-spec "#=(java.lang.System/exit 1)")) "isn't valid EDN"))
    (is (some #(str/includes? % "not a known type")
              (engine/check-spec {:kind :csv :map {:type :nope/Nope :attrs {}}})))
    (is (some #(str/includes? % "not an attribute of Transaction")
              (engine/check-spec {:kind :csv :map {:type :transaction/Transaction :attrs {:person/name ["x"]}}})))
    (is (some #(str/includes? % ":allow-hosts")
              (engine/check-spec {:kind :http-json :http {:url "https://x.example"}
                                  :map {:type :transaction/Transaction :attrs {}}})))
    (is (str/includes? (refused #(run s src :source/import {:file "/no/such/file.csv"})) "No such file"))))

;; ---------------------------------------------------------------- HTTP

(defn- serve
  "A local JSON API: /bookmarks returns two pages linked with a Link header."
  [pages]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        port (.getPort (.getAddress server))
        seen (atom [])]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ ex]
                        (let [q (or (.getRawQuery (.getRequestURI ex)) "")
                              page (if (str/includes? q "page=2") 1 0)
                              body (.getBytes ^String (nth pages page) "UTF-8")]
                          (swap! seen conj (.getFirst (.getRequestHeaders ex) "Authorization"))
                          (when (zero? page)
                            (.set (.getResponseHeaders ex) "Link"
                                  (str "<http://127.0.0.1:" port "/bookmarks?page=2>; rel=\"next\"")))
                          (.sendResponseHeaders ex 200 (alength body))
                          (with-open [o (.getResponseBody ex)] (.write o body))))))
    (.start server)
    {:server server :port port :seen seen}))

(def page-1
  "[{\"id\":\"1\",\"url\":\"https://m.example/@ola/1\",\"content\":\"<p>Hello &amp; welcome</p>\",
     \"created_at\":\"2026-11-20T10:00:00.000Z\",\"tags\":[{\"name\":\"keyboards\"},{\"name\":\"retro\"}],
     \"account\":{\"acct\":\"ola@mastodon.example\",\"display_name\":\"Ola Hansen\"}},
    {\"id\":\"2\",\"url\":\"https://m.example/@kari/2\",\"content\":\"<p>Second</p>\",
     \"created_at\":\"2026-11-21T10:00:00.000Z\",\"tags\":[],
     \"account\":{\"acct\":\"kari@mastodon.example\",\"display_name\":\"Kari\"}}]")

(def page-2
  "[{\"id\":\"3\",\"url\":\"https://m.example/@ola/3\",\"content\":\"<p>Third</p>\",
     \"created_at\":\"2026-11-22T10:00:00.000Z\",\"tags\":[],
     \"account\":{\"acct\":\"ola@mastodon.example\",\"display_name\":\"Ola Hansen\"}}]")

(defn- json-spec [port host]
  (str "{:kind :http-json
         :http {:url \"http://127.0.0.1:" port "/bookmarks\"
                :allow-hosts #{\"" host "\"}
                :auth {:type :bearer :env \"TEST_TOKEN\"}}
         :items []
         :paginate {:type :link-header}
         :map {:type :post/Post
               :identity [:id]
               :attrs {:post/text {:path [:content] :as :html}
                       :post/url [:url]
                       :post/created {:path [:created_at] :as :inst}
                       :post/tag [:tags :* :name]
                       :post/author {:ref :person/Person
                                     :identity [:account :acct]
                                     :attrs {:person/name [:account :display_name]
                                             :person/handle [:account :acct]}}}}}"))

(defn- post-store []
  (let [s (examples/load-sample! (store/create))]
    (define-type! s "Post"
      [{:name "text" :kind "text" :cardinality "one"}
       {:name "url" :kind "url" :cardinality "one" :label "yes"}
       {:name "created" :kind "inst" :cardinality "one"}
       {:name "tag" :kind "string" :cardinality "many"}
       {:name "author" :kind "ref" :cardinality "one" :ref-type "person/Person"}])
    s))

(deftest json-import
  (let [{:keys [server port seen]} (serve [page-1 page-2])
        s (post-store)
        src (source! s "Mastodon bookmarks" (json-spec port "127.0.0.1"))]
    (try
      (binding [engine/*getenv* {"TEST_TOKEN" "secret-123"}]
        (testing "preview follows pagination and maps nested objects"
          (let [p (engine/plan s src (engine/read-spec (store/value s src :source/spec)))]
            (is (= 2 (:pages p)))
            (is (= 3 (:count p)))
            (is (= {:post/Post 3 :person/Person 2} (frequencies (map :type (:objects p)))) "authors deduplicated")
            (is (= #{"Bearer secret-123"} (set @seen)) "the secret is sent, from the environment")))
        (testing "import"
          (run s src :source/import {})
          (let [posts (store/ids-of-type s :post/Post)
                first-post (first (filter #(= "https://m.example/@ola/1" (store/value s % :post/url)) posts))
                author (:id (store/value s first-post :post/author))]
            (is (= 3 (count posts)))
            (is (= "Hello & welcome" (store/value s first-post :post/text)) "HTML stripped")
            (is (= #{"keyboards" "retro"} (set (store/values s first-post :post/tag)))
                "[:tags :* :name] maps a list to several values")
            (is (= "Ola Hansen" (store/label s author)))
            (is (= 2 (count (filter #(= :person/Person (store/entity-type s %)) (engine/imported-ids s src)))))))
        (testing "re-import after a change upstream updates in place"
          (let [{s2 :server p2 :port} (serve [(str/replace page-1 "Hello &amp; welcome" "Edited") page-2])]
            (try
              (store/set-attr! s src :source/spec (json-spec p2 "127.0.0.1"))
              (let [p (engine/plan s src (engine/read-spec (store/value s src :source/spec)))]
                (is (= {:changed 1 :unchanged 4} (frequencies (map :status (:objects p))))))
              (run s src :source/import {})
              (is (= 3 (count (store/ids-of-type s :post/Post))))
              (finally (.stop s2 0)))))
        (testing "delete imported objects in one undoable step"
          (run s src :source/delete-imported {})
          (is (empty? (store/ids-of-type s :post/Post)))
          (is (= 2 (count (store/ids-of-type s :person/Person))) "the sample people are untouched")
          (store/undo-last! s)
          (is (= 3 (count (store/ids-of-type s :post/Post))))))
      (finally (.stop server 0)))))

(deftest http-guardrails
  (let [{:keys [server port]} (serve [page-1 page-2])
        s (post-store)]
    (try
      (testing "hosts outside :allow-hosts are refused"
        (let [src (source! s "Elsewhere" (json-spec port "example.org"))]
          (binding [engine/*getenv* {"TEST_TOKEN" "x"}]
            (is (str/includes? (refused #(run s src :source/preview {})) "may not contact 127.0.0.1")))))
      (testing "a missing secret is explained"
        (let [src (source! s "No token" (json-spec port "127.0.0.1"))]
          (binding [engine/*getenv* {}]
            (is (str/includes? (refused #(run s src :source/preview {})) "TEST_TOKEN")))))
      (testing "plain http to other hosts is refused"
        (is (str/includes? (refused #(engine/fetch-json {:http {:url "http://example.org/x" :allow-hosts #{"example.org"}}}))
                           "Only https")))
      (finally (.stop server 0)))))

(deftest browser-flow
  (let [[s src file] (bank-store)
        req (fn [method path form] (web/app s {:method method :path path :query {} :form form
                                               :headers {"host" "localhost:8080"}}))]
    (testing "the new-source form starts from the template"
      (is (str/includes? (:body (req "GET" "/type/meta/Source" {})) "A source is one EDN map")))
    (testing "preview shows the plan and an import button carrying the file"
      (let [r (req "POST" (str "/e/" src "/do/source/preview") {"file" file})]
        (is (= 200 (:status r)))
        (is (str/includes? (:body r) "3 records: 3 new"))
        (is (str/includes? (:body r) "REMA 1000 BERGEN"))
        (is (str/includes? (:body r) (str "action=\"/e/" src "/do/source/import\"")))
        (is (empty? (store/ids-of-type s :transaction/Transaction)))))
    (testing "import, then the source page shows the result"
      (is (= 303 (:status (req "POST" (str "/e/" src "/do/source/import") {"file" file}))))
      (is (str/includes? (:body (req "GET" (str "/e/" src) {})) "3 records: 3 new")))
    (testing "a broken spec is reported on the form"
      (store/set-attr! s src :source/spec "{:kind :csv :map {:type :nope/Nope :attrs {}}}")
      (let [r (req "POST" (str "/e/" src "/do/source/check") {})]
        (is (str/includes? (:body r) "not a known type"))))
    (io/delete-file file true)))
