(ns od.dev
  "REPL helpers. From a REPL started with clojure -M:repl:
    (require '[od.dev :refer :all])
    (start!)            ; sample store in memory, browser on :8080
    (start! {:file (od.main/default-file)})   ; your real store
    (find-ids \"matrix\")
    (stop!)"
  (:require [clojure.string :as str]
            [od.examples :as examples]
            [od.main]
            [od.registry :as reg]
            [od.store :as store]
            [od.types]
            [od.web :as web]))

(defonce state (atom nil))

(defn s [] (:store @state))

(defn start!
  ([] (start! {}))
  ([{:keys [file port] :or {port 8080}}]
   (when-let [server (:server @state)] (web/stop! server))
   (let [st (if file
              (store/open file)
              (-> (store/create)
                  examples/load-sample!
                  examples/load-family-example!
                  examples/load-weather-example!
                  (examples/load-bank-example! (examples/write-example-csv! (System/getProperty "java.io.tmpdir")))))]
     (reset! state {:store st :server (web/start! st {:port port})})
     (println (str "http://localhost:" port))
     st)))

(defn stop! []
  (when-let [server (:server @state)] (web/stop! server))
  (reset! state nil))

(defn find-ids
  "Ids of objects whose label contains text."
  [text]
  (filter #(str/includes? (str/lower-case (store/label (s) %)) (str/lower-case text))
          (store/all-ids (s))))

(defn show
  "An object's facts, with labels for references."
  [id]
  (for [[a v] (store/facts (s) id)]
    [a (if (instance? od.store.Ref v) (str "-> " (store/label (s) (:id v))) v)]))

(comment
  (start!)
  (def kb (first (find-ids "TDV")))
  (show kb)
  (reg/actions-for :project/Project)
  ((:run (reg/action :project/everything)) (s) kb {})
  (store/undo-last! (s))
  (stop!))
