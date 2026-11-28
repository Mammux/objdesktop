(ns od.main
  "Start the object browser.
    clojure -M:run [--file PATH] [--port N] [--sample]"
  (:gen-class)
  (:require [clojure.java.io :as io]
            [od.examples :as examples]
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
        s (store/open file)]
    (when (and sample (zero? (store/version s)))
      (examples/load-sample! s)
      (examples/load-family-example! s)
      (examples/load-bank-example!
       s (examples/write-example-csv! (.getParentFile (io/file (.getAbsolutePath (io/file file)))))))
    (web/start! s opts)
    (println (str "Object Desktop on http://localhost:" port "  (store: " file ", "
                  (count (store/all-ids s)) " objects)"))
    (println "Ctrl-C to stop. Every change is saved as it happens.")
    @(promise)))
