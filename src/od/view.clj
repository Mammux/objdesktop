(ns od.view
  "Views: how objects of a type are presented, written as data.

  A view is an EDN map, stored in a meta/View object:

    {:type :metar/Metar          ; which objects it is for
     :context :detail            ; :detail (top of an object's page) or :row (list pages)
     :blocks [[:headline [:attr :metar/station]]
              [:fields [\"Wind\" [:re \"(\\\\d{3})\\\\d{2}KT\" [:attr :metar/text]]]]]}

  Blocks lay things out; expressions compute values from the object's
  attributes with regular expressions, lookup tables, arithmetic and
  conditions. There is no code, no HTML and no styling: values are always
  escaped text, colours come from a fixed set of tones, and every
  expression is pure and bounded (pattern sizes, text sizes, list sizes and
  nesting are limited). A view that breaks shows a note where it broke and
  leaves the rest of the page alone.

  The full reference, which is also what Claude is given, is in
  resources/od/view-guide.md."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [od.registry :as reg]
            [od.store :as store])
  (:import [java.text SimpleDateFormat]
           [java.util Date TimeZone]
           [java.util.regex Pattern]))

(def max-pattern-chars 400)
(def max-text-chars 5000)
(def max-items 200)
(def max-depth 60)
(def max-nodes 4000)
(def tones #{:good :info :warn :bad :special :neutral})
(def contexts #{:detail :row})

;; ---------------------------------------------------------------- checking

(def ^:private expr-arity
  "Expression heads with their allowed number of arguments [min max]."
  {:attr [1 1] :attrs [1 1] :it [0 0] :var [1 1] :let [2 2]
   :re [2 3] :re-all [2 3] :split [2 2] :replace [3 3] :matches [2 2]
   :lookup [2 3] :num [1 1] :+ [1 20] :- [1 20] :* [1 20] :/ [2 2] :round [1 2]
   :min [1 20] :max [1 20] :count [1 1] :first [1 1] :last [1 1] :nth [2 2]
   :str [0 40] :join [1 2] :upper [1 1] :lower [1 1] :trim [1 1] :pad [2 2]
   :each [2 2] :filter [2 2] :distinct [1 1]
   :if [2 3] :cond [2 41] := [2 2] :not= [2 2] :< [2 2] :<= [2 2] :> [2 2] :>= [2 2]
   :and [1 20] :or [1 20] :not [1 1] :some [1 1] :time [2 3]})

(def ^:private block-heads #{:headline :subtitle :badge :badges :fields :text :code :list :table :section :when})

(defn- pattern-problem [p]
  (cond
    (not (string? p)) "A pattern must be a string."
    (> (count p) max-pattern-chars) (str "A pattern is longer than " max-pattern-chars " characters.")
    :else (try (Pattern/compile p) nil
               (catch Exception e (str "Pattern " (pr-str p) " doesn't compile: " (first (str/split-lines (ex-message e))))))))

(declare check-expr)

(defn- check-expr [x depth problems]
  (cond
    (> depth max-depth) (conj problems "The view is nested too deeply.")
    (and (vector? x) (keyword? (first x)))
    (let [[op & args] x
          [lo hi] (get expr-arity op)]
      (cond
        (nil? lo) (conj problems (str "Unknown expression " (pr-str op) "."))
        (not (<= lo (count args) hi)) (conj problems (str (pr-str op) " takes " lo (when (not= lo hi) (str " to " hi)) " arguments: " (pr-str x)))
        :else
        (let [problems (cond-> problems
                         (#{:attr :attrs} op) (cond-> (not (keyword? (first args))) (conj (str (pr-str op) " needs an attribute like :ns/name.")))
                         (#{:re :re-all :split :matches} op) (cond-> (pattern-problem (first args)) (conj (pattern-problem (first args))))
                         (= :replace op) (cond-> (pattern-problem (first args)) (conj (pattern-problem (first args))))
                         (= :lookup op) (cond-> (not (map? (first args))) (conj ":lookup needs a map as its first argument."))
                         (= :let op) (cond-> (not (and (vector? (first args)) (even? (count (first args)))
                                                       (every? keyword? (take-nth 2 (first args)))))
                                       (conj ":let takes [:name expr ...] and a body.")))
              ;; arguments that are data, not expressions
              skip (case op
                     (:attr :attrs :var) (set (range (count args)))
                     (:re :re-all :split :matches) #{0}
                     :replace #{0 1}
                     :lookup #{0}
                     :time #{1 2}
                     #{})
              args (if (= :let op)
                     (concat (take-nth 2 (rest (first args))) [(second args)])
                     (keep-indexed (fn [i a] (when-not (skip i) a)) args))]
          (reduce #(check-expr %2 (inc depth) %1) problems args))))
    (vector? x) (reduce #(check-expr %2 (inc depth) %1) problems x)
    (or (string? x) (number? x) (boolean? x) (nil? x) (keyword? x)) problems
    (map? x) (conj problems (str "A map can only appear as a :lookup table: " (pr-str x)))
    :else (conj problems (str "Not allowed in a view: " (pr-str x)))))

(declare check-block)

(defn- check-block [b depth problems]
  (if-not (and (vector? b) (block-heads (first b)))
    (conj problems (str "Unknown block " (pr-str (if (vector? b) (first b) b))
                        ". Blocks: " (str/join " " (sort block-heads)) "."))
    (let [[op & args] b]
      (case op
        (:headline :subtitle :text :code :list) (if (= 1 (count args))
                                                  (check-expr (first args) depth problems)
                                                  (conj problems (str (pr-str op) " takes one expression.")))
        :badge (if (<= 1 (count args) 2)
                 (reduce #(check-expr %2 depth %1) problems args)
                 (conj problems ":badge takes a value and a tone."))
        :badges (reduce #(if (and (vector? %2) (= :badge (first %2))) (check-block %2 depth %1)
                             (conj %1 ":badges holds [:badge value tone] items."))
                        problems args)
        :fields (reduce (fn [ps f]
                          (if (and (vector? f) (= 2 (count f)) (string? (first f)))
                            (check-expr (second f) depth ps)
                            (conj ps (str ":fields holds [\"Label\" expr] pairs, not " (pr-str f)))))
                        problems args)
        :table (let [[rows cols] args]
                 (if (and (= 2 (count args)) (vector? cols) (every? #(and (vector? %) (= 2 (count %)) (string? (first %))) cols))
                   (reduce #(check-expr (second %2) depth %1) (check-expr rows depth problems) cols)
                   (conj problems ":table takes a list expression and [[\"Header\" expr-using-[:it]] ...].")))
        :section (if (string? (first args))
                   (reduce #(check-block %2 (inc depth) %1) problems (rest args))
                   (conj problems ":section starts with a title string."))
        :when (reduce #(check-block %2 (inc depth) %1) (check-expr (first args) depth problems) (rest args))))))

(defn- count-nodes [x] (if (coll? x) (reduce + 1 (map count-nodes (if (map? x) (concat (keys x) (vals x)) x))) 1))

(defn check-view
  "Problems with a view spec, empty when it's fine."
  [{:keys [type context blocks vars] :as v}]
  (cond
    (not (map? v)) ["A view is a map: {:type :ns/Type :context :detail :blocks [...]}."]
    :else
    (let [problems (cond-> []
                     (not (keyword? type)) (conj ":type should name a type, like :metar/Metar.")
                     (and (keyword? type) (not (reg/type-def type)) (not (namespace type)))
                     (conj ":type should be a namespaced type key.")
                     (not (contexts context)) (conj ":context should be :detail or :row.")
                     (not (vector? blocks)) (conj ":blocks should be a vector of blocks.")
                     (> (count-nodes v) max-nodes) (conj "The view is too large.")
                     (and (some? vars) (not (and (vector? vars) (even? (count vars)) (every? keyword? (take-nth 2 vars)))))
                     (conj ":vars should be [:name expr :name expr ...]."))
          problems (if (and (vector? vars) (even? (count vars)))
                     (reduce #(check-expr %2 0 %1) problems (take-nth 2 (rest vars)))
                     problems)]
      (if (vector? blocks)
        (vec (distinct (reduce #(check-block %2 0 %1) problems blocks)))
        problems))))

;; ---------------------------------------------------------------- evaluating

(declare canon show-join)

(def ^:private compiled (memoize (fn [^String p] (Pattern/compile p))))

(defn- fmt-num [x]
  (cond
    (and (number? x) (== x (Math/rint (double x))) (< (Math/abs (double x)) 1e15)) (str (long x))
    (number? x) (let [s (format "%.6f" (double x))] (str/replace s #"\.?0+$" ""))
    :else (str x)))

(defn show
  "A value as display text."
  [v]
  (cond
    (nil? v) nil
    (string? v) v
    (number? v) (fmt-num v)
    (keyword? v) (name v)
    (boolean? v) (if v "yes" "no")
    (instance? Date v) (.format (doto (SimpleDateFormat. "yyyy-MM-dd HH:mm 'UTC'") (.setTimeZone (TimeZone/getTimeZone "UTC"))) v)
    (sequential? v) (let [xs (keep show v)] (when (seq xs) (str/join ", " xs)))
    :else (str v)))

(defn- text [v]
  (when-let [s (show v)]
    (if (> (count s) max-text-chars) (subs s 0 max-text-chars) s)))

(defn- present? [v]
  (not (or (nil? v) (false? v) (and (string? v) (str/blank? v)) (and (coll? v) (empty? v)))))

(defn- to-num [v]
  (cond (number? v) v
        (nil? v) nil
        :else (let [s (str/replace (str/trim (str (show v))) "," ".")]
                (when (re-matches #"[-+]?\d+(\.\d+)?" s)
                  (let [d (Double/parseDouble s)] (if (re-find #"\." s) d (long d)))))))

(defn- nums [vs] (keep to-num (if (and (= 1 (count vs)) (sequential? (first vs))) (first vs) vs)))

(defn- limit [xs] (vec (take max-items xs)))

(defn- group-of [^java.util.regex.Matcher m g]
  (let [g (or g (if (pos? (.groupCount m)) 1 0))]
    (when (<= g (.groupCount m)) (.group m (int g)))))

(defn- attr-values [{:keys [s id]} a]
  (for [v (store/values s id a)]
    (if (instance? od.store.Ref v) (when (store/exists? s (:id v)) (store/label s (:id v))) v)))

(defn ev
  "Evaluate an expression for one object. ctx: {:s store :id id :it item :vars {}}."
  ([ctx x] (ev ctx x 0))
  ([ctx x depth]
   (when (> depth max-depth) (throw (ex-info "The view is nested too deeply." {})))
   (let [e #(ev ctx % (inc depth))
         e-with #(ev %1 %2 (inc depth))]
     (cond
       (and (vector? x) (keyword? (first x)))
       (let [[op & args] x
             [a b c] args]
         (case op
           :attr (first (attr-values ctx a))
           :attrs (limit (remove nil? (attr-values ctx a)))
           :it (:it ctx)
           :var (get-in ctx [:vars a])
           :let (let [ctx (reduce (fn [c [k v]] (assoc-in c [:vars k] (e-with c v))) ctx (partition 2 a))]
                  (e-with ctx b))
           :re (when-let [t (text (e b))]
                 (let [m (re-matcher (compiled a) t)] (when (.find m) (group-of m c))))
           :re-all (when-let [t (text (e b))]
                     (let [m (re-matcher (compiled a) t)]
                       (loop [acc []] (if (and (< (count acc) max-items) (.find m)) (recur (conj acc (group-of m c))) acc))))
           :split (when-let [t (text (e b))] (limit (remove str/blank? (str/split t (compiled a)))))
           :replace (when-let [t (text (e c))] (str/replace t (compiled a) (str b)))
           :matches (boolean (when-let [t (text (e b))] (.find (re-matcher (compiled a) t))))
           :lookup (let [k (show (e b))] (get a k (when c (e c))))
           :num (to-num (e a))
           :+ (let [vs (map e args)]
                (if (and (= 1 (count vs)) (sequential? (first vs)))
                  (let [ns (nums vs)] (when (seq ns) (reduce + ns)))   ; the sum of a list
                  (let [ns (map to-num vs)] (when (every? some? ns) (reduce + ns)))))
           :- (let [ns (map (comp to-num e) args)] (when (every? some? ns) (if (next ns) (reduce - ns) (- (first ns)))))
           :* (let [ns (map (comp to-num e) args)] (when (every? some? ns) (reduce * ns)))
           :/ (let [[p q] (map (comp to-num e) args)] (when (and p q (not (zero? q))) (/ (double p) q)))
           :round (when-let [n (to-num (e a))]
                    (let [d (or (to-num (when b (e b))) 0)
                          f (Math/pow 10 d)]
                      (/ (Math/round (* (double n) f)) f)))
           :min (let [ns (nums (map e args))] (when (seq ns) (apply min ns)))
           :max (let [ns (nums (map e args))] (when (seq ns) (apply max ns)))
           :count (let [v (e a)] (if (sequential? v) (count v) (if (present? v) 1 0)))
           :first (let [v (e a)] (if (sequential? v) (first v) v))
           :last (let [v (e a)] (if (sequential? v) (last v) v))
           :nth (let [v (e a) i (to-num (e b))] (when (and (sequential? v) (integer? i)) (nth v i nil)))
           :str (apply str (keep (comp show e) args))
           :join (let [v (e a)] (show-join v (when b (e b))))
           :upper (some-> (text (e a)) str/upper-case)
           :lower (some-> (text (e a)) str/lower-case)
           :trim (some-> (text (e a)) str/trim)
           :pad (when-let [t (text (e a))] (let [n (or (to-num (e b)) 0)] (str (apply str (repeat (- n (count t)) "0")) t)))
           :each (let [v (e a)] (limit (keep #(e-with (assoc ctx :it %) b) (if (sequential? v) v (when (present? v) [v])))))
           :filter (let [v (e a)] (limit (filter #(present? (e-with (assoc ctx :it %) b)) (if (sequential? v) v (when (present? v) [v])))))
           :distinct (let [v (e a)] (if (sequential? v) (vec (distinct v)) v))
           :if (if (present? (e a)) (e b) (when c (e c)))
           :cond (loop [[t v & more] args]
                   (cond (nil? t) nil
                         (= :else t) (e v)
                         (present? (e t)) (e v)
                         :else (recur more)))
           := (= (canon (e a)) (canon (e b)))
           :not= (not= (canon (e a)) (canon (e b)))
           (:< :<= :> :>=) (let [p (to-num (e a)) q (to-num (e b))]
                             (when (and p q) ((case op :< < :<= <= :> > :>= >=) p q)))
           :and (every? #(present? (e %)) args)
           :or (boolean (some #(present? (e %)) args))
           :not (not (present? (e a)))
           :some (present? (e a))
           :time (let [v (e a)
                       d (cond (instance? Date v) v
                               (string? v) (try (Date/from (java.time.Instant/parse v)) (catch Exception _ nil)))]
                   (when d (.format (doto (SimpleDateFormat. (str b)) (.setTimeZone (TimeZone/getTimeZone (str (or c "UTC"))))) d)))))
       (vector? x) (limit (map e x))
       :else x))))

(defn- canon [v] (if (number? v) (double v) (if (keyword? v) (name v) v)))

(defn- show-join [v sep]
  (let [xs (keep show (if (sequential? v) v [v]))]
    (when (seq xs) (str/join (or (show sep) ", ") xs))))

;; ---------------------------------------------------------------- rendering

(defn- tone-of [v]
  (let [k (cond (keyword? v) v (string? v) (keyword (str/replace v #"^:" "")) :else :neutral)]
    (if (tones k) k :neutral)))

(defn- render-block [ctx b]
  (try
    (let [[op & args] b
          e #(ev ctx %)]
      (case op
        :headline (when-let [t (text (e (first args)))] [:div {:class "v-headline"} t])
        :subtitle (when-let [t (text (e (first args)))] [:div {:class "v-subtitle"} t])
        :badge (let [[x tone] args v (text (e x))]
                 (when (present? v) [:span {:class (str "v-badge v-" (name (tone-of (when tone (e tone)))))} v]))
        :badges (let [bs (keep #(render-block ctx %) args)] (when (seq bs) [:div {:class "v-badges"} bs]))
        :fields (let [rows (for [[label x] args :let [v (text (e x))] :when (present? v)] (list [:dt label] [:dd v]))]
                  (when (seq rows) [:dl {:class "v-fields"} rows]))
        :text (when-let [t (text (e (first args)))] [:p {:class "v-text"} t])
        :code (when-let [t (text (e (first args)))] [:pre {:class "code"} t])
        :list (let [v (e (first args)) xs (keep text (if (sequential? v) v [v]))]
                (when (seq xs) [:ul {:class "v-list"} (for [x xs] [:li x])]))
        :table (let [[rows cols] args
                     items (let [v (e rows)] (if (sequential? v) v (when (present? v) [v])))]
                 (when (seq items)
                   [:table {:class "v-table"}
                    [:thead [:tr (for [[h _] cols] [:th h])]]
                    [:tbody (for [it (take max-items items)]
                              [:tr (for [[_ x] cols] [:td (or (text (ev (assoc ctx :it it) x)) "")])])]]))
        :section (let [inner (keep #(render-block ctx %) (rest args))]
                   (when (seq inner) [:div {:class "v-section"} [:h3 (first args)] inner]))
        :when (when (present? (e (first args))) (seq (keep #(render-block ctx %) (rest args))))))
    (catch Exception ex
      [:p {:class "muted"} (str "(Part of this view failed: " (ex-message ex) ")")])))

(defn- with-vars
  "ctx with the view's :vars computed, in order. Returns [ctx errors]."
  [ctx vars]
  (reduce (fn [[c errs] [k x]]
            (try [(assoc-in c [:vars k] (ev c x)) errs]
                 (catch Exception ex [(assoc-in c [:vars k] nil) (conj errs (str (pr-str k) ": " (ex-message ex)))])))
          [ctx []] (partition 2 vars)))

(defn render
  "Hiccup for a view on one object."
  [s id {:keys [context blocks vars]}]
  (let [[ctx _] (with-vars {:s s :id id :vars {}} vars)]
    [:div {:class (str "view view-" (name (or context :detail)))}
     (keep #(render-block ctx %) blocks)]))

(defn render-errors
  "Errors rendering a view on an object, as text (for checking drafts)."
  [s id view]
  (let [[ctx var-errors] (with-vars {:s s :id id :vars {}} (:vars view))
        errors (atom var-errors)]
    (letfn [(walk [b]
              (try
                (let [[op & args] b]
                  (case op
                    (:section) (doseq [x (rest args)] (walk x))
                    (:when) (do (ev ctx (first args)) (doseq [x (rest args)] (walk x)))
                    (:badges) (doseq [x args] (walk x))
                    (:fields) (doseq [[_ x] args] (ev ctx x))
                    (:table) (let [[rows cols] args
                                   items (ev ctx rows)]
                               (doseq [it (take 5 (if (sequential? items) items [items])) [_ x] cols]
                                 (ev (assoc ctx :it it) x)))
                    (doseq [x args] (ev ctx x))))
                (catch Exception ex (swap! errors conj (str (pr-str (first b)) ": " (ex-message ex))))))]
      (doseq [b (:blocks view)] (walk b)))
    (vec (distinct @errors))))

;; ---------------------------------------------------------------- views in the store

(def view-template
  ";; A view: how objects of one type are shown. See the reference in
;; resources/od/view-guide.md, or use \"Design a view with Claude\" on an object.
{:type :ns/Type
 :context :detail
 :blocks [[:headline [:attr :ns/name]]
          [:fields [\"Created\" [:attr :ns/created]]]]}
")

(reg/register-type!
 {:type :meta/View
  :name "View"
  :meta? true
  :attrs [{:attr :view/name :kind :string}
          {:attr :view/spec :kind :text :code true}
          {:attr :view/notes :kind :text}]
  :label-attrs [:view/name]
  :list-attrs [:view/notes]
  :create-defaults {:view/spec view-template}})

(defn read-view [text]
  (try
    (let [v (edn/read-string {:readers {} :default (fn [tag _] (throw (ex-info (str "Unknown tag #" tag) {})))} (or text ""))]
      (when (map? v) v))
    (catch Exception _ nil)))

(defn view-for
  "The newest working view for a type and context: [view-object-id view], or nil."
  [s type context]
  (->> (store/ids-of-type s :meta/View)
       (keep (fn [vid]
               (let [v (read-view (store/value s vid :view/spec))]
                 (when (and v (= type (:type v)) (= context (:context v)) (empty? (check-view v)))
                   [vid v]))))
       (sort-by #(store/eid s (first %)))
       last))

(reg/register-note!
 {:id :view/detail
  :render (fn [s id]
            (let [type (store/entity-type s id)]
              (when-not (:meta? (reg/type-def type))
                (when-let [[vid v] (view-for s type :detail)]
                  (list (render s id v)
                        [:p {:class "muted view-origin"} "Shown with the view "
                         [:a {:href (str "/e/" vid)} (store/label s vid)] ". All attributes are below."])))))})

(reg/register-note!
 {:id :view/problems
  :render (fn [s id]
            (when (= :meta/View (store/entity-type s id))
              (let [v (read-view (store/value s id :view/spec))
                    problems (if v (check-view v) ["The spec isn't a readable EDN map."])]
                (if (seq problems)
                  [:div {:class "warning"} [:p "This view isn't used, because it has problems:"]
                   [:ul (for [p problems] [:li p])]]
                  [:p {:class "muted"} (str "Used for " (reg/type-name (:type v)) " "
                                            (if (= :row (:context v)) "lists" "pages") ".")]))))})
