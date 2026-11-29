(ns od.source.engine
  "Importing records from outside into objects, driven by a spec (EDN data).

  A spec says where records come from (a JSON API over HTTP, or a CSV file),
  and how each record maps onto an object of some type. Running it is two
  steps: `plan` fetches and maps without writing anything, which gives a
  preview; `apply!` commits a plan as one transaction, so an import can be
  undone in one step.

  Imported objects carry :source/origin (the Source object) and
  :source/external-id, so a later import updates them instead of making
  duplicates, and only the attributes the spec maps are ever touched."
  (:require [clojure.data.csv :as csv]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [datascript.core :as d]
            [od.registry :as reg]
            [od.http :as http]
            [od.source.xml :as xml]
            [od.store :as store])
  (:import [java.net URI]
           [java.security MessageDigest]
           [java.time Duration Instant LocalDate LocalDateTime OffsetDateTime ZoneId]
           [java.time.format DateTimeFormatter]
           [java.util Date UUID]))

(def ^:dynamic *getenv*
  "How secrets are looked up. Rebind in tests."
  (fn [name] (System/getenv name)))

(defn refuse [msg] (throw (reg/user-error msg)))

;; ---------------------------------------------------------------- spec

(defn read-spec
  "Parse spec text. Only plain EDN: no reader tags, no code."
  [text]
  (try
    (let [spec (edn/read-string {:readers {} :default (fn [tag _] (throw (ex-info (str "Unknown tag #" tag) {})))} text)]
      (when-not (map? spec) (refuse "The spec should be a map: { ... }"))
      spec)
    (catch clojure.lang.ExceptionInfo e (throw e))
    (catch Exception e
      (refuse (str "The spec isn't valid EDN: " (ex-message e))))))

