(ns od.store
  "The object store. Datascript holds the current facts; next to it we keep
  our own log of every transaction (its datoms, when, and why), which gives
  history, undo, and a simple file format: the store file is the log, and
  opening it replays the log."
  (:refer-clojure :exclude [ref])
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [datascript.core :as d]
            [od.registry :as reg])
  (:import [java.nio.file CopyOption Files StandardCopyOption]
           [java.util Date UUID]))

(defrecord Ref [id])

(defn create
  "A new, empty store. With a file, every transaction is saved to it."
  ([] (create nil))
  ([file]
   {:conn (d/create-conn (reg/datascript-schema))
    :log (atom [])
    :file file
    :lock (Object.)}))

(defn db [store] @(:conn store))
(defn log [store] @(:log store))
(defn version [store] (count (log store)))

(defn ref
  "A reference to the entity with this id, for use in transaction data."
  [id]
  [:entity/id id])

(defn eid [store id]
  (when id (d/entid (db store) [:entity/id id])))

(defn exists? [store id] (some? (eid store id)))

;; ---------------------------------------------------------------- persistence

(defn save! [store file]
  (let [f (io/file file)
        tmp (io/file (str file ".tmp"))]
    (io/make-parents f)
    (binding [*print-length* nil *print-level* nil *print-namespace-maps* false]
      (spit tmp (pr-str (log store))))
    (Files/move (.toPath tmp) (.toPath f)
                (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING
                                        StandardCopyOption/ATOMIC_MOVE]))
    file))

(defn- datoms->ops [datoms]
  (vec (for [[e a v added] datoms] [(if added :db/add :db/retract) e a v])))

(defn open
  "Open the store saved in file, or a new one there if it doesn't exist yet."
  [file]
  (let [store (create file)
        f (io/file file)]
    (when (.exists f)
      (let [entries (edn/read-string (slurp f))]
        (doseq [{:keys [datoms]} entries]
          (d/transact! (:conn store) (datoms->ops datoms)))
        (reset! (:log store) (vec entries))))
    store))

;; ---------------------------------------------------------------- writing

(defn transact!
  "Commit tx-data with a human description. Returns the log entry, or nil if
  nothing changed."
  [store description tx-data]
  (locking (:lock store)
    (let [report (d/transact! (:conn store) tx-data)
          datoms (mapv (fn [dt] [(:e dt) (:a dt) (:v dt) (:added dt)]) (:tx-data report))]
      (when (seq datoms)
        (let [entry {:tx (inc (version store))
                     :instant (Date.)
                     :description description
                     :datoms datoms}]
          (swap! (:log store) conj entry)
          (when-let [file (:file store)] (save! store file))
          entry)))))

(defn- value->tx [attr v]
  (if (reg/ref-attr? attr) (ref (if (instance? Ref v) (:id v) v)) v))

(defn- attr-ops [e attr v]
  (let [vs (if (and (reg/many? attr) (coll? v)) v [v])]
    (for [x vs :when (some? x)] [:db/add e attr (value->tx attr x)])))

(defn create!
  "Create an entity of type with attrs (a map; refs given as ids, many-valued
  attributes as collections). Returns the new id."
  [store type attrs]
  (let [id (str (UUID/randomUUID))
        on-create (or (:on-create (reg/type-def type)) identity)
        attrs (on-create attrs)]
    (transact! store (str "New " (reg/type-name type))
               (into [[:db/add "new" :entity/id id]
                      [:db/add "new" :entity/type type]]
                     (mapcat (fn [[a v]] (attr-ops "new" a v)) attrs)))
    id))

(defn set-attr!
  "Set a single-valued attribute; nil removes it. For many-valued attributes, adds."
  [store id attr v]
  (let [e (ref id)]
    (transact! store (str "Set " (name attr))
               (if (nil? v)
                 (for [x (d/q '[:find [?v ...] :in $ ?e ?a :where [?e ?a ?v]] (db store) e attr)]
                   [:db/retract e attr x])
                 (attr-ops e attr v)))))

(defn add! [store id attr v]
  (transact! store (str "Add " (name attr)) (attr-ops (ref id) attr v)))

(defn retract! [store id attr v]
  (transact! store (str "Remove " (name attr)) [[:db/retract (ref id) attr (value->tx attr v)]]))

(defn delete! [store id]
  (transact! store "Delete" [[:db.fn/retractEntity (ref id)]]))

(defn undo!
  "Commit the inverse of a log entry."
  [store entry]
  (transact! store (str "Undo #" (:tx entry) " " (:description entry))
             (vec (for [[e a v added] (rseq (vec (:datoms entry)))]
                    [(if added :db/retract :db/add) e a v]))))

(defn undo-last! [store]
  (when-let [entry (peek (log store))] (undo! store entry)))

;; ---------------------------------------------------------------- reading

(defn- read-value [db attr v]
  (if (reg/ref-attr? attr)
    (->Ref (:entity/id (d/entity db v)))
    v))

(defn facts
  "All current [attr value] pairs of an entity, sorted by attribute.
  Reference values come back as Ref records."
  [store id]
  (let [db (db store)]
    (when-let [e (eid store id)]
      (->> (d/datoms db :eavt e)
           (map (fn [dt] [(:a dt) (read-value db (:a dt) (:v dt))]))
           (sort-by (comp str first))))))

(defn values [store id attr]
  (vec (for [[a v] (facts store id) :when (= a attr)] v)))

(defn value [store id attr] (first (values store id attr)))

(defn entity-type [store id] (value store id :entity/type))

(defn refs
  "Ids referenced from an attribute."
  [store id attr]
  (mapv :id (filter #(instance? Ref %) (values store id attr))))

(defn all-ids [store]
  (mapv :v (d/datoms (db store) :aevt :entity/id)))

(defn ids-of-type [store type]
  (let [db (db store)]
    (mapv (fn [dt] (:entity/id (d/entity db (:e dt))))
          (d/datoms db :avet :entity/type type))))

(defn label [store id]
  (let [type (entity-type store id)]
    (or (value store id :entity/label)
        (some #(value store id %) (:label-attrs (reg/type-def type)))
        (str (reg/type-name type) " " (subs id 0 (min 8 (count id)))))))

(defn referenced-by
  "[{:from id :via attr}] for every entity pointing at this one."
  [store id]
  (let [db (db store)]
    (when-let [e (eid store id)]
      (vec (for [a (reg/ref-attrs)
                 dt (d/datoms db :avet a e)]
             {:from (:entity/id (d/entity db (:e dt))) :via a})))))

(defn history
  "Every change to this entity, oldest first: [{:entry :attr :value :added}].
  Reference values are internal entity numbers; see describe-value."
  [store id]
  (when-let [e (eid store id)]
    (vec (for [entry (log store)
               [de a v added] (:datoms entry)
               :when (= de e)]
           {:entry entry :attr a :value v :added added}))))

(defn history-value
  "A history value made readable: reference numbers become Refs when the
  target still exists."
  [store attr v]
  (if (reg/ref-attr? attr)
    (if-let [id (:entity/id (d/entity (db store) v))] (->Ref id) (str "#" v))
    v))
