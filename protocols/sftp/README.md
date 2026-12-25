# SFTP

Clojure port of `natalie-o-perret/go-libs/protocols/sftp` at
`71d13e4567caa8d5edbb2cd3ec5382b40a54f0f7`, using SFTP version 3.
Requires Clojure 1.12.7 and Java 17 or newer. The daemon uses Apache MINA SSHD
2.21.0, with its Ed25519 provider `net.i2p.crypto/eddsa` 0.3.0. No custom SSH or crypto.

## Namespaces

All names start with `clojure-libs.protocols.sftp.`:

| Namespace | Purpose |
| --- | --- |
| `wire` | Packet types, bounded framing, unsigned integers, binary strings and v3 attributes |
| `client` | Client, remote files, Java streams, transfers and directory operations |
| `server` | Subsystem handler over supplied streams or a `ByteChannel` |
| `backend` | Backend protocol and confined POSIX filesystem implementation |
| `main` | Stdin/stdout subsystem entry point |
| `daemon` | SFTP-only MINA SSHD server, authentication and managed subsystem factory |
| `daemon-main` | Daemon CLI with EDN and environment/file credentials |

## Client

Supply the input and output streams of an already established SFTP subsystem.
The client does not establish SSH sessions or verify hosts. Its transport provider
must do those things securely before handing over streams.

```clojure
(require '[clojure-libs.protocols.sftp.client :as sftp])

(with-open [client (sftp/connect subsystem-in subsystem-out)]
  (sftp/mkdir! client "/uploads")
  (sftp/upload! client "/uploads/data.bin" (byte-array [0 -1 -128]))
  (sftp/rename! client "/uploads/data.bin" "/uploads/done.bin")
  (println (sftp/stat client "/uploads/done.bin"))
  (println (sftp/read-dir client "/uploads")))
```

`connect` also accepts one established `java.nio.channels.ByteChannel`.
Closing the client closes its supplied streams or channel and releases a waiting
request. Calls from multiple threads are safe but requests are serialised.
One daemon reader thread belongs to each client. There are no per-request
deadlines or cancellation tokens. Configure transport timeouts if required.
Custom streams must support close or interruption to stop their underlying I/O.

`open`, `create`, `append` and `open-file` return `Closeable` remote files.
`read!` returns a byte array or nil at EOF. `write!` returns the byte count.
`read-at!`, `write-at!` and `seek!` support offsets. `input-stream` and
`output-stream` adapt a remote file to Java streams and close its handle.
`upload!` and `download!` use `clojure.java.io/copy` and close only the remote file.
They can leave a partial destination on failure, just like ordinary stream copies.

Remote errors are `ExceptionInfo` with numeric `:sftp/code`, `:message` and
`:language`. Protocol or transport errors close the client.

## Subsystem and filesystem

```clojure
(require '[clojure-libs.protocols.sftp.backend :as backend]
         '[clojure-libs.protocols.sftp.server :as server])

(with-open [fs (backend/filesystem "/srv/files")]
  (server/serve! fs subsystem-in subsystem-out))
```

`serve!` blocks until EOF or a fatal framing error. It closes the supplied
streams and all open file and directory handles, including on failure.
The caller owns the backend and must keep it open until its sessions finish.
Share one filesystem backend between sessions that use the same root.
Complete WRITE requests, including append EOF lookup and partial writes, are
serialised on that shared backend. Independent backends and host processes do
not share this coordination.

The root must already exist on a POSIX provider with `SecureDirectoryStream`.
Unsupported providers fail closed. Paths beginning with `/` are relative to the
virtual root, not the host root. Traversal components, NUL, backslashes and
symlink following are rejected. `lstat` and directory listings report final
symlinks without following them. Removing a final symlink unlinks only that link.
Files and directory traversal use pinned directory handles with no-follow opens.
Only regular files may be opened.

`mkdir!` stages an empty directory privately, then moves it through pinned
directory handles. Names starting with `.sftp-stage-` are reserved and hidden.
The backend removes its private staging directory on clean shutdown.
Do not move or replace the configured root or its staging directory while it is
running. Local administrators and processes with the server's own credentials
are trusted. Pre-existing hard links and mount points are not a sandbox boundary.
Keep sensitive hard links and mounts out of the served root.

`mkdir!` creates exactly one directory. `rmdir!` removes only an empty directory.
`rename!` rejects existing destinations instead of overwriting them.
The no-overwrite check is serialised within a shared backend, not atomic against
unrelated host processes. These are safer, standard v3 semantics rather than
the upstream recursive mkdir/rmdir behaviour.

## Wire contract and limits

- Frames are bounded to 1 MiB, including the packet type. Clean EOF is distinct
  from truncated headers or bodies. Outbound frames have the same bound.
- Binary strings are byte arrays. Text paths use strict UTF-8.
- uint32 uses non-negative longs. uint64 uses longs or big integers across its
  full range. The filesystem supports offsets through `Long/MAX_VALUE`.
- Each read or write is limited to 32 KiB. Transfers split larger buffers.
- Sessions allow 128 open handles. Readdir returns at most 64 entries per packet.
- Attributes use key presence, so zero size, uid, gid and timestamps survive.
  V3 flag `0x08` carries atime followed by mtime, both uint32 Unix seconds.
  Extended attribute pairs are binary. Unknown flags and trailing bytes fail.
