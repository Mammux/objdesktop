(ns od.vocab
  "Identifiers from shared vocabularies, so a type or attribute can say what
  it means in terms other systems understand: schema.org, Wikidata, FOAF,
  the RELATIONSHIP vocabulary, PROV-O and others.

  Identifiers are written compactly, as prefix:name (schema:Person, wd:Q5,
  wdt:P22), or as a full http(s) URI."
  (:require [clojure.edn]
            [clojure.java.io]
            [clojure.string :as str]))

(def prefixes
  (array-map
   "schema" "https://schema.org/"
   "wd"     "http://www.wikidata.org/entity/"
   "wdt"    "http://www.wikidata.org/prop/direct/"
   "foaf"   "http://xmlns.com/foaf/0.1/"
   "rel"    "http://purl.org/vocab/relationship/"
   "prov"   "http://www.w3.org/ns/prov#"
   "org"    "http://www.w3.org/ns/org#"
   "vcard"  "http://www.w3.org/2006/vcard/ns#"
   "dcterms" "http://purl.org/dc/terms/"
   "gx"     "http://gedcomx.org/"))

(defn expand
  "The full URI for an identifier."
  [id]
  (let [[_ p local] (re-matches #"([a-z][a-z0-9]*):(.+)" (str id))]
    (if (and p (contains? prefixes p) (not (str/starts-with? local "//")))
      (str (get prefixes p) local)
      (str id))))

(defn problem
  "Why id isn't a usable identifier, or nil."
  [id]
  (let [id (str/trim (str id))]
    (cond
      (str/blank? id) "An identifier can't be empty."
      (re-matches #"https?://[^\s<>\"]+" id) nil
      (re-matches #"([a-z][a-z0-9]*):[A-Za-z0-9_.\-/#%]+" id)
      (let [p (first (str/split id #":"))]
        (when-not (contains? prefixes p)
          (str "Unknown prefix “" p ":”. Known prefixes: "
               (str/join ", " (map #(str % ":") (keys prefixes))) ", or use a full https:// address.")))
      :else (str "“" id "” isn't an identifier. Write it as prefix:name, like schema:Person or wd:Q5, or as a full address."))))

(defn parse-list
  "Identifiers from user input separated by spaces, commas or new lines.
  Throws a list of problems as ex-info data when any is invalid."
  [text]
  (vec (distinct (remove str/blank? (map str/trim (str/split (str text) #"[\s,]+"))))))

(defn prompt-text
  "The prefixes, for a prompt or documentation."
  []
  (str/join "\n" (for [[p uri] prefixes] (str "  " p ": " uri))))

;; ---------------------------------------------------------------- names from Wikidata
;;
;; wd: and wdt: identifiers get their name and description from Wikidata, for
;; hover text and short labels. Names are kept in a file (next to the store),
;; so pages never wait for Wikidata: a page shows what is known, and asks for
;; the rest in the background. Requests go through od.http (identifying
;; User-Agent, pacing), as Wikidata's User-Agent policy asks.

(def ^:dynamic *wikidata-api*
  "The Wikidata API endpoint, or nil to never ask Wikidata (as in tests:
  -Dod.offline=true)."
  (when-not (= "true" (System/getProperty "od.offline")) "https://www.wikidata.org/w/api.php"))

(def ^:dynamic *labels-file*
  "Where known names are kept. main sets it next to the store file."
  (clojure.java.io/file (or (System/getProperty "od.data-dir")
                            (str (clojure.java.io/file (System/getProperty "user.home") ".object-desktop")))
                        "vocab-labels.edn"))

(def refresh-after-ms (* 30 24 3600 1000))
(def retry-failed-after-ms (* 10 60 1000))
(def languages ["en" "nb" "nn" "mul"])

(defonce ^:private labels (atom nil))
(defonce ^:private in-flight (atom #{}))

(defn wikidata-id
  "Q476773 for wd:Q476773, P22 for wdt:P22 (or the full Wikidata addresses)."
  [id]
  (let [id (str/trim (str id))]
    (or (second (re-matches #"(?:wd|wdt):([QP]\d+)" id))
        (second (re-matches #"https?://(?:www\.)?wikidata\.org/(?:entity|prop/direct|wiki(?:/Property:)?)/?([QP]\d+)" id)))))

(defn- load-labels []
  (or @labels
      (reset! labels (or (try (let [f (clojure.java.io/file *labels-file*)]
                                (when (.isFile f) (clojure.edn/read-string (slurp f :encoding "UTF-8"))))
                              (catch Exception _ nil))
                         {}))))

(defn- save-labels! []
  (try
    (let [f (clojure.java.io/file *labels-file*) tmp (clojure.java.io/file (str f ".tmp"))]
      (clojure.java.io/make-parents f)
      (spit tmp (pr-str @labels) :encoding "UTF-8")
      (.renameTo tmp f))
    (catch Exception _ nil)))

(defn reset-labels!
  "Forget names held in memory (for tests)."
  []
  (reset! labels nil)
  (reset! in-flight #{}))

(defn- pick [m]
  (some #(get-in m [% "value"]) languages))

(defn fetch-labels!
  "Ask Wikidata for the names of these Q/P ids, in one request per 50.
  Records what it learns and returns {qid {:label :description :missing?}}.
  Throws if Wikidata can't be reached."
  [qids]
  (load-labels)
  (when-not *wikidata-api* (throw (ex-info "Not asking Wikidata (offline)." {})))
  (let [request (requiring-resolve 'od.http/request)
        host (.getHost (java.net.URI. *wikidata-api*))
        check (fn [u] (let [uri (java.net.URI. u)]
                        (if (= host (.getHost uri)) uri
                            (throw (ex-info (str "Unexpected host " (.getHost uri)) {})))))
        found (into {}
                    (for [batch (partition-all 50 (distinct qids))
                          :let [url (str *wikidata-api* "?action=wbgetentities&format=json&props=labels%7Cdescriptions"
                                         "&languages=" (str/join "%7C" languages)
                                         "&ids=" (str/join "%7C" batch))
                                {:keys [status body]} (request url check {})
                                _ (when-not (= 200 status) (throw (ex-info (str "Wikidata answered " status) {})))
                                entities (get ((requiring-resolve 'clojure.data.json/read-str) body) "entities")]
                          [qid e] entities]
                      [qid (if (contains? e "missing")
                             {:missing? true}
                             {:label (pick (get e "labels")) :description (pick (get e "descriptions"))})]))
        now (System/currentTimeMillis)]
    (swap! labels merge (into {} (for [[k v] found] [k (assoc v :fetched now)])))
    (save-labels!)
    found))

(defn- known [qid]
  (get (load-labels) qid))

(defn- stale? [{:keys [fetched failed]}]
  (let [now (System/currentTimeMillis)]
    (cond failed (> (- now failed) retry-failed-after-ms)
          fetched (> (- now fetched) refresh-after-ms)
          :else true)))

(defn- fetch-in-background! [qid]
  (when (and *wikidata-api* (not (contains? @in-flight qid)))
    (swap! in-flight conj qid)
    (future
      (try (fetch-labels! [qid])
           (catch Exception _
             (swap! labels assoc qid (assoc (or (get @labels qid) {}) :failed (System/currentTimeMillis))))
           (finally (swap! in-flight disj qid))))))

(defn info
  "What is known about an identifier: {:label :description :source}, from
  Wikidata (fetched in the background when not yet known) or from the
  vocabulary's own naming."
  [id]
  (let [id (str/trim (str id))]
    (if-let [qid (wikidata-id id)]
      (let [k (known qid)]
        (when (or (nil? k) (stale? k)) (fetch-in-background! qid))
        (merge {:source (str "Wikidata " qid)} (select-keys k [:label :description :missing?])))
      (let [[_ p local] (re-matches #"([a-z][a-z0-9]*):(.+)" id)]
        (when (and p (contains? prefixes p))
          {:label local
           :source (case p
                     "schema" "schema.org" "foaf" "FOAF" "rel" "RELATIONSHIP vocabulary" "prov" "PROV-O"
                     "org" "W3C Organization Ontology" "vcard" "vCard" "dcterms" "Dublin Core" "gx" "GEDCOM X"
                     p)})))))

(defn describe
  "Hover text for an identifier."
  [id]
  (let [{:keys [label description source missing?]} (info id)]
    (cond
      missing? (str id ": not found on " source)
      label (str label (when description (str " — " description)) " (" source ")")
      source (str id " (" source ", name not fetched yet)")
      :else (expand id))))

(defn check-exist
  "Problems for Wikidata identifiers that Wikidata says don't exist. If
  Wikidata can't be reached, nothing is reported: the identifiers are kept."
  [ids]
  (let [qids (keep wikidata-id ids)]
    (if (empty? qids)
      []
      (try
        (let [found (fetch-labels! qids)]
          (vec (for [id ids
                     :let [qid (wikidata-id id)]
                     :when (and qid (:missing? (get found qid)))]
                 (str id " doesn't exist on Wikidata."))))
        (catch Exception _ [])))))
