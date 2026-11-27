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
- **Browser**: a small local web app on the JDK's built-in HTTP server. It listens on
  127.0.0.1 only, refuses cross-origin form posts, and reloads pages when the store changes.

The only dependency is Datascript.

## Requirements

- Java 11 or newer
- The Clojure CLI: https://clojure.org/guides/install_clojure
  (macOS: `brew install clojure/tools/clojure`; Linux: the install script on that page).

## Running

```sh
clojure -M:run --sample
```

Then open http://localhost:8080. `--sample` fills an empty store with a few
objects to explore; leave it out to start empty. The store is saved to
`~/.object-desktop/store.edn`. Other options: `--file PATH`, `--port N`.

Things to try:

- Open **Note › Key matrix findings**, run **Extract links from text**, and look
  at the new Link and the note's **Referenced by** section.
- On a project, run **Show everything touching this project**.
- Use **Add to project** on any object, then **Undo last change** in the top bar,
  or undo any earlier change from the **Log**.
- Create objects from the form at the bottom of each type's page.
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

## Tests

```sh
clojure -X:test
```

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
src/od/types.clj      Person, Note, Project, Link and their actions
src/od/web.clj        the object browser (pages, forms, HTTP server)
src/od/html.clj       a tiny Hiccup-style renderer
src/od/examples.clj   sample objects
src/od/main.clj       command line entry point
dev/od/dev.clj        REPL helpers
test/od/              store, action, type-definition and web tests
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
- The store file is plain text. Keep it somewhere encrypted before adding bank data.

## Next steps

1. Data sources as objects: a declarative spec for HTTP/JSON APIs and CSV files,
   mapping records onto types like these, with a dry-run preview before import.
   Bank CSV exports first, then an Enable Banking adapter.
2. An IMAP adapter mirroring mail as read-only Person, Message and Thread objects.
3. View specs as objects, so each type can have several views per context.
