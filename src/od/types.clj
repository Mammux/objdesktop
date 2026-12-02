(ns od.types
  "The first object types: Person, Note, Project and Link, plus actions that
  work on any object. Another namespace can add types or actions the same way."
  (:require [clojure.string :as str]
            [od.meta]
            [od.source]
            [od.draft]
            [od.family]
            [od.view]
            [od.design]
            [od.registry :as reg]
            [od.store :as store])
  (:import [java.util Date]))

;; ---------------------------------------------------------------- types

(reg/register-type!
 {:type :person/Person
  :name "Person"
  :same-as ["schema:Person" "wd:Q5" "foaf:Person"]
  :attrs [{:attr :person/name :kind :string :same-as ["schema:name" "foaf:name"]}
          {:attr :person/email :kind :string :cardinality :many :same-as ["schema:email"]}
          {:attr :person/handle :kind :string :cardinality :many}
          ;; Family: only parents and spouses are stored; od.family derives the rest.
          {:attr :person/parent :kind :ref :cardinality :many :ref-type :person/Person
           :same-as ["schema:parent" "rel:childOf"]}
          {:attr :person/spouse :kind :ref :cardinality :many :ref-type :person/Person
           :same-as ["schema:spouse" "wdt:P26" "rel:spouseOf"]}
          {:attr :person/gender :kind :string :no-form true :same-as ["schema:gender" "wdt:P21"]}]
  :label-attrs [:person/name]
  :list-attrs [:person/email]})

