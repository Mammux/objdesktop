(ns od.web
  "The object browser: a small local web app on the JDK's built-in HTTP server.
  Every page is generated from the registry and the store, so a new type or
  action shows up without any UI code. `app` is a pure function from request
  map to response map; `start!` wires it to a socket."
  (:require [clojure.string :as str]
            [datascript.core :as d]
            [od.html :as h :refer [raw]]
            [od.registry :as reg]
            [od.store :as store]
            [od.view :as view]
            [od.vocab :as vocab])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress URLDecoder]
           [java.nio.charset StandardCharsets]
           [java.text SimpleDateFormat]
           [java.util Date]
           [od.store Ref]))

;; ---------------------------------------------------------------- look

(def css "
:root{--ground:#F4F3EF;--ink:#1B1B1F;--muted:#5F6068;--line:#E1DFD8;--accent:#3B4CCA;--accent-soft:#E3E6FB;--accent-ink:#23308F}
*{box-sizing:border-box}
body{margin:0;background:var(--ground);color:var(--ink);font:14px/1.5 Inter,system-ui,-apple-system,'Segoe UI',sans-serif}
a{color:var(--accent);text-decoration:none}a:hover{text-decoration:underline}
code,.mono{font-family:'JetBrains Mono',ui-monospace,Menlo,Consolas,monospace;font-size:12px}
.top{display:flex;gap:16px;align-items:center;padding:10px 16px;background:var(--ink);color:#F4F3EF;flex-wrap:wrap}
.top a{color:#D6D9FF}.brand{font-weight:600;color:#fff!important;margin-right:8px}
.top form{margin:0}.search{flex:1 1 200px;min-width:160px;max-width:520px}
.search input{width:100%;padding:8px 12px;border-radius:8px;border:0;background:#2C2C33;color:#fff;font:inherit}
.top button{background:#2C2C33;color:#fff;border:1px solid #44444d}
.wrap{display:flex;flex-wrap:wrap;min-height:calc(100vh - 54px)}
.side{flex:1 1 200px;padding:20px 12px;border-right:1px solid var(--line)}
.nowrap{white-space:nowrap}
.side h2{font-size:11px;letter-spacing:.06em;text-transform:uppercase;color:var(--muted);margin:0 8px 6px}
.side ul{list-style:none;margin:0;padding:0}.side li a{display:flex;justify-content:space-between;padding:6px 8px;border-radius:6px;color:var(--ink)}
.side li a:hover{background:#E9E7E1;text-decoration:none}.count{color:var(--muted)}
.side h2.gap{margin-top:22px}.side a.add{color:var(--accent)}
main{flex:999 1 560px;min-width:0;padding:24px 28px;max-width:1200px}
h1{font-size:24px;font-weight:600;margin:4px 0 12px}h2{font-size:15px;margin:28px 0 10px}h3{font-size:12px;color:var(--muted);font-weight:500;margin:16px 0 6px;font-family:ui-monospace,Menlo,monospace}
.muted{color:var(--muted)}.head{display:flex;gap:10px;align-items:center;flex-wrap:wrap}
.chip{font-family:ui-monospace,Menlo,monospace;font-size:11px;padding:2px 7px;border-radius:4px;background:var(--accent-soft);color:var(--accent-ink)}
table{width:100%;border-collapse:collapse;background:#fff;border:1px solid var(--line);border-radius:10px;overflow:hidden}
th{text-align:left;font-size:11px;letter-spacing:.05em;text-transform:uppercase;color:var(--muted);font-weight:600;padding:9px 12px;border-bottom:1px solid var(--line)}
td{padding:9px 12px;border-bottom:1px solid #F0EEE9;vertical-align:top}
.scroll{overflow-x:auto}
.grid2{display:flex;flex-wrap:wrap;gap:28px;align-items:flex-start}.grid2>section{flex:999 1 520px;min-width:0}
.actions{flex:1 1 260px;background:#fff;border:1px solid var(--line);border-radius:12px;padding:16px;display:flex;flex-direction:column;gap:8px}
.actions h2{margin:0 0 4px}.action{display:block;padding:10px 12px;border-radius:8px;border:1px solid #D6D4CC;color:var(--ink)}
.action:hover{border-color:var(--accent);text-decoration:none}.action.generic{color:var(--muted)}
dl{display:grid;grid-template-columns:minmax(90px,160px) minmax(0,1fr);gap:6px 14px;margin:0;background:#fff;border:1px solid var(--line);border-radius:10px;padding:12px 14px}
dt{color:var(--muted)}dd{margin:0;overflow-wrap:anywhere}.text{white-space:pre-wrap}
.cards{display:flex;flex-wrap:wrap;gap:12px}.card{flex:1 1 180px;background:#fff;border:1px solid var(--line);border-radius:12px;padding:16px;color:var(--ink);display:flex;flex-direction:column}
.card:hover{border-color:var(--accent);text-decoration:none}
.form{display:flex;flex-direction:column;gap:14px;max-width:640px;background:#fff;border:1px solid var(--line);border-radius:12px;padding:18px}
.field{display:flex;flex-direction:column;gap:6px}.field label{font-weight:500}
input,textarea,select{font:inherit;padding:8px 10px;border:1px solid #CFCDC5;border-radius:8px;background:#fff;color:var(--ink)}
button,.button{font:inherit;padding:8px 14px;min-height:40px;border-radius:8px;border:1px solid #D6D4CC;background:#fff;color:var(--ink);cursor:pointer;display:inline-flex;align-items:center}
button.small{min-height:30px;padding:4px 10px;font-size:12px}
.primary{background:var(--accent);border-color:var(--accent);color:#fff;font-weight:600}
.buttons{display:flex;gap:8px;justify-content:flex-end}
.error{color:#A33A00;font-weight:600}
ul.objects{background:#fff;border:1px solid var(--line);border-radius:10px;padding:8px 14px;list-style:none}ul.objects li{padding:6px 0}
.view-detail{background:#fff;border:1px solid var(--line);border-radius:12px;padding:16px 18px;margin:0 0 6px;display:flex;flex-direction:column;gap:10px}
.view-row{display:flex;flex-wrap:wrap;gap:6px 14px;align-items:center}
.view-row .v-headline{font-size:15px}.view-row .v-fields{display:flex;flex-wrap:wrap;gap:4px 14px;border:0;padding:0;background:none}
.view-row .v-fields dt{color:var(--muted)}.view-row .v-fields dd{margin-right:6px}
a.view-row-link{color:var(--ink);display:block}a.view-row-link:hover{text-decoration:none;background:#FAF9F6}
.v-headline{font-size:20px;font-weight:600}.v-subtitle{color:var(--muted)}
.v-badges{display:flex;flex-wrap:wrap;gap:6px}
.v-badge{font-size:12px;font-weight:600;padding:3px 9px;border-radius:999px;background:#ECEAE4;color:#3C3D44}
.v-good{background:#DDF3E4;color:#17602F}.v-info{background:#E3E6FB;color:#23308F}.v-warn{background:#FDE7C7;color:#8A3B00}
.v-bad{background:#FBDADA;color:#9B1C1C}.v-special{background:#F6DDF4;color:#7A1C72}
.view .v-fields{margin:0}.v-section h3{margin:4px 0 6px}.v-list{margin:0;padding-left:20px}
.v-table{width:auto;min-width:50%}.v-text{margin:0}.view-origin{font-size:12px;margin:0 0 14px}
div.warning{color:#8A3B00;background:#FDF0DC;border-radius:8px;padding:4px 14px;margin-bottom:12px}
p.credit{font-size:12px;color:var(--muted);background:#fff;border:1px solid var(--line);border-radius:8px;padding:8px 12px;margin:0 0 12px}
p.warning{color:#8A3B00;background:#FDF0DC;border-radius:8px;padding:8px 12px}
details.attrs{margin:4px 0 18px}details.attrs summary{cursor:pointer;color:var(--accent)}details.attrs table{margin-top:8px}
.family td:first-child{color:var(--muted);white-space:nowrap;width:170px}
li.choice button{white-space:nowrap}li.choice{display:flex;justify-content:space-between;align-items:center;gap:16px;border-bottom:1px solid #F0EEE9}li.choice:last-child{border-bottom:0}
pre.code{margin:0;font:12px/1.5 'JetBrains Mono',ui-monospace,Menlo,Consolas,monospace;white-space:pre-wrap;background:#F7F6F2;border-radius:6px;padding:8px 10px}
.sr{position:absolute;width:1px;height:1px;overflow:hidden;clip:rect(0 0 0 0)}
")

(def live-js
  "(function(){var v=null;setInterval(function(){fetch('/version').then(function(r){return r.text()}).then(function(t){
if(v===null){v=t;return}if(t!==v){var a=document.activeElement;
if(a&&(a.tagName==='INPUT'||a.tagName==='TEXTAREA'||a.tagName==='SELECT')){v=t}else{location.reload()}}}).catch(function(){})},2000)})();")

;; ---------------------------------------------------------------- helpers

(defn kw-path [k] (if (namespace k) (str (namespace k) "/" (name k)) (name k)))
(defn entity-url [id] (str "/e/" id))
(defn type-url [t] (str "/type/" (kw-path t)))
(defn action-url [id a] (str "/e/" id "/do/" (kw-path a)))

(defn fmt-date [^Date d] (.format (SimpleDateFormat. "yyyy-MM-dd HH:mm") d))

(declare same-as-link)

(defn display-attr
  "Hiccup for one value of an attribute."
  [s attr v]
  (let [kind (:kind (reg/attr-def attr))]
    (cond
      (instance? Ref v) (if (store/exists? s (:id v))
                          [:a {:href (entity-url (:id v))} (store/label s (:id v))]
                          [:span {:class "muted"} "(no longer exists)"])
      (instance? Date v) (fmt-date v)
      (keyword? v) [:code (kw-path v)]
      (= kind :identifier) (same-as-link (str v))
      (and (= kind :url) (string? v) (re-matches #"https?://\S+" v))
      [:a {:href v :target "_blank" :rel "noopener noreferrer"} v]
      (and (= kind :text) (:code (reg/attr-def attr))) [:pre {:class "code"} (str v)]
      (= kind :text) [:div {:class "text"} (str v)]
      (instance? java.math.BigDecimal v) (.toPlainString ^java.math.BigDecimal v)
      :else (str v))))

(defn- type-label [s id] (reg/type-name (store/entity-type s id)))

(defn same-as-link
  "An identifier as a link to its definition, with its name on hover, and
  its name next to it when known (labels? true)."
  ([x] (same-as-link x true))
  ([x labels?]
   (let [{:keys [label missing?]} (vocab/info x)
         uri (vocab/expand x)]
     (list (if (re-matches #"https?://\S+" uri)
             [:a {:href uri :target "_blank" :rel "noopener noreferrer" :class "mono" :title (vocab/describe x)} x]
             [:code {:title (vocab/describe x)} x])
           (cond
             missing? [:span {:class "error"} " (not found)"]
             (and labels? label (vocab/wikidata-id x)) [:span {:class "muted"} (str " " label)])))))

(defn same-as-links
  "Identifiers as links to what they mean."
  [ids]
  (interpose " · " (for [x ids] (same-as-link x))))

(defn- n-objects [n] (str n (if (= 1 n) " object" " objects")))

(defn layout [s title & body]
  (h/page
   [:head
    [:meta {:charset "utf-8"}]
    [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
    [:title (str title " · Object Desktop")]
    [:style (raw css)]]
   [:body
    [:header {:class "top"}
     [:a {:href "/" :class "brand"} "Object Desktop"]
     [:form {:action "/search" :method "get" :class "search" :role "search"}
      [:label {:for "q" :class "sr"} "Find objects"]
      [:input {:id "q" :name "q" :placeholder "Find objects…"}]]
     [:form {:action "/undo" :method "post"}
      [:button {:type "submit"} "Undo last change"]]
     [:a {:href "/log"} "Log"]]
    [:div {:class "wrap"}
     [:nav {:class "side" :aria-label "Types"}
      [:h2 "Types"]
      [:ul (for [{:keys [type name]} (remove :meta? (reg/types))]
             [:li [:a {:href (type-url type)}
                   [:span name] [:span {:class "count"} (count (store/ids-of-type s type))]]])
       [:li [:a {:href (str (type-url :meta/Type) "#new") :class "add"} [:span "+ New type"]]]]
      [:h2 {:class "gap"} "Setup"]
      [:ul (for [{:keys [type name]} (filter :meta? (reg/types))]
             [:li [:a {:href (type-url type)}
                   [:span name] [:span {:class "count"} (count (store/ids-of-type s type))]]])]]
     [:main body]]
    [:script (raw live-js)]]))

(defn- ok [body] {:status 200 :headers {"Content-Type" "text/html; charset=utf-8"} :body body})
(defn- redirect [url] {:status 303 :headers {"Location" url} :body ""})
(defn- not-found [s msg]
  (assoc (ok (layout s "Not found"
                     [:h1 "Not found"] [:p msg]
                     [:p [:a {:href "/log"} "See the log"] " — it may have been deleted or undone."]))
         :status 404))

;; ---------------------------------------------------------------- pieces

(defn field
  "A form field for an action parameter or attribute."
  [s {pname :name :keys [label kind options ref-type default required]}]
  (let [n (kw-path pname)
        id (str "f-" (str/replace n "/" "-"))]
    [:div {:class "field"}
     [:label {:for id} label]
     (case kind
       :text [:textarea {:id id :name n :rows 6 :required required} (or default "")]
       :choice [:select {:id id :name n :required required}
                (for [o options
                      :let [[v text] (if (vector? o) o [o o])]]
                  [:option {:value v :selected (= v default)} text])]
       :ref [:select {:id id :name n :required required}
             [:option {:value ""} "Choose…"]
             (for [rid (sort-by #(str/lower-case (store/label s %))
                                (if ref-type
                                  (store/ids-of-type s ref-type)
                                  (remove #(:meta? (reg/type-def (store/entity-type s %))) (store/all-ids s))))]
               [:option {:value rid :selected (= rid default)}
                (if ref-type (store/label s rid) (str (store/label s rid) " · " (type-label s rid)))])]
       [:input {:id id :name n :type (if (= kind :url) "url" "text")
                :value (or default "") :required required}])]))

(defn log-table [entries]
  (if (empty? entries)
    [:p {:class "muted"} "No changes yet."]
    [:div {:class "scroll"}
     [:table
      [:thead [:tr [:th "#"] [:th "When"] [:th "Change"] [:th "Facts"] [:th [:span {:class "sr"} "Undo"]]]]
      [:tbody
       (for [{:keys [tx instant description datoms]} entries]
         [:tr
          [:td tx]
          [:td {:class "nowrap"} (fmt-date instant)]
          [:td [:a {:href (str "/tx/" tx)} (or description "(no description)")]]
          [:td (count datoms)]
          [:td [:form {:method "post" :action (str "/undo/" tx)}
                [:button {:type "submit" :class "small"} "Undo"]]]])]]]))

(defn object-list [s ids]
  (if (seq ids)
    [:ul {:class "objects"}
     (for [id ids]
       [:li [:a {:href (entity-url id)} (store/label s id)]
        [:span {:class "muted"} (str " · " (type-label s id))]])]
    [:p {:class "muted"} "Nothing to show."]))

;; ---------------------------------------------------------------- pages

(defn available-actions
  "Actions for an object's type whose :available? check (if any) passes."
  [s id]
  (filter (fn [{:keys [available?]}] (or (nil? available?) (available? s id)))
          (reg/actions-for (store/entity-type s id))))

(defn home-page [s]
  (layout s "Home"
          [:h1 "Your objects"]
          [:div {:class "cards"}
           (for [{:keys [type name]} (remove :meta? (reg/types))]
             [:a {:class "card" :href (type-url type)}
              [:strong name]
              [:span {:class "muted"} (n-objects (count (store/ids-of-type s type)))]])
           [:a {:class "card" :href (str (type-url :meta/Type) "#new")}
            [:strong "+ New type"]
            [:span {:class "muted"} "Define your own kind of object"]]]
          [:h2 "Recent changes"]
          (log-table (take 10 (rseq (store/log s))))))

(defn type-page
  ([s type] (type-page s type nil nil))
  ([s type error values]
  (let [{:keys [name list-attrs no-create? dynamic id description create-defaults]} (reg/type-def type)
        ids (sort-by #(str/lower-case (store/label s %)) (store/ids-of-type s type))]
    (layout s name
            [:div {:class "head"} [:h1 name] [:span {:class "chip"} (kw-path type)]]
            (when description [:p {:class "text"} description])
            (when (seq (:same-as (reg/type-def type)))
              [:p "Same as " (same-as-links (:same-as (reg/type-def type)))])
            [:p {:class "muted"}
             (n-objects (count ids)) " · "
             (if dynamic
               (list "defined in the store · " [:a {:href (entity-url id)} "edit this type"])
               "built in")]
            [:details {:class "attrs"}
             [:summary "Attributes"]
             [:div {:class "scroll"}
              [:table
               [:thead [:tr [:th "Attribute"] [:th "Kind"] [:th "Same as"]]]
               [:tbody
                (for [a (:attrs (reg/type-def type))
                      :let [{:keys [kind cardinality ref-type same-as]} (reg/attr-def a)]]
                  [:tr [:td [:code (kw-path a)]]
                   [:td (clojure.core/name (or kind :string))
                    (when (= :many cardinality) ", many")
                    (when ref-type (list " → " [:a {:href (type-url ref-type)} (reg/type-name ref-type)]))]
                   [:td (same-as-links same-as)]])]]]]
            (if-let [[_ row-view] (when (seq ids) (view/view-for s type :row))]
              [:ul {:class "objects view-rows"}
               (for [id ids]
                 [:li [:a {:href (entity-url id) :class "view-row-link"} (view/render s id row-view)]])]
            (if (seq ids)
              [:div {:class "scroll"}
               [:table
                [:thead [:tr [:th "Label"] (for [a list-attrs] [:th (clojure.core/name a)])]]
                [:tbody
                 (for [id ids]
                   [:tr [:td [:a {:href (entity-url id)} (store/label s id)]]
                    (for [a list-attrs]
                      [:td (interpose ", " (map #(display-attr s a %) (store/values s id a)))])])]]]
              [:p "None yet."]))
            (when-not no-create?
              (list
               [:h2 {:id "new"} (str "New " name)]
               (when error [:p {:class "error" :role "alert"} error])
               [:form {:method "post" :action (str "/new/" (kw-path type)) :class "form"}
                (for [{:keys [attr kind]} (sort-by #(not (some #{(:attr %)} (:label-attrs (reg/type-def type))))
                                                   (reg/creatable-attrs type))]
                  (field s {:name attr :label (clojure.core/name attr) :kind kind
                            :default (if values (get values (kw-path attr)) (get create-defaults attr))}))
                [:div {:class "buttons"} [:button {:type "submit" :class "primary"} "Create"]]]))))))

(defn entity-page [s id]
  (let [type (store/entity-type s id)
        facts (remove (fn [[a _]] (#{:entity/id :entity/type} a)) (store/facts s id))
        groups (sort-by key (group-by (comp namespace first) facts))
        refd (store/referenced-by s id)]
    (layout s (store/label s id)
            [:div {:class "grid2"}
             [:section
              [:div {:class "head"}
               [:a {:class "chip" :href (type-url type)} (kw-path type)]
               [:code {:class "muted"} id]]
              [:h1 (store/label s id)]
              (for [{:keys [render]} (reg/notes)] (render s id))
              (if (seq groups)
                (for [[ns fs] groups]
                  [:div
                   [:h3 (str ns "/")]
                   [:dl (for [[a v] fs] (list [:dt (name a)] [:dd (display-attr s a v)]))]])
                [:p {:class "muted"} "No attributes."])
              (for [{:keys [title render]} (reg/sections-for type)]
                (list [:h2 title] (render s id)))
              [:h2 "Referenced by"]
              (if (seq refd)
                [:ul {:class "objects"}
                 (for [{:keys [from via]} (take 50 refd)]
                   [:li [:a {:href (entity-url from)} (store/label s from)]
                    [:span {:class "muted"} (str " · " (type-label s from) " via ")]
                    [:code (kw-path via)]])
                 (when (> (count refd) 50)
                   [:li {:class "muted"} (str "… and " (- (count refd) 50) " more.")])]
                [:p {:class "muted"} "Nothing points here yet."])
              [:h2 "History"]
              [:div {:class "scroll"}
               [:table
                [:thead [:tr [:th "#"] [:th "When"] [:th "Op"] [:th "Attribute"] [:th "Value"]]]
                [:tbody
                 (for [{:keys [entry attr value added]} (reverse (store/history s id))]
                   [:tr
                    [:td [:a {:href (str "/tx/" (:tx entry))} (str "#" (:tx entry))]]
                    [:td {:class "nowrap"} (fmt-date (:instant entry))]
                    [:td (if added "+" "−")]
                    [:td [:code (kw-path attr)]]
                    [:td (let [v (store/history-value s attr value)]
                           (if (and (string? v) (> (count v) 160))
                             (str (subs v 0 160) "…")
                             (display-attr s attr v)))]])]]]]
             [:aside {:class "actions" :aria-label "Actions"}
              [:h2 "Actions"]
              (for [a (remove :hidden? (available-actions s id))]
                [:a {:class (if (= :any (:applies-to a)) "action generic" "action")
                     :href (action-url id (:id a))}
                 (:label a)])]])))

(defn- action-params [s id action]
  (let [p (:params action)] (if (fn? p) (p s id) p)))

(defn action-page
  ([s id action] (action-page s id action nil nil))
  ([s id action error values]
   (layout s (:label action)
           [:p [:a {:href (entity-url id)} (str "← " (store/label s id))]]
           [:h1 (:label action)]
           [:p {:class "muted"}
            (str "On " (type-label s id) " “" (store/label s id) "”. "
                 "Review, then run. Any change can be undone from the log.")]
           (when error [:p {:class "error" :role "alert"} error])
           [:form {:method "post" :action (action-url id (:id action)) :class "form"}
            (for [p (action-params s id action)]
              (field s (cond-> p (contains? values (:name p)) (assoc :default (get values (:name p))))))
            [:div {:class "buttons"}
             [:a {:href (entity-url id) :class "button"} "Cancel"]
             [:button {:type "submit" :class "primary"} "Run"]]])))

(defn tx-page [s entry]
  (layout s (str "#" (:tx entry))
          [:h1 (str "#" (:tx entry) " " (:description entry))]
          [:p {:class "muted"} (fmt-date (:instant entry))]
          [:div {:class "scroll"}
           [:table
            [:thead [:tr [:th "Op"] [:th "Object"] [:th "Attribute"] [:th "Value"]]]
            [:tbody
             (for [[e a v added] (:datoms entry)
                   :let [ent-id (:entity/id (d/entity (store/db s) e))]]
               [:tr
                [:td (if added "+" "−")]
                [:td (if ent-id [:a {:href (entity-url ent-id)} (store/label s ent-id)] [:span {:class "muted"} (str "#" e " (gone)")])]
                [:td [:code (kw-path a)]]
                [:td (display-attr s a (store/history-value s a v))]])]]]
          [:form {:method "post" :action (str "/undo/" (:tx entry))}
           [:p [:button {:type "submit"} "Undo this change"]]]))

(defn search-page [s q]
  (let [needle (str/lower-case (str/trim (or q "")))
        hits (when (seq needle)
               (->> (store/all-ids s)
                    (filter (fn [id]
                              (some (fn [[_ v]] (and (string? v) (str/includes? (str/lower-case v) needle)))
                                    (store/facts s id))))
                    (sort-by #(str/lower-case (store/label s %)))))]
    (layout s "Search"
            [:h1 (if (seq needle) (str "Objects matching “" q "”") "Search")]
            (object-list s hits))))

;; ---------------------------------------------------------------- handlers

(defn- form->params [form]
  (into {} (for [[k v] form] [(keyword k) v])))

(defn- refusal
  "The message of a user-facing refusal, or nil."
  [e]
  (when (and (instance? clojure.lang.ExceptionInfo e) (reg/user-error? e)) (ex-message e)))

(defn- run-action [s id action form]
  (let [params (form->params form)
        declared (action-params s id action)
        missing (seq (for [p declared :when (and (:required p) (str/blank? (get params (:name p))))] (:label p)))
        refuse (fn [msg] (assoc (ok (action-page s id action msg params)) :status 400))]
    (if missing
      (refuse (str "Please fill in: " (str/join ", " missing)))
      (let [type (store/entity-type s id)
            outcome (try {:result ((:run action) s id params)}
                         (catch Exception e
                           (if-let [msg (refusal e)] {:error msg} (throw e))))
            result (:result outcome)]
        (cond
          (:error outcome) (refuse (:error outcome))
          (and (string? result) (store/exists? s result)) (redirect (entity-url result))
          (and (map? result) (:view result))
          (ok (layout s (:label action)
                      [:p [:a {:href (entity-url id)} (str "← " (store/label s id))]]
                      [:h1 (:label action)]
                      (:view result)
                      (when-let [choices (seq (:choices result))]
                        [:ul {:class "objects"}
                         (for [{:keys [label details button params]} choices]
                           [:li {:class "choice"}
                            [:div [:strong label] [:div {:class "muted"} details]]
                            [:form {:method "post" :action (action-url id (:id action))}
                             (for [[k v] params] [:input {:type "hidden" :name (kw-path k) :value v}])
                             [:button {:type "submit" :class "small"} (or button "Choose")]]])])
                      (when-let [{nxt :action :keys [label params]} (:next result)]
                        [:form {:method "post" :action (action-url id nxt)}
                         (for [[k v] params] [:input {:type "hidden" :name (kw-path k) :value v}])
                         [:div {:class "buttons" :style "justify-content:flex-start;margin-top:16px"}
                          [:a {:href (entity-url id) :class "button"} "Cancel"]
                          [:button {:type "submit" :class "primary"} label]]])))
          (sequential? result) (ok (layout s (:label action)
                                           [:p [:a {:href (entity-url id)} (str "← " (store/label s id))]]
                                           [:h1 (:label action)]
                                           (object-list s result)))
          (store/exists? s id) (redirect (entity-url id))
          :else (redirect (type-url type)))))))

(defn- create-entity [s type form]
  (let [attrs (into {} (for [{:keys [attr]} (reg/creatable-attrs type)
                             :let [v (str/trim (get form (kw-path attr) ""))]
                             :when (seq v)]
                         [attr v]))]
    (try
      (redirect (entity-url (store/create! s type attrs)))
      (catch Exception e
        (if-let [msg (refusal e)]
          (assoc (ok (type-page s type msg form)) :status 400)
          (throw e))))))

(defn- entry-by-tx [s n]
  (let [log (store/log s) i (dec n)]
    (when (< -1 i (count log)) (nth log i))))

(defn app
  "Request {:method :path :query :form :headers} -> response {:status :headers :body}."
  [s {:keys [method path query form headers]}]
  (let [get? (= "GET" method)
        post? (= "POST" method)
        origin (get headers "origin")
        host (get headers "host")]
    (if (and post? origin host (not= origin (str "http://" host)))
      {:status 403 :headers {"Content-Type" "text/plain"} :body "Cross-origin request refused."}
      (or
       (when (and get? (= "/" path)) (ok (home-page s)))
       (when (and get? (= "/version" path))
         {:status 200 :headers {"Content-Type" "text/plain"} :body (str (store/version s))})
       (when (and get? (= "/log" path))
         (ok (layout s "Log" [:h1 "Log"] (log-table (rseq (store/log s))))))
       (when (and get? (= "/search" path)) (ok (search-page s (get query "q"))))
       (when-let [[_ n] (and get? (re-matches #"/tx/(\d+)" path))]
         (if-let [e (entry-by-tx s (parse-long n))] (ok (tx-page s e)) (not-found s "No such transaction.")))
       (when-let [[_ t] (and get? (re-matches #"/type/([^/]+/[^/]+)" path))]
         (let [type (keyword t)]
           (if (reg/type-def type) (ok (type-page s type)) (not-found s "No such type."))))
       (when-let [[_ id a] (re-matches #"/e/([0-9a-f-]+)/do/([^/]+/[^/]+)" path)]
         (let [action (reg/action (keyword a))]
           (cond
             (not (store/exists? s id)) (not-found s "That object doesn't exist any more.")
             (not (some #(= (:id action) (:id %)) (available-actions s id)))
             (not-found s "That action isn't available here.")
             get? (ok (action-page s id action))
             post? (run-action s id action form))))
       (when-let [[_ id] (and get? (re-matches #"/e/([0-9a-f-]+)" path))]
         (if (store/exists? s id) (ok (entity-page s id)) (not-found s "That object doesn't exist any more.")))
       (when-let [[_ t] (and post? (re-matches #"/new/([^/]+/[^/]+)" path))]
         (let [type (keyword t)]
           (if (reg/type-def type) (create-entity s type form) (not-found s "No such type."))))
       (when (and post? (= "/undo" path))
         (store/undo-last! s)
         (redirect "/log"))
       (when-let [[_ n] (and post? (re-matches #"/undo/(\d+)" path))]
         (if-let [e (entry-by-tx s (parse-long n))]
           (do (store/undo! s e) (redirect "/log"))
           (not-found s "No such transaction.")))
       (not-found s "Nothing here.")))))

;; ---------------------------------------------------------------- server

(defn- parse-params [s]
  (if (str/blank? s)
    {}
    (into {} (for [pair (str/split s #"&")
                   :when (seq pair)
                   :let [[k v] (str/split pair #"=" 2)]]
               [(URLDecoder/decode k "UTF-8") (URLDecoder/decode (or v "") "UTF-8")]))))

(defn- exchange->request [^HttpExchange ex]
  (let [uri (.getRequestURI ex)
        method (.getRequestMethod ex)
        hs (.getRequestHeaders ex)]
    {:method method
     :path (.getPath uri)
     :query (parse-params (.getRawQuery uri))
     :form (if (= "POST" method) (parse-params (slurp (.getRequestBody ex) :encoding "UTF-8")) {})
     :headers {"origin" (.getFirst hs "Origin") "host" (.getFirst hs "Host")}}))

(defn- respond! [^HttpExchange ex {:keys [status headers body]}]
  (let [bytes (.getBytes (str body) StandardCharsets/UTF_8)
        hs (.getResponseHeaders ex)]
    (doseq [[k v] headers] (.set hs k v))
    (.set hs "Cache-Control" "no-store")
    (.sendResponseHeaders ex status (if (zero? (alength bytes)) -1 (alength bytes)))
    (when (pos? (alength bytes))
      (with-open [out (.getResponseBody ex)] (.write out bytes)))
    (.close ex)))

(defn- handle [s ^HttpExchange ex]
  (try
    (respond! ex (app s (exchange->request ex)))
    (catch Throwable t
      (try
        (respond! ex {:status 500 :headers {"Content-Type" "text/html; charset=utf-8"}
                      :body (h/page [:body [:h1 "Something went wrong"] [:pre (str t)]])})
        (catch Throwable _ (.close ex))))))

(defn start!
  "Serve the object browser for store s. Listens on 127.0.0.1 only by default."
  [s {:keys [port host] :or {port 8080 host "127.0.0.1"}}]
  (doto (HttpServer/create (InetSocketAddress. ^String host (int port)) 0)
    (.createContext "/" (reify HttpHandler (handle [_ ex] (handle s ex))))
    (.setExecutor nil)
    (.start)))

(defn stop! [^HttpServer server] (.stop server 0))
