(ns od.meta-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [od.examples :as examples]
            [od.meta :as meta]
            [od.registry :as reg]
            [od.store :as store]
            [od.types]
            [od.web :as web]))

(defn- run [s id action params]
  ((:run (reg/action action)) s id params))

(defn- refused-message [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e
         (when (reg/user-error? e) (ex-message e)))))

(defn- part-type
  "A store with a Part type: name (label), datasheet url, and used-in, a
  many-valued reference to projects."
  []
  (let [s (examples/load-sample! (store/create))
        t (store/create! s :meta/Type {:type/name "Part"})]
    (run s t :meta/add-attribute {:name "name" :kind "string" :cardinality "one" :label "yes"})
    (run s t :meta/add-attribute {:name "datasheet" :kind "url" :cardinality "one"})
    (run s t :meta/add-attribute {:name "used in" :kind "ref" :cardinality "many" :ref-type "project/Project"})
    [s t]))

(deftest names
  (is (= :part/Part (meta/type-key "Part")))
  (is (= :bank-account/BankAccount (meta/type-key " Bank account ")))
  (is (= :part/used-in (meta/attr-key :part/Part "Used in")))
  (is (= :crm/score (meta/attr-key :part/Part "crm/score")))
  (is (refused-message #(meta/type-key "3D printer")))
  (is (refused-message #(meta/type-key "Type")) "reserved namespace")
  (is (refused-message #(meta/attr-key :part/Part "entity/type"))))

(deftest a-type-defined-in-the-store-works-like-a-built-in-one
  (let [[s t] (part-type)
        project (first (store/ids-of-type s :project/Project))]
    (testing "the registry knows the type and its attributes"
      (is (= "Part" (reg/type-name :part/Part)))
      (is (= [:part/datasheet :part/name :part/used-in] (:attrs (reg/type-def :part/Part))))
      (is (= [:part/name] (:label-attrs (reg/type-def :part/Part))))
      (is (= #{:part/name :part/datasheet} (set (map :attr (reg/creatable-attrs :part/Part))))))
    (testing "objects of the new type"
      (let [p (store/create! s :part/Part {:part/name "Teensy 4.1" :part/datasheet "https://example.com/teensy.pdf"})]
        (is (= "Teensy 4.1" (store/label s p)))
        (testing "a many-valued reference, which needs the schema rebuilt"
          (store/add! s p :part/used-in project)
          (store/add! s p :part/used-in (second (store/ids-of-type s :project/Project)))
          (is (= 2 (count (store/refs s p :part/used-in))))
          (is (some #(= {:from p :via :part/used-in} %) (store/referenced-by s project))))
        (testing "the generic Link action offers the reference attribute"
          (is ((:available? (reg/action :entity/link)) s p))
          (is (= [:part/used-in] (map :name ((:params (reg/action :entity/link)) s p))))
          (is (str/includes? (refused-message #(run s p :entity/link {:part/used-in (first (store/ids-of-type s :note/Note))}))
                             "must refer to a Project")))
        (testing "show objects"
          (is (= [p] (run s t :meta/show-objects {}))))))
    (testing "the type object itself"
      (is (= "Part" (store/label s t)))
      (is (= :part/Part (store/value s t :type/key))))))

(deftest refusals
  (let [[s t] (part-type)]
    (is (str/includes? (refused-message #(store/create! s :meta/Type {:type/name "Person"}))
                       "already a type"))
    (is (str/includes? (refused-message #(store/create! s :meta/Type {:type/name "Part"}))
                       "already a type"))
    (is (str/includes? (refused-message #(run s t :meta/add-attribute {:name "datasheet" :kind "url" :cardinality "one"}))
                       "already has"))
    (is (str/includes? (refused-message #(run s t :meta/add-attribute {:name "person/email" :kind "string" :cardinality "one"}))
                       "built-in"))
    (testing "an attribute whose existing values don't fit"
      (let [p (store/create! s :part/Part {:part/name "Teensy"})]
        (store/transact! s "untyped data" [[:db/add (store/ref p) :part/supplier "Elfa"]])
        (is (str/includes? (refused-message #(run s t :meta/add-attribute {:name "supplier" :kind "ref" :cardinality "one"}))
                           "aren't references"))
        (is (nil? (refused-message #(run s t :meta/add-attribute {:name "supplier" :kind "string" :cardinality "one"}))))
        (is (= "Elfa" (store/value s p :part/supplier)))))))

(deftest undo-and-remove
  (let [[s t] (part-type)]
    (testing "undo of adding an attribute takes it out of the type"
      (run s t :meta/add-attribute {:name "notes" :kind "text" :cardinality "one"})
      (is (some #{:part/notes} (:attrs (reg/type-def :part/Part))))
      (store/undo-last! s)
      (is (not (some #{:part/notes} (:attrs (reg/type-def :part/Part))))))
    (testing "remove attribute keeps the data but drops it from the type"
      (let [p (store/create! s :part/Part {:part/name "Teensy" :part/datasheet "https://example.com/t.pdf"})
            ds (first (filter #(= :part/datasheet (store/value s % :attr/key)) (store/refs s t :type/attribute)))]
        (run s t :meta/remove-attribute {:attribute ds})
        (is (not (some #{:part/datasheet} (:attrs (reg/type-def :part/Part)))))
        (is (= "https://example.com/t.pdf" (store/value s p :part/datasheet)))))
    (testing "undo of creating the type removes it from the registry"
      (let [t2 (store/create! s :meta/Type {:type/name "Order"})]
        (is (reg/type-def :order/Order))
        (store/undo-last! s)
        (is (not (store/exists? s t2)))
        (is (nil? (reg/type-def :order/Order)))))))

(deftest round-trip-through-the-file
  (let [file (str (io/file (System/getProperty "java.io.tmpdir") (str "od-meta-" (random-uuid) ".edn")))
        s (examples/load-sample! (store/create file))
        t (store/create! s :meta/Type {:type/name "Part"})
        _ (run s t :meta/add-attribute {:name "name" :kind "string" :cardinality "one" :label "yes"})
        _ (run s t :meta/add-attribute {:name "used in" :kind "ref" :cardinality "many" :ref-type "project/Project"})
        projects (store/ids-of-type s :project/Project)
        p (store/create! s :part/Part {:part/name "Teensy" :part/used-in projects})
        deleted (store/create! s :note/Note {:note/title "Short-lived"})
        _ (store/delete! s deleted)
        reopened (store/open file)]
    (is (= "Part" (reg/type-name :part/Part)))
    (is (= "Teensy" (store/label reopened p)))
    (is (= (set projects) (set (store/refs reopened p :part/used-in))) "many-valued refs survive")
    (testing "ids of deleted objects are not reused after reopening"
      (let [n (store/create! reopened :note/Note {:note/title "New"})]
        (is (> (store/eid reopened n)
               (reduce max (for [{ds :datoms} (butlast (store/log reopened)) [e] ds] e))))))
    (io/delete-file file true)))

(deftest browser
  (let [[s t] (part-type)
        req (fn [method path form] (web/app s {:method method :path path :query {} :form form
                                               :headers {"host" "localhost:8080"}}))]
    (testing "the sidebar lists the new type and the schema types"
      (let [body (:body (req "GET" "/" {}))]
        (is (str/includes? body "/type/part/Part"))
        (is (str/includes? body "Schema"))))
    (testing "create an object of the new type from its page"
      (is (str/includes? (:body (req "GET" "/type/part/Part" {})) "edit this type"))
      (is (= 303 (:status (req "POST" "/new/part/Part" {"part/name" "Teensy" "part/datasheet" ""}))))
      (is (= 1 (count (store/ids-of-type s :part/Part)))))
    (testing "a refused definition shows its reason"
      (let [r (req "POST" "/new/meta/Type" {"type/name" "Person"})]
        (is (= 400 (:status r)))
        (is (str/includes? (:body r) "already a type"))))
    (testing "add attribute through the action form"
      (is (= 200 (:status (req "GET" (str "/e/" t "/do/meta/add-attribute") {}))))
      (is (= 303 (:status (req "POST" (str "/e/" t "/do/meta/add-attribute")
                               {"name" "supplier" "kind" "string" "cardinality" "one" "ref-type" "" "label" "no"}))))
      (is (some #{:part/supplier} (:attrs (reg/type-def :part/Part))))
      (let [r (req "POST" (str "/e/" t "/do/meta/add-attribute")
                   {"name" "supplier" "kind" "string" "cardinality" "one" "ref-type" "" "label" "no"})]
        (is (= 400 (:status r)))
        (is (str/includes? (:body r) "already has"))))))
