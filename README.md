# Object Desktop (Clojure)

A prototype of a Naked Objects style personal desktop. Typed objects live in a
fact store, and a generic object browser in your web browser shows every object,
its attributes, what points at it, its history, and the actions it offers. All
of it is generated from the type registry, so a new type or action needs no UI code.

- **Store**: [Datascript](https://github.com/tonsky/datascript) holds the current
  facts. Next to it is a log of every transaction (its facts, when, and why),
  which gives history, undo of any change, and the file format: the store file is
  the log, saved after every change and read back on start. When a type
  definition changes, the Datascript schema is rebuilt to match.
- **Types**: Person, Note, Project and Link are built in (`od.types`). You can
  define your own types in the browser: they are objects in the store, with
  history and undo like everything else. Attribute names are namespaced
  (`person/email`, `part/supplier`).
- **Actions**: functions registered per type, or for every type. Parameters
  become a form you review before running. An action can return an object to
  open or a list of objects to show.
- **Sources**: JSON and XML APIs (including RSS and Atom feeds), and CSV and
  XML files, described by a spec, also stored as
  objects. A preview shows what an import would change before anything is
  written; an import is one undoable step, and imported objects link back to
  their source. A **lookup source** fetches on demand instead: it adds an
  action to the types you choose, such as looking up the company behind a
  bank transaction in Brønnøysundregistrene.
- **Shared identifiers**: types and attributes can say what they mean in
  shared vocabularies (schema.org, Wikidata, FOAF, PROV-O and others), so
  sources and other tools can agree on what a Person or an Organisation is.
- **Family**: only parents and spouses are stored; siblings, grandparents,
  cousins, in-laws and step-relations are derived by Datalog rules.
- **Views**: how a type's objects are presented, written in a small checked
  language and stored as objects. **Design a view with Claude** writes one
  for you, for example decoding METARs into wind, visibility, clouds and
  flight category.
- **Drafting with Claude**: describe a source (and optionally link its API
  documentation or give a sample), and Claude drafts the spec and any new types
  it needs. The draft is checked, shown for review, and only saved when you
  accept it.
- **Browser**: a small local web app on the JDK's built-in HTTP server. It listens on
  127.0.0.1 only, refuses cross-origin form posts, and reloads pages when the store changes.

Dependencies: Datascript, data.json and data.csv (XML uses the JDK's parser). Drafting specs with Claude
also needs an Anthropic API key (below).

## Requirements

- Java 11 or newer
- The Clojure CLI: https://clojure.org/guides/install_clojure
  (macOS: `brew install clojure/tools/clojure`; Linux: the install script on that page).

## Running

```sh
clojure -M:run --sample
```

Then open http://localhost:8080. `--sample` fills an empty store with a few
objects to explore, plus a bank example: Transaction and Organisation types,
a bank CSV source with a sample export, and a Brønnøysund lookup source; a
small family; and a weather source for Bergen from MET Norway (read their
terms first, see below). Leave it out to start empty. The store is saved to
`~/.object-desktop/store.edn`. Other options: `--file PATH`, `--port N`.

Things to try:

- Open **Note › Key matrix findings**, run **Extract links from text**, and look
  at the new Link and the note's **Referenced by** section.
- On a project, run **Show everything touching this project**.
- Use **Add to project** on any object, then **Undo last change** in the top bar,
  or undo any earlier change from the **Log**.
- Create objects from the form at the bottom of each type's page.
- Open **Source › Bank export** and run **Preview import**, then **Import
  these**. Open a REMA transaction and run **Look up company (Brønnøysund)**:
  pick a result, and both REMA transactions are linked to the company.
- Define a type of your own (next section).

## Defining types in the browser

1. Click **+ New type** in the sidebar, give it a name such as `Part`, and
   create it. Its key becomes `part/Part`.
2. On the new Type object, run **Add attribute** once per attribute: a name
   (`supplier`, or `crm/score` to use another namespace), a kind (one-line text,
   several lines, web address, or reference to another object), one value or
   several, and for references which type they point to. Mark one text
   attribute as the label.
3. **Part** now appears in the sidebar with a list page and a creation form.
   Reference attributes are filled in with **Link to…** on each object.

Behind the scenes a Type is a `meta/Type` object pointing at `meta/Attribute`
objects; the registry reads them, and the schema follows. Everything is
checked first: built-in types and attributes can't be redefined, names must be
valid, and an attribute can't get a shape its existing values don't fit (for
example a reference, when it already holds text). **Remove attribute** takes
an attribute out of the type but keeps the values, and **Undo** reverses any of it.

## Importing data: sources

A **Source** (under *Setup* in the sidebar) is a name plus a spec, a small EDN
map that says where records come from and how each becomes an object. The
new-source form starts from a commented template.

```clojure
{:kind :csv                                   ; or :http-json
 :csv {:separator ";" :encoding "UTF-8" :file "/path/to/export.csv"}
 :map {:type :transaction/Transaction         ; a type you have defined
       :identity [...]                         ; optional, see below
       :attrs {:transaction/date   {:path ["Dato"] :as :date :format "dd.MM.yyyy"}
               :transaction/text   ["Beskrivelse"]
               :transaction/amount {:path ["Beløp"] :as :number :decimal ","}}}}
```

On a source, run **Preview import** to see what would be created or changed,
with any problems per record, then **Import these**. Other actions: **Import
now**, **Check spec**, **Show imported objects** and **Delete imported
objects**. Every import is a single entry in the log, so it can be undone in
one step.

**Paths** pick values out of a record: `["Beløp"]` is a CSV column,
`[:account :acct]` goes into nested JSON, `[:tags 0]` takes the first item of
a list, and `[:tags :* :name]` takes the name of every item. A list maps to
several values on a many-valued attribute.

**Conversions** (`{:path [...] :as ...}`): `:number` (with `:decimal ","` for
Norwegian amounts like `-1 289,00`), `:date` (with a `:format`), `:inst` for
ISO timestamps, `:html` to strip markup, `:string`. `{:const x}` sets a fixed
value. A value that doesn't convert is reported in the preview, and the rest
of the record is still imported.

**References**: `{:ref :person/Person :identity [:account :acct] :attrs {...}}`
maps part of a record to another object, such as a post's author. These are
deduplicated, so one author shared by many posts becomes one Person.

**Identity**: `:identity [:id]` names the field that identifies a record, so a
re-import updates objects in place. Without it, records are identified by their
mapped values, which suits bank exports: importing the same file twice adds
nothing. Only the attributes the spec maps are written. Your own notes, links
and project memberships on imported objects are left alone. Each imported
object gets `source/origin` (its Source) and `source/external-id`.

**XML**: `:kind :http-xml` works like `:http-json` (same `:http` options,
pagination, auth and lookups), and `:kind :xml` reads a local file:
`:xml {:file "/path/export.xml" :encoding "UTF-8"}`. `:items` is required and
starts at the root element. XML is read into maps so the same paths work:
an element with only text is that text, attributes are `"@name"` keys, text
beside attributes is `"#text"`, repeated elements are lists, and prefixed
names are kept as written. An RSS feed:

```clojure
{:kind :http-xml
 :http {:url "https://blog.example/feed.xml" :allow-hosts #{"blog.example"}}
 :items [:rss :channel :item]
 :map {:type :article/Article
       :identity [:guid "#text"]
       :attrs {:article/title [:title]
               :article/url [:link]
               :article/published {:path [:pubDate] :as :inst}   ; RFC 1123 dates work
               :article/author ["dc:creator"]
               :article/tag [:category :*]
               :article/summary {:path [:description] :as :html}}}}
```

For Atom, `[:feed :entry]` with `[:link :* "@href"]`. `:*` walks a list, or a
single element where there's only one. The parser never reads anything
outside the document: no external entities or DTDs, and entity expansion is
limited. Files over 100 MB aren't read yet (a very large export, like Apple
Health, needs streaming).

**JSON APIs**:

```clojure
{:kind :http-json
 :http {:url "https://mastodon.example/api/v1/bookmarks"
        :allow-hosts #{"mastodon.example"}
        :auth {:type :bearer :env "MASTODON_TOKEN"}}
 :items []                                    ; path to the list in each response
 :paginate {:type :link-header :max-pages 5}  ; or {:type :next-field :path [:next]}
 :map {...}}
```

Guardrails: a source may only contact the hosts in `:allow-hosts`, over https
(plain http only to localhost), and redirects aren't followed. Secrets are
never in the spec: `:auth` names an environment variable (`:bearer`, or
`{:type :header :name "X-Api-Key" :env "..."}`), which you set before starting
the desktop. Specs are plain EDN: no reader tags, no code.

## Lookup sources: fetching on demand

A source with a `:lookup` section doesn't import on its own. It adds an action
to the types it names, which runs only when you ask, on one object:

1. The form is prefilled from the object (for example the transaction's text,
   tidied by `:clean` patterns), and you can change it.
2. The search runs and the results are shown as choices; nothing is written.
3. **Use this** imports that one result and links it from the object, and if
   you agreed, from other objects with the same text, in one undoable step.

A second lookup of the same company reuses the object it already made, and
refreshes it. The bundled example (`resources/od/examples/brreg.edn`):

```clojure
{:kind :http-json
 :lookup {:label "Look up company (Brønnøysund)"
          :applies-to #{:transaction/Transaction}
          :inputs {:name  {:label "Company name" :from :transaction/text
                           :clean ["^(?i)(vipps|varekjøp|kortkjøp|visa)\\s*\\*?\\s*"]}
                   :orgnr {:label "Organisation number (optional, overrides the name)"}}
          :link :transaction/counterparty}
 :http {:url "https://data.brreg.no/enhetsregisteret/api/enheter?navn={name}&size=10"
        :url-by {:orgnr "https://data.brreg.no/enhetsregisteret/api/enheter/{orgnr}"}
        :allow-hosts #{"data.brreg.no"}}
 :items [:_embedded :enheter]
 :items-by {:orgnr []}
 :map {:type :organisation/Organisation
       :identity [:organisasjonsnummer]
       :attrs {:organisation/name [:navn]
               :organisation/orgnr [:organisasjonsnummer]
               :organisation/city [:forretningsadresse :poststed]
               ...}}}
```

- `{name}` in a URL is filled from that input, URL-encoded. `:url-by` picks
  another URL (and `:items-by` another list path) when that input has a value,
  here the exact lookup by organisation number.
- `:link` is the reference attribute to set on the object you started from,
  or a map from type to attribute when the action applies to several types.
  The type needs that attribute; the action says so if it's missing.
- A lookup needs `:map :identity`. A 404 or an empty answer means "no match",
  not an error.
- The action belongs to the source: changing the spec changes it, and
  deleting the source removes it.

## Shared identifiers ("same as")

Types and attributes can carry identifiers from shared vocabularies, written
as `prefix:name` or as a full https address. The built-in types have them
(Person is `schema:Person`, `wd:Q5`, `foaf:Person`; `person/spouse` is
`schema:spouse`, `wdt:P26`), and so does the bank example. Each type's page
shows them as links, with a table of its attributes.

For types you define: **Add same-as identifier** and **Remove same-as
identifier** on a Type or Attribute object, or the *Same as* field in **Add
attribute**. Known prefixes: `schema:` (schema.org), `wd:` and `wdt:`
(Wikidata items and properties), `foaf:`, `rel:` (RELATIONSHIP), `prov:`,
`org:`, `vcard:`, `dcterms:`, `gx:` (GEDCOM X); see `src/od/vocab.clj`.

Identifiers link to their definitions wherever they're shown. For Wikidata
(`wd:Q476773`, `wdt:P26`), the item's name and description come from
Wikidata: hover an identifier to see them, and the name is shown next to it.
When you add a Wikidata identifier, it's checked to exist, which catches
typos; if Wikidata can't be reached, it's accepted anyway. Names are kept in
`vocab-labels.edn` next to the store file and refreshed after 30 days, so
pages never wait for Wikidata: a name not known yet is fetched in the
background and appears when the page is next shown.

Claude sees these identifiers when drafting a spec, so it can tell that a
source's people are your `schema:Person` type, and it is asked to give new
types and attributes identifiers when one clearly fits.

## Family

A Person's page has a **Family** section, worked out when the page is shown:

| Stored | Derived by rules |
|---|---|
| `person/parent` (any number) | siblings and half-siblings, grandparents, grandchildren, great-grandparents |
| `person/spouse` (stored once, read both ways) | uncles and aunts, nephews and nieces, cousins, parents-, children- and siblings-in-law, step-parents and stepchildren |

Because nothing derived is stored, nothing goes out of date: add one parent
and every grandchild and cousin follows. `person/gender`, if set, only picks
the words (father or mother, half-brother or half-sister); without it the
neutral word is used. Hover a relation to see its identifiers.

Actions on a person: **Add parent**, **Add child**, **Add spouse**, **New
relative** (creates the person and the link in one step; a new sibling gets
the same parents), **Set gender** and **Remove family link**. Impossible links
are refused, such as making someone their own ancestor. The rules are in
`src/od/family.clj` and are ordinary Datascript Datalog, so you can use them in
your own queries too.

`--sample` includes a small family around Ola Hansen, with a half-brother and
in-laws.

## Drafting specs with Claude

Writing specs by hand is optional. Set an API key before starting the desktop:

```sh
export ANTHROPIC_API_KEY=sk-ant-...
clojure -M:run
```

Create a Source (any name, leave the template), then run **Draft spec with
Claude** on it:

- **What should this source bring in?** In your own words, for example
  "my bookmarks from mastodon.social, with the authors as people" or "my
  Sparebanken Norge CSV export, into my Transaction type".
- Optionally a **link to the API documentation**, **a few records** pasted
  in, or **a CSV file** to sample (its first 20 lines are sent).

Claude gets the spec reference (`resources/od/spec-guide.md`), your types and
attributes, and what you gave it. It replies with a spec, plus new types if
none of yours fit. The draft is checked; if anything is wrong, the problems go
back to Claude once so it can fix them. You then see the draft, its new types
and any notes (for example which environment variable to set for a key).

Nothing is saved until **Use this draft**. That creates the new types and sets
the spec in one transaction, which is checked again and undone if it doesn't
fit. Then use **Preview import** as usual.

- Documentation, samples and file contents are wrapped as untrusted data in
  the prompt, and Claude is told not to follow instructions found in them.
  Whatever comes back is only a spec, with the same checks, host allowlist and
  preview as one you write yourself.
- Secrets never go to Claude or into the spec: a spec only names the
  environment variable that holds a key.
- Settings: `OD_CLAUDE_MODEL` (default `claude-sonnet-5-5`),
  `OD_CLAUDE_MAX_TOKENS` (the starting room for a reply; by default 16000 for
  specs and 32000 for views), and `OD_ANTHROPIC_URL` to use another endpoint.
- Current models may think before they answer, and thinking counts towards
  the reply's room. If a reply runs out of room, it's asked for again once with
  twice as much (up to 64000); if it still doesn't fit, or Claude declines, or
  the reply is empty, the message says which. Calls may take up to 10 minutes.

## Views, and designing them with Claude

A **View** (under *Setup*) says how objects of one type are presented: at the
top of each object's page (`:context :detail`), or as the rows of list pages
(`:context :row`). It's written in a small data language: blocks (headline,
badges, fields, tables, sections) and expressions that compute values from the
object's attributes with regular expressions, lookup tables, arithmetic and
conditions. The reference is `resources/od/view-guide.md`.