(reg/register-type!
 {:type :note/Note
  :name "Note"
  :same-as ["schema:NoteDigitalDocument"]
  :attrs [{:attr :note/title :kind :string :same-as ["schema:name"]}
          {:attr :note/text :kind :text :same-as ["schema:text"]}
          {:attr :note/created :kind :inst :same-as ["schema:dateCreated"]}
          {:attr :note/about :kind :ref :cardinality :many :same-as ["schema:about"]}]
  :label-attrs [:note/title]
  :list-attrs [:note/created]
  :on-create #(merge {:note/created (Date.)} %)})

(reg/register-type!
 {:type :project/Project
  :name "Project"
  :same-as ["schema:Project", "wd:Q170584"]
  :attrs [{:attr :project/name :kind :string :same-as ["schema:name"]}
          {:attr :project/status :kind :string}
          {:attr :project/description :kind :text :same-as ["schema:description"]}
          {:attr :project/member :kind :ref :cardinality :many}]
  :label-attrs [:project/name]
  :list-attrs [:project/status]
  :on-create #(merge {:project/status "active"} %)})

(reg/register-type!
 {:type :link/Link
  :name "Link"
  :same-as ["schema:WebPage"]
  :attrs [{:attr :link/url :kind :url :same-as ["schema:url"]}
          {:attr :link/title :kind :string :same-as ["schema:name"]}
          {:attr :link/source :kind :ref :same-as ["schema:isBasedOn"]}
          {:attr :link/tag :kind :string :cardinality :many :same-as ["schema:keywords"]}]
  :label-attrs [:link/title :link/url]
  :list-attrs [:link/url]})

;; ---------------------------------------------------------------- helpers

(defn blank->nil [s] (when-not (str/blank? s) s))

(defn find-urls [text]
  (vec (distinct (re-seq #"https?://[^\s<>\"']+[^\s<>\"'.,;:!?)\]]" (or text "")))))

(defn everything-touching
  "Members of a project, objects pointing at it, and objects pointing at any member."
  [s project-id]
  (let [members (store/refs s project-id :project/member)]
    (->> (concat members
                 (map :from (store/referenced-by s project-id))
                 (mapcat #(map :from (store/referenced-by s %)) members))
         (remove #{project-id})
         distinct
         (sort-by #(store/label s %))
         vec)))

;; ---------------------------------------------------------------- actions on any object

(reg/register-action!
 {:id :entity/edit
  :label "Edit attributes"
  :applies-to :any
  :params (fn [s id]
            (for [{:keys [attr kind]} (reg/creatable-attrs (store/entity-type s id))]
              {:name attr :label (name attr) :kind kind :default (store/value s id attr)}))
  :run (fn [s id params]
         (let [e (store/ref id)
               tx (for [{:keys [attr]} (reg/creatable-attrs (store/entity-type s id))
                        :let [new (blank->nil (get params attr))
                              old (store/value s id attr)]
                        :when (not= new old)]
                    (if new [:db/add e attr new] [:db/retract e attr old]))]
           (store/transact! s (str "Edit " (store/label s id)) (vec tx))
           id))})

(reg/register-action!
 {:id :entity/add-to-project
  :label "Add to project"
  :applies-to :any
  :params [{:name :project :label "Project" :kind :ref :ref-type :project/Project :required true}]
  :run (fn [s id {:keys [project]}]
         (store/transact! s (str "Add " (store/label s id) " to " (store/label s project))
                          [[:db/add (store/ref project) :project/member (store/ref id)]])
         project)})

(reg/register-action!
 {:id :entity/delete
  :label "Delete"
  :applies-to :any
  :params []
  :run (fn [s id _]
         (store/transact! s (str "Delete " (store/label s id))
                          [[:db.fn/retractEntity (store/ref id)]])
         nil)})

;; ---------------------------------------------------------------- Person

(reg/register-action!
 {:id :person/add-email
  :label "Add email address"
  :applies-to #{:person/Person}
  :params [{:name :email :label "Email" :kind :string :required true}]
  :run (fn [s id {:keys [email]}]
         (store/add! s id :person/email (str/trim email))
         id)})

(reg/register-action!
 {:id :person/new-note
  :label "New note about this person"
  :applies-to #{:person/Person}
  :params (fn [s id]
            [{:name :title :label "Title" :kind :string :required true
              :default (str "About " (store/label s id))}
             {:name :text :label "Text" :kind :text}])
  :run (fn [s id {:keys [title text]}]
         (store/create! s :note/Note {:note/title title
                                      :note/text (blank->nil text)
                                      :note/about [id]}))})

;; ---------------------------------------------------------------- Note

(reg/register-action!
 {:id :note/extract-links
  :label "Extract links from text"
  :applies-to #{:note/Note}
  :params []
  :run (fn [s id _]
         (let [known (set (for [l (store/ids-of-type s :link/Link)
                                :when (= id (:id (store/value s l :link/source)))]
                            (store/value s l :link/url)))]
           (vec (for [url (find-urls (store/value s id :note/text))
                      :when (not (known url))]
                  (store/create! s :link/Link {:link/url url :link/source id})))))})

;; ---------------------------------------------------------------- Project

(reg/register-action!
 {:id :project/add-note
  :label "Add a note"
  :applies-to #{:project/Project}
  :params [{:name :title :label "Title" :kind :string :required true}
           {:name :text :label "Text" :kind :text}]
  :run (fn [s id {:keys [title text]}]
         (let [note (store/create! s :note/Note {:note/title title :note/text (blank->nil text)})]
           (store/add! s id :project/member note)
           note))})

(reg/register-action!
 {:id :project/set-status
  :label "Change status"
  :applies-to #{:project/Project}
  :params (fn [s id]
            [{:name :status :label "Status" :kind :choice :required true
              :options ["active" "paused" "archived"]
              :default (store/value s id :project/status)}])
  :run (fn [s id {:keys [status]}]
         (store/set-attr! s id :project/status status)
         id)})

(reg/register-action!
 {:id :project/everything
  :label "Show everything touching this project"
  :applies-to #{:project/Project}
  :params []
  :run (fn [s id _] (everything-touching s id))})

;; ---------------------------------------------------------------- Link

(reg/register-action!
 {:id :link/add-tag
  :label "Add tag"
  :applies-to #{:link/Link}
  :params [{:name :tag :label "Tag" :kind :string :required true}]
  :run (fn [s id {:keys [tag]}]
         (store/add! s id :link/tag (str/trim tag))
         id)})
