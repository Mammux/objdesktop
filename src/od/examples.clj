(ns od.examples
  "Sample objects to explore."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [od.registry :as reg]
            [od.store :as store]
            [od.types]))

(defn load-sample!
  "Fill a store with two people, two projects, notes and a link. Returns the store."
  [s]
  (let [kari (store/create! s :person/Person {:person/name "Kari Nordmann"
                                              :person/email ["kari@example.no"]})
        ola (store/create! s :person/Person {:person/name "Ola Hansen"
                                             :person/email ["ola@example.no"]
                                             :person/handle ["@ola@mastodon.example"]})
        matrix (store/create! s :note/Note
                              {:note/title "Key matrix findings"
                               :note/text "Matrix looks like 8 rows x 16 columns.\nService manual scan: https://example.com/tdv2200-service-manual.pdf\nOla has a second unit we can compare against."
                               :note/about [ola]})
        firmware (store/create! s :note/Note
                                {:note/title "Firmware plan"
                                 :note/text "Start from QMK with a custom matrix scan.\nSee https://docs.qmk.fm/ for the custom matrix docs."})
        qmk (store/create! s :link/Link {:link/url "https://docs.qmk.fm/"
                                         :link/title "QMK documentation"
                                         :link/tag ["firmware"]})
        recap (store/create! s :note/Note
                             {:note/title "Session recap"
                              :note/text "The party reached the ruined chapel. Kari's character found the reliquary."
                              :note/about [kari]})]
    (store/create! s :project/Project
                   {:project/name "TDV 2200 USB adapter"
                    :project/description "Read the old terminal keyboard's scan matrix with a microcontroller and present it as a USB keyboard."
                    :project/member [matrix firmware qmk ola]})
    (store/create! s :project/Project
                   {:project/name "Pathfinder campaign"
                    :project/member [recap kari]})
    s))

(defn- add-attrs! [s type-id attrs]
  (doseq [a attrs] ((:run (reg/action :meta/add-attribute)) s type-id a)))

(defn example-text [file] (slurp (io/resource (str "od/examples/" file))))

(defn load-bank-example!
  "Organisation and Transaction types, a bank CSV source reading csv-path,
  and a lookup source for Brønnøysundregistrene. Returns the store."
  [s csv-path]
  (let [org (store/create! s :meta/Type {:type/name "Organisation"
                                         :type/description "Companies and other legal entities."})
        tx (store/create! s :meta/Type {:type/name "Transaction"
                                        :type/description "Bank transactions."})]
    ((:run (reg/action :meta/add-same-as)) s org {:ids "schema:Organization wd:Q43229 org:Organization"})
    (add-attrs! s org [{:name "name" :kind "string" :cardinality "one" :label "yes" :same-as "schema:legalName"}
                       {:name "orgnr" :kind "string" :cardinality "one" :same-as "schema:taxID"}
                       {:name "form" :kind "string" :cardinality "one"}
                       {:name "address" :kind "string" :cardinality "one" :same-as "schema:streetAddress"}
                       {:name "postcode" :kind "string" :cardinality "one" :same-as "schema:postalCode"}
                       {:name "city" :kind "string" :cardinality "one" :same-as "schema:addressLocality"}
                       {:name "industry" :kind "string" :cardinality "one"}
                       {:name "website" :kind "string" :cardinality "one" :same-as "schema:url"}])
    (add-attrs! s tx [{:name "text" :kind "string" :cardinality "one" :label "yes" :same-as "schema:description"}
                      {:name "date" :kind "inst" :cardinality "one"}
                      {:name "amount" :kind "number" :cardinality "one" :same-as "schema:amount"}
                      {:name "counterparty" :kind "ref" :cardinality "one" :ref-type "organisation/Organisation"}])
    (store/create! s :meta/Source {:source/name "Bank export"
                                   :source/spec (str/replace (example-text "bank-csv.edn") "BANK_CSV_PATH" (str csv-path))})
    (store/create! s :meta/Source {:source/name "Brønnøysund"
                                   :source/spec (example-text "brreg.edn")})
    s))

(defn write-example-csv!
  "Copy the sample bank export to a file; returns its path."
  [dir]
  (let [f (io/file dir "bank-example.csv")]
    (io/make-parents f)
    (spit f (example-text "bank.csv"))
    (str f)))

(defn load-family-example!
  "A small family around Ola Hansen from the sample: parents, a sister with a
  husband and a daughter, and a half-brother. Returns the store."
  [s]
  (let [ola (first (filter #(= "Ola Hansen" (store/label s %)) (store/ids-of-type s :person/Person)))
        person (fn [n g & {:as attrs}]
                 (store/create! s :person/Person (merge {:person/name n :person/gender g} attrs)))
        per (person "Per Hansen" "male")
        liv (person "Liv Hansen" "female")
        anne (person "Anne Lie" "female")
        ingrid (person "Ingrid Hansen" "female" :person/parent [per liv])
        erik (person "Erik Berg" "male" :person/spouse [ingrid])
        _nora (person "Nora Berg" "female" :person/parent [ingrid erik])
        _jonas (person "Jonas Hansen" "male" :person/parent [per anne])]
    (store/transact! s "Example family"
                     [[:db/add (store/ref ola) :person/parent (store/ref per)]
                      [:db/add (store/ref ola) :person/parent (store/ref liv)]
                      [:db/add (store/ref ola) :person/gender "male"]
                      [:db/add (store/ref per) :person/spouse (store/ref liv)]])
    s))

(defn load-weather-example!
  "A Forecast type and a source for MET Norway's Locationforecast (Bergen).
  Nothing is fetched until you preview or import. Returns the store."
  [s]
  (let [t (store/create! s :meta/Type {:type/name "Forecast"
                                       :type/description "Hourly weather forecasts. Data from MET Norway."})]
    (add-attrs! s t [{:name "hour" :kind "string" :cardinality "one" :label "yes"}
                     {:name "time" :kind "inst" :cardinality "one"}
                     {:name "temperature" :kind "number" :cardinality "one"}
                     {:name "wind-speed" :kind "number" :cardinality "one"}
                     {:name "precipitation" :kind "number" :cardinality "one"}
                     {:name "symbol" :kind "string" :cardinality "one"}])
    (store/create! s :meta/Source {:source/name "Weather in Bergen (MET Norway)"
                                   :source/spec (example-text "met-weather.edn")})
    s))
