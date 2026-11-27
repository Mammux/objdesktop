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
    (add-attrs! s org [{:name "name" :kind "string" :cardinality "one" :label "yes"}
                       {:name "orgnr" :kind "string" :cardinality "one"}
                       {:name "form" :kind "string" :cardinality "one"}
                       {:name "address" :kind "string" :cardinality "one"}
                       {:name "postcode" :kind "string" :cardinality "one"}
                       {:name "city" :kind "string" :cardinality "one"}
                       {:name "industry" :kind "string" :cardinality "one"}
                       {:name "website" :kind "string" :cardinality "one"}])
    (add-attrs! s tx [{:name "text" :kind "string" :cardinality "one" :label "yes"}
                      {:name "date" :kind "inst" :cardinality "one"}
                      {:name "amount" :kind "number" :cardinality "one"}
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
