# Object Desktop (Clojure)

A prototype of a Naked Objects style personal desktop. Typed objects live in a
fact store, and a generic object browser in your web browser shows every object,
its attributes, what points at it, its history, and the actions it offers. All
of it is generated from the type registry, so a new type or action needs no UI code.

- **Store**: [Datascript](https://github.com/tonsky/datascript) holds the current
  facts. Next to it is a log of every transaction (its facts, when, and why),
  which gives history, undo of any change, and the file format: the store file is
  the log, saved after every change and replayed on start.
- **Types**: Person, Note, Project and Link, defined as data in `od.types`.
  Attribute names are namespaced (`person/email`, `project/member`).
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
src/od/types.clj      Person, Note, Project, Link and their actions
src/od/web.clj        the object browser (pages, forms, HTTP server)
src/od/html.clj       a tiny Hiccup-style renderer
src/od/examples.clj   sample objects
src/od/main.clj       command line entry point
dev/od/dev.clj        REPL helpers
test/od/              store, action and web tests
```

## Adding a type

In any namespace that is loaded before the store is created (require it from
`od.main`):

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
- The schema is fixed when the store opens, so register types before opening it.
- Single device only: no sync or conflict handling yet.
- The store file is plain text. Keep it somewhere encrypted before adding bank data.

## Next steps

1. Account and Transaction types with a CSV importer for bank exports, then an
   Enable Banking adapter feeding the same types.
2. An IMAP adapter mirroring mail as read-only Person, Message and Thread objects.
3. View specs as objects, so each type can have several views per context.
