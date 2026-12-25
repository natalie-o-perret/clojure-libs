# data

Clojure port of `go-libs/data` at `71d13e4567caa8d5edbb2cd3ec5382b40a54f0f7`.
Requires Clojure 1.12.7 and Java 17 or newer. Dependencies are pinned in `deps.edn`.

## Use

Add this module with `clojure-libs/data {:local/root "path/to/clojure-libs/data"}`
in your project's `:deps`.

```clojure
(require '[clojure-libs.data :as data]
         '[clojure-libs.data.json :as json]
         '[clojure-libs.data.anonymize :as anonymize]
         '[clojure-libs.data.pretty :as pretty])

(def value (json/unmarshal "{\"id\":\"item-123\",\"items\":[1,2]}"))
(data/walk value (fn [path child] (println path child)))
(data/transform value (fn [_ child] (if (number? child) (inc child) child)))
(anonymize/identifiers value)
(pretty/render value)
```

`walk` is pre-order. `transform` is post-order and does not mutate its input.
Both descend into Clojure maps and vectors only, sort map keys lexically and
visit vectors in index order. Root paths are `[]`. Exceptions propagate unchanged.
Shared persistent containers are visited at every occurrence.

## Namespaces

| Namespace | Public functions |
| --- | --- |
| `clojure-libs.data` | `walk`, `transform`, `sorted-keys` |
| `clojure-libs.data.json` | `marshal`, `unmarshal`, `format`, `compact`, `valid?`, `new-encoder`, `new-decoder` |
| `clojure-libs.data.yaml` | Codec functions above except `compact`, plus `documents` |
| `clojure-libs.data.toml` | Codec functions above except `compact` |
| `clojure-libs.data.xml` | Codec functions above except `compact` |
| `clojure-libs.data.anonymize` | `identifiers`, `identifier-name?` |
| `clojure-libs.data.barcode` | `encode`, `decode`, `dimension`, `formats` |
| `clojure-libs.data.pretty` | `render`, `tree`, `table`, `title` |

`clojure-libs.data.internal` contains shared codec plumbing, not a supported API.

## Codecs and streams

`marshal` and `format` return strings. Parsers accept strings, UTF-8 byte arrays,
`Reader` or `InputStream`. Encoders accept `Writer` or `OutputStream`. Object keys
may be strings or keywords. Decoded keys are strings. YAML mappings with non-string
keys are rejected. Duplicate encoded key names are rejected. Unsupported values,
including ratios and nonstandard numeric classes, raise exceptions.

JSON uses Jackson, YAML uses SnakeYAML's `SafeConstructor`, TOML uses NightConfig,
and XML uses the JDK's hardened DOM parser. JSON formatting uses two spaces,
sorts keys, preserves numeric tokens and does not HTML-escape text. JSON compacting
preserves key order and number spelling. Decimal decoding uses `BigDecimal` rather
than a lossy floating-point conversion. TOML retains `java.time` values and arrays
of tables. Empty TOML formats as a newline.

```clojure
(require '[clojure-libs.data.yaml :as yaml])
(def output (java.io.StringWriter.))
(def encode (yaml/new-encoder output))
(encode {"one" 1})
(encode {"two" 2})
(def decode (yaml/new-decoder (str output)))
(decode) ; => {"one" 1}
(decode) ; => {"two" 2}
(decode) ; => :clojure-libs.data.internal/eof
```

Each codec exports `eof`. Decoders are zero-argument functions. Encoders take one
value, flush output and never close caller-owned streams. JSON reads consecutive
values. YAML reads documents separated by `---`. XML reads consecutive elements.
TOML reads one whole document.
YAML and XML stream constructors validate the entire buffered input before returning.

JSON `new-decoder` reads `Reader` and `InputStream` inputs lazily and incrementally,
without a total-stream cap. Each decode permits 8,388,608 UTF-16 characters,
including separators, plus up to 4,096 characters of read-ahead. UTF-8 byte and
character buffers are each 4,096 units. Depth is capped at 100, number tokens at
1,000 characters and field names at 50,000. Strings and byte arrays retain the
whole-input 8 Mi character cap, as do the other codecs' buffered inputs.
Malformed UTF-8, parse errors and I/O errors are terminal for that decoder.
Repeated EOF returns `eof`. Caller-owned inputs stay open, but read-ahead can
consume bytes belonging to later values.

YAML `unmarshal` requires one document. Use `documents` to decode a complete stream
or `new-decoder` to consume its documents individually. `valid?` and `format` check
the whole stream. Formatting retains comments, mapping order, flow collections,
quoted scalars and literal or folded block styles instead of re-encoding values.
Empty documents format as `null`. Aliases, duplicate mapping keys and custom tags
are rejected.
YAML nesting is capped at 50 and each stream at 250000 syntax tokens.
XML DTDs, external entities, schemas and XInclude are
disabled. XML nesting is capped at 100 and attributes at 1000 per element. JSON
nesting is capped at 100. Input limits also apply to strings and byte arrays.

