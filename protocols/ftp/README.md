# FTP and FTPS

Clojure port of `natalie-o-perret/go-libs/protocols/ftp` at
`71d13e4567caa8d5edbb2cd3ec5382b40a54f0f7`.
Uses Apache Commons Net 3.13.0, Apache FtpServer 1.2.1, and tomlj 1.1.1.
Requires Clojure 1.12.7 and Java 17 or newer.

## Client

```clojure
(require '[clojure.java.io :as io]
         '[clojure-libs.protocols.ftp.client :as ftp])

(ftp/with-client [client {:host "ftp.example.com"
                          :tls :explicit
                          :user "alice"
                          :password (System/getenv "FTP_PASSWORD")}]
  (ftp/list-files client)
  (with-open [input (io/input-stream "local.txt")]
    (ftp/upload! client "remote.txt" input))
  (with-open [output (io/output-stream "download.txt")]
    (ftp/download! client "remote.txt" output)))
```

`:tls :implicit` selects implicit FTPS, default port 990.
Omit `:tls` for plain FTP, default port 21. Plain FTP exposes passwords and data.
FTPS verifies the certificate chain and hostname on control and data connections,
uses TLS 1.2 or newer, and negotiates `PBSZ 0` and `PROT P`.
Private CAs can supply a trusted `javax.net.ssl.SSLContext` as `:ssl-context`.
There is no insecure verification option.

`connect` returns a Commons Net `FTPClient` or `FTPSClient`.
Omitting `:user` leaves it unauthenticated. Call `login!` afterwards.
Binary transfers and passive mode are the defaults. Clients are not thread-safe.
`close!` closes the control connection. Upload and download leave caller streams open.
Use the returned Java object for advanced Commons Net operations.

Client helpers include `pwd`, `cwd!`, `cdup!`, `mkdir!`, `rmdir!`, `delete!`,
`rename!`, `upload!`, `download!`, `list-files`, `mlsd`, `size`, `mdtm`,
`features`, `supports?`, `noop!`, `command!`, and `reply`.
`upload!` accepts `{:append? true}`. `download!` accepts `{:offset 123}`.
Listings return maps with `:name`, `:size`, `:directory?`, `:modified`, `:owner`, and `:group`.
Timeout options are `:connect-timeout-ms`, `:read-timeout-ms`, and `:data-timeout-ms`.
`:disable-epsv? true` selects PASV on IPv4.
Rejected operations throw `ExceptionInfo` containing `:reply`. Network and TLS errors
retain the JVM exception type. `command!` returns raw replies except where Commons Net
throws a TLS exception. Do not log passwords or raw `PASS` commands.

## Embedded server

```clojure
(require '[clojure-libs.protocols.ftp.server :as server])

(with-open [running (server/start!
                     {:root "/srv/ftp"
                      :port 0
                      :users [{:name "alice"
                               :password (System/getenv "FTP_PASSWORD")
                               :home "."
                               :write? true}]})]
  (server/address running))
```

Keep the `with-open` scope around the work that needs the server.
`start!` binds immediately. `:port 0` requests an ephemeral port.
`address` returns `{:host ... :port ...}`. `stop!` is idempotent and closes active sessions.
The default address is `127.0.0.1:2121`. `:listen "host:port"` is also accepted.

The root and user homes must already exist. User homes are relative to the root.
Names are case-insensitive. Empty passwords, anonymous users, and duplicate names
are rejected. Users are read-only unless `:write? true` is explicit.
Symlink access is disabled, including directory listing entries.
Keep the root under trusted local control. These checks are not an OS sandbox and
do not protect against local filesystem races or administrator-created hard links.
Run the process under a restricted OS account.

For FTPS, add `:tls {:mode :explicit :keystore "/path/server.p12"
:password "keystore-secret" :type "PKCS12"}`. `:implicit` is also supported.
TLS-enabled servers reject plaintext login, clear data transfers, and `CCC`.
Other options include `:name`, `:banner`, `:welcome-message`, `:max-connections`,
`:idle-timeout-seconds`, `:passive-port-start`, and `:passive-port-end`.
Active data connections are disabled to avoid FTP bounce attacks.

## TOML and ftpd

Create an existing directory and a private `ftpd.toml` file:

```toml
root = "/srv/ftp"

[server]
listen = "127.0.0.1:2121"
name = "my-ftp"
banner = "Welcome"
passive_port_start = 50000
passive_port_end = 50100

[[users]]
name = "alice"
password = "replace-with-a-long-secret"
home = "."
write = false
```

```sh
clojure -M:ftpd --config ftpd.toml
clojure -M:ftpd --config ftpd.toml --addr 127.0.0.1:2122 --root /srv/other
```

`config/parse` accepts a TOML string or Reader. `config/load-file` reads a file.
Unknown fields and malformed TOML are rejected. `[tls]` accepts `mode`, `keystore`,
`password`, and `type` with the same meaning as the server options.
Relative filesystem and keystore paths use the process working directory.
Credentials are plaintext in TOML and held in memory. Restrict file permissions.
The CLI requires `--config`, does not create an anonymous server, and stops on SIGTERM.

## Namespaces and parity

All namespaces start with `clojure-libs.protocols.ftp.`:

| Suffix | Purpose |
| --- | --- |
| `ftp` | Command/reply parsing and formatting, reply codes, PASV/EPSV and PORT/EPRT helpers |
| `client` | FTP and FTPS client operations |
| `client.ftps` | FTPS-only `connect`, explicit by default |
| `server` | Embedded server lifecycle |
| `server.auth` | Immutable static user manager |
| `server.fs` | Rooted Apache filesystem factory |
| `config` | TOML parsing |
| `ftpd` | CLI entry point |

Wire parsing supports RFC multiline replies, including unprefixed intermediate lines.
It rejects command injection, malformed codes, invalid ports, oversized lines, and
oversized multiline replies. Streaming replies use a `java.io.Reader` and require CRLF.
Wire helpers are independent of the Commons Net client parser.

This is not a Go API compatibility layer. There is no in-memory filesystem,
custom authentication callback, graceful session draining, or Go-style split data-stream
completion callback. Apache supplies the protocol engine and extension support.
The server exposes passive transfers only. Java interop supplies advanced client operations.

Run `clojure -M:test` from this directory. Tests use actual ephemeral loopback servers,
exercise the CLI process, upload/download/list/rename/mkdir, read-only permissions,
bad logins, root traversal, symlink escapes, and active-session shutdown.
Explicit and implicit FTPS both transfer real encrypted data with a generated local
certificate. Tests reject untrusted certificates, hostname mismatches, plaintext login,
and unprotected transfers. Certificate fixtures use the JDK's `keytool`.
No public server, NAT deployment, mutual TLS, or adversarial local filesystem race is tested.

MIT licensed. See `LICENSE`.
