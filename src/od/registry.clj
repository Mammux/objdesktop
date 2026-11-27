(ns od.registry
  "Types, attributes and actions. Everything is data in one registry, so any
  namespace can add a type, add attributes to an existing namespace, or add
  actions to someone else's type.")

(defonce ^:private registry (atom {:types {} :attrs {} :actions {}}))

(def core-attrs
  [{:attr :entity/id :kind :string :unique true}
   {:attr :entity/type :kind :keyword :index true}
   {:attr :entity/label :kind :string}])

;; ---------------------------------------------------------------- attributes

(defn register-attrs!
  "Attribute definitions: {:attr :ns/name :kind k :cardinality :one|:many}.
  Kinds used so far: :string :text :url :keyword :inst :ref."
  [attrs]
  (swap! registry update :attrs
         (fn [m] (reduce (fn [m a] (assoc m (:attr a) (merge {:cardinality :one} a))) m attrs))))

(register-attrs! core-attrs)

(defn attr-def [attr] (get-in @registry [:attrs attr]))
(defn all-attrs [] (sort-by (comp str :attr) (vals (:attrs @registry))))
(defn ref-attr? [attr] (= :ref (:kind (attr-def attr))))
(defn many? [attr] (= :many (:cardinality (attr-def attr))))
(defn ref-attrs [] (map :attr (filter #(= :ref (:kind %)) (all-attrs))))

(defn datascript-schema []
  (into {}
        (for [{:keys [attr kind cardinality unique index]} (all-attrs)
              :let [m (cond-> {}
                        (= kind :ref) (assoc :db/valueType :db.type/ref)
                        (= cardinality :many) (assoc :db/cardinality :db.cardinality/many)
                        unique (assoc :db/unique :db.unique/identity)
                        index (assoc :db/index true))]
              :when (seq m)]
          [attr m])))

;; ---------------------------------------------------------------- types

(defn register-type!
  "A type: {:type :ns/Name, :name \"Name\", :attrs [...], :label-attrs [...],
  :list-attrs [...], :on-create (fn [attrs] attrs)}."
  [{:keys [type attrs] :as t}]
  (register-attrs! attrs)
  (swap! registry assoc-in [:types type] (assoc t :attrs (mapv :attr attrs)))
  type)

(defn type-def [type] (get-in @registry [:types type]))
(defn types [] (sort-by :name (vals (:types @registry))))

(defn type-name [type]
  (or (:name (type-def type)) (if type (name type) "Untyped")))

(defn creatable-attrs
  "Single-valued plain attributes a generic form can ask for."
  [type]
  (for [a (:attrs (type-def type))
        :let [d (attr-def a)]
        :when (and (#{:string :text :url} (:kind d)) (= :one (:cardinality d)))]
    d))

;; ---------------------------------------------------------------- actions

(defn register-action!
  "An action: {:id :ns/name, :label \"...\", :applies-to #{types} or :any,
  :params [param ...] or (fn [store id] [param ...]),
  :run (fn [store id params] result)}.
  A param: {:name :k :label \"...\" :kind :string|:text|:url|:choice|:ref
  :options [...] :ref-type :ns/Type :default v :required bool}.
  :run returns an entity id to open, a collection of ids to list, or nil."
  [{:keys [id] :as action}]
  (swap! registry assoc-in [:actions id] action)
  id)

(defn action [id] (get-in @registry [:actions id]))

(defn actions-for [type]
  (->> (vals (:actions @registry))
       (filter (fn [{:keys [applies-to]}]
                 (or (= :any applies-to) (contains? applies-to type))))
       (sort-by (juxt #(if (= :any (:applies-to %)) 1 0) :label))))
