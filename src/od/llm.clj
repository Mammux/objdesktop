(ns od.llm
  "A minimal client for Anthropic's Messages API.

  Settings come from the environment (through engine/*getenv*, so tests can
  rebind them):
    ANTHROPIC_API_KEY   required
    OD_CLAUDE_MODEL     optional, default claude-sonnet-5-5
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

(defn complete
  "Send a conversation and return the reply text.
  messages: [{:role \"user\"|\"assistant\" :content \"...\"}]."
  [{:keys [system messages max-tokens] :or {max-tokens 4096}}]
  (let [key (engine/*getenv* "ANTHROPIC_API_KEY")
        _ (when (str/blank? key)
            (engine/refuse "Drafting with Claude needs an API key. Set ANTHROPIC_API_KEY before starting the desktop."))
        base (setting "OD_ANTHROPIC_URL" default-base-url)
        host (.getHost (URI. base))
        uri (engine/checked-uri (str (str/replace base #"/+$" "") "/v1/messages") #{host})
        body (json/write-str {:model (setting "OD_CLAUDE_MODEL" default-model)
                              :max_tokens max-tokens
                              :system system
                              :messages messages})
        {:keys [status body]} (try
                                (engine/http-send uri "POST"
                                                  {"x-api-key" key
                                                   "anthropic-version" "2023-06-01"
                                                   "content-type" "application/json"}
                                                  body)
                                (catch java.io.IOException e
                                  (engine/refuse (str "Couldn't reach the Claude API: " (ex-message e)))))
        data (try (json/read-str body) (catch Exception _ nil))]
    (when-not (<= 200 status 299)
      (engine/refuse (str "The Claude API answered " status
                          (when-let [m (get-in data ["error" "message"])] (str ": " m)))))
    (let [text (->> (get data "content")
                    (filter #(= "text" (get % "type")))
                    (map #(get % "text"))
                    (str/join "\n"))]
      (when (str/blank? text) (engine/refuse "The Claude API gave an empty answer."))
      text)))

(defn untrusted
  "Wrap outside content (web pages, files) so the model treats it as data."
  [label text]
  (str "<untrusted_data source=\"" (str/replace (str label) "\"" "'") "\">\n"
       (str/replace (str text) "</untrusted_data>" "&lt;/untrusted_data>")
       "\n</untrusted_data>"))
