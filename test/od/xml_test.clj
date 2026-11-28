(ns od.xml-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [od.draft :as draft]
            [od.examples :as examples]
            [od.registry :as reg]
            [od.source.engine :as engine]
            [od.source.xml :as xml]
            [od.store :as store])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.net InetSocketAddress]))

;; ---------------------------------------------------------------- parsing

(deftest xml-as-data
  (testing "the documented RSS example"
    (is (= {"rss" {"@version" "2.0"
                   "channel" {"title" "Feed"
                              "item" [{"title" "One" "category" ["a" "b"]}
                                      {"title" "Two" "link" {"@href" "https://x" "@rel" "alternate"}}]}}}
           (xml/parse "<rss version=\"2.0\">
                         <channel>
                           <title>Feed</title>
                           <item><title>One</title><category>a</category><category>b</category></item>
                           <item><title>Two</title><link href=\"https://x\" rel=\"alternate\"/></item>
                         </channel>
                       </rss>"))))
  (testing "Atom: namespace declarations dropped, text next to attributes, one entry"
    (is (= {"feed" {"title" "My feed"
                    "entry" {"title" {"@type" "html" "#text" "Hello <b>there</b>"}
                             "link" [{"@rel" "alternate" "@href" "https://a.example/1"}
                                     {"@rel" "enclosure" "@href" "https://a.example/1.mp3"}]}}}
           (xml/parse "<?xml version=\"1.0\" encoding=\"utf-8\"?>
                       <feed xmlns=\"http://www.w3.org/2005/Atom\">
                         <title>My feed</title>
                         <entry>
                           <title type=\"html\">Hello &lt;b&gt;there&lt;/b&gt;</title>
                           <link rel=\"alternate\" href=\"https://a.example/1\"/>
                           <link rel=\"enclosure\" href=\"https://a.example/1.mp3\"/>
                         </entry>
                       </feed>"))))
  (testing "prefixes kept, CDATA read, empty elements are nil, byte order mark ignored"
    (is (= {"item" {"dc:creator" "Kari" "description" "<p>Hi & bye</p>" "empty" nil}}
           (xml/parse "﻿<item xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:creator>Kari</dc:creator><description><![CDATA[<p>Hi & bye</p>]]></description><empty/></item>")))))

(defn- serve [handler]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        hits (atom [])]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ ex]
                        (let [path (.getPath (.getRequestURI ex))
                              _ (swap! hits conj path)
                              [status ctype body] (handler path)
                              bytes (.getBytes ^String body "UTF-8")]
                          (.set (.getResponseHeaders ex) "Content-Type" ctype)
                          (.sendResponseHeaders ex status (alength bytes))
                          (with-open [o (.getResponseBody ex)] (.write o bytes))))))
    (.start server)
    {:server server :port (.getPort (.getAddress server)) :hits hits}))

(deftest nothing-outside-the-document-is-read
  (let [secret (io/file (System/getProperty "java.io.tmpdir") (str "od-secret-" (random-uuid) ".txt"))
        _ (spit secret "TOP-SECRET")
        {:keys [server port hits]} (serve (fn [_] [200 "application/xml-dtd" "<!ENTITY y \"FROM-THE-NETWORK\">"]))]
    (try
      (testing "an external entity pointing at a local file is not read"
        (let [doc (str "<!DOCTYPE r [<!ENTITY x SYSTEM \"" (.toURI secret) "\">]><r>&x;</r>")
              result (try (pr-str (xml/parse doc)) (catch Exception e (ex-message e)))]
          (is (not (str/includes? (str result) "TOP-SECRET")))))
      (testing "external DTDs and parameter entities are not fetched"
        (try (xml/parse (str "<!DOCTYPE r SYSTEM \"http://127.0.0.1:" port "/evil.dtd\"><r>x</r>")) (catch Exception _))
        (try (xml/parse (str "<!DOCTYPE r [<!ENTITY % p SYSTEM \"http://127.0.0.1:" port "/p.dtd\"> %p;]><r>&y;</r>"))
             (catch Exception _))
        (is (empty? @hits)))
      (testing "entity expansion bombs are stopped"
        (let [bomb (str "<!DOCTYPE r [<!ENTITY a \"aaaaaaaaaa\">"
                        (apply str (for [i (range 1 10)]
                                     (str "<!ENTITY " (char (+ 97 i)) " \""
                                          (apply str (repeat 10 (str "&" (char (+ 96 i)) ";"))) "\">")))
                        "]><r>&j;</r>")
              result (try (count (pr-str (xml/parse bomb))) (catch Exception _ :refused))]
          (is (or (= :refused result) (< result 1000000)))))
      (testing "broken XML is explained"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"The XML can't be read" (engine/parse-xml "<r><unclosed></r>"))))
      (finally (.stop server 0) (io/delete-file secret true)))))

