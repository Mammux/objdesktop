(ns od.source
  "Data sources as objects. A meta/Source holds a name and a spec (EDN text,
  see od.source.engine); its actions preview an import, run it, list what it
  brought in, and remove it again. Every import is one transaction, so Undo
  reverses it, and imported objects point back at their source.

  A spec with a :lookup section is a lookup source: instead of importing
  everything, it adds an action to the types it names. The action searches
  with values taken from the object, lets you pick a result, imports just
  that one, and links it from the object, in one undoable step."
  (:require [clojure.string :as str]
            [datascript.core :as d]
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
 [{:attr :source/origin :kind :ref :ref-type :meta/Source :index true :same-as ["prov:hadPrimarySource"]}
  {:attr :source/external-id :kind :string :index true :same-as ["schema:identifier"]}])

;; ---------------------------------------------------------------- helpers

(defn spec-of [s id]
  (engine/read-spec (or (store/value s id :source/spec) "")))

(defn attribution-of [s source-id]
  (try (let [a (:attribution (spec-of s source-id))] (when (and (map? a) (string? (:text a))) a))
       (catch Exception _ nil)))

(defn- safe-href [u] (when (and (string? u) (re-matches #"https?://\S+" u)) u))

(defn credit-view
  "The credit line for data from a source. via: the Source's id, when shown
  on an imported object; derived?: say that the data was changed."
  [s {:keys [text provider url license license-url]} via derived?]
  [:p {:class "credit"}
   (if (safe-href url) [:a {:href url :target "_blank" :rel "noopener noreferrer"} text] text)
   (when license
     (list ", licensed under "
           (if (safe-href license-url) [:a {:href license-url :target "_blank" :rel "noopener noreferrer"} license] license)))
   "."
   (when via (list " Imported by " [:a {:href (str "/e/" via)} (store/label s via)] "."))
   (when derived?
     (str " Converted into objects by Object Desktop, which selects and reformats fields; "
          (or provider "the provider") " is not responsible for these changes."))])

(defn- warnings-view [warnings]
  (for [w warnings] [:p {:class "warning" :role "alert"} w]))

(defn- file-params [s id]
  (let [spec (try (spec-of s id) (catch Exception _ nil))]
    (if (engine/file-kind? spec)
      [{:name :file :label (str (if (= :xml (:kind spec)) "XML" "CSV") " file on this computer")
        :kind :string :required true
        :default (get-in spec [(:kind spec) :file])}]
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
  (let [{:keys [objects errors pages warnings]} the-plan
        shown (take 50 (remove #(= :unchanged (:status %)) objects))]
    (list
     (warnings-view warnings)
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

(reg/register-note!
 {:id :source/credit
  :render (fn [s id]
            (if (= :meta/Source (store/entity-type s id))
              (when-let [a (attribution-of s id)] (credit-view s a nil false))
              (when-let [src (:id (store/value s id :source/origin))]
                (when (store/exists? s src)
                  (when-let [a (attribution-of s src)] (credit-view s a src true))))))})

(reg/register-action!
 {:id :source/preview
  :label "Preview import"
  :applies-to #{:meta/Source}
  :params file-params
  :run (fn [s id {:keys [file]}]
         (let [the-plan (engine/plan s id (spec-of s id) file)]
           {:view (list (when-let [a (attribution-of s id)] (credit-view s a nil true))
                        (preview-view s the-plan))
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

;; ---------------------------------------------------------------- lookups

(defn- link-attr-for [{:keys [link]} type]
  (if (map? link) (get link type) link))

(defn- clean [s patterns]
  (str/trim (reduce (fn [s p] (str/replace s (re-pattern p) "")) (str s) patterns)))

(defn- input-default [s id {:keys [from clean-patterns] :as input}]
  (when from
    (let [v (store/value s id from)]
      (when (some? v) (clean v (or (:clean input) clean-patterns []))))))

(defn- similar-key
  "The attribute and raw value used to find similar objects: the first input
  that is taken from the object."
  [s id {:keys [inputs]}]
  (first (for [[_ {:keys [from]}] inputs
               :when from
               :let [v (store/value s id from)]
               :when (some? v)]
           [from v])))

(defn- similar-objects [s id lookup link-attr]
  (when-let [[attr v] (similar-key s id lookup)]
    (let [type (store/entity-type s id)]
      (vec (for [o (store/ids-of-type s type)
                 :when (and (not= o id)
                            (= v (store/value s o attr))
                            (nil? (store/value s o link-attr)))]
             o)))))

(defn- lookup-params [s id {:keys [lookup]}]
  (let [similar (similar-key s id lookup)]
    (concat
     (for [[k input] (:inputs lookup)]
       {:name k :label (or (:label input) (name k)) :kind :string
        :default (input-default s id input)})
     (when similar
       [{:name :link-similar :label (str "Also link other objects with the same " (name (first similar)))
         :kind :choice :default "yes" :options [["yes" "Yes"] ["no" "No"]]}]))))

(defn- choice-details [s the-plan main-ext]
  (let [{:keys [attrs id type]} (first (filter #(= main-ext (:ext %)) (:objects the-plan)))
        label-attrs (set (:label-attrs (reg/type-def type)))]
    (list
     (str/join " · " (for [[a vs] (sort-by key attrs)
                           :when (not (label-attrs a))]
                       (str/join ", " (map #(fmt % s) vs))))
     (when id [:span {:class "muted"} " (already among your objects)"]))))

(defn run-lookup
  "Without :pick in params: search and offer the results as choices. With
  :pick: import the chosen result and link it from the object (and, if asked,
  from similar objects)."
  [s source-id id params]
  (let [spec (spec-of s source-id)
        lookup (:lookup spec)
        type (store/entity-type s id)
        link-attr (link-attr-for lookup type)
        ident (get-in spec [:map :identity])
        map-type (get-in spec [:map :type])
        inputs (into {} (for [k (keys (:inputs lookup))] [k (str/trim (or (get params k) ""))]))]
    (let [problems (engine/check-spec spec)]
      (when (seq problems) (engine/refuse (str "The source's spec has problems: " (str/join " " problems)))))
    (when-not (and link-attr (reg/ref-attr? link-attr) (some #{link-attr} (:attrs (reg/type-def type))))
      (engine/refuse (str (reg/type-name type) " needs a reference attribute "
                          (if link-attr (name link-attr) "to link to")
                          " before this lookup can link its result. Add it with Add attribute on the type.")))
    (when (every? str/blank? (vals inputs))
      (engine/refuse "Please fill in something to look up."))
    (let [{:keys [items pages warnings]} (engine/fetch-lookup spec inputs)
          ext-of #(str source-id "/" (subs (str map-type) 1) "/" (engine/identity-value % ident))
          pick (not-empty (get params :pick))]
      (if pick
        (let [item (first (filter #(= pick (engine/identity-value % ident)) items))
              _ (when-not item (engine/refuse "That result isn't in the answer any more. Please look it up again."))
              the-plan (engine/plan-items s source-id spec [item] pages)
              ext (ext-of item)
              similar (when (= "yes" (get params :link-similar)) (similar-objects s id lookup link-attr))
              targets (cons id similar)
              target-label (or (some #(some-> (get-in (first (filter (fn [o] (= ext (:ext o))) (:objects the-plan))) [:attrs %]) first str)
                                     (:label-attrs (reg/type-def map-type)))
                               pick)]
          (engine/apply! s source-id the-plan
                         {:description (str (:label lookup "Look up") ": " (store/label s id) " → " target-label
                                            (when (seq similar) (str " (and " (count similar) " similar)")))
                          :extra (fn [ref-of]
                                   (for [t targets] [:db/add (store/ref t) link-attr (ref-of ext)]))})
          id)
        (let [choices (vec (for [item (take 25 items)
                                 :let [k (engine/identity-value item ident)]
                                 :when k
                                 :let [p (engine/plan-items s source-id spec [item] pages)]]
                             {:label (planned-label (first (filter #(= (ext-of item) (:ext %)) (:objects p))) s)
                              :details (choice-details s p (ext-of item))
                              :button "Use this"
                              :params (merge inputs
                                             {:pick k}
                                             (when-let [ls (get params :link-similar)] {:link-similar ls}))}))]
          {:view (list
                  (warnings-view warnings)
                  (when-let [a (:attribution spec)] (when (string? (:text a)) (credit-view s a nil false)))
                  [:p (if (empty? choices)
                        (str "No matches for " (str/join ", " (remove str/blank? (vals inputs))) ".")
                        (str (count items) (if (= 1 (count items)) " match" " matches")
                             (when (> (count items) 25) ", showing the first 25")
                             ". Choose one to link from " (store/label s id) "."))]
                  (when (empty? choices)
                    [:p {:class "muted"} "Try a shorter or different search, or an organisation number."]))
           :choices choices})))))

(defn- lookup-actions
  "Store layer loader: one action per lookup source."
  [db]
  {:actions
   (into {}
         (for [dt (d/datoms db :avet :entity/type :meta/Source)
               :let [ent (d/entity db (:e dt))
                     source-id (:entity/id ent)
                     spec (try (engine/read-spec (or (:source/spec ent) "")) (catch Exception _ nil))
                     lookup (:lookup spec)]
               :when (and source-id (map? lookup) (coll? (:applies-to lookup)))]
           (let [aid (keyword "lookup" source-id)]
             [aid {:id aid
                   :label (or (:label lookup) (str "Look up in " (:source/name ent)))
                   :applies-to (set (:applies-to lookup))
                   :source source-id
                   :params (fn [s id] (lookup-params s id (spec-of s source-id)))
                   :run (fn [s id params] (run-lookup s source-id id params))}])))})

(reg/add-dynamic-loader! :b-sources lookup-actions)
