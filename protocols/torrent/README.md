# Torrent

Clojure port of `go-libs/protocols/torrent` at
`71d13e4567caa8d5edbb2cd3ec5382b40a54f0f7`.
Requires Clojure 1.12.7 and JDK 17 or newer. No runtime dependencies beyond Clojure and the JDK.

## Namespaces

All namespaces start with `clojure-libs.protocols.torrent.`.

| Namespace | API |
| --- | --- |
| `bencode` | `encode`, `decode`, `decode-document`, `lookup`, `key`, `text`, `bytes` |
| `bitfield` | `create`, `has?`, `set!`, `count`, `validate` |
| `metainfo` | `decode`, `validate`, `validate-info`, `total-length`, `trackers`, `sha1`, `hash-string` |
| `tracker` | `announce`, `announce-url`, `parse-response`, `peer-address` |
| `peer` | Handshakes, framed messages, have, request, cancel and piece payloads |
| `piece` | `create`, `next-request!`, `reset-requests!`, `store!`, `complete?`, `verified-data` |
| `download` | `download!` to a positional writer callback |
| `output` | `download!` to a file or directory |
| `cli` | `info` and `download` commands |

```clojure
(require '[clojure.java.io :as io]
         '[clojure-libs.protocols.torrent.metainfo :as metainfo]
         '[clojure-libs.protocols.torrent.output :as output])

(def meta
  (with-open [input (io/input-stream "sample.torrent")]
    (metainfo/decode input)))

(:name (:info meta))
(metainfo/hash-string (:info-hash meta))
(metainfo/trackers meta)

;; Only download content you are authorised to access.
(output/download! meta "new-output-path" {:timeout-ms 30000})
```

Single-file output is a file. Multi-file output is a directory containing the
metainfo file paths, without adding another copy of the torrent name.
The destination's parent directory must already exist.

`download/download!` calls `(write-at! byte-array offset)` only after a piece
passes verification. The callback must write all bytes or throw.
It returns `{:bytes total :pieces count}`. `output/download!` also returns
`:destination`. Options include `:timeout-ms`, a 20-byte `:peer-id`, and a
zero-argument `:cancelled?` predicate. Cancellation is checked between network
operations, not as an immediate interrupt of a blocked tracker request.

### Binary bencode

Decoded byte strings are byte arrays. Decoded dictionary keys are immutable
vectors of unsigned octets. This preserves arbitrary bytes without treating
binary data as Unicode. `lookup` converts a UTF-8 string key for convenience.
The encoder accepts string, byte-array or octet-vector dictionary keys and
sorts them lexicographically by unsigned bytes, including prefix ordering.
String values are encoded as UTF-8. Use byte arrays for binary values.

```clojure
(require '[clojure-libs.protocols.torrent.bencode :as b])

(def decoded (b/decode (b/encode {"payload" (byte-array [0 -1 32])})))
(vec (b/lookup decoded "payload")) ; => [0 -1 32]
(b/text (b/decode "4:spam"))       ; => "spam"
(get (b/decode (b/encode {[255] 42})) [255]) ; => 42
```

Integers are signed 64-bit values. Noncanonical integers and lengths, unsorted
or duplicate dictionary keys, trailing data and nesting above 64 levels fail.
Metainfo and default bencode inputs are capped at 64 MiB. Metainfo hashes the
exact original `info` dictionary bytes, including unknown binary keys.
UTF-8 decoding is strict for names, paths and textual metadata.

### Tracker and peer APIs

```clojure
(require '[clojure-libs.protocols.torrent.download :as download]
         '[clojure-libs.protocols.torrent.tracker :as tracker])

(tracker/announce
 (first (metainfo/trackers meta))
 {:info-hash (:info-hash meta) :peer-id (download/new-peer-id)
  :port 6881 :uploaded 0 :downloaded 0
  :left (metainfo/total-length (:info meta)) :event "started" :numwant 50})
```

Announce hashes and peer IDs are percent-encoded directly from their bytes.
Existing tracker query parameters are preserved. Responses support compact
IPv4 peers and dictionary peers with IPv4, IPv6 or DNS hosts, capped at 50.
HTTP errors, tracker failures, malformed peers and responses over 4 MiB fail.
Announce timeouts cover connection setup, headers and the entire response body.
Timed-out or interrupted requests are cancelled, including trickled responses.
Redirects are not followed. Announce events are started, completed and stopped.

Peer messages use keyword IDs such as `:request`, `:piece` and `:bitfield`.
`read-message` returns nil for a keepalive. `write-message` accepts nil to send
one. Handshakes are 68 bytes. Request and cancel payloads are 12 bytes.
Piece payloads contain an 8-byte index/offset header and 1 to 16384 data bytes.
Frames are capped at 4 MiB and standard message payload lengths are checked.
The downloader pipelines up to 5 requests and retries outstanding blocks after
a choke. Keepalives and trickled frames do not extend the piece progress deadline.

## CLI and local demo

Run from this module directory:

```sh
clojure -M:cli info sample.torrent
clojure -M:cli download -o new-output-path sample.torrent
clojure -M:test
```

The reusable fixture runs a real CLI subprocess against an in-memory tracker
and peer bound only to `127.0.0.1`. It covers both single-file and multi-file
downloads. It never fetches external content. Give it a new, empty directory:

```sh
demo_dir=$(mktemp -d "${TMPDIR:-/tmp}/torrent-demo.XXXXXX")
clojure -M:demo "$demo_dir"
```

The fixture prints the exact CLI commands and output. It leaves the generated
`.torrent` files and verified downloads in that directory for inspection.

## Safety and parity limits

- Supports BEP 3 HTTP(S) tracker downloads and BEP 23 compact IPv4 peers.
- As upstream, there are no magnets, UDP trackers, DHT, peer exchange, resume
  or seeding. There is no BEP 10 extension negotiation or compact IPv6 peer list.
- Connections and pieces are processed sequentially, with per-peer request
  pipelining and failover across discovered peers and tracker URLs. There is no
  continuous swarm scheduler or periodic tracker refresh.
- Piece buffers and metainfo are capped at 64 MiB. Paths reject traversal,
  separators, control bytes, ambiguous trailing dots/spaces and file/directory
  conflicts. Existing destinations and `.part` paths are not reused.
- Output uses a private `.part` file or directory, verifies each piece before
  writing, then rechecks stored hashes and sizes before an atomic move.
  Symlink parents and changed staging file identities are rejected. Normal
  failures remove the newly created staging tree, without following symlinks.
  Cleanup is registered before staging starts and prevents further creation
  after cleanup. JVM shutdown hooks clean staging output on normal CLI
  termination, including SIGTERM. Forced termination such as SIGKILL can leave `.part` output.
  There is no resume support.
- Use a private output directory that other processes do not mutate.
  Standard JDK atomic moves have no portable no-replace flag. The final
  existence check cannot prevent another process racing the move, or a
  hostile process swapping parent directories between filesystem operations.
  This is not a race-proof filesystem sandbox. Unsupported atomic moves fail
  rather than falling back to non-atomic publication.
- SHA-1 is used only through JDK `MessageDigest` for BEP 3 compatibility.
  It verifies the hashes supplied by the metainfo, not the publisher's identity.
- Tests use local HTTP and TCP fixtures, including binary encoding, malformed
  wire data, hash tampering, traversal, symlinks, failover and actual CLI runs.
  Public tracker interoperability and forced-kill cleanup are not tested.

MIT licensed. See `LICENSE`.