;; ---------------------------------------------------------------- importing

(def rss
  "<?xml version=\"1.0\"?>
<rss version=\"2.0\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\">
  <channel>
    <title>Retro computing</title>
    <item>
      <title>Restoring a Tandberg terminal</title>
      <link>https://blog.example/tandberg</link>
      <guid isPermaLink=\"false\">post-1</guid>
      <pubDate>Fri, 27 Nov 2026 10:00:00 GMT</pubDate>
      <dc:creator>Ola Hansen</dc:creator>
      <category>keyboards</category>
      <category>retro</category>
      <description><![CDATA[<p>The key matrix is <b>8 by 16</b>.</p>]]></description>
    </item>
    <item>
      <title>Scanning a matrix with QMK</title>
      <link>https://blog.example/qmk</link>
      <guid isPermaLink=\"false\">post-2</guid>
      <pubDate>Thu, 26 Nov 2026 08:30:00 +0100</pubDate>
      <dc:creator>Kari Nordmann</dc:creator>
      <category>firmware</category>
      <description>Plain text.</description>
    </item>
  </channel>
</rss>")

(defn- article-type! [s]
  (let [t (store/create! s :meta/Type {:type/name "Article"})]
    (doseq [a [{:name "title" :kind "string" :cardinality "one" :label "yes"}
               {:name "url" :kind "url" :cardinality "one"}
               {:name "published" :kind "inst" :cardinality "one"}
               {:name "author" :kind "string" :cardinality "one"}
               {:name "tag" :kind "string" :cardinality "many"}
               {:name "summary" :kind "text" :cardinality "one"}]]
      ((:run (reg/action :meta/add-attribute)) s t a))))

(def article-map
  ":map {:type :article/Article
        :identity [:guid \"#text\"]
        :attrs {:article/title [:title]
                :article/url [:link]
                :article/published {:path [:pubDate] :as :inst}
                :article/author [\"dc:creator\"]
                :article/tag [:category :*]
                :article/summary {:path [:description] :as :html}}}")

(defn- by-title [s title]
  (first (filter #(= title (store/label s %)) (store/ids-of-type s :article/Article))))

(deftest rss-over-http
  (let [{:keys [server port]} (serve (fn [path] (if (= "/feed.xml" path) [200 "application/rss+xml" rss] [404 "text/plain" "no"])))
        s (examples/load-sample! (store/create))
        _ (article-type! s)
        src (store/create! s :meta/Source
                           {:source/name "Retro blog"
                            :source/spec (str "{:kind :http-xml
                                                :http {:url \"http://127.0.0.1:" port "/feed.xml\"
                                                       :allow-hosts #{\"127.0.0.1\"}}
                                                :items [:rss :channel :item]
                                                " article-map "}")})]
    (try
      (is (= [] (engine/check-spec (engine/read-spec (store/value s src :source/spec)))))
      ((:run (reg/action :source/import)) s src {})
      (let [a (by-title s "Restoring a Tandberg terminal")
            b (by-title s "Scanning a matrix with QMK")]
        (is (= 2 (count (store/ids-of-type s :article/Article))))
        (is (= "https://blog.example/tandberg" (store/value s a :article/url)))
        (is (= "Ola Hansen" (store/value s a :article/author)) "prefixed element")
        (is (= #{"keyboards" "retro"} (set (store/values s a :article/tag))) "repeated element")
        (is (= ["firmware"] (store/values s b :article/tag)) ":* over a single element")
        (is (= "The key matrix is 8 by 16." (store/value s a :article/summary)) "CDATA with markup stripped")
        (is (= #inst "2026-11-27T10:00:00Z" (store/value s a :article/published)) "RFC 1123 date")
        (is (= #inst "2026-11-26T07:30:00Z" (store/value s b :article/published)) "with an offset")
        (is (str/ends-with? (store/value s a :source/external-id) "/post-1") "identity from guid text next to an attribute"))
      (testing "re-importing changes nothing"
        (let [p (engine/plan s src (engine/read-spec (store/value s src :source/spec)))]
          (is (every? #(= :unchanged (:status %)) (:objects p)))))
      (finally (.stop server 0)))))

(deftest xml-file
  (let [file (io/file (System/getProperty "java.io.tmpdir") (str "od-feed-" (random-uuid) ".xml"))
        _ (spit file rss)
        s (examples/load-sample! (store/create))
        _ (article-type! s)
        src (store/create! s :meta/Source
                           {:source/name "Saved feed"
                            :source/spec (str "{:kind :xml :xml {:file \"" file "\"} :items [:rss :channel :item] " article-map "}")})]
    (testing "the file is offered as a parameter, prefilled"
      (is (= [(str file)] (map :default ((:params (reg/action :source/import)) s src)))))
    ((:run (reg/action :source/import)) s src {:file (str file)})
    (is (= 2 (count (store/ids-of-type s :article/Article))))
    (testing "spec checks"
      (is (some #(str/includes? % ":items should be the path")
                (engine/check-spec {:kind :xml :map {:type :article/Article :attrs {}}}))))
    (testing "drafting samples the start of a long one-line XML file"
      (let [long-file (io/file (System/getProperty "java.io.tmpdir") (str "od-long-" (random-uuid) ".xml"))]
        (spit long-file (str "<r>" (apply str (repeat 5000 "<i>x</i>")) "</r>"))
        (is (< (count (draft/file-head (str long-file))) 8100))
        (io/delete-file long-file true)))
    (io/delete-file file true)))

(deftest lookup-over-xml
  (let [{:keys [server port]}
        (serve (fn [path]
                 [200 "application/xml"
                  (if (str/includes? path "/search")
                    "<results><company><id>911111111</id><name>REMA 1000 AS</name><city>OSLO</city></company></results>"
                    "<results/>")]))
        dir (io/file (System/getProperty "java.io.tmpdir") (str "od-xml-lookup-" (random-uuid)))
        s (examples/load-bank-example! (store/create) (examples/write-example-csv! dir))
        src (store/create! s :meta/Source
                           {:source/name "XML registry"
                            :source/spec (str "{:kind :http-xml
                                                :lookup {:applies-to #{:transaction/Transaction}
                                                         :inputs {:name {:from :transaction/text}}
                                                         :link :transaction/counterparty}
                                                :http {:url \"http://127.0.0.1:" port "/search?q={name}\"
                                                       :allow-hosts #{\"127.0.0.1\"}}
                                                :items [:results :company]
                                                :map {:type :organisation/Organisation
                                                      :identity [:id]
                                                      :attrs {:organisation/name [:name]
                                                              :organisation/orgnr [:id]
                                                              :organisation/city [:city]}}}")})
        tx (store/create! s :transaction/Transaction {:transaction/text "REMA 1000"})
        action (reg/action (keyword "lookup" src))]
    (try
      (let [r ((:run action) s tx {:name "REMA 1000"})]
        (is (= ["REMA 1000 AS"] (map :label (:choices r))) "a single element is one result"))
      ((:run action) s tx {:name "REMA 1000" :pick "911111111"})
      (is (= "REMA 1000 AS" (store/label s (:id (store/value s tx :transaction/counterparty)))))
      (finally (.stop server 0)))))