- Correct v3 values include realpath 16, stat 17, rename 18 and readlink 19.
  NAME replies include the required entry count.

The filesystem reports size, POSIX type/permission bits, atime and mtime.
It honours creation permissions, but not ownership, size or timestamp changes.
Unsupported creation attributes return status 8 rather than being ignored.
`fstat` currently reports size only.

## SSH daemon

```clojure
(require '[clojure-libs.protocols.sftp.daemon :as daemon])

(def service
  (daemon/start! {:root "/srv/files"
                  :host "127.0.0.1" :port 2022
                  :host-key "/run/secrets/sftp-host-key"
                  :users {"alice" (System/getenv "SFTP_ALICE_PASSWORD")}}))
;; On application shutdown:
(.close service)
```

`start!` returns a `Closeable` daemon. `create-daemon` returns the same object
without binding a listener. Its `:server` is the configured MINA `SshServer`.
Both own one shared filesystem backend per daemon, keeping append coordination
across authenticated sessions. All users share that root and the server's OS
permissions, without per-user ACLs. Stop destroys active commands, waits for subsystem
threads, stops MINA and closes the backend. Destroy and channel disconnect also
close handles and streams. Exit callbacks run once, with 0 for EOF/destroy and
1 for malformed protocol or I/O failure.

Configuration requires `:root`, either `:host-key` or `:key-provider`, and explicit
authentication. Defaults are host `127.0.0.1` and port `2022`. Port 0 is supported.
`:users` is a username/password map, with passwords of 16..1024 characters.
Alternatively provide `:usernames #{"alice"}` and
`:authenticate (fn [username password session] ...)`, returning exactly true to
accept. Unknown users, anonymous/demo names, short passwords and callback errors
are rejected. There are no default credentials or anonymous/none authentication.
Password comparisons use the JDK's constant-time comparison, not a custom hash.

`host-key-provider` only loads existing owner-only regular files, never generates
or writes keys. Missing, invalid, public-only or undersized keys fail startup.
RSA keys require at least 2048 bits. ECDSA and Ed25519 are supported too.
For encrypted keys or external storage, supply a read-only MINA `KeyPairProvider`
as `:key-provider`. Keys are loaded once at startup with a nil session context.
MINA's generating host-key providers are rejected before loading.

`subsystem-factory` adapts a caller-owned backend into a `Closeable`
`SubsystemFactory`. The factory owns its commands, not that supplied backend.
It uses the existing `server/serve!`, not MINA's separate SFTP filesystem layer.
Shell, exec, agent/X11/TCP forwarding and non-session channels are disabled.
MINA supplies transport algorithms, with SHA-1 signatures/MACs removed and no
legacy-algorithm or host-verification bypass options.

## CLI and credentials

```sh
clojure -M:daemon --root /srv/files --host-key /run/secrets/sftp-host-key \
  --user alice --password-env SFTP_ALICE_PASSWORD --host 127.0.0.1 --port 2022
clojure -M:daemon --config /etc/sftp-daemon.edn
clojure -M:daemon --help
```

An EDN config can define several users:

```clojure
{:root "/srv/files" :host-key "/run/secrets/sftp-host-key"
 :host "127.0.0.1" :port 2022
 :users {"alice" {:password-env "SFTP_ALICE_PASSWORD"}
         "bob" {:password-file "/run/secrets/sftp-bob-password"}}}
```

Individual CLI options accept `--password-env` or `--password-file`, never a
password value. Configure environment variables through your service/secret
manager. Password files contain the plaintext secret, with one optional final
newline. They and host-key files must use mode 0600 or 0400 and cannot be symlinks.
Use long, unique secrets and keep keys/password files outside the served root.
Environment variables and in-memory credentials remain visible to the process
owner. Use the callback API for an external credential verifier if needed.
The CLI waits until shutdown and closes its listener, commands and backend.

The existing raw stdin/stdout entry point is unchanged:

```sh
clojure -M:subsystem /srv/files
```

This separate alias reads/writes raw SFTP packets, without an SSH listener.

## Parity gaps

Upstream high-level file and directory operations are covered. Differences are
serial rather than pipelined client calls, no Go context cancellation, rejected
symlink following and non-recursive mkdir/rmdir. The daemon uses explicit named
users instead of upstream's shared demo password. CLI config uses EDN, not TOML,
and `--host`/`--port` replace `-addr`. Keys use `--host-key`, not `-hostkey`.
Neither this server nor the upstream server implements setstat, fsetstat,
realpath, readlink, symlink or extension requests. They return status 8 here.
No SSH handshake, SSH authentication exchange or external-server interoperability
has been tested. There are deliberately no SSH client connections, even loopback.

## Test

```sh
clojure -M:test
```

Tests use in-process duplex pipes and byte channels, never SSH connections.
They exercise binary transfers, offsets, append, rename, stat, paged directories,
status errors, handle limits, shutdown, malformed frames, and traversal/symlink
confinement including concurrent directory-to-symlink swaps. Daemon tests call
auth/key providers directly and drive actual MINA `Command` objects using local
streams. Listener lifecycle tests bind ports but make zero connections.

MIT licence, matching upstream.
