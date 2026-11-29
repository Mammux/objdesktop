(ns od.main
  "Start the object browser.
    clojure -M:run [--file PATH] [--port N] [--sample]"
  (:gen-class)
  (:require [clojure.java.io :as io]
            [od.examples :as examples]
            [od.http :as http]
            [od.vocab :as vocab]
            [od.store :as store]
            [od.types]
            [od.web :as web]))

(defn default-file []
  (str (io/file (System/getProperty "user.home") ".object-desktop" "store.edn")))

(defn parse-args [args]
  (loop [opts {:file (default-file) :port 8080 :sample false}
         [a & more] args]
    (case a
      nil opts
      "--file" (recur (assoc opts :file (first more)) (rest more))
      "--port" (recur (assoc opts :port (parse-long (first more))) (rest more))
      "--sample" (recur (assoc opts :sample true) more)
      (throw (ex-info (str "Unknown option: " a) {:arg a})))))

(defn -main [& args]
  (let [{:keys [file port sample] :as opts} (parse-args args)
        dir (.getParentFile (io/file (.getAbsolutePath (io/file file))))
        _ (alter-var-root #'http/*cache-dir* (constantly (io/file dir "http-cache")))
        _ (alter-var-root #'vocab/*labels-file* (constantly (io/file dir "vocab-labels.edn")))
        s (store/open file)]
    (when (and sample (zero? (store/version s)))
      (examples/load-sample! s)
      (examples/load-family-example! s)
      (examples/load-weather-example! s)
      (examples/load-bank-example!
       s (examples/write-example-csv! (.getParentFile (io/file (.getAbsolutePath (io/file file)))))))
    (web/start! s opts)
    (println (str "Object Desktop on http://localhost:" port "  (store: " file ", "
                  (count (store/all-ids s)) " objects)"))
    (println "Ctrl-C to stop. Every change is saved as it happens.")
    (println (str "Requests identify themselves as: " (http/user-agent)
                  (when-not (System/getenv "OD_CONTACT") "  (set OD_CONTACT to add your email)")))
    @(promise)))
