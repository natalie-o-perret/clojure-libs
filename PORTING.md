# Porting status

Reference: [go-libs at 71d13e4](https://github.com/natalie-o-perret/go-libs/tree/71d13e4567caa8d5edbb2cd3ec5382b40a54f0f7).

This document records the staged port's scope. A module being present does not
mean every Go API, command, wire extension or formatting choice is identical.
Each module's README describes its supported surface and limitations.

## Language adaptations

- Persistent maps, vectors, lists and sets replace Go collection wrappers.
- Core lazy sequences and transducers replace fluent generic sequence methods.
- Threading macros replace fixed-arity pipe helpers.
- Explicit tagged values retain option/result distinctions, including present `nil`.
- Data schemas replace Go struct reflection for OpenAPI.
- JDBC replaces `database/sql`. Resource-backed queries must close on early exit.
- SFTP accepts already-authorised streams. Transport authentication remains separate.

## Functional libraries and data

- Functional helpers cover explicit options, results, accumulating validation,
  sequence additions, cancellable sequential tasks and bounded ordered parallel
  operations. Native collections and macros replace Go-only wrappers. Context
  deadlines, unsigned arithmetic and Go iterator caching semantics are not copied.
- Data covers traversal, JSON/YAML/TOML/XML codecs, identifier anonymisation,
  barcode images and pretty rendering. YAML formatting is value-based, scalar
  resolution follows YAML 1.1, and aliases are rejected. XML uses document trees
  and rejects DTDs. Stream decoders are bounded but buffered, not incremental.
- Pretty output is deterministic, not byte-identical to Go's terminal renderer.
  Anonymisation only covers identifier-shaped values, not complete redaction.

## SQL and OpenAPI

- SQL has explicit column bindings, parameterised execution, eager and reducible
  queries, and transactions. Reduction closes cursors on early exit and errors.
  Missing rows return `nil`, JDBC errors throw, and result-based rollback uses
  an explicit predicate. Pools, retries and nested transactions stay external.
- OpenAPI uses explicit JSON Schema maps, a synchronous Ring router and a static
  EDN-to-JSON CLI. Go reflection and framework adapters become ordinary data and
  Ring adapters. Required inputs and decoding are enforced, schema constraints
  and authentication need application hooks or middleware.
- Scalar and Swagger pages use pinned CDN assets or caller-supplied asset URLs.
  Bundled offline assets and executable UI extensions are not ported. Generated
  HTML is tested for escaping. Both pages were rendered locally in headless
  Chromium with the example OpenAPI document.

## FTP and FTPS

- Wire helpers, FTP/FTPS clients, rooted authenticated servers, TOML configuration
  and `ftpd` are available through Commons Net and Apache FtpServer.
- Explicit and implicit FTPS tests transfer encrypted data and reject untrusted
  certificates, wrong hostnames, plaintext authentication and clear data channels.
- Servers permit passive transfers only. Custom authentication callbacks and
  graceful session draining are not ported. Root confinement assumes
  trusted local filesystem administration, it is not an OS sandbox.

## SFTP

- Bounded v3 framing, binary attributes, stream/channel clients, subsystem servers
  and a confined POSIX backend are available. Tests use local pipes and channels.
- The CLI is a raw stdin/stdout subsystem, not an SSH daemon. The embedding
  transport must authenticate callers and verify hosts. No SSH connections were
  used for verification.
- Client requests are serialised. Cancellation and deadlines belong to the
  transport. The backend requires `SecureDirectoryStream`, rejects symlink
  following, and implements non-recursive mkdir/rmdir and no-overwrite rename.
- Creation only applies permissions. Numeric ownership and full fstat attributes
  are not ported. Setstat, fsetstat, realpath, readlink, symlink and extensions
  remain unsupported, as in the upstream server. Keep the root and its private
  staging directory stable while serving.
- Append coordination covers sessions sharing one backend, not independent
  backends or unrelated host writers.

## BitTorrent

- Binary-safe bencode, bitfields, exact-byte info hashes, metainfo, HTTP trackers,
  peer messages, piece verification, downloads and the CLI are available.
- Single-file and multi-file CLI tests use synthetic loopback trackers and peers.
  Output is verified in private staging paths before an atomic move. Existing
  destinations are rejected. Output directories must remain private and stable.
- As upstream, magnets, UDP trackers, DHT, peer exchange, resume and seeding are
  not implemented. Cancellation is cooperative. Public swarms are not tested.

## IRC

- Messages, modes, history, TCP/TLS clients, a standalone server, account-isolated
  bouncers, active DCC/XDCC, EDN/TOML configuration and all three CLIs are available.
- Clients support PLAIN, EXTERNAL, SCRAM-SHA-256 and SCRAM-SHA-512 through established
  SCRAM code and JDK primitives. The server supports PLAIN with explicit transport
  policy. TLS verification is mandatory, plaintext credentials require opt-in.
- Advanced server administration and IRCv3 extensions, full capability bridging
  and advanced DCC negotiation remain unported. Server authentication is PLAIN-only
  and history is in memory. The module README contains the command-by-command
  parity matrix.
- This checkpoint is not a production-hardened ircd. Public-network interoperability,
  flood/load behaviour and production deployment have not been verified.

## Verification

Tests run both together and with each module's own dependency graph. Network
integration tests use disposable local services, not public protocol servers.
Passing these tests does not establish full standards conformance or production
hardening. The Go test suite is a behavioural reference, not a Clojure test suite.
