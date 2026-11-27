(ns od.html
  "A tiny Hiccup-style renderer, so the project needs no web libraries.
  [:div {:class \"x\"} \"text\" [:b \"bold\"]] -> <div class=\"x\">text<b>bold</b></div>
  Strings are always escaped; wrap trusted markup in (raw ...)."
  (:require [clojure.string :as str]))

(defrecord Raw [s])
(defn raw [s] (->Raw s))

(def ^:private void-tags #{"area" "base" "br" "col" "embed" "hr" "img" "input" "link" "meta" "source" "track" "wbr"})

(defn esc [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")
      (str/replace "'" "&#39;")))

(defn- attrs-map? [x] (and (map? x) (not (record? x))))

(defn- render-attrs [attrs]
  (apply str (for [[k v] attrs
                   :when (and (some? v) (not (false? v)))]
               (if (true? v)
                 (str " " (name k))
                 (str " " (name k) "=\"" (esc v) "\"")))))

(defn html [x]
  (cond
    (nil? x) ""
    (instance? Raw x) (:s x)
    (string? x) (esc x)
    (vector? x) (let [[tag & more] x
                      [attrs children] (if (attrs-map? (first more))
                                         [(first more) (rest more)]
                                         [nil more])
                      tag (name tag)]
                  (str "<" tag (render-attrs attrs) ">"
                       (when-not (void-tags tag)
                         (str (apply str (map html children)) "</" tag ">"))))
    (sequential? x) (apply str (map html x))
    :else (esc x)))

(defn page [& content]
  (str "<!doctype html>" (html (vec (cons :html (cons {:lang "en"} content))))))
