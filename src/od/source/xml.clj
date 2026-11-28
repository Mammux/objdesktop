(ns od.source.xml
  "Reading XML into plain data that spec paths can walk.

  <rss version=\"2.0\">
    <channel>
      <title>Feed</title>
      <item><title>One</title><category>a</category><category>b</category></item>
      <item><title>Two</title><link href=\"https://x\" rel=\"alternate\"/></item>
    </channel>
  </rss>

  becomes

  {\"rss\" {\"@version\" \"2.0\"
           \"channel\" {\"title\" \"Feed\"
                      \"item\" [{\"title\" \"One\" \"category\" [\"a\" \"b\"]}
                               {\"title\" \"Two\" \"link\" {\"@href\" \"https://x\" \"@rel\" \"alternate\"}}]}}}

  - An element with only text becomes that text (CDATA included).
  - Attributes become \"@name\" keys; text next to attributes or child elements
    becomes \"#text\".
  - A child that occurs more than once becomes a list, so [:rss :channel :item]
    is the list of items.
  - Prefixed names are kept as written: \"dc:creator\", \"media:content\".

  The parser refuses to load anything from outside the document: no external
  entities, no external DTDs, and entity expansion is limited."
  (:require [clojure.string :as str])
  (:import [java.io ByteArrayInputStream]
           [javax.xml XMLConstants]
           [javax.xml.parsers DocumentBuilderFactory]
           [org.w3c.dom Element Node]
           [org.xml.sax ErrorHandler InputSource]))

(defn- builder []
  (let [f (DocumentBuilderFactory/newInstance)]
    (.setFeature f XMLConstants/FEATURE_SECURE_PROCESSING true)
    (doseq [[feature on?] [["http://xml.org/sax/features/external-general-entities" false]
                           ["http://xml.org/sax/features/external-parameter-entities" false]
                           ["http://apache.org/xml/features/nonvalidating/load-external-dtd" false]]]
      (try (.setFeature f feature on?) (catch Exception _ nil)))
    (.setNamespaceAware f false)
    (.setXIncludeAware f false)
    (.setExpandEntityReferences f false)
    (.setValidating f false)
    (doto (.newDocumentBuilder f)
      ;; never resolve anything outside the document
      (.setEntityResolver (reify org.xml.sax.EntityResolver
                            (resolveEntity [_ _ _] (InputSource. (ByteArrayInputStream. (byte-array 0))))))
      ;; don't print parse warnings to stderr; errors still throw
      (.setErrorHandler (reify ErrorHandler
                          (warning [_ _])
                          (error [_ e] (throw e))
                          (fatalError [_ e] (throw e)))))))

(defn- children [^Node n]
  (let [nl (.getChildNodes n)]
    (for [i (range (.getLength nl))] (.item nl i))))

(defn- element->data [^Element el]
  (let [attrs (let [as (.getAttributes el)]
                (into {} (for [i (range (.getLength as))
                               :let [a (.item as i)]
                               :when (not (str/starts-with? (.getNodeName a) "xmlns"))]
                           [(str "@" (.getNodeName a)) (.getNodeValue a)])))
        kids (filter #(= Node/ELEMENT_NODE (.getNodeType ^Node %)) (children el))
        text (str/trim (apply str (for [^Node n (children el)
                                        :when (#{Node/TEXT_NODE Node/CDATA_SECTION_NODE} (.getNodeType n))]
                                    (.getNodeValue n))))]
    (if (and (empty? kids) (empty? attrs))
      (when-not (str/blank? text) text)
      (let [grouped (reduce (fn [m ^Element k] (update m (.getNodeName k) (fnil conj []) (element->data k)))
                            {} kids)]
        (cond-> (into attrs (for [[tag vs] grouped] [tag (if (next vs) vs (first vs))]))
          (not (str/blank? text)) (assoc "#text" text))))))

(defn parse
  "Parse XML text into {root-tag data}."
  [^String text]
  (let [text (if (str/starts-with? text "﻿") (subs text 1) text)
        doc (.parse (builder) (InputSource. (java.io.StringReader. text)))
        root (.getDocumentElement doc)]
    {(.getNodeName root) (element->data root)}))
