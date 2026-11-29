(ns od.store-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [od.examples :as examples]
            [od.registry :as reg]
            [od.store :as store]
            [od.types :as types]))

(defn- run-action [s id action-id params]
  ((:run (reg/action action-id)) s id params))

(deftest create-and-read
  (let [s (store/create)
        kari (store/create! s :person/Person {:person/name "Kari" :person/email ["k@example.no"]})]
    (is (= "Kari" (store/label s kari)))
    (is (= :person/Person (store/entity-type s kari)))
    (is (= [kari] (store/ids-of-type s :person/Person)))
    (is (= ["k@example.no"] (store/values s kari :person/email)))))

(deftest single-valued-attributes-are-replaced
  (let [s (store/create)
        kari (store/create! s :person/Person {:person/name "Kari"})]
    (store/set-attr! s kari :person/name "Kari N.")
    (is (= ["Kari N."] (store/values s kari :person/name)))
    (store/set-attr! s kari :person/name nil)
    (is (= [] (store/values s kari :person/name)))))

(deftest many-valued-attributes-accumulate
  (let [s (store/create)
        kari (store/create! s :person/Person {:person/name "Kari"})]
    (store/add! s kari :person/email "a@example.no")
    (store/add! s kari :person/email "b@example.no")
    (is (= #{"a@example.no" "b@example.no"} (set (store/values s kari :person/email))))))

(deftest references-are-indexed-both-ways
  (let [s (store/create)
        kari (store/create! s :person/Person {:person/name "Kari"})
        project (store/create! s :project/Project {:project/name "Keyboard" :project/member [kari]})]
    (is (= [kari] (store/refs s project :project/member)))
    (is (= [{:from project :via :project/member}] (store/referenced-by s kari)))))

(deftest undo-restores-previous-state
  (let [s (store/create)
        kari (store/create! s :person/Person {:person/name "Kari"})]
    (store/set-attr! s kari :person/name "Kari N.")
    (store/undo-last! s)
    (is (= "Kari" (store/label s kari)))
    (testing "undoing a creation removes the object, undoing that brings it back"
      (let [n (store/create! s :note/Note {:note/title "Temp"})]
        (store/undo-last! s)
        (is (not (store/exists? s n)))
        (store/undo-last! s)
        (is (= "Temp" (store/label s n)))))))

(deftest delete-and-undo
  (let [s (store/create)
        kari (store/create! s :person/Person {:person/name "Kari"})
        project (store/create! s :project/Project {:project/name "Keyboard" :project/member [kari]})]
    (store/delete! s kari)
    (is (not (store/exists? s kari)))
    (is (= [] (store/refs s project :project/member)) "deleting also removes references to it")
    (store/undo-last! s)
    (is (= [kari] (store/refs s project :project/member)))))

(deftest history-records-every-change
  (let [s (store/create)
        kari (store/create! s :person/Person {:person/name "Kari"})]
    (store/set-attr! s kari :person/name "Kari N.")
    (is (= 2 (count (distinct (map (comp :tx :entry) (store/history s kari))))))))

(deftest save-and-open-round-trip
  (let [file (str (io/file (System/getProperty "java.io.tmpdir") (str "od-test-" (random-uuid) ".edn")))
        s (examples/load-sample! (store/create file))
        reopened (store/open file)]
    (is (= (store/version s) (store/version reopened)))
    (is (= (set (map #(store/label s %) (store/all-ids s)))
           (set (map #(store/label reopened %) (store/all-ids reopened)))))
    (testing "references survive the round trip"
      (let [p (first (filter #(= "TDV 2200 USB adapter" (store/label reopened %))
                             (store/ids-of-type reopened :project/Project)))]
        (is (= 4 (count (store/refs reopened p :project/member))))))
    (testing "new objects after reopening don't collide with old ones"
      (let [n (store/create! reopened :note/Note {:note/title "After reopen"})]
        (is (= "After reopen" (store/label reopened n)))
        (is (= (inc (count (store/all-ids s))) (count (store/all-ids reopened))))))
    (io/delete-file file true)))

(deftest actions
  (let [s (examples/load-sample! (store/create))
        note (first (filter #(= "Key matrix findings" (store/label s %)) (store/ids-of-type s :note/Note)))
        project (first (filter #(= "TDV 2200 USB adapter" (store/label s %)) (store/ids-of-type s :project/Project)))]
    (testing "actions are found for a type, including the generic ones"
      (is (= #{:note/extract-links :entity/edit :entity/add-to-project :entity/delete :entity/link :view/design :view/accept}
             (set (map :id (reg/actions-for :note/Note))))))
    (testing "extract links creates Link objects pointing back at the note, once"
      (let [links (run-action s note :note/extract-links {})]
        (is (= ["https://example.com/tdv2200-service-manual.pdf"]
               (map #(store/value s % :link/url) links)))
        (is (= 1 (count (filter #(= :link/source (:via %)) (store/referenced-by s note)))))
        (is (= [] (run-action s note :note/extract-links {})))))
    (testing "everything touching a project"
      (is (= #{"Key matrix findings" "Firmware plan" "QMK documentation" "Ola Hansen"
               "https://example.com/tdv2200-service-manual.pdf"}
             (set (map #(store/label s %) (types/everything-touching s project))))))
    (testing "edit only changes what changed"
      (run-action s note :entity/edit {:note/title "Matrix findings" :note/text (store/value s note :note/text)})
      (is (= "Matrix findings" (store/label s note)))
      (is (= "Edit Key matrix findings" (:description (peek (store/log s))))))))

(deftest find-urls
  (is (= ["https://example.com/a" "http://example.org/b"]
         (types/find-urls "See https://example.com/a, and (http://example.org/b) today."))))