(defn path? [p] (and (vector? p) (every? #(or (keyword? %) (string? %) (int? %)) p)))


(defn- check-mapping [errors where {:keys [type identity attrs]}]
  (let [td (reg/type-def type)]
    (cond-> errors
      (not td) (conj (str where ":type " (pr-str type) " is not a known type."))
      (and identity (not (path? identity)) (not (every? path? identity)))
      (conj (str where ":identity should be a path like [:id], or a list of paths."))
      (not (map? attrs)) (conj (str where ":attrs should map attributes to paths."))
      (map? attrs)
      (into (for [[a v] attrs
                  err [(when-not (reg/attr-def a) (str where (pr-str a) " is not a known attribute."))
                       (when (and td (reg/attr-def a) (not (some #{a} (:attrs td))))
                         (str where (pr-str a) " is not an attribute of " (:name td) "."))
                       (when-not (or (path? v) (and (map? v) (or (path? (:path v)) (contains? v :const) (:ref v))))
                         (str where (pr-str a) " should map to a path like [:name] or {:path [...] :as ...}."))]
                  :when err]
              err)))))

(defn- placeholders [url] (set (map (comp keyword second) (re-seq #"\{([a-zA-Z0-9_-]+)\}" (str url)))))

(defn- check-lookup [{:keys [lookup http kind] :as spec}]
  (let [{:keys [applies-to inputs link]} lookup
        input-keys (set (keys inputs))]
    (cond-> []
      (not (#{:http-json :http-xml} kind)) (conj "A :lookup source must be :kind :http-json or :http-xml.")
      (not (and (coll? applies-to) (seq applies-to))) (conj ":lookup :applies-to should list the types that get the action.")
      (coll? applies-to) (into (for [t applies-to :when (not (reg/type-def t))]
                                 (str ":lookup :applies-to " (pr-str t) " is not a known type.")))
      (not (and (map? inputs) (seq inputs))) (conj ":lookup :inputs should name at least one input.")
      (not (or (keyword? link) (map? link))) (conj ":lookup :link should name the reference attribute to set.")
      (not (get-in spec [:map :identity])) (conj "A lookup needs :map :identity, so results can be told apart.")
      true (into (for [url (cons (:url http) (vals (:url-by http)))
                       p (placeholders url)
                       :when (not (input-keys p))]
                   (str "The URL uses {" (name p) "}, which is not one of the :inputs."))))))

(defn spec-hosts
  "Hosts a spec's URLs point at."
  [{:keys [http]}]
  (set (keep #(try (.getHost (URI. (str/replace (str %) #"\{[^}]*\}" "x"))) (catch Exception _ nil))
             (cons (:url http) (vals (:url-by http))))))

(def met-attribution
  {:text "Data from MET Norway"
   :provider "MET Norway"
   :url "https://www.met.no/en"
   :license "CC BY 4.0"
   :license-url "https://creativecommons.org/licenses/by/4.0/"})

(defn- check-attribution [{:keys [attribution] :as spec}]
  (cond-> []
    (and (some? attribution) (not (and (map? attribution) (string? (:text attribution)))))
    (conj ":attribution should be a map with at least :text, like {:text \"Data from X\" :license \"CC BY 4.0\" :license-url \"...\"}.")
    (and (some http/met-host? (spec-hosts spec)) (not (map? attribution)))
    (conj (str "MET Norway's terms require crediting their data (CC BY 4.0). Add "
               (pr-str (dissoc met-attribution :provider)) " as :attribution."))))

(defn check-spec
  "A list of problems with a spec, empty when it's fine."
  [{:keys [kind http csv map] :as spec}]
  (let [errors (cond-> []
                 (not (#{:http-json :http-xml :csv :xml} kind)) (conj ":kind should be :http-json, :http-xml, :csv or :xml.")
                 (and (#{:http-xml :xml} kind) (not (vector? (:items spec))))
                 (conj ":items should be the path to the repeated element, like [:rss :channel :item].")
                 (not (map? map)) (conj ":map is missing.")
                 (and (#{:http-json :http-xml} kind) (not (string? (:url http)))) (conj ":http :url is missing.")
                 (and (#{:http-json :http-xml} kind) (empty? (:allow-hosts http)))
                 (conj ":http :allow-hosts should list the hosts this source may contact.")
                 (and (= kind :csv) (some? (:separator csv)) (not= 1 (count (str (:separator csv)))))
                 (conj ":csv :separator should be one character, like \";\"."))]
    (cond-> errors
      (:lookup spec) (into (check-lookup spec))
      true (into (check-attribution spec))
      (map? map) (check-mapping ":map " map)
      (map? map) (into (for [[a v] (:attrs map)
                             :when (and (map? v) (:ref v))
                             err (check-mapping [] (str ":map " a " ") (assoc v :type (:ref v)))]
                         err)))))

;; ---------------------------------------------------------------- fetching

(defn- allowed-url! [url allow-hosts]
  (let [uri (try (URI. url) (catch Exception _ (refuse (str "Not a valid address: " url))))
        host (.getHost uri)
        local? (#{"localhost" "127.0.0.1"} host)]
    (when-not (contains? (set allow-hosts) host)
      (refuse (str "The source may not contact " host ". Add it to :allow-hosts if that's intended.")))
    (when-not (or (= "https" (.getScheme uri)) (and local? (= "http" (.getScheme uri))))
      (refuse (str "Only https addresses are allowed (http only for localhost): " url)))
    uri))

(defn- auth-headers [{:keys [type env name]}]
  (case (or type :none)
    :none {}
    (:bearer :header)
    (let [secret (*getenv* env)]
      (when (str/blank? secret)
        (refuse (str "The secret isn't set. Set the environment variable " env " before starting the desktop.")))
      (if (= type :bearer) {"Authorization" (str "Bearer " secret)} {name secret}))
    (refuse (str "Unknown auth type " type))))

(defn http-send
  "One HTTP request to a URI that has already been checked, through od.http
  (User-Agent, gzip, pacing, caching). Redirects stay on the same host."
  ([^URI uri headers] (http-send uri "GET" headers nil))
  ([^URI uri method headers body] (http-send uri method headers body {}))
  ([^URI uri method headers body opts]
   (http/request (str uri)
                 (fn [u] (let [v (URI. u)]
                           (if (= (.getHost v) (.getHost uri)) (allowed-url! u #{(.getHost uri)})
                               (refuse (str "A redirect tried to leave " (.getHost uri) ": " u)))))
                 (merge opts {:method method :headers headers :body body}))))

(defn checked-uri
  "The URI for url if it may be contacted: its host in allow-hosts, https
  (plain http only to localhost)."
  [url allow-hosts]
  (allowed-url! url allow-hosts))

(defn- next-link [link-header]
  (when link-header
    (some (fn [part]
            (when (re-find #"rel=\"?next\"?" part)
              (second (re-find #"<([^>]+)>" part))))
          (str/split link-header #","))))

(defn- get-path
  "Follow a path into JSON data or a CSV row. Keys may be keywords or strings,
  numbers index lists, and :* applies the rest of the path to every item of a
  list: [:tags :* :name] gives the name of each tag."
  [x path]
  (loop [x x [k & more :as path] path]
    (cond
      (empty? path) x
      (nil? x) nil
      (#{:* "*"} k) (let [xs (if (sequential? x) x [x])]
                      (vec (remove nil? (map #(get-path % more) xs))))
      (int? k) (recur (when (sequential? x) (nth x k nil)) more)
      :else (recur (get x (if (keyword? k) (name k) k)) more))))

(defn fill-template
  "Replace {name} in a URL with URL-encoded input values."
  [url inputs]
  (str/replace url #"\{([a-zA-Z0-9_-]+)\}"
               (fn [[_ k]]
                 (let [v (get inputs (keyword k))]
                   (when (str/blank? (str v)) (refuse (str "Please fill in " k ".")))
                   (str/replace (java.net.URLEncoder/encode (str/trim (str v)) "UTF-8") "+" "%20")))))

(def ^:private xml-accept
  "application/xml, text/xml, application/rss+xml, application/atom+xml;q=0.9, */*;q=0.5")

(defn- xml-kind? [spec] (#{:http-xml :xml} (:kind spec)))

(defn parse-xml [text]
  (try (xml/parse text)
       (catch Exception e (refuse (str "The XML can't be read: " (ex-message e))))))

(defn- as-list
  "The records at the :items path. XML gives a single element where there is
  only one, so a map counts as a list of one."
  [batch xml? lookup? items]
  (cond (sequential? batch) batch
        (and (map? batch) (or xml? lookup?)) [batch]
        (and (string? batch) xml?) [batch]
        (and (nil? batch) (or xml? lookup?)) []
        :else (refuse (str ":items " (pr-str items) " doesn't point at a list in the response."))))

(defn fetch-json
  "Records from a JSON or XML API (by the spec's :kind), following
  pagination. Returns {:items [...] :pages n}.
  opts: :url and :items override the spec's; :lookup? treats 404 and a missing
  list as no results instead of an error."
  ([spec] (fetch-json spec {}))
  ([{:keys [http paginate] :as spec} {:keys [lookup?] :as opts}]
   (let [{:keys [allow-hosts headers auth]} http
         xml? (xml-kind? spec)
         url (or (:url opts) (:url http))
         items (or (:items opts) (:items spec) [])
         headers (merge {"Accept" (if xml? xml-accept "application/json")} headers (auth-headers auth))
         max-pages (or (:max-pages paginate) (if lookup? 1 20))]
     (loop [url url pages 0 acc [] warnings []]
       (let [{:keys [status body] :as resp} (http/request url #(allowed-url! % allow-hosts) {:headers headers})
             uri (URI. (:url resp))
             warnings (into warnings (:warnings resp))]
         (if (and lookup? (= 404 status))
           {:items acc :pages (inc pages) :warnings warnings}
           (do
             (when (= 403 status)
               (refuse (str (.getHost uri) " refused the request (403). Some services, like api.met.no, refuse "
                            "requests that don't identify the application, or that break their terms.")))
             (when-not (<= 200 status 299)
               (refuse (str "The server answered " status " for " url)))
             (let [data (if xml?
                          (parse-xml body)
                          (try (json/read-str body) (catch Exception e (refuse (str "The response isn't JSON: " (ex-message e))))))
                   batch (as-list (get-path data items) xml? lookup? items)
                   acc (into acc batch)
                   pages (inc pages)
                   next-url (case (:type paginate)
                              :link-header (next-link (get-in resp [:headers "link"]))
                              :next-field (get-path data (:path paginate))
                              nil)]
               (if (and next-url (< pages max-pages) (seq batch))
                 (recur (str (.resolve uri ^String next-url)) pages acc warnings)
                 {:items acc :pages pages :warnings warnings})))))))))

(defn fetch-lookup
  "Records for a lookup with these inputs. :url-by and :items-by pick a URL
  (and list path) by the first input that has a value; otherwise :url."
  [{:keys [http items-by] :as spec} inputs]
  (let [k (first (for [k (keys (:url-by http)) :when (not (str/blank? (str (get inputs k))))] k))
        url (if k (get-in http [:url-by k]) (:url http))]
    (fetch-json spec {:url (fill-template url inputs)
                      :items (if (and k (contains? items-by k)) (get items-by k) (:items spec))
                      :lookup? true})))

(defn read-csv
  "Records from a CSV file: one map per row, keyed by the header row."
  [{:keys [csv]} file]
  (let [f (io/file (str/trim (or file "")))]
    (when-not (.isFile f) (refuse (str "No such file: " file)))
    (let [text (slurp f :encoding (or (:encoding csv) "UTF-8"))
          text (if (str/starts-with? text "﻿") (subs text 1) text)
          rows (csv/read-csv text :separator (first (or (:separator csv) ",")))
          [header & rows] (remove #(every? str/blank? %) rows)
          header (map str/trim header)]
      {:items (mapv #(zipmap header (map str/trim %)) rows) :pages 1})))

(def max-xml-file-bytes (* 100 1024 1024))

(defn read-xml-file
  "Records from a local XML file, at the spec's :items path."
  [{:keys [xml items]} file]
  (let [f (io/file (str/trim (or file "")))]
    (when-not (.isFile f) (refuse (str "No such file: " file)))
    (when (> (.length f) max-xml-file-bytes)
      (refuse (str "The file is larger than " (quot max-xml-file-bytes (* 1024 1024)) " MB, which XML sources don't read yet.")))
    (let [data (parse-xml (slurp f :encoding (or (:encoding xml) "UTF-8")))]
      {:items (vec (as-list (get-path data (or items [])) true false items)) :pages 1})))

(defn file-kind? [spec] (#{:csv :xml} (:kind spec)))

(defn spec-file
  "The file a file source reads: the one given at run time, or the spec's."
  [spec file]
  (or (not-empty (str/trim (str file)))
      (get-in spec [(:kind spec) :file])))

(defn fetch
  "Records for a spec. CSV and XML file sources take a file path."
  [spec file]
  (case (:kind spec)
    (:http-json :http-xml) (fetch-json spec)
    :csv (read-csv spec (spec-file spec file))
    :xml (read-xml-file spec (spec-file spec file))))

;; ---------------------------------------------------------------- mapping

(defn strip-html [s]
  (-> s
      (str/replace #"(?i)<br\s*/?>|</p>\s*<p>" "\n")
      (str/replace #"<[^>]*>" "")
      (str/replace "&amp;" "&") (str/replace "&lt;" "<") (str/replace "&gt;" ">")
      (str/replace "&quot;" "\"") (str/replace "&#39;" "'") (str/replace "&nbsp;" " ")
      str/trim))

(defn- parse-inst [s]
  (let [s (str/trim (str s))]
    (or (some (fn [f] (try (f s) (catch Exception _ nil)))
              [#(Date/from (Instant/parse %))
               #(Date/from (.toInstant (OffsetDateTime/parse %)))
               #(Date/from (.toInstant (.atZone (LocalDateTime/parse %) (ZoneId/systemDefault))))
               #(Date/from (.toInstant (.atStartOfDay (LocalDate/parse %) (ZoneId/systemDefault))))
               ;; RSS: Fri, 27 Nov 2026 10:00:00 GMT (also +0100 offsets)
               #(Date/from (.toInstant (java.time.ZonedDateTime/parse % DateTimeFormatter/RFC_1123_DATE_TIME)))])
        (throw (ex-info (str "not a date: " s) {})))))

(defn- parse-date [s fmt]
  (Date/from (.toInstant (.atStartOfDay (LocalDate/parse (str/trim (str s)) (DateTimeFormatter/ofPattern fmt))
                                        (ZoneId/systemDefault)))))

(defn- parse-number [x decimal]
  (if (number? x)
    x
    (let [s (-> (str x) (str/replace #"[\s ']" ""))
          s (if (= "," decimal) (-> s (str/replace "." "") (str/replace "," ".")) (str/replace s "," ""))]
      (try (bigdec s) (catch Exception _ (throw (ex-info (str "not a number: " x) {})))))))

(defn- convert [x {:keys [as format decimal strip-html?]}]
  (cond
    (nil? x) nil
    (and (string? x) (str/blank? x)) nil
    :else
    (case as
      :inst (parse-inst x)
      :date (parse-date x (or format "yyyy-MM-dd"))
      :number (parse-number x decimal)
      :html (strip-html (str x))
      :string (str x)
      (cond-> x (and strip-html? (string? x)) strip-html))))

(defn- digest [x]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (apply str (map #(format "%02x" %) (take 12 (.digest md (.getBytes (pr-str x) "UTF-8")))))))

(defn identity-value
  "The identity of a record, as a string, or nil."
  [item identity]
  (when identity
    (let [paths (if (path? identity) [identity] identity)
          vs (map #(get-path item %) paths)]
      (when-not (some nil? vs) (str/join "|" vs)))))

(defn- external-id [source-id type identity item mapped]
  (let [key (if identity
              (let [paths (if (path? identity) [identity] identity)
                    vs (map #(get-path item %) paths)]
                (when (some nil? vs)
                  (throw (ex-info (str "missing identity " (pr-str identity)) {})))
                (str/join "|" vs))
              (str "#" (digest mapped)))]
    (str source-id "/" (subs (str type) 1) "/" key)))

(declare map-object)

(defn- map-value
  "One mapped attribute value: a list of values (refs as {:ext ...})."
  [ctx attr spec-v item]
  (let [{:keys [path ref const] :as opts} (if (vector? spec-v) {:path spec-v} spec-v)]
    (cond
      (contains? opts :const) [const]
      ref (when-let [ext (map-object ctx (assoc opts :type ref) item)] [{:ext ext}])
      :else (let [x (get-path item path)
                  xs (if (sequential? x) x [x])]
              (vec (keep #(convert % opts) xs))))))

(defn- map-object
  "Map item onto an object of (:type m); records it in the plan atom and
  returns its external id, or nil if it couldn't be mapped."
  [{:keys [source-id objects errors index] :as ctx} {:keys [type identity attrs]} item]
  (try
    (let [values (into {}
                       (for [[a spec-v] attrs
                             :let [vs (try (map-value ctx a spec-v item)
                                           (catch clojure.lang.ExceptionInfo e
                                             (swap! errors conj {:item index :attr a :message (ex-message e)})
                                             nil))]
                             :when (seq vs)]
                         [a (if (reg/many? a) (vec (distinct vs)) [(first vs)])]))
          ext (external-id source-id type identity item values)]
      (swap! objects (fn [m]
                       (if (contains? m ext)
                         (update-in m [ext :attrs] merge values)
                         (assoc m ext {:ext ext :type type :attrs values :order (count m)}))))
      ext)
    (catch clojure.lang.ExceptionInfo e
      (swap! errors conj {:item index :message (ex-message e)})
      nil)))

;; ---------------------------------------------------------------- plan and apply

(defn existing-id [s ext]
  (when-let [e (first (map :e (d/datoms (store/db s) :avet :source/external-id ext)))]
    (:entity/id (d/entity (store/db s) e))))

(defn- current-values [s id attr]
  (set (map #(if (instance? od.store.Ref %) {:id (:id %)} %) (store/values s id attr))))

(defn- wanted-values
  "New values with refs resolved to {:id ...} where the target already exists."
  [s objects vs]
  (set (for [v vs]
         (if-let [ext (:ext v)]
           (if-let [id (existing-id s ext)] {:id id} {:new ext})
           v))))

(declare plan-items)

(defn plan
  "Fetch and map without writing. Returns
  {:objects [{:ext :type :attrs :id :status :changes}] :errors [...] :pages n :count n}."
  ([s source-id spec] (plan s source-id spec nil))
  ([s source-id spec file]
   (let [problems (check-spec spec)]
     (when (seq problems) (refuse (str "The spec has problems: " (str/join " " problems)))))
   (let [{:keys [items pages warnings]} (fetch spec file)]
     (assoc (plan-items s source-id spec items pages) :warnings (vec warnings)))))

(defn plan-items
  "Map already fetched records to a plan, without writing."
  [s source-id spec items pages]
   (let [objects (atom {})
         errors (atom [])]
     (doseq [[i item] (map-indexed vector items)]
       (map-object {:source-id source-id :objects objects :errors errors :index i} (:map spec) item))
     (let [objs (for [o (sort-by :order (vals @objects))
                      :let [id (existing-id s (:ext o))
                            changes (into {}
                                          (for [[a vs] (:attrs o)
                                                :let [new (wanted-values s @objects vs)
                                                      old (if id (current-values s id a) #{})]
                                                :when (not= new old)]
                                            [a {:old old :new new}]))]]
                  (assoc o :id id :changes changes
                         :status (cond (nil? id) :new (seq changes) :changed :else :unchanged)))]
       {:objects (vec objs)
        :errors @errors
        :pages pages
        :count (count items)})))

(defn summary [{:keys [objects errors count warnings]}]
  (let [n (frequencies (map :status objects))]
    (str count " records: " (get n :new 0) " new, " (get n :changed 0) " changed, "
         (get n :unchanged 0) " unchanged"
         (when (seq errors) (str ", " (clojure.core/count errors) " problems"))
         (when (seq warnings) (str ", " (clojure.core/count warnings) " warning" (when (next warnings) "s"))))))

(defn apply!
  "Commit a plan as one transaction, and record the run on the source.
  opts: :description, and :extra, a function given ref-of (external id ->
  reference usable in this transaction) that returns more tx ops."
  ([s source-id the-plan] (apply! s source-id the-plan {}))
  ([s source-id the-plan {:keys [description extra]}]
  (let [tempid #(str "new:" %)
        ref-of (fn [v]
                 (if-let [ext (:ext v)]
                   (if-let [id (existing-id s ext)] (store/ref id) (tempid ext))
                   v))
        src (store/ref source-id)
        tx (concat
            (for [{:keys [ext type attrs status]} (:objects the-plan)
                  :when (= :new status)
                  op (concat [[:db/add (tempid ext) :entity/id (str (UUID/randomUUID))]
                              [:db/add (tempid ext) :entity/type type]
                              [:db/add (tempid ext) :source/origin src]
                              [:db/add (tempid ext) :source/external-id ext]]
                             (for [[a vs] attrs v vs] [:db/add (tempid ext) a (ref-of v)]))]
              op)
            (for [{:keys [id status changes]} (:objects the-plan)
                  :when (= :changed status)
                  [a {:keys [old new]}] changes
                  op (concat (for [v old :when (not (contains? new v))]
                               [:db/retract (store/ref id) a (if (:id v) (store/ref (:id v)) v)])
                             (for [v new :when (not (contains? old v))]
                               [:db/add (store/ref id) a (cond (:id v) (store/ref (:id v))
                                                               (:new v) (tempid (:new v))
                                                               :else v)]))]
              op)
            [[:db/add src :source/last-run (Date.)]
             [:db/add src :source/last-result (summary the-plan)]]
            (when extra (extra #(ref-of {:ext %}))))]
    (store/transact! s (or description (str "Import " (store/label s source-id) ": " (summary the-plan))) (vec tx)))))

(defn imported-ids [s source-id]
  (when-let [e (store/eid s source-id)]
    (let [db (store/db s)]
      (mapv #(:entity/id (d/entity db (:e %)))
            (d/datoms db :avet :source/origin e)))))