YAML untyped values use Go-style resolution: `yes`, `no`, `on` and `off` stay strings,
while `true`, `True`, `TRUE` and the corresponding false forms become booleans.
Sexagesimal values such as `1:20` stay strings. Both `0o77` and `0777` decode as octal,
and `08` and `1e3` decode as floating-point values. Untyped quoted values remain strings.
Dates and supported timestamps are calendar-checked. Explicit scalar tags must
agree with their values. Unquoted legacy boolean words are valid string keys.
Signed 64-bit integers decode as `Long`, unsigned values above that range as
`BigInteger`. Decimal integer overflow follows the float64 fallback, then stays a
string if out of float64 range. Overflow with a `0b`, `0o` or `0x` prefix stays a
string. `%YAML` directives must specify `1.1`. Named tag handles are scoped to one
document and can be redeclared independently in later documents.

Timestamps decode as Date-compatible `java.sql.Timestamp` values with nanosecond
precision. Their numeric timezone offset is available at
`:clojure-libs.data.yaml/offset-seconds` in `meta` and survives marshaling.
Longer fractional seconds truncate to nanoseconds. UTF-8 `!!binary` data decodes as
a string, other binary data as a byte array. Byte arrays marshal as `!!binary`.

XML uses an immutable document tree, preserving ordered mixed content:

```clojure
(require '[clojure-libs.data.xml :as xml])
(xml/unmarshal "<p>Hello <b>world</b>!</p>")
; => {:type :document, :declaration? false,
;     :content [{:tag "p", :attrs {},
;                :content ["Hello " {:tag "b", :attrs {}, :content ["world"]} "!"]}]}
(xml/marshal {:tag "item" :attrs {"id" "7"} :content ["text"]})
```

Comments, processing instructions and CDATA have `:comment`, `:pi` and `:cdata`
nodes. Lexical namespace prefixes are retained. XML formatting indents element-only
content with two spaces, preserves mixed content and honours `xml:space`. Marshaling
validates names and node delimiters before rendering. Character-reference carriage
returns retain their values. Stream decoders reject CDATA outside elements.

## Identifiers

`identifiers` recognises `id`, `organization_id`, `requestId`, UUIDs and hexadecimal
strings of at least 16 characters, including identifier-shaped object keys.
Repeated typed identifiers share a replacement within each call. Replacements use
`SecureRandom`. Letter case, digit positions, separators, numeric classes and
integral-number digit lengths and decimal scales are retained. Negative identifiers
never become zero. Fractional and non-finite numbers stay
unchanged. Collisions and shape-shortening zero replacements retry at most 1024
times. Equal typed decimals share one numeric replacement across scales. If exact
scale restoration is impossible or changes the integral digit shape, anonymisation
fails instead of splitting references. Exhausted small identifier spaces and object
key collisions also raise exceptions.
Integral decimal identifiers reject scales above 1000 to bound coefficient expansion.

This is not complete privacy redaction. Names, email addresses, secrets and free
text still need separate handling.

## Barcodes and rendering

```clojure
(require '[clojure-libs.data.barcode :as barcode])
(def image (barcode/encode "hello" :qr-code 160 160))
(select-keys (barcode/decode image) [:text :format])
; => {:text "hello", :format :qr-code}
```

ZXing encodes `:codabar`, `:code39`, `:code93`, `:code128`, `:data-matrix`, `:ean8`,
`:ean13`, `:itf`, `:qr-code` and `:upca`. Decoding additionally supports `:aztec` and
`:rss14`. Results contain `:text`, `:bytes` and `:format`. Images are
`BufferedImage` values, suitable for `ImageIO`. Requested, intrinsic and actual
dimensions are checked against 16384 per side and 16 Mi pixels in total. Intrinsic
size is checked before scaling or allocating the image. Contents are capped at
16384 characters to bound intrinsic encoding work.

`pretty/render` returns a deterministic tree, rounded table or indented JSON
fallback. `(pretty/render writer value)` writes the result. It retains row order,
extracts repeated scalar columns, infers byte columns and wraps table cells at
48 characters. Terminal controls in values and headings are escaped, including
escape sequences and C1 controls. `tree` and `table` expose those renderings directly.

## Parity limits

- YAML output can differ in blank lines, comment or sequence indentation and
  document marker layout. Scalar values, comments, explicit tags, quoting and
  flow/block styles are retained, with Go-compatible multiline/tab normalisation.
- JVM values do not expose Go's integer types or `time.Time` location objects.
  Unsigned integers use `BigInteger`, timestamp offsets use metadata, and non-UTF-8
  Go byte strings use byte arrays rather than replacement characters. Programmatic
  integer inputs outside the signed/unsigned 64-bit range are rejected. Clojure
  decimal inputs use float64 rounding. These are value-representation differences,
  not permission to change source scalars during formatting.
- YAML aliases and XML DTDs are deliberately unsupported. YAML duplicate keys fail
  validation. YAML `unmarshal` rejects extra documents instead of ignoring them.
- XML uses document trees rather than Go struct tags. Attribute order is sorted,
  empty elements use explicit closing tags and XML declarations normalise to UTF-8
  version 1.0. Entity spelling and source attribute order are not retained.
- Stream helpers are functions, not upstream configurable encoder or decoder
  objects. Only JSON decodes Readers and InputStreams incrementally. Go-specific
  encoder options and typed-struct decoding have no direct equivalent here.
- Traversal does not inspect mutable Java maps or lists. Clojure persistent maps
  and vectors cannot directly contain themselves, so there is no Go cycle-error API.
- Pretty output follows the source's layout policies but is not a byte-for-byte
  replacement for go-pretty. Unicode terminal display widths and ANSI escape
  sequences are not measured specially.

## Test

```sh
clojure -M:test
```

MIT licensed. See `LICENSE`.
