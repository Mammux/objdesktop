(ns od.web-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [od.examples :as examples]
            [od.html :as h]
            [od.store :as store]
            [od.web :as web]))

(defn- req
  ([s method path] (req s method path {}))
  ([s method path form]
   (web/app s {:method method :path path :query {} :form form
               :headers {"host" "localhost:8080"}})))

(defn- find-id [s type label]
  (first (filter #(= label (store/label s %)) (store/ids-of-type s type))))

(deftest html-escapes
  (is (= "<p class=\"a\">&lt;b&gt; &amp; &quot;</p>" (h/html [:p {:class "a"} "<b> & \""])))
  (is (= "<input required>" (h/html [:input {:required true :value nil}]))))

(deftest pages-render
  (let [s (examples/load-sample! (store/create))
        note (find-id s :note/Note "Key matrix findings")]
    (doseq [path ["/" "/log" "/type/person/Person" "/type/project/Project" "/tx/1"
                  (str "/e/" note) (str "/e/" note "/do/note/extract-links")
                  (str "/e/" note "/do/entity/edit") (str "/e/" note "/do/entity/add-to-project")]]
      (testing path
        (is (= 200 (:status (req s "GET" path))))))
    (is (str/includes? (:body (req s "GET" (str "/e/" note))) "Referenced by"))
    (is (= 404 (:status (req s "GET" "/e/00000000-0000-0000-0000-000000000000"))))
    (is (= 404 (:status (req s "GET" "/type/no/Such"))))))

(deftest create-run-and-undo-through-the-web
  (let [s (examples/load-sample! (store/create))
        note (find-id s :note/Note "Key matrix findings")
        project (find-id s :project/Project "Pathfinder campaign")]
    (testing "create from the generic form"
      (let [r (req s "POST" "/new/person/Person" {"person/name" "Lise"})]
        (is (= 303 (:status r)))
        (is (find-id s :person/Person "Lise"))))
    (testing "an action returning several objects shows a list"
      (let [r (req s "POST" (str "/e/" note "/do/note/extract-links") {})]
        (is (= 200 (:status r)))
        (is (str/includes? (:body r) "tdv2200-service-manual.pdf"))))
    (testing "required parameters are checked"
      (is (= 400 (:status (req s "POST" (str "/e/" note "/do/entity/add-to-project") {"project" ""})))))
    (testing "a ref parameter"
      (is (= 303 (:status (req s "POST" (str "/e/" note "/do/entity/add-to-project") {"project" project}))))
      (is (some #{note} (store/refs s project :project/member))))
    (testing "undo from the web"
      (req s "POST" "/undo")
      (is (not (some #{note} (store/refs s project :project/member)))))
    (testing "cross-origin posts are refused"
      (is (= 403 (:status (web/app s {:method "POST" :path "/undo" :query {} :form {}
                                      :headers {"host" "localhost:8080" "origin" "http://evil.example"}})))))))
