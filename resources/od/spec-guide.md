# Source spec reference

A spec is one EDN map. Plain EDN only: no reader tags, no code, no regex literals (patterns are strings).

## Credits and terms

When a provider's licence or terms ask for credit, add `:attribution`; it is shown on the source and
on every object imported from it, with a note that the data was converted:

```
:attribution {:text "Data from MET Norway" :provider "MET Norway" :url "https://www.met.no/en"
              :license "CC BY 4.0" :license-url "https://creativecommons.org/licenses/by/4.0/"}
```

It is required for MET Norway (`*.met.no`, e.g. api.met.no). Object Desktop already sends an identifying
User-Agent, caches answers until they expire, and truncates coordinates to 4 decimals for MET; use their
newest product versions (for example `locationforecast/2.0/compact`). Don't name sources after Yr.

## Kinds

- `:kind :csv` reads a CSV file: `:csv {:separator ";" :encoding "UTF-8" :file "/path/file.csv"}`.
  Each row is a map keyed by the header row's column names (strings).
- `:kind :http-json` fetches JSON over HTTP GET:
  `:http {:url "https://..." :allow-hosts #{"host.example"} :headers {"Name" "value"} :auth {...}}`.
  `:allow-hosts` must list every host contacted. Only https (plain http only to localhost).
  `:auth` is `{:type :none}`, `{:type :bearer :env "VAR"}` or `{:type :header :name "X-Api-Key" :env "VAR"}`.
  The secret is read from the environment variable named by `:env`. Never put a secret in a spec.
  `:items` is the path to the list of records in each response (`[]` when the response is the list).
  `:paginate` is `{:type :link-header}` (Link header with rel="next"), `{:type :next-field :path [...]}`
  (a field holding the next URL), or absent. `:max-pages` limits it (default 20).

- `:kind :http-xml` is the same as `:http-json` for XML (RSS, Atom, XML APIs). `:items` is required.
- `:kind :xml` reads a local XML file: `:xml {:file "/path/file.xml" :encoding "UTF-8"}`. `:items` is required.

## XML as data

XML is read into maps so the same paths work:

- the root element is the first path step: `[:rss :channel :item]`, `[:feed :entry]`
- an element with only text is that text (CDATA included)
- attributes are `"@name"` keys: `[:link "@href"]`, `[:enclosure "@url"]`
- text next to attributes or child elements is `"#text"`: `[:title "#text"]`
- an element that occurs more than once is a list; `:*` walks a list or a single element:
  `[:category :*]`, `[:link :* "@href"]`
- prefixed names are kept as written, as strings: `["dc:creator"]`, `["media:content" "@url"]`

`:items` points at the repeated element; one element alone still counts as one record.

## Mapping

```
:map {:type :ns/Type                ; an existing type, or one in :new-types
      :identity [:id]               ; path to the field identifying a record; optional for CSV
      :attrs {:ns/attr <value spec> ...}}
```

Attributes must belong to the type. A value spec is:

- a path: `[:name]`, `[:account :acct]` (nested), `["Beløp"]` (CSV column), `[:tags 0]` (list index),
  `[:tags :* :name]` (the name of every item in a list, for attributes with several values)
- `{:path [...] :as <conversion>}` with conversions `:number` (add `:decimal ","` for decimal commas),
  `:date` (add `:format "dd.MM.yyyy"`), `:inst` (ISO-8601 timestamps), `:html` (strip markup), `:string`
- `{:const value}`
- `{:ref :ns/OtherType :identity [...] :attrs {...}}` to map part of the record to a linked object,
  for an attribute of kind `:ref`. Linked objects are deduplicated by their identity.

Without `:identity`, records are identified by their mapped values (good for bank exports).

## Lookups (fetched on demand from one object)

Add `:lookup` to an `:http-json` spec to make an action on objects instead of a bulk import:

```
:lookup {:label "Look up company"
         :applies-to #{:ns/Type}
         :inputs {:name {:label "Name" :from :ns/attr :clean ["regex to remove" ...]}
                  :id {:label "Number (optional)"}}
         :link :ns/reference-attr}
:http {:url "https://host/search?q={name}"
       :url-by {:id "https://host/items/{id}"}
       :allow-hosts #{"host"}}
:items [:results]
:items-by {:id []}
```

`{input}` in a URL is filled from that input. `:url-by` / `:items-by` are used when that input has a value.
`:link` names a reference attribute on the object the action runs on. Lookups require `:map :identity`.
