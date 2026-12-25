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
- SFTP's stream subsystem stays transport-independent. An optional established
  SSH server adapter handles daemon authentication and channel lifecycle.

## Functional libraries and data

- Functional helpers cover explicit options, results, accumulating validation,
  sequence additions, cancellable sequential tasks and bounded ordered parallel
  operations. Cancellation tokens accept cooperative Instant/Duration deadlines,
  with stable causes and no background scheduler. Native collections and macros
  replace Go-only wrappers. Parent contexts, unsigned arithmetic and Go iterator
  caching semantics are not copied.
- Data covers traversal, JSON/YAML/TOML/XML codecs, identifier anonymisation,
  barcode images and pretty rendering. YAML formatting preserves nodes, comments,
  ordering and scalar styles, with Go-style scalar resolution. Aliases are rejected.
  XML uses document trees and rejects DTDs. JSON Reader/InputStream decoders are
  lazy and incremental with per-value limits and terminal errors. Other codecs
  still buffer bounded input before decoding.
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
- Scalar and Swagger serve the upstream's bundled browser assets from classpath
  resources, including their third-party notices. Explicit CDN/self-hosted URLs
  remain available. Mount paths, asset caching and data-only Swagger request
  headers are supported. Both pages rendered at application subpaths in headless
  Chromium with external DNS blocked. Arbitrary executable UI extensions remain
  application-owned, rather than accepting raw scripts or templates as options.

## FTP and FTPS

- Wire helpers, FTP/FTPS clients, rooted authenticated servers, TOML configuration
  and `ftpd` are available through Commons Net and Apache FtpServer.
- Explicit and implicit FTPS tests transfer encrypted data and reject untrusted
  certificates, wrong hostnames, plaintext authentication and clear data channels.
- Custom Apache authentication/filesystem providers are supported, and active
  transfers are opt-in with client-IP and unprivileged-port checks. Graceful
  shutdown refuses new clients and drains existing sessions until its deadline.
  Forced expiry can leave partial uploads. Default native root confinement assumes
  trusted local filesystem administration, it is not an OS sandbox. Custom
  filesystems own their confinement. Go-style pre-bound listeners and separate
  read/write deadlines are replaced by the Apache listener and idle timeout.

## SFTP

- Bounded v3 framing, binary attributes, stream/channel clients, subsystem servers
  and a confined POSIX backend are available. Tests use local pipes and channels.
- The raw stdin/stdout subsystem remains available. A separate Apache MINA SSHD
  daemon provides named-user authentication, existing host-key loading and managed
  SFTP-only channels. Shell, exec and forwarding are disabled. The stream client
  still needs an embedding transport that authenticates callers and verifies hosts.
- Daemon tests call authentication/key providers directly and drive actual MINA
  Command objects over local duplex streams. Listener and CLI lifecycle tests make
  no connections. SSH handshake, authentication exchange and external
  interoperability remain unverified. No SSH connections were used.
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
  bouncers, active/passive DCC/XDCC, EDN/TOML configuration and all three CLIs are
  available.
- Clients support PLAIN, EXTERNAL, SCRAM-SHA-256 and SCRAM-SHA-512 through established
  SCRAM code and JDK primitives. The server supports PLAIN with explicit transport
  policy. TLS verification is mandatory, plaintext credentials require opt-in.
- Server administration, role/user modes, expanded queries and the upstream's 19
  concrete IRCv3 capabilities are implemented, with conditional SASL and STS.
  Bouncers bridge notifications, batch and extended JOIN data per downstream,
  retain JOIN keys, optionally connect eagerly and answer CHATHISTORY TARGETS.
  DCC supports owned passive tokens, RESUME/ACCEPT and signed-64-bit sizes with
  wrapping ACK validation. IPv6 DCC is unsupported. Server authentication remains
  PLAIN-only and history stays in memory. The module README contains the
  command-by-command parity matrix and intentional language adaptations.
- This checkpoint is not a production-hardened ircd. Public-network interoperability,
  flood/load behaviour and production deployment have not been verified.

## Verification

Tests run both together and with each module's own dependency graph. Network
integration tests use disposable local services, not public protocol servers.
Passing these tests does not establish full standards conformance or production
hardening. The Go test suite is a behavioural reference, not a Clojure test suite.
