(ns od.llm-test
  "The Claude client against a stand-in API that replies with scripted
  responses, including the ones that used to give 'an empty answer'."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [od.llm :as llm]
            [od.source.engine :as engine])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.net InetSocketAddress]))

(defn- scripted
  "A stand-in Messages API answering with the given response maps in order."
  [responses]
  (let [queue (atom responses)
        seen (atom [])
        server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ ex]
                        (swap! seen conj (json/read-str (slurp (.getRequestBody ex) :encoding "UTF-8")))
                        (let [r (first @queue)
                              _ (swap! queue rest)
                              bytes (.getBytes ^String (json/write-str r) "UTF-8")]
                          (.sendResponseHeaders ex 200 (alength bytes))
                          (with-open [o (.getResponseBody ex)] (.write o bytes))))))
    (.start server)
    {:server server :port (.getPort (.getAddress server)) :seen seen}))

(defn- with-api [responses env f]
  (let [{:keys [server port seen]} (scripted responses)]
    (try
      (binding [engine/*getenv* (merge {"ANTHROPIC_API_KEY" "k" "OD_ANTHROPIC_URL" (str "http://127.0.0.1:" port)} env)]
        (f seen))
      (finally (.stop server 0)))))

(def thinking-only {"content" [{"type" "thinking" "thinking" "Let me work out the cloud layers..."}] "stop_reason" "max_tokens"})
(def answer {"content" [{"type" "thinking" "thinking" "..."} {"type" "text" "text" "Here it is."}] "stop_reason" "end_turn"})
(def empty-end {"content" [] "stop_reason" "end_turn"})

(deftest replies
  (testing "a reply that ran out of room while thinking is asked for again, with twice the room"
    (with-api [thinking-only answer] {}
      (fn [seen]
        (is (= "Here it is." (llm/complete {:system "s" :messages [{:role "user" :content "hi"}] :max-tokens 16000})))
        (is (= [16000 32000] (map #(get % "max_tokens") @seen)))
        (is (= "claude-sonnet-5-5" (get (first @seen) "model"))))))
  (testing "it stops doubling at the cap, and says what happened"
    (with-api [thinking-only] {}
      (fn [_]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"ran out of room \(64000 tokens\).*most of it spent thinking"
                              (llm/complete {:system "s" :messages [{:role "user" :content "hi"}] :max-tokens 64000}))))))
  (testing "OD_CLAUDE_MAX_TOKENS sets the starting budget"
    (with-api [answer] {"OD_CLAUDE_MAX_TOKENS" "48000"}
      (fn [seen]
        (llm/complete {:system "s" :messages [{:role "user" :content "hi"}] :max-tokens 16000})
        (is (= 48000 (get (first @seen) "max_tokens"))))))
  (testing "an empty reply is asked for once more"
    (with-api [empty-end answer] {}
      (fn [seen]
        (is (= "Here it is." (llm/complete {:system "s" :messages [{:role "user" :content "hi"}]})))
        (is (= 2 (count @seen))))))
  (testing "twice empty: the stop reason and what was sent are reported"
    (with-api [empty-end {"content" [{"type" "thinking" "thinking" "hm"}] "stop_reason" "end_turn"}] {}
      (fn [_]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"empty answer \(stop reason: end_turn; it sent only: thinking\)"
                              (llm/complete {:system "s" :messages [{:role "user" :content "hi"}]}))))))
  (testing "a refusal is reported as such"
    (with-api [{"content" [] "stop_reason" "refusal"}] {}
      (fn [_]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"declined"
                              (llm/complete {:system "s" :messages [{:role "user" :content "hi"}]})))))))