It's data, not code: no HTML, no styling beyond a fixed set of colours, all
values shown as escaped text, and every expression is pure and bounded
(pattern and text sizes, list sizes and nesting are limited). A view is
checked before it's used; one with problems isn't used, and its page says why.
If part of a view fails on an object, only that part shows a note.

**Design a view with Claude** is on every object's page:

1. Say what you want ("decode the METARs for a pilot") and whether it's for
   pages or lists.
2. Claude gets the view reference, the type and its attributes, the current
   view if there is one (so you can ask for changes), and up to five objects of
   the type as examples, marked as untrusted data.
3. The draft is checked and tried on the examples; if that fails, Claude gets
   the problems back once to fix them.
4. You see it rendered on your own objects. Nothing is saved until **Use this
   view**, which adds or replaces the view in one step you can undo.

You can also write or edit views by hand: create a View, or use **Edit
attributes** on one. `resources/od/examples/metar-view.edn` is a full example
that decodes METARs in TAC: flight category (VFR/MVFR/IFR/LIFR from ceiling
and visibility), wind with gusts and variation, visibility (metres, CAVOK or
statute miles), present weather in words, cloud layers, temperature and dew
point, QNH or altimeter, and the trend, kept apart from current conditions.

## How Object Desktop talks to web services

All requests go through one HTTP layer (`src/od/http.clj`), which follows the
terms of MET Norway's api.met.no and is polite to every other service too:

