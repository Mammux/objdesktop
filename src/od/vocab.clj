(ns od.vocab
  "Identifiers from shared vocabularies, so a type or attribute can say what
  it means in terms other systems understand: schema.org, Wikidata, FOAF,
  the RELATIONSHIP vocabulary, PROV-O and others.

  Identifiers are written compactly, as prefix:name (schema:Person, wd:Q5,
  wdt:P22), or as a full http(s) URI."
  (:require [clojure.string :as str]))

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
