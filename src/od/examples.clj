(ns od.examples
  "Sample objects to explore."
  (:require [od.store :as store]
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