- **Identifies itself**: `User-Agent: ObjectDesktop/<version>
  (+https://github.com/Mammux/objdesktop)`. Set `OD_CONTACT` to add your own
  email address. Specs can't replace it.
- **Caches answers** (in `http-cache/` next to the store file): nothing is
  fetched again before its `Expires` or `Cache-Control: max-age` time, and
  after that the request is conditional (`If-Modified-Since`,
  `If-None-Match`), so unchanged data isn't downloaded again. Answers to
  requests that carry an API key stay in memory only, never on disk.
- **Paces itself**: at most one request every 100 ms per host. After a 429
  (too many requests), nothing is sent to that host until `Retry-After` has
  passed (10 minutes if not given).
- **HTTPS only**, gzip and deflate accepted, redirects followed but only to
  hosts the spec allows, GET for fetching (no HEAD before GET).
- **Deprecated API versions** (HTTP 203) are shown as a warning in the
  preview and the lookup results.
- **Credits**: a spec can carry `:attribution`; it's shown on the source and
  on every object imported from it, with a note that the data was converted
  and the provider isn't responsible for the changes.

### MET Norway (api.met.no)

Before using any `*.met.no` source, **read and accept MET's [Terms of
Service](https://api.met.no/doc/TermsOfService) yourself**. Their terms say a
person has to do this; it can't be delegated to software or an AI. In short,
and what Object Desktop does about each:

| MET's terms | Object Desktop |
|---|---|
| Identifying User-Agent with contact details | Sends the one above; add `OD_CONTACT` if you like |
| Cache, don't repeat requests before `Expires`, use `If-Modified-Since` | Done for every request |
| Below 20 requests/second; stop at once on 429 | Paced to 10/s per host at most; backs off on 429 |
| Coordinates at most 4 decimals | Truncated automatically for `*.met.no` (altitude to whole metres) |
| Credit MET Norway (CC BY 4.0), say if data was changed | A `*.met.no` spec is refused without `:attribution`; the credit is shown on every imported object |
| Watch for 203 (deprecated version) | Shown as a warning |
| HTTPS, redirects, gzip | Yes |
| Spread scheduled requests | Imports only run when you ask; any future scheduling must add random delays |
| Don't present the service as Yr, NRK or MET | Don't name your sources "Yr" |

The bundled example (`resources/od/examples/met-weather.edn`) fetches
Locationforecast 2.0 for Bergen into a Forecast type. Change `lat`, `lon` and
`altitude` for your place. MET asks for at most one request per 30 minutes for
the same place; the cache takes care of that, because MET's answers say when
they expire.

## Tests

```sh
clojure -X:test
```

Tests run offline (they never ask Wikidata) and keep their files in
`target/test-data`, not in `~/.object-desktop`.

## REPL

```sh
clojure -M:repl
```

```clojure
(require '[od.dev :refer :all])
(start!)                       ; sample store in memory, browser on :8080
(def kb (first (find-ids "TDV")))
(show kb)
(stop!)
```

## Layout

```
src/od/registry.clj   types, attributes and actions as data
src/od/store.clj      Datascript + transaction log, history, undo, save/open
src/od/meta.clj       types and attributes as objects: meta/Type, meta/Attribute
src/od/source.clj     sources as objects: meta/Source and its actions
src/od/source/engine.clj  spec checking, fetching, mapping, preview and import
src/od/source/xml.clj     safe XML reading into path-friendly data
src/od/vocab.clj      shared vocabularies: prefixes and identifier checks
src/od/http.clj       all HTTP: identification, caching, pacing, redirects, MET rules
src/od/family.clj     family relationships: rules, the Family section, actions
src/od/view.clj       views: the language, checks, rendering, meta/View
src/od/design.clj     Design a view with Claude
src/od/llm.clj        a small client for Anthropic's Messages API
src/od/draft.clj      Draft spec with Claude: prompt, checks, review, accept
src/od/types.clj      Person, Note, Project, Link and their actions
src/od/web.clj        the object browser (pages, forms, HTTP server)
src/od/html.clj       a tiny Hiccup-style renderer
src/od/examples.clj   sample objects and the bank example
resources/od/examples/  example specs (bank CSV, Brønnøysund, MET weather), a METAR view, and a sample bank export
resources/od/spec-guide.md  the spec reference given to Claude when drafting
resources/od/view-guide.md  the view reference, for you and for Claude
src/od/main.clj       command line entry point
dev/od/dev.clj        REPL helpers
test/od/              store, action, type-definition, source, lookup, drafting, XML, family, HTTP, view and web tests
```

## Adding a type in code

Types that need their own actions can be written in code instead, in any
namespace loaded before the store is created (require it from `od.main`):

```clojure
(ns od.parts
  (:require [od.registry :as reg]
            [od.store :as store]))

(reg/register-type!
 {:type :part/Part
  :name "Part"
  :attrs [{:attr :part/name :kind :string}
          {:attr :part/supplier :kind :string}
          {:attr :part/datasheet :kind :url}
          {:attr :part/quantity :kind :string}]
  :label-attrs [:part/name]
  :list-attrs [:part/supplier]})

(reg/register-action!
 {:id :part/reorder
  :label "Mark for reorder"
  :applies-to #{:part/Part}
  :params [{:name :note :label "Why" :kind :text}]
  :run (fn [s id {:keys [note]}]
         (store/set-attr! s id :part/quantity "0")
         id)})
```

The browser picks it up on the next start. Actions can also be added to existing
types from your own namespace, the same way.

Attribute kinds: `:string`, `:text`, `:url`, `:inst`, `:keyword`, `:ref`, each
`:cardinality :one` (default) or `:many`. Parameter kinds: `:string`, `:text`,
`:url`, `:choice` (with `:options`), `:ref` (with `:ref-type`).

## Known limits

- The whole log is rewritten on every save. That's fine for thousands of
  changes; past that, switch to appending.
- An action that makes several transactions (such as **Add a note** on a
  project) needs several undos.
- Types defined in code must be registered before the store opens; types
  defined in the browser can be added at any time.
- There is one open store per process (the registry's store layer is global).
- Renaming a type changes its display name, not its key. Deleting a type
  leaves its objects in place, shown under their key.
- Single device only: no sync or conflict handling yet.
- The store file is plain text. Keep it somewhere encrypted before importing bank data.
- Imports run when you ask; there is no schedule yet. CSV files are read from
  a path on the computer running the desktop (no upload).
- A re-import replaces the values of many-valued attributes it maps.

## Next steps

1. Scheduled imports, and secrets from the OS keychain instead of environment
   variables.
2. Small transform functions in specs, run in a sandbox (SCI), for what paths
   and conversions can't express.
3. Let Claude suggest the match for a lookup (for messy bank texts), and
   draft from an OpenAPI file or an MCP server's tool list.
4. An Enable Banking adapter (signed requests need a small auth plugin).
5. An IMAP adapter mirroring mail as read-only Person, Message and Thread objects.
6. More view blocks (charts for numbers over time, maps for coordinates), and
   views for several objects at once (for example a METAR history per airport).
