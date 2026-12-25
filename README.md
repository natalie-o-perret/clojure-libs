# clojure-libs

Clojure ports of the protocol, SQL, structured-data, OpenAPI and functional
libraries in [go-libs](https://github.com/natalie-o-perret/go-libs).

The port targets behaviour, not Go syntax. Clojure's persistent collections,
lazy sequences, transducers and threading macros replace the corresponding
Go wrappers. JVM libraries supply established codecs and transports where useful.

## Modules

Each directory has its own `deps.edn` and can be used independently.

| Directory | Scope |
| --- | --- |
| [functionalish](functionalish) | Option, result, validation and sequence operations |
| [data](data) | Codecs, traversal, anonymisation, barcodes and rendering |
| [sql](sql) | Explicit JDBC column mapping, queries and transactions |
| [api-docs](api-docs) | OpenAPI 3.1, HTTP routing and documentation UIs |
| [protocols/ftp](protocols/ftp) | FTP and FTPS |
| [protocols/irc](protocols/irc) | IRC messages, clients, servers and bouncers |
| [protocols/sftp](protocols/sftp) | SFTP framing, clients, server subsystems and SSH daemon |
| [protocols/torrent](protocols/torrent) | BEP 3 BitTorrent |

See [PORTING.md](PORTING.md) and each module's README for compatibility details
and remaining work. This is a staged port, not a claim of complete Go parity.

## Requirements

Clojure CLI and Java 21 or newer. Dependencies are pinned in each `deps.edn`.

## Use a module

For a local checkout, add only the module you need to your application's `deps.edn`:

```clojure
{:deps {org.clojure/clojure {:mvn/version "1.12.7"}
        clojure-libs/data {:local/root "../clojure-libs/data"}}}
```

```clojure
(require '[clojure-libs.data.json :as json])
(json/unmarshal "{\"hello\":\"world\"}")
;; => {"hello" "world"}
```

Adjust the checkout path to your directory layout. For a Git dependency, pin the
latest code checkpoint's full commit SHA:

```clojure
{:deps {org.clojure/clojure {:mvn/version "1.12.7"}
        clojure-libs/data
        {:git/url "https://github.com/natalie-o-perret/clojure-libs.git"
         :git/sha "e2534fe2b5a2bf1e8ee3278db58cde7f50bd33b1"
         :deps/root "data"}}}
```

## Development

From the repository root:

```sh
clojure -M:fmt-check
clojure -M:lint
clojure -M:check
clojure -M:test
```

`check` loads every production namespace. Clojure does not have a static
typecheck step. `clojure -M:fmt` applies the same formatter used by CI.

Each module can also run its tests on its own:

```sh
cd functionalish
clojure -M:test
```

The root `deps.edn` links the modules through local dependencies. Runtime
module dependencies do not include development tooling.

[JMH benchmarks](bench/README.md) measure runtime and allocations. PR checks
compare base/head on the same runner and publish an informational job summary.

## Licence

MIT, like the Go source. Third-party dependencies and bundled UI assets retain
their own licences. See [the UI notices](api-docs/THIRD_PARTY_NOTICES.md).
