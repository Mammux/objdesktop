(ns od.meta
  "Types and attributes as objects in the store.

  A meta/Type object (key, name, attributes, label attribute) and the
  meta/Attribute objects it points at (key, kind, cardinality, ref type)
  define a type exactly like register-type! does in code. The registry's
  store layer is loaded from these objects, and the store rebuilds its schema
  whenever one changes, so a new type is usable straight away, shows up in
  the browser, has history, and can be undone.

  Changes go through actions that check them first: names must be valid,
  built-in types and attributes can't be redefined, and an attribute can't
  be given a shape its existing values don't fit."
  (:require [clojure.string :as str]
            [datascript.core :as d]
            [od.registry :as reg]
            [od.store :as store]
            [od.vocab :as vocab])
  (:import [java.util UUID]))

(def reserved-namespaces #{"entity" "type" "attr" "meta"})
(def kinds [:string :text :url :number :inst :ref])

(defn kw-str [k] (when k (subs (str k) 1)))

;; ---------------------------------------------------------------- names

(defn type-key
  "\"Bank account\" -> :bank-account/BankAccount"
  [type-name]
  (let [n (str/trim (or type-name ""))]
    (when-not (re-matches #"\p{L}[\p{L}\p{N} -]*" n)
      (throw (reg/user-error "A type name starts with a letter and uses only letters, digits, spaces and hyphens.")))
    (let [words (remove str/blank? (str/split n #"[ -]+"))
          k (keyword (str/lower-case (str/join "-" words))
                     (apply str (map str/capitalize words)))]
      (when (reserved-namespaces (namespace k))
        (throw (reg/user-error (str "“" n "” is reserved. Please choose another name."))))
      k)))

(defn attr-key
  "\"supplier\" on :part/Part -> :part/supplier. \"crm/score\" is kept as given,
  which adds an attribute in another namespace."
  [type-k input]
  (let [n (-> (or input "") str/trim str/lower-case (str/replace #"\s+" "-"))
        part "\\p{Ll}[\\p{Ll}\\p{N}-]*"
        k (cond
            (re-matches (re-pattern part) n) (keyword (namespace type-k) n)
            (re-matches (re-pattern (str part "/" part)) n) (keyword n)
            :else (throw (reg/user-error "An attribute name starts with a letter and uses only letters, digits and hyphens, optionally as namespace/name.")))]
    (when (reserved-namespaces (namespace k))
      (throw (reg/user-error (str "The namespace “" (namespace k) "” is reserved."))))
    k))

;; ---------------------------------------------------------------- types

(reg/register-type!
 {:type :meta/Type
  :name "Type"
  :meta? true
  :attrs [{:attr :type/key :kind :keyword}
          {:attr :type/name :kind :string}
          {:attr :type/description :kind :text}
          {:attr :type/attribute :kind :ref :cardinality :many :ref-type :meta/Attribute}
          {:attr :type/label-attribute :kind :ref :ref-type :meta/Attribute}
          {:attr :type/same-as :kind :identifier :cardinality :many}]
  :label-attrs [:type/name]
  :list-attrs [:type/key :type/description]
  :on-create (fn [attrs]
               (let [k (type-key (:type/name attrs))]
                 (when (reg/type-def k)
                   (throw (reg/user-error (str "There is already a type called “" (reg/type-name k) "”."))))
                 (assoc attrs :type/key k :type/name (str/trim (:type/name attrs)))))})

(reg/register-type!
 {:type :meta/Attribute
  :name "Attribute"
  :meta? true
  :no-create? true
  :attrs [{:attr :attr/key :kind :keyword}
          {:attr :attr/kind :kind :keyword}
          {:attr :attr/cardinality :kind :keyword}
          {:attr :attr/ref-type :kind :keyword}
          {:attr :attr/doc :kind :text}
          {:attr :attr/same-as :kind :identifier :cardinality :many}]
  :label-attrs [:attr/key]
  :list-attrs [:attr/kind :attr/cardinality :attr/ref-type]})

;; ---------------------------------------------------------------- loading the store layer

(defn- entities-of [db type]
  (map #(d/entity db (:e %)) (d/datoms db :avet :entity/type type)))

(defn from-db
  "The registry's store layer, read from meta objects in db."
  [db]
  (let [attrs (into {}
                    (for [a (entities-of db :meta/Attribute)
                          :let [k (:attr/key a)]
                          :when (and (keyword? k) (not (reg/code-attr? k)))]
                      [k (cond-> {:attr k
                                  :kind (or (:attr/kind a) :string)
                                  :cardinality (or (:attr/cardinality a) :one)
                                  :dynamic true
                                  :id (:entity/id a)}
                           (:attr/ref-type a) (assoc :ref-type (:attr/ref-type a))
                           (:attr/doc a) (assoc :doc (:attr/doc a))
                           (seq (:attr/same-as a)) (assoc :same-as (vec (sort (:attr/same-as a)))))]))
        attr-kind #(or (:kind (get attrs %)) (:kind (reg/attr-def %)))
        types (for [t (entities-of db :meta/Type)
                    :let [k (:type/key t)]
                    :when (and (keyword? k) (not (reg/code-type? k)))]
                (let [as (vec (sort-by str (keep :attr/key (:type/attribute t))))
                      label (or (:attr/key (:type/label-attribute t))
                                (first (filter #(= :string (attr-kind %)) as)))]
                  {:type k
                   :name (or (:type/name t) (name k))
                   :description (:type/description t)
                   :attrs as
                   :label-attrs (if label [label] [])
                   :list-attrs (vec (take 3 (remove #(or (= label %) (= :text (attr-kind %))) as)))
                   :same-as (vec (sort (:type/same-as t)))
                   :dynamic true
                   :id (:entity/id t)}))]
    {:types (into {} (map (juxt :type identity)) types)
     :attrs attrs}))

(reg/add-dynamic-loader! :a-meta from-db)

;; ---------------------------------------------------------------- checks

(defn- attribute-object
  "The meta/Attribute object defining k, if there is one."
  [s k]
  (first (filter #(= k (store/value s % :attr/key)) (store/ids-of-type s :meta/Attribute))))

(defn- check-fits-data
  "Refuse a definition the existing values of k don't fit."
  [s k kind cardinality]
  (let [ds (d/datoms (store/db s) :aevt k)]
    (when (seq ds)
      (when (and (= kind :ref) (not (every? #(int? (:v %)) ds)))
        (throw (reg/user-error (str (kw-str k) " already has values that aren't references."))))
      (when (and (not= kind :ref) (reg/ref-attr? k))
        (throw (reg/user-error (str (kw-str k) " already holds references."))))
      (when (and (= cardinality :one) (some #(> % 1) (vals (frequencies (map :e ds)))))
        (throw (reg/user-error (str "Some objects already have several values for " (kw-str k)
                                    ", so it has to allow many.")))))))

(defn- type-attr-options [s id]
  (for [a (store/refs s id :type/attribute)
        :let [k (store/value s a :attr/key)]]
    [a (kw-str k)]))

(defn checked-ids
  "Identifiers from text or a list, refused if any isn't valid."
  [x]
  (let [ids (if (sequential? x) (vec (distinct (map #(str/trim (str %)) x))) (vocab/parse-list x))
        problems (keep vocab/problem ids)
        problems (if (seq problems) problems (vocab/check-exist ids))]
    (when (seq problems) (throw (reg/user-error (str/join " " problems))))
    ids))

;; ---------------------------------------------------------------- actions on types

(reg/register-action!
 {:id :meta/add-attribute
  :label "Add attribute"
  :applies-to #{:meta/Type}
  :params (fn [_ _]
            [{:name :name :label "Name (e.g. supplier, or crm/score)" :kind :string :required true}
             {:name :kind :label "Kind" :kind :choice :default "string"
              :options [["string" "Text, one line"] ["text" "Text, several lines"]
                        ["url" "Web address"] ["number" "Number"] ["inst" "Date"]
                        ["ref" "Reference to another object"]]}
             {:name :cardinality :label "Values" :kind :choice :default "one"
              :options [["one" "One value"] ["many" "Several values"]]}
             {:name :ref-type :label "Refers to (for references)" :kind :choice :default ""
              :options (cons ["" "Any object"]
                             (for [t (reg/types) :when (not (:meta? t))]
                               [(kw-str (:type t)) (:name t)]))}
             {:name :label :label "Use as the label of its objects" :kind :choice :default "no"
              :options [["no" "No"] ["yes" "Yes"]]}
             {:name :same-as :label "Same as (optional), e.g. schema:name wdt:P1476" :kind :string}])
  :run (fn [s id {:keys [name kind cardinality ref-type label same-as]}]
         (let [type-k (store/value s id :type/key)
               k (attr-key type-k name)
               kind (keyword (or (not-empty kind) "string"))
               cardinality (keyword (or (not-empty cardinality) "one"))
               ref-type (when (and (= kind :ref) (seq ref-type)) (keyword ref-type))
               existing (attribute-object s k)
               type-e (store/ref id)]
           (when-not (some #{kind} kinds)
             (throw (reg/user-error "Unknown kind.")))
           (when (reg/code-attr? k)
             (throw (reg/user-error (str (kw-str k) " is a built-in attribute. Please choose another name."))))
           (when (some #{k} (:attrs (reg/type-def type-k)))
             (throw (reg/user-error (str (reg/type-name type-k) " already has " (kw-str k) "."))))
           (when existing
             (let [ek (store/value s existing :attr/kind)
                   ec (store/value s existing :attr/cardinality)]
               (when (not= [kind cardinality] [ek ec])
                 (throw (reg/user-error (str (kw-str k) " already exists as " (kw-str ek) ", " (kw-str ec)
                                             " value(s). Use the same kind, or another name."))))))
           (check-fits-data s k kind cardinality)
           (let [same-as (checked-ids same-as)
                 attr-e (if existing (store/ref existing) "attr")
                 tx (cond-> []
                      (not existing)
                      (into (cond-> [[:db/add "attr" :entity/id (str (UUID/randomUUID))]
                                     [:db/add "attr" :entity/type :meta/Attribute]
                                     [:db/add "attr" :attr/key k]
                                     [:db/add "attr" :attr/kind kind]
                                     [:db/add "attr" :attr/cardinality cardinality]]
                              ref-type (conj [:db/add "attr" :attr/ref-type ref-type])))
                      true (conj [:db/add type-e :type/attribute attr-e])
                      (= "yes" label) (conj [:db/add type-e :type/label-attribute attr-e])
                      true (into (for [x same-as] [:db/add attr-e :attr/same-as x])))]
             (store/transact! s (str "Add attribute " (kw-str k) " to " (store/label s id)) tx))
           id))})

(reg/register-action!
 {:id :meta/remove-attribute
  :label "Remove attribute"
  :applies-to #{:meta/Type}
  :available? (fn [s id] (seq (store/refs s id :type/attribute)))
  :params (fn [s id]
            [{:name :attribute :label "Attribute" :kind :choice :required true
              :options (cons ["" "Choose…"] (type-attr-options s id))}])
  :run (fn [s id {:keys [attribute]}]
         (let [type-e (store/ref id)
               attr-e (store/ref attribute)
               k (store/value s attribute :attr/key)]
           (when-not (some #{attribute} (store/refs s id :type/attribute))
             (throw (reg/user-error "That attribute isn't part of this type.")))
           (store/transact! s (str "Remove attribute " (kw-str k) " from " (store/label s id))
                            (cond-> [[:db/retract type-e :type/attribute attr-e]]
                              (= attribute (:id (store/value s id :type/label-attribute)))
                              (conj [:db/retract type-e :type/label-attribute attr-e])))
           id))})

(reg/register-action!
 {:id :meta/set-label
  :label "Choose label attribute"
  :applies-to #{:meta/Type}
  :available? (fn [s id] (seq (store/refs s id :type/attribute)))
  :params (fn [s id]
            [{:name :attribute :label "Objects are labelled by" :kind :choice :required true
              :default (:id (store/value s id :type/label-attribute))
              :options (type-attr-options s id)}])
  :run (fn [s id {:keys [attribute]}]
         (when-not (some #{attribute} (store/refs s id :type/attribute))
           (throw (reg/user-error "That attribute isn't part of this type.")))
         (store/set-attr! s id :type/label-attribute attribute)
         id)})

(reg/register-action!
 {:id :meta/show-objects
  :label "Show its objects"
  :applies-to #{:meta/Type}
  :params []
  :run (fn [s id _]
         (let [k (store/value s id :type/key)]
           (vec (sort-by #(store/label s %) (store/ids-of-type s k)))))})

(defn- same-as-attr [s id]
  (case (store/entity-type s id) :meta/Type :type/same-as :meta/Attribute :attr/same-as nil))

(reg/register-action!
 {:id :meta/add-same-as
  :label "Add same-as identifier"
  :applies-to #{:meta/Type :meta/Attribute}
  :params [{:name :ids :label "Identifiers, e.g. schema:Person wd:Q5 (space separated)" :kind :string :required true}]
  :run (fn [s id {:keys [ids]}]
         (let [a (same-as-attr s id)
               ids (checked-ids ids)]
           (store/transact! s (str "Same as " (str/join ", " ids) " for " (store/label s id))
                            (vec (for [x ids] [:db/add (store/ref id) a x])))
           id))})

(reg/register-action!
 {:id :meta/remove-same-as
  :label "Remove same-as identifier"
  :applies-to #{:meta/Type :meta/Attribute}
  :available? (fn [s id] (seq (store/values s id (same-as-attr s id))))
  :params (fn [s id]
            [{:name :id :label "Identifier" :kind :choice :required true
              :options (cons ["" "Choose…"] (sort (store/values s id (same-as-attr s id))))}])
  :run (fn [s id params]
         (store/retract! s id (same-as-attr s id) (:id params))
         id)})

;; ---------------------------------------------------------------- linking, for every type

(defn- link-attrs
  "The reference attributes of an object's type."
  [s id]
  (let [td (reg/type-def (store/entity-type s id))]
    (when-not (:meta? td)
      (filter reg/ref-attr? (:attrs td)))))

(reg/register-action!
 {:id :entity/link
  :label "Link to…"
  :applies-to :any
  :available? (fn [s id] (seq (link-attrs s id)))
  :params (fn [s id]
            (for [a (link-attrs s id)
                  :let [{:keys [ref-type cardinality]} (reg/attr-def a)]]
              {:name a
               :label (str (name a) (when (= :many cardinality) " (adds one)"))
               :kind :ref
               :ref-type ref-type
               :default (when (= :one cardinality) (:id (store/value s id a)))}))
  :run (fn [s id params]
         (let [e (store/ref id)
               tx (vec (for [a (link-attrs s id)
                             :let [target (not-empty (get params a))
                                   want (:ref-type (reg/attr-def a))]
                             :when (and target (store/exists? s target))]
                         (if (and want (not= want (store/entity-type s target)))
                           (throw (reg/user-error (str (name a) " must refer to a " (reg/type-name want) ".")))
                           [:db/add e a (store/ref target)])))]
           (store/transact! s (str "Link " (store/label s id)) tx)
           id))})

;; ---------------------------------------------------------------- several types at once

(defn- as-kw [x] (cond (keyword? x) x (string? x) (keyword (str/replace x #"^:" "")) :else nil))

(defn new-types-tx
  "Transaction data defining new types, with the same checks as creating a
  type and running Add attribute. Each type:
    {:name \"Post\" :description \"...\"
     :attributes [{:name \"text\" :kind :text :cardinality :one
                   :ref-type :person/Person :label true} ...]}
  Kinds and types may be given as keywords or strings."
  [s types]
  (let [type-keys (mapv #(type-key (:name %)) types)]
    (when (not= (count type-keys) (count (distinct type-keys)))
      (throw (reg/user-error "The same type is defined twice.")))
    (doseq [k type-keys]
      (when (reg/type-def k)
        (throw (reg/user-error (str "There is already a type called “" (reg/type-name k) "”.")))))
    (vec
     (mapcat
      (fn [{tname :name :keys [description attributes same-as]} k]
        (let [te (str "type:" (kw-str k))
              attrs (for [{aname :name :keys [kind cardinality ref-type label same-as]} attributes]
                      (let [ak (attr-key k aname)
                            kind (or (as-kw kind) :string)
                            card (or (as-kw cardinality) :one)
                            ref-type (when (= kind :ref) (as-kw ref-type))
                            existing (attribute-object s ak)]
                        (when-not (some #{kind} kinds)
                          (throw (reg/user-error (str "Unknown kind " (pr-str kind) " for " (kw-str ak) "."))))
                        (when-not (#{:one :many} card)
                          (throw (reg/user-error (str "Cardinality for " (kw-str ak) " should be :one or :many."))))
                        (when (reg/code-attr? ak)
                          (throw (reg/user-error (str (kw-str ak) " is a built-in attribute."))))
                        (when existing
                          (let [ek (store/value s existing :attr/kind)
                                ec (store/value s existing :attr/cardinality)]
                            (when (not= [kind card] [ek ec])
                              (throw (reg/user-error (str (kw-str ak) " already exists as " (kw-str ek) ", "
                                                          (kw-str ec) " value(s)."))))))
                        (check-fits-data s ak kind card)
                        {:key ak :kind kind :card card :ref-type ref-type :label label
                         :same-as (checked-ids (or same-as []))
                         :e (if existing (store/ref existing) (str "attr:" (kw-str ak)))
                         :new? (not existing)}))]
          (when (not= (count attrs) (count (distinct (map :key attrs))))
            (throw (reg/user-error (str (str/trim tname) " lists the same attribute twice."))))
          (concat
           [[:db/add te :entity/id (str (UUID/randomUUID))]
            [:db/add te :entity/type :meta/Type]
            [:db/add te :type/key k]
            [:db/add te :type/name (str/trim tname)]]
           (when-not (str/blank? description) [[:db/add te :type/description (str/trim description)]])
           (for [x (checked-ids (or same-as []))] [:db/add te :type/same-as x])
           (mapcat (fn [{:keys [key kind card ref-type label e new? same-as]}]
                     (concat
                      (when new?
                        (cond-> [[:db/add e :entity/id (str (UUID/randomUUID))]
                                 [:db/add e :entity/type :meta/Attribute]
                                 [:db/add e :attr/key key]
                                 [:db/add e :attr/kind kind]
                                 [:db/add e :attr/cardinality card]]
                          ref-type (conj [:db/add e :attr/ref-type ref-type])))
                      [[:db/add te :type/attribute e]]
                      (for [x same-as] [:db/add e :attr/same-as x])
                      (when label [[:db/add te :type/label-attribute e]])))
                   attrs))))
      types type-keys))))
