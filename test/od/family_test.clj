(ns od.family-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [od.draft :as draft]
            [od.examples :as examples]
            [od.family :as family]
            [od.meta :as meta]
            [od.registry :as reg]
            [od.store :as store]
            [od.vocab :as vocab]
            [od.web :as web]))

(defn- family-store [] (-> (store/create) examples/load-sample! examples/load-family-example!))

(defn- id-of [s n] (first (filter #(= n (store/label s %)) (store/ids-of-type s :person/Person))))

(defn- relatives
  "{relation-word #{names}} for a person."
  [s n]
  (reduce (fn [m {:keys [relation id]}] (update m relation (fnil conj #{}) (store/label s id)))
          {} (family/family s (id-of s n))))

(defn- run [s id action params] ((:run (reg/action action)) s id params))

(deftest derived-relationships
  (let [s (family-store)]
    (testing "Ola: parents, a full sister, a half-brother, a niece, a brother-in-law"
      (is (= {"Father" #{"Per Hansen"}
              "Mother" #{"Liv Hansen"}
              "Sister" #{"Ingrid Hansen"}
              "Half-brother" #{"Jonas Hansen"}
              "Niece" #{"Nora Berg"}
              "Brother-in-law" #{"Erik Berg"}}
             (relatives s "Ola Hansen"))))
    (testing "Erik: married in"
      (is (= {"Wife" #{"Ingrid Hansen"}
              "Daughter" #{"Nora Berg"}
              "Father-in-law" #{"Per Hansen"}
              "Mother-in-law" #{"Liv Hansen"}
              "Brother-in-law" #{"Ola Hansen" "Jonas Hansen"}}
             (relatives s "Erik Berg"))))
    (testing "Nora: two generations up, uncles on her mother's side"
      (is (= {"Father" #{"Erik Berg"} "Mother" #{"Ingrid Hansen"}
              "Grandfather" #{"Per Hansen"} "Grandmother" #{"Liv Hansen"}
              "Uncle" #{"Ola Hansen" "Jonas Hansen"}}
             (relatives s "Nora Berg"))))
    (testing "step-relations: Liv is married to Per, Jonas's father, but isn't Jonas's mother"
      (is (= #{"Liv Hansen"} (get (relatives s "Jonas Hansen") "Stepmother")))
      (is (= #{"Jonas Hansen"} (get (relatives s "Liv Hansen") "Stepson")))
      (is (nil? (get (relatives s "Ola Hansen") "Stepmother")) "not for her own children"))
    (testing "spouses are read both ways from one stored link"
      (is (= #{"Erik Berg"} (get (relatives s "Ingrid Hansen") "Husband")))
      (is (= [(id-of s "Ingrid Hansen")] (store/refs s (id-of s "Erik Berg") :person/spouse)))
      (is (empty? (store/refs s (id-of s "Ingrid Hansen") :person/spouse))))
    (testing "adding one parent updates everyone below"
      (let [kjell (store/create! s :person/Person {:person/name "Kjell Berg" :person/gender "male"})]
        (run s (id-of s "Erik Berg") :family/add-parent {:person kjell})
        (is (= #{"Per Hansen" "Kjell Berg"} (get (relatives s "Nora Berg") "Grandfather")))
        (is (= #{"Nora Berg"} (get (relatives s "Kjell Berg") "Granddaughter")))
        (is (= #{"Ingrid Hansen"} (get (relatives s "Kjell Berg") "Daughter-in-law")))))))

(deftest actions
  (let [s (family-store)
        ola (id-of s "Ola Hansen")
        nora (id-of s "Nora Berg")
        per (id-of s "Per Hansen")]
    (testing "impossible links are refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"own parent" (run s ola :family/add-parent {:person ola})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already a parent" (run s ola :family/add-parent {:person per})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is a descendant of"
                            (run s per :family/add-parent {:person nora})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is a descendant of"
                            (run s nora :family/add-child {:person per})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already linked as spouses"
                            (run s (id-of s "Ingrid Hansen") :family/add-spouse {:person (id-of s "Erik Berg")}))))
    (testing "a new sibling shares the parents, in one step"
      (let [v (store/version s)]
        (run s ola :family/new-relative {:name "Siri Hansen" :relation "sibling" :gender "female"})
        (is (= (inc v) (store/version s))))
      (is (contains? (get (relatives s "Ola Hansen") "Sister") "Siri Hansen"))
      (is (contains? (get (relatives s "Nora Berg") "Aunt") "Siri Hansen")))
    (testing "a new child"
      (run s ola :family/new-relative {:name "Emil Hansen" :relation "child" :gender ""})
      (is (= #{"Emil Hansen"} (get (relatives s "Ola Hansen") "Child")))
      (is (= #{"Emil Hansen"} (get (relatives s "Per Hansen") "Grandchild"))))
    (testing "a sibling needs parents to share"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Add a parent first"
                            (run s per :family/new-relative {:name "X" :relation "sibling"}))))
    (testing "removing a spouse link from either side"
      (let [ingrid (id-of s "Ingrid Hansen")
            erik (id-of s "Erik Berg")]
        (run s ingrid :family/remove-link {:link (str "spouse:" erik)})
        (is (nil? (get (relatives s "Ingrid Hansen") "Husband")))
        (is (store/exists? s erik) "the person is kept")
        (store/undo-last! s)
        (is (= #{"Erik Berg"} (get (relatives s "Ingrid Hansen") "Husband")))))
    (testing "gender only changes the words"
      (run s (id-of s "Jonas Hansen") :family/set-gender {:gender ""})
      (is (nil? (store/value s (id-of s "Jonas Hansen") :person/gender)))
      (is (= #{"Jonas Hansen"} (get (relatives s "Nora Berg") "Uncle or aunt")))
      (is (= #{"Jonas Hansen"} (get (relatives s "Ola Hansen") "Half-sibling")))
      (run s (id-of s "Jonas Hansen") :family/set-gender {:gender "male"})
      (is (contains? (get (relatives s "Nora Berg") "Uncle") "Jonas Hansen")))))

(deftest family-on-person-pages
  (let [s (family-store)
        body (:body (web/app s {:method "GET" :path (str "/e/" (id-of s "Ola Hansen")) :query {} :form {}
                                :headers {"host" "localhost:8080"}}))]
    (is (str/includes? body "<h2>Family</h2>"))
    (is (str/includes? body "Half-brother"))
    (is (str/includes? body "title=\"schema:sibling · wdt:P3373\""))
    (is (str/includes? body "New relative"))
    (is (not (str/includes? body "f-person-gender")) "gender isn't in the generic forms")))

;; ---------------------------------------------------------------- identifiers

(deftest identifiers
  (testing "vocabulary"
    (is (= "https://schema.org/Person" (vocab/expand "schema:Person")))
    (is (= "http://www.wikidata.org/entity/Q5" (vocab/expand "wd:Q5")))
    (is (= "http://www.wikidata.org/prop/direct/P22" (vocab/expand "wdt:P22")))
    (is (= "https://example.org/x" (vocab/expand "https://example.org/x")))
    (is (nil? (vocab/problem "schema:Person")))
    (is (nil? (vocab/problem "https://example.org/vocab#Thing")))
    (is (str/includes? (vocab/problem "nope:Thing") "Unknown prefix"))
    (is (str/includes? (vocab/problem "just words") "isn't an identifier"))
    (is (= ["schema:Book" "wd:Q571"] (vocab/parse-list " schema:Book, wd:Q571\nschema:Book"))))
  (testing "built-in types carry identifiers"
    (is (= ["schema:Person" "wd:Q5" "foaf:Person"] (:same-as (reg/type-def :person/Person))))
    (is (= ["schema:spouse" "wdt:P26" "rel:spouseOf"] (:same-as (reg/attr-def :person/spouse)))))
  (let [file (str (io/file (System/getProperty "java.io.tmpdir") (str "od-ids-" (random-uuid) ".edn")))
        s (store/create file)
        t (store/create! s :meta/Type {:type/name "Book"})]
    (testing "on types defined in the store"
      (run s t :meta/add-same-as {:ids "schema:Book wd:Q571"})
      (is (= ["schema:Book" "wd:Q571"] (:same-as (reg/type-def :book/Book))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown prefix"
                            (run s t :meta/add-same-as {:ids "bogus:Book"})))
      (run s t :meta/add-attribute {:name "isbn" :kind "string" :cardinality "one" :same-as "schema:isbn"})
      (is (= ["schema:isbn"] (:same-as (reg/attr-def :book/isbn))))
      (run s t :meta/remove-same-as {:id "wd:Q571"})
      (is (= ["schema:Book"] (:same-as (reg/type-def :book/Book)))))
    (testing "on types created in one go, as a drafted spec does"
      (store/transact! s "types" (meta/new-types-tx s [{:name "Film" :same-as ["schema:Movie"]
                                                         :attributes [{:name "title" :kind :string :label true
                                                                       :same-as ["schema:name"]}]}]))
      (is (= ["schema:Movie"] (:same-as (reg/type-def :film/Film))))
      (is (= ["schema:name"] (:same-as (reg/attr-def :film/title))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown prefix"
                            (meta/new-types-tx s [{:name "Song" :same-as ["x:Song"] :attributes []}]))))
    (testing "survive reopening"
      (store/open file)
      (is (= ["schema:Book"] (:same-as (reg/type-def :book/Book))))
      (is (= ["schema:isbn"] (:same-as (reg/attr-def :book/isbn)))))
    (io/delete-file file true))
  (testing "Claude sees them when drafting, and is asked for them"
    (let [_ (store/create)
          prompt (draft/system-prompt)]
      (is (str/includes? prompt ":person/Person \"Person\" (labelled by :person/name) same as schema:Person wd:Q5 foaf:Person"))
      (is (str/includes? prompt ":person/spouse ref, many, refers to :person/Person, same as schema:spouse"))
      (is (str/includes? prompt "schema: https://schema.org/"))
      (is (str/includes? prompt "Leave :same-as out rather than guess"))))
  (testing "type pages link them, and list attributes"
    (let [s (store/create)
          body (:body (web/app s {:method "GET" :path "/type/person/Person" :query {} :form {}
                                  :headers {"host" "localhost:8080"}}))]
      (is (str/includes? body "href=\"https://schema.org/Person\""))
      (is (str/includes? body "href=\"http://www.wikidata.org/entity/Q5\""))
      (is (str/includes? body "<summary>Attributes</summary>"))
      (is (str/includes? body "person/parent")))))
