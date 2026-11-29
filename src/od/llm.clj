(ns od.llm
  "A minimal client for Anthropic's Messages API.

  Settings come from the environment (through engine/*getenv*, so tests can
  rebind them):
    ANTHROPIC_API_KEY   required
    OD_CLAUDE_MODEL     optional, default claude-sonnet-5-5
    OD_CLAUDE_MAX_TOKENS optional, the starting token budget for a reply
    OD_ANTHROPIC_URL    optional, default https://api.anthropic.com
                        (plain http is accepted only for localhost)"
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [od.source.engine :as engine])
  (:import [java.net URI]))

(def default-model "claude-sonnet-5-5")
(def default-base-url "https://api.anthropic.com")

(defn- setting [k default]
  (let [v (engine/*getenv* k)] (if (str/blank? v) default v)))

(def max-budget 64000)
(def request-timeout-s 600)

(defn- budget
  "The starting token budget: OD_CLAUDE_MAX_TOKENS if set, else the caller's."
  [requested]
  (let [env (some-> (engine/*getenv* "OD_CLAUDE_MAX_TOKENS") str/trim not-empty parse-long)]
    (min max-budget (or env requested))))

(defn- call!
  "One request. Returns the parsed response body."
  [uri key body]
  (let [{:keys [status body]} (try
                                (engine/http-send uri "POST"
                                                  {"x-api-key" key
                                                   "anthropic-version" "2023-06-01"
                                                   "content-type" "application/json"}
                                                  body
                                                  {:timeout-s request-timeout-s})
                                (catch java.io.IOException e
                                  (engine/refuse (str "Couldn't reach the Claude API: " (ex-message e)))))
        data (try (json/read-str body) (catch Exception _ nil))]
    (when-not (<= 200 status 299)
      (engine/refuse (str "The Claude API answered " status
                          (when-let [m (get-in data ["error" "message"])] (str ": " m)))))
    data))

(defn- reply-text [data]
  (->> (get data "content")
       (filter #(= "text" (get % "type")))
       (map #(get % "text"))
       (str/join "\n")))

(defn complete
  "Send a conversation and return the reply text.
  messages: [{:role \"user\"|\"assistant\" :content \"...\"}].

  Current models may think before answering, and thinking counts towards
  max-tokens. If the reply stops at the limit, it is asked for again once
  with twice the room (up to 64000). An empty reply is asked for again once.
  Otherwise the reason Claude stopped is reported."
  [{:keys [system messages max-tokens] :or {max-tokens 16000}}]
  (let [key (engine/*getenv* "ANTHROPIC_API_KEY")
        _ (when (str/blank? key)
            (engine/refuse "This needs an Anthropic API key. Set ANTHROPIC_API_KEY before starting the desktop."))
        base (setting "OD_ANTHROPIC_URL" default-base-url)
        host (.getHost (URI. base))
        uri (engine/checked-uri (str (str/replace base #"/+$" "") "/v1/messages") #{host})
        model (setting "OD_CLAUDE_MODEL" default-model)]
    (loop [tokens (budget max-tokens) retried-empty? false]
      (let [data (call! uri key (json/write-str {:model model :max_tokens tokens :system system :messages messages}))
            stop (get data "stop_reason")
            text (reply-text data)
            kinds (str/join ", " (distinct (map #(get % "type") (get data "content"))))]
        (cond
          (= "refusal" stop)
          (engine/refuse "Claude declined to answer this request.")

          (and (= "max_tokens" stop) (< tokens max-budget))
          (recur (min max-budget (* 2 tokens)) retried-empty?)

          (= "max_tokens" stop)
          (engine/refuse (str "Claude ran out of room (" tokens " tokens) before finishing its answer"
                              (when (str/includes? kinds "thinking") ", most of it spent thinking")
                              ". Try a shorter or simpler request."))

          (and (str/blank? text) (not retried-empty?))
          (recur tokens true)

          (str/blank? text)
          (engine/refuse (str "The Claude API gave an empty answer (stop reason: " (or stop "none")
                              (when-not (str/blank? kinds) (str "; it sent only: " kinds))
                              "). Please try again."))

          :else text)))))

(defn untrusted
  "Wrap outside content (web pages, files) so the model treats it as data."
  [label text]
  (str "<untrusted_data source=\"" (str/replace (str label) "\"" "'") "\">\n"
       (str/replace (str text) "</untrusted_data>" "&lt;/untrusted_data>")
       "\n</untrusted_data>"))
