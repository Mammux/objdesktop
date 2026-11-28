(ns od.family
  "Family relationships between people.

  Only two relationships are stored: person/parent (a person's parents) and
  person/spouse (stored once, read both ways). Everything else is derived by
  Datalog rules when asked: siblings and half-siblings, grandparents and
  grandchildren, uncles and aunts, nephews and nieces, cousins, in-laws and
  step-relations. Nothing derived is stored, so nothing gets out of step:
  add a parent, and siblings, cousins and grandchildren follow.

  person/gender, if set, only chooses the words: father or mother, brother or
  sister, and so on."
  (:require [clojure.string :as str]
            [datascript.core :as d]
            [od.registry :as reg]
            [od.store :as store])
  (:import [java.util UUID]))

(def rules
  '[[(parent ?c ?p) [?c :person/parent ?p]]
    [(child ?p ?c) [?c :person/parent ?p]]
    [(spouse ?a ?b) [?a :person/spouse ?b]]
    [(spouse ?a ?b) [?b :person/spouse ?a]]
    [(sibling ?a ?b) [?a :person/parent ?p] [?b :person/parent ?p] [(not= ?a ?b)]]
    [(grandparent ?c ?g) [?c :person/parent ?p] [?p :person/parent ?g]]
    [(grandchild ?g ?c) [?c :person/parent ?p] [?p :person/parent ?g]]
    [(great-grandparent ?c ?g) [?c :person/parent ?p] [?p :person/parent ?q] [?q :person/parent ?g]]
    [(great-grandchild ?g ?c) [?c :person/parent ?p] [?p :person/parent ?q] [?q :person/parent ?g]]
    [(uncle-aunt ?c ?u) [?c :person/parent ?p] (sibling ?p ?u)]
    [(uncle-aunt ?c ?u) [?c :person/parent ?p] (sibling ?p ?s) (spouse ?s ?u)]
    [(nephew-niece ?u ?c) (uncle-aunt ?c ?u)]
    [(cousin ?a ?b) [?a :person/parent ?p] (sibling ?p ?q) [?b :person/parent ?q] [(not= ?a ?b)]]
    [(step-parent ?c ?sp) [?c :person/parent ?p] (spouse ?p ?sp) (not [?c :person/parent ?sp])]
    [(step-child ?sp ?c) (step-parent ?c ?sp)]
    [(parent-in-law ?a ?pl) (spouse ?a ?s) [?s :person/parent ?pl]]
    [(child-in-law ?a ?cl) [?c :person/parent ?a] (spouse ?c ?cl)]
    [(sibling-in-law ?a ?b) (spouse ?a ?s) (sibling ?s ?b)]
    [(sibling-in-law ?a ?b) (sibling ?a ?s) (spouse ?s ?b)]
    [(descendant ?a ?d) [?d :person/parent ?a]]
    [(descendant ?a ?d) [?x :person/parent ?a] (descendant ?x ?d)]])

