(ns od.source
  "Data sources as objects. A meta/Source holds a name and a spec (EDN text,
  see od.source.engine); its actions preview an import, run it, list what it
  brought in, and remove it again. Every import is one transaction, so Undo
  reverses it, and imported objects point back at their source."
  (:require [clojure.string :as str]
            [od.registry :as reg]
            [od.source.engine :as engine]
            [od.store :as store])
  (:import [java.text SimpleDateFormat]
           [java.util Date]))

(def spec-template
  ";; A source is one EDN map. This one reads a bank export (CSV).
;; Change :type and :attrs to fit a type you have defined.
{:kind :csv
 :csv {:separator \";\" :encoding \"UTF-8\" :file \"/path/to/export.csv\"}
 :map {:type :transaction/Transaction
       ;; Without :identity, rows are told apart by their mapped values,
       ;; so importing the same file twice doesn't duplicate anything.
       :attrs {:transaction/date   {:path [\"Dato\"] :as :date :format \"dd.MM.yyyy\"}
               :transaction/text   [\"Beskrivelse\"]
               :transaction/amount {:path [\"Beløp\"] :as :number :decimal \",\"}}}}

;; A JSON API looks like this instead:
;; {:kind :http-json
;;  :http {:url \"https://mastodon.example/api/v1/bookmarks\"
;;         :allow-hosts #{\"mastodon.example\"}
;;         :auth {:type :bearer :env \"MASTODON_TOKEN\"}}
;;  :items []                                   ; path to the list in each response
;;  :paginate {:type :link-header :max-pages 5}
;;  :map {:type :post/Post
;;        :identity [:id]
;;        :attrs {:post/text {:path [:content] :as :html}
;;                :post/url [:url]
;;                :post/tag [:tags :* :name]               ; :* = each item of a list
;;                :post/author {:ref :person/Person
;;                              :identity [:account :acct]
;;                              :attrs {:person/name [:account :display_name]
;;                                      :person/handle [:account :acct]}}}}}
")

(reg/register-type!
 {:type :meta/Source
  :name "Source"
  :meta? true
  :attrs [{:attr :source/name :kind :string}
          {:attr :source/spec :kind :text :code true}
          {:attr :source/last-run :kind :inst}
          {:attr :source/last-result :kind :string}]
  :label-attrs [:source/name]
  :list-attrs [:source/last-run :source/last-result]
  :create-defaults {:source/spec spec-template}})

;; Provenance on imported objects. Not part of any type's attribute list, but
;; known to the registry so references and lookups work.
(reg/register-attrs!
 [{:attr :source/origin :kind :ref :ref-type :meta/Source :index true}
  {:attr :source/external-id :kind :string :index true}])

;; ---------------------------------------------------------------- helpers

(defn spec-of [s id]
  (engine/read-spec (or (store/value s id :source/spec) "")))

(defn- file-params [s id]
  (let [spec (try (spec-of s id) (catch Exception _ nil))]
    (if (= :csv (:kind spec))
      [{:name :file :label "CSV file on this computer" :kind :string :required true
        :default (get-in spec [:csv :file])}]
      [])))

(defn- fmt [v s]
  (cond
    (nil? v) ""
    (:id v) (if (store/exists? s (:id v)) (store/label s (:id v)) "(gone)")
    (:new v) "(new object)"
    (instance? Date v) (.format (SimpleDateFormat. "yyyy-MM-dd") v)
    :else (str v)))

(defn- fmt-set [vs s]
  (str/join ", " (map #(fmt % s) (sort-by str vs))))

(defn- planned-label [{:keys [type attrs id ext]} s]
  (or (when id (store/label s id))
      (some #(some-> (get attrs %) first str) (:label-attrs (reg/type-def type)))
      (last (str/split ext #"/"))))

(defn preview-view
  "Hiccup for a plan."
  [s the-plan]
  (let [{:keys [objects errors pages]} the-plan
        shown (take 50 (remove #(= :unchanged (:status %)) objects))]
    (list
     [:p [:strong (engine/summary the-plan)]
      [:span {:class "muted"} (str " · " pages (if (= 1 pages) " page" " pages") " fetched. Nothing has been written yet.")]]
     (when (seq errors)
       (list [:h2 "Problems"]
             [:ul {:class "objects"}
              (for [{:keys [item attr message]} (take 20 errors)]
                [:li (str "Record " (inc item) (when attr (str ", " (name attr))) ": " message)])]
             (when (> (count errors) 20) [:p {:class "muted"} (str "… and " (- (count errors) 20) " more.")])))
     [:h2 "What would change"]
     (if (empty? shown)
       [:p {:class "muted"} "Nothing: everything is up to date."]
       [:div {:class "scroll"}
        [:table
         [:thead [:tr [:th "Status"] [:th "Object"] [:th "Type"] [:th "Values"]]]
         [:tbody
          (for [{:keys [status type attrs changes] :as o} shown]
            [:tr
             [:td (name status)]
             [:td (planned-label o s)]
             [:td (reg/type-name type)]
             [:td (if (= :new status)
                    (interpose [:br] (for [[a vs] (sort-by key attrs)]
                                       (str (name a) ": " (fmt-set (map #(if (:ext %) {:new (:ext %)} %) vs) s))))
                    (interpose [:br] (for [[a {:keys [old new]}] (sort-by key changes)]
                                       (str (name a) ": " (fmt-set old s) " → " (fmt-set new s)))))]])]]])
     (when (> (count (remove #(= :unchanged (:status %)) objects)) 50)
       [:p {:class "muted"} "Showing the first 50."]))))

;; ---------------------------------------------------------------- actions

(reg/register-action!
 {:id :source/preview
  :label "Preview import"
  :applies-to #{:meta/Source}
  :params file-params
  :run (fn [s id {:keys [file]}]
         (let [the-plan (engine/plan s id (spec-of s id) file)]
           {:view (preview-view s the-plan)
            :next {:action :source/import
                   :label (if (some #(not= :unchanged (:status %)) (:objects the-plan))
                            "Import these" "Import anyway")
                   :params (if file {:file file} {})}}))})

(reg/register-action!
 {:id :source/import
  :label "Import now"
  :applies-to #{:meta/Source}
  :params file-params
  :run (fn [s id {:keys [file]}]
         (let [the-plan (engine/plan s id (spec-of s id) file)]
           (engine/apply! s id the-plan)
           id))})

(reg/register-action!
 {:id :source/show-imported
  :label "Show imported objects"
  :applies-to #{:meta/Source}
  :params []
  :run (fn [s id _]
         (vec (sort-by #(str/lower-case (store/label s %)) (engine/imported-ids s id))))})

(reg/register-action!
 {:id :source/delete-imported
  :label "Delete imported objects"
  :applies-to #{:meta/Source}
  :available? (fn [s id] (seq (engine/imported-ids s id)))
  :params []
  :run (fn [s id _]
         (let [ids (engine/imported-ids s id)]
           (store/transact! s (str "Delete " (count ids) " objects imported by " (store/label s id))
                            (vec (for [i ids] [:db.fn/retractEntity (store/ref i)])))
           id))})

(reg/register-action!
 {:id :source/check
  :label "Check spec"
  :applies-to #{:meta/Source}
  :params []
  :run (fn [s id _]
         (let [problems (engine/check-spec (spec-of s id))]
           {:view (if (seq problems)
                    (list [:p {:class "error"} "The spec has problems:"]
                          [:ul {:class "objects"} (for [p problems] [:li p])])
                    [:p "The spec looks fine. Run " [:strong "Preview import"] " to try it."])}))})
