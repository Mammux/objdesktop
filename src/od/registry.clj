(ns od.registry
  "Types, attributes and actions. Everything is data, in two layers:

  - the code layer: types, attributes and actions registered by namespaces
    when they load (register-type!, register-action!);
  - the store layer: types and attributes defined as meta/Type and
    meta/Attribute objects in the store, loaded with load-dynamic! and
    reloaded whenever they change.

  Lookups see both layers. The code layer wins on a name clash, so a type
  defined in the store can never replace a built-in one.")

(defonce ^:private registry (atom {:types {} :attrs {} :actions {}}))
(defonce ^:private dynamic (atom {:types {} :attrs {}}))
(defonce ^:private dynamic-loader (atom nil))

(def core-attrs
  [{:attr :entity/id :kind :string :unique true}
   {:attr :entity/type :kind :keyword :index true}
   {:attr :entity/label :kind :string}])

;; ---------------------------------------------------------------- attributes

(defn register-attrs!
  "Attribute definitions: {:attr :ns/name :kind k :cardinality :one|:many}.
  Kinds: :string :text :url :keyword :inst :ref (refs may give :ref-type)."
  [attrs]
  (swap! registry update :attrs
         (fn [m] (reduce (fn [m a] (assoc m (:attr a) (merge {:cardinality :one} a))) m attrs))))

(register-attrs! core-attrs)

(defn code-attr? [attr] (contains? (:attrs @registry) attr))

(defn attr-def [attr]
  (or (get-in @registry [:attrs attr]) (get-in @dynamic [:attrs attr])))

(defn all-attrs []
  (sort-by (comp str :attr) (vals (merge (:attrs @dynamic) (:attrs @registry)))))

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
  :list-attrs [...], :on-create (fn [attrs] attrs), :meta? bool}."
  [{:keys [type attrs] :as t}]
  (register-attrs! attrs)
  (swap! registry assoc-in [:types type] (assoc t :attrs (mapv :attr attrs)))
  type)

(defn code-type? [type] (contains? (:types @registry) type))

(defn type-def [type]
  (or (get-in @registry [:types type]) (get-in @dynamic [:types type])))

(defn types []
  (sort-by :name (vals (merge (:types @dynamic) (:types @registry)))))

(defn type-name [type]
  (or (:name (type-def type)) (if type (name type) "Untyped")))

(defn creatable-attrs
  "Single-valued plain attributes a generic form can ask for."
  [type]
  (for [a (:attrs (type-def type))
        :let [d (attr-def a)]
        :when (and (#{:string :text :url} (:kind d)) (= :one (:cardinality d)))]
    d))

;; ---------------------------------------------------------------- the store layer

(defn set-dynamic-loader!
  "f takes a Datascript db and returns {:types {type def} :attrs {attr def}}."
  [f]
  (reset! dynamic-loader f))

(defn clear-dynamic! [] (reset! dynamic {:types {} :attrs {}}))

(defn load-dynamic!
  "Reload the store layer from a Datascript db."
  [db]
  (reset! dynamic (if-let [f @dynamic-loader] (f db) {:types {} :attrs {}})))

(defn dynamic-snapshot [] @dynamic)
(defn restore-dynamic! [snapshot] (reset! dynamic snapshot))

;; ---------------------------------------------------------------- actions

(defn register-action!
  "An action: {:id :ns/name, :label \"...\", :applies-to #{types} or :any,
  :available? (fn [store id] bool) optional,
  :params [param ...] or (fn [store id] [param ...]),
  :run (fn [store id params] result)}.
  A param: {:name :k :label \"...\" :kind :string|:text|:url|:choice|:ref
  :options [...] :ref-type :ns/Type :default v :required bool}.
  :run returns an entity id to open, a collection of ids to list, or nil.
  To refuse, throw (ex-info \"message for the user\" {:user-error true})."
  [{:keys [id] :as action}]
  (swap! registry assoc-in [:actions id] action)
  id)

(defn action [id] (get-in @registry [:actions id]))

(defn actions-for [type]
  (->> (vals (:actions @registry))
       (filter (fn [{:keys [applies-to]}]
                 (or (= :any applies-to) (contains? applies-to type))))
       (sort-by (juxt #(if (= :any (:applies-to %)) 1 0) :label))))

(defn user-error [msg] (ex-info msg {:user-error true}))
(defn user-error? [e] (:user-error (ex-data e)))