;; Relations shown on a Person's page, closest first. :words picks the word
;; by the relative's gender; :same-as says what the relation means in shared
;; vocabularies.
(def relations
  [{:rule 'parent      :words ["Father" "Mother" "Parent"]                 :same-as ["schema:parent" "wdt:P22" "wdt:P25"]}
   {:rule 'step-parent :words ["Stepfather" "Stepmother" "Step-parent"]}
   {:rule 'spouse      :words ["Husband" "Wife" "Spouse"]                  :same-as ["schema:spouse" "wdt:P26"]}
   {:rule 'sibling     :words ["Brother" "Sister" "Sibling"]               :same-as ["schema:sibling" "wdt:P3373"]
    :half ["Half-brother" "Half-sister" "Half-sibling"]}
   {:rule 'child       :words ["Son" "Daughter" "Child"]                   :same-as ["schema:children" "wdt:P40"]}
   {:rule 'step-child  :words ["Stepson" "Stepdaughter" "Stepchild"]}
   {:rule 'grandparent :words ["Grandfather" "Grandmother" "Grandparent"]  :same-as ["rel:grandchildOf"]}
   {:rule 'grandchild  :words ["Grandson" "Granddaughter" "Grandchild"]    :same-as ["rel:grandparentOf"]}
   {:rule 'great-grandparent :words ["Great-grandfather" "Great-grandmother" "Great-grandparent"]}
   {:rule 'great-grandchild  :words ["Great-grandson" "Great-granddaughter" "Great-grandchild"]}
   {:rule 'uncle-aunt  :words ["Uncle" "Aunt" "Uncle or aunt"]}
   {:rule 'nephew-niece :words ["Nephew" "Niece" "Nephew or niece"]}
   {:rule 'cousin      :words ["Cousin" "Cousin" "Cousin"]}
   {:rule 'parent-in-law  :words ["Father-in-law" "Mother-in-law" "Parent-in-law"]}
   {:rule 'child-in-law   :words ["Son-in-law" "Daughter-in-law" "Child-in-law"]}
   {:rule 'sibling-in-law :words ["Brother-in-law" "Sister-in-law" "Sibling-in-law"]}])

;; ---------------------------------------------------------------- queries

(defn related
  "Ids of the people related to id by rule (a symbol from `rules`)."
  [s id rule]
  (if-let [e (store/eid s id)]
    (let [db (store/db s)
          q {:find '[[?r ...]] :in '[$ % ?p] :where [(list rule '?p '?r)]}]
      (->> (d/q q db rules e)
           (remove #{e})
           (map #(:entity/id (d/entity db %)))
           (remove nil?)
           distinct
           vec))
    []))

(defn- word [s id [male female other]]
  (case (store/value s id :person/gender) "male" male "female" female other))

(defn half-sibling?
  "Siblings who don't share all their parents."
  [s a b]
  (not= (set (store/refs s a :person/parent)) (set (store/refs s b :person/parent))))

(defn family
  "Everyone related to id: [{:relation word :id other :same-as [...]}], closest first."
  [s id]
  (vec (for [{:keys [rule words half same-as]} relations
             other (sort-by #(str/lower-case (store/label s %)) (related s id rule))]
         {:relation (word s other (if (and half (half-sibling? s id other)) half words))
          :id other
          :same-as same-as})))

;; ---------------------------------------------------------------- the Family section

(defn- render [s id]
  (let [rows (family s id)]
    (if (empty? rows)
      [:p {:class "muted"} "No family linked yet. Use Add parent, Add child, Add spouse or New relative."]
      [:div {:class "scroll"}
       [:table {:class "family"}
        [:tbody
         (for [{:keys [relation id same-as]} rows]
           [:tr [:td {:title (when (seq same-as) (str/join " · " same-as))} relation]
            [:td [:a {:href (str "/e/" id)} (store/label s id)]]])]]])))

(reg/register-section!
 {:id :family/family
  :type :person/Person
  :title "Family"
  :render render})

;; ---------------------------------------------------------------- actions

(defn- refuse [msg] (throw (reg/user-error msg)))

(defn- person? [s id] (= :person/Person (store/entity-type s id)))

(defn- check-parent!
  "May parent be added as a parent of child?"
  [s child parent]
  (when-not (and (person? s child) (person? s parent)) (refuse "Both must be people."))
  (when (= child parent) (refuse "Someone can't be their own parent."))
  (when (some #{parent} (store/refs s child :person/parent))
    (refuse (str (store/label s parent) " is already a parent of " (store/label s child) ".")))
  (when (some #{parent} (related s child 'descendant))
    (refuse (str (store/label s parent) " is a descendant of " (store/label s child)
                 ", so can't also be their parent."))))

(defn- check-spouse! [s a b]
  (when-not (and (person? s a) (person? s b)) (refuse "Both must be people."))
  (when (= a b) (refuse "Someone can't be their own spouse."))
  (when (some #{b} (related s a 'spouse))
    (refuse (str (store/label s a) " and " (store/label s b) " are already linked as spouses."))))

(def ^:private person-param
  {:name :person :label "Person" :kind :ref :ref-type :person/Person :required true})

(reg/register-action!
 {:id :family/add-parent
  :label "Add parent"
  :applies-to #{:person/Person}
  :params [person-param]
  :run (fn [s id {:keys [person]}]
         (check-parent! s id person)
         (store/transact! s (str (store/label s person) " is a parent of " (store/label s id))
                          [[:db/add (store/ref id) :person/parent (store/ref person)]])
         id)})

(reg/register-action!
 {:id :family/add-child
  :label "Add child"
  :applies-to #{:person/Person}
  :params [person-param]
  :run (fn [s id {:keys [person]}]
         (check-parent! s person id)
         (store/transact! s (str (store/label s person) " is a child of " (store/label s id))
                          [[:db/add (store/ref person) :person/parent (store/ref id)]])
         id)})

(reg/register-action!
 {:id :family/add-spouse
  :label "Add spouse"
  :applies-to #{:person/Person}
  :params [person-param]
  :run (fn [s id {:keys [person]}]
         (check-spouse! s id person)
         (store/transact! s (str (store/label s id) " and " (store/label s person) " are spouses")
                          [[:db/add (store/ref id) :person/spouse (store/ref person)]])
         id)})

(def gender-options [["" "Not set"] ["female" "Female"] ["male" "Male"] ["other" "Other"]])

(reg/register-action!
 {:id :family/new-relative
  :label "New relative"
  :applies-to #{:person/Person}
  :params [{:name :name :label "Name" :kind :string :required true}
           {:name :relation :label "Relation" :kind :choice :required true :default "child"
            :options [["parent" "Parent"] ["child" "Child"] ["spouse" "Spouse"] ["sibling" "Sibling (shares this person's parents)"]]}
           {:name :gender :label "Gender (only chooses words like father or mother)" :kind :choice
            :default "" :options gender-options}]
  :run (fn [s id {:keys [relation gender] pname :name}]
         (let [pname (str/trim (or pname ""))
               e (store/ref id)
               parents (store/refs s id :person/parent)]
           (when (str/blank? pname) (refuse "Please give a name."))
           (when (and (= "sibling" relation) (empty? parents))
             (refuse (str "A sibling shares parents, and " (store/label s id) " has none linked yet. Add a parent first.")))
           (let [ops (concat [[:db/add "new" :entity/id (str (UUID/randomUUID))]
                              [:db/add "new" :entity/type :person/Person]
                              [:db/add "new" :person/name pname]]
                             (when (#{"female" "male" "other"} gender) [[:db/add "new" :person/gender gender]])
                             (case relation
                               "parent" [[:db/add e :person/parent "new"]]
                               "child" [[:db/add "new" :person/parent e]]
                               "spouse" [[:db/add e :person/spouse "new"]]
                               "sibling" (for [p parents] [:db/add "new" :person/parent (store/ref p)])
                               (refuse "Unknown relation.")))]
             (store/transact! s (str "New " relation " of " (store/label s id) ": " pname) (vec ops))
             id)))})

(reg/register-action!
 {:id :family/set-gender
  :label "Set gender"
  :applies-to #{:person/Person}
  :params (fn [s id]
            [{:name :gender :label "Gender (only chooses words like father or mother)" :kind :choice
              :default (or (store/value s id :person/gender) "") :options gender-options}])
  :run (fn [s id {:keys [gender]}]
         (store/set-attr! s id :person/gender (when (#{"female" "male" "other"} gender) gender))
         id)})

(defn- direct-links [s id]
  (concat
   (for [p (store/refs s id :person/parent)] [(str "parent:" p) (str "Parent: " (store/label s p))])
   (for [c (related s id 'child)] [(str "child:" c) (str "Child: " (store/label s c))])
   (for [p (related s id 'spouse)] [(str "spouse:" p) (str "Spouse: " (store/label s p))])))

(reg/register-action!
 {:id :family/remove-link
  :label "Remove family link"
  :applies-to #{:person/Person}
  :available? (fn [s id] (seq (direct-links s id)))
  :params (fn [s id]
            [{:name :link :label "Link to remove (the people themselves are kept)" :kind :choice :required true
              :options (cons ["" "Choose…"] (direct-links s id))}])
  :run (fn [s id {:keys [link]}]
         (let [[kind other] (str/split (str link) #":" 2)
               e (store/ref id)
               o (when other (store/ref other))
               ops (case kind
                     "parent" [[:db/retract e :person/parent o]]
                     "child" [[:db/retract o :person/parent e]]
                     "spouse" (vec (concat (when (some #{other} (store/refs s id :person/spouse))
                                             [[:db/retract e :person/spouse o]])
                                           (when (some #{id} (store/refs s other :person/spouse))
                                             [[:db/retract o :person/spouse e]])))
                     (refuse "Please choose a link."))]
           (when-not (store/exists? s other) (refuse "That person doesn't exist any more."))
           (store/transact! s (str "Remove " kind " link between " (store/label s id) " and " (store/label s other)) ops)
           id))})
