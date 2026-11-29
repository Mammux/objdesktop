# View reference

A view says how objects of one type are presented. It is one EDN map. Plain EDN only: no code, no HTML,
no reader tags; regular expressions are strings (Java syntax, so write `\\d` for `\d` inside EDN strings).

```
{:type :ns/Type           ; the type it presents
 :context :detail         ; :detail = top of an object's page; :row = one line in lists
 :vars [:name expr ...]   ; optional: values computed once, in order, used as [:var :name]
 :blocks [block ...]}
```

## Blocks

- `[:headline expr]` large title text; `[:subtitle expr]` smaller text under it
- `[:badges [:badge expr tone] ...]` small coloured labels; a badge whose value is empty is hidden.
  tone is an expression giving one of `"good"` (green) `"info"` (blue) `"warn"` (amber) `"bad"` (red)
  `"special"` (magenta) `"neutral"` (grey)
- `[:fields ["Label" expr] ...]` a list of labelled values; empty values are hidden
- `[:text expr]` a paragraph; `[:code expr]` monospace text, for raw data
- `[:list expr]` a bulleted list of the values of a list expression
- `[:table rows-expr [["Header" expr] ...]]` one row per item of rows-expr; in the column expressions,
  `[:it]` is the row's item
- `[:section "Title" block ...]` a titled group (hidden when all its blocks are empty)
- `[:when condition block ...]` blocks shown only when condition has a value

For `:row` views, keep to `:headline`, `:badges` and a few short `:fields`.

## Expressions

Values: strings, numbers, `true`, `false`, `nil`. Lists (vectors without a keyword first) evaluate each item.

- `[:attr :ns/a]` the attribute's value (references give the target's label); `[:attrs :ns/a]` all values
- `[:var :name]` a value from `:vars`; `[:it]` the current item in `:each`, `:filter` or a table column;
  `[:let [:a expr :b expr] body]` local values
- Text: `[:re "pattern" x]` first match (group 1 if the pattern has groups, else the whole match;
  a third argument picks the group), `[:re-all "pattern" x]` all matches as a list,
  `[:matches "pattern" x]` true/false, `[:replace "pattern" "replacement" x]` (`$1` refers to groups),
  `[:split "pattern" x]`, `[:str a b ...]` joins texts (empty parts left out),
  `[:join list ", "]`, `[:upper x]`, `[:lower x]`, `[:trim x]`, `[:pad x 2]` left-pads with zeros
- `[:lookup {"key" "value" ...} x default]` translates codes to words
- Numbers: `[:num x]` parses `"12"`, `"-3.5"`, `"1,5"`; `[:+ a b]` `[:- a b]` `[:* a b]` `[:/ a b]`
  (`[:+ list]` sums a list),
  `[:round x digits]`, `[:min ...]` `[:max ...]` (of arguments or of one list), `[:count list]`
- Lists: `[:each list expr]` (expr uses `[:it]`), `[:filter list condition]`, `[:first list]`,
  `[:last list]`, `[:nth list i]`, `[:distinct list]`
- Conditions: `[:if c then else]`, `[:cond c1 v1 c2 v2 :else v]`, `[:= a b]`, `[:not= a b]`,
  `[:< a b]` `[:<= a b]` `[:> a b]` `[:>= a b]` (numbers), `[:and ...]`, `[:or ...]`, `[:not x]`,
  `[:some x]` (has a value: not nil, false, empty text or empty list)
- `[:time x "yyyy-MM-dd HH:mm" "Europe/Oslo"]` formats a date attribute or ISO timestamp (zone optional, UTC default)

Anything that can't be computed (no match, missing attribute, a number that isn't one) is `nil`, and
operations on `nil` give `nil`, so fields and badges with nothing to show simply disappear.

## Limits

Patterns up to 400 characters, texts up to 5000 characters, lists up to 200 items, nesting up to 60 levels.

## Example

```
{:type :forecast/Forecast
 :context :detail
 :vars [:t [:attr :forecast/temperature]]
 :blocks [[:headline [:time [:attr :forecast/time] "EEEE HH:mm" "Europe/Oslo"]]
          [:badges [:badge [:if [:< [:var :t] 0] "Frost"] "info"]]
          [:fields ["Temperature" [:if [:some [:var :t]] [:str [:round [:var :t] 1] " °C"]]]
                   ["Wind" [:str [:attr :forecast/wind-speed] " m/s"]]]]}
```
