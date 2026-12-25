# IRC

A staged Clojure port of `natalie-o-perret/go-libs/protocols/irc` at
`71d13e4567caa8d5edbb2cd3ec5382b40a54f0f7`.
The client, standalone server, account-isolated bouncer and active/passive DCC transfers
run over real sockets. This is not yet a full replacement for the Go ircd.

Requires Clojure 1.12.7 and JDK 21. Dependencies are pinned in `deps.edn`.

## Run

From this directory:

```sh
clojure -M:test
clojure -M:ircd
clojure -M:ircd server.toml
clojure -M:ircb bouncer.edn
clojure -M:ircx download.edn
```

The default ircd listens on `127.0.0.1:6667`, with no configured credentials.
Library listeners default to loopback and an ephemeral port.
The CLIs take one EDN or TOML file, not the Go command-line flags.

## Library

```clojure
(require '[clojure-libs.protocols.irc.message :as message]
         '[clojure-libs.protocols.irc.server :as server]
         '[clojure-libs.protocols.irc.client :as client])

(message/parse ":nick!user@host PRIVMSG #clojure :hello world")

(def srv (server/start! {}))
(def c (client/start! {:host "127.0.0.1" :port (:port srv) :nick "alice"}))
(client/await-ready! c)
(client/on! c "PRIVMSG" (fn [_ msg] (println (message/trailing msg))))
(client/send-command! c "JOIN" "#clojure")
(client/send-command! c "PRIVMSG" "#clojure" "hello")
(client/receive! c 1000)
(client/close! c)
(server/stop! srv)
```

Messages are immutable maps. Commands are strings, parameters are vectors and
tag keys are strings. `message/format` returns a validated line without CRLF.
`router/route` returns `{:state ... :send [[connection-id message] ...] :close #{...}}`.
Set `:now` to a `java.time.Instant` when driving the router without the server.
The server serialises state transitions and queues effects without doing socket
writes under its routing lock.

Client `start!` is asynchronous. `await-ready!` waits for the initial welcome or
throws the first connection failure. With `:auto-reconnect? true`, later attempts
continue even after that initial failure. Read `(:status @(:state c))` for current
state, and use an `001` handler for each successful registration.
Each reconnect gets fresh CAP and SASL state. The receive queue drops its oldest
message when full and increments `:dropped`. Callback delivery is separate from
that queue. Callbacks run on the reader thread, must not block, and exceptions
are retained as `:callback-error` without killing unrelated handlers.
During registration, nickname collisions try distinct numbered candidates within
the 30-character limit, with at most 29 retries. A collision after registration
does not change the nickname automatically. CAP requests are split to fit wire
limits and wait for every outstanding response before starting SASL or ending CAP.

## TLS and authentication

TLS uses JDK `SSLContext`, trusted CA validation and mandatory client hostname
verification. There is no insecure certificate-verification switch.
Use PKCS12 stores containing the certificate chain and private key:

```clojure
(require '[clojure-libs.protocols.irc.transport :as transport]
         '[clojure-libs.protocols.irc.sasl :as sasl])

(def server-tls
  (transport/tls-context {:key-store "server.p12" :key-password "replace-me"}))

(def secure-server (server/start! {:port 6697 :ssl-context server-tls}))

(def secure-client
  (client/start! {:host "irc.example.org" :port 6697 :nick "alice" :tls? true
                  :sasl {:mechanism "SCRAM-SHA-256"
                         :username "alice" :password "replace-me"}}))

(sasl/password-hash "choose-a-new-password")
```

Use `:trust-store` and `:trust-password` for a private CA. EXTERNAL clients also
need a key store in their `:ssl-context`. SASL credentials are required when
configured. Missing mechanisms, authentication errors and unverified SCRAM
server signatures cannot fall back to anonymous registration.
PLAIN and EXTERNAL framing is local code. Ongres SCRAM handles the SCRAM protocol
and SASLprep. Its SHA-512 mechanism SPI uses JDK SHA-512, HMAC and PBKDF2.
SCRAM iteration policy is 4,096 to 1,000,000.

The ircd authenticates SASL PLAIN against `:accounts`, for example
`{"alice" {:password-hash hash}}`. Set `:require-auth? true` to disallow anonymous
registration. `:password-hash` on the server itself protects PASS instead.
Pending NICK reservations cannot receive chat, tags or invites and are not
reported by user queries. They still prevent nickname collisions.
The bouncer authenticates downstream PASS against its users' hashes.
Hashes must be bcrypt `$2a$`, with the same cost for all accounts in one service.
Passwords longer than 72 UTF-8 bytes are rejected rather than silently truncated.
Server-side EXTERNAL and SCRAM account verification are not implemented.

Credential-bearing plaintext connections are rejected by default, even on
loopback. Explicit `:allow-insecure-auth? true` is available for controlled local
tests or a separately secured transport. It is not a TLS replacement.
The ircd and bouncer also require TLS or this explicit opt-in when credentials
are configured. EXTERNAL always requires TLS.

Operators are separate from login accounts: configure
`:opers {"root" {:password-hash hash}}` and authenticate with OPER.
Setting user mode `+o` cannot grant operator privileges.
Accounts can additionally set `:name` for the displayed account identity and
`:host` for a login vhost.

`:ssl-context` alone keeps the listener TLS-only. To serve both transports,
also set `:tls-port` and optionally `:tls-bind`. `:port` then selects the plaintext
listener. Credentials still require TLS unless explicitly allowed otherwise.
An optional `:sts {:port 6697 :duration-seconds 3600 :hostnames ["irc.example.org"]}`
advertises a TLS upgrade on plaintext and a duration policy only for matching
TLS SNI names. `:preload? true` adds preload to a positive-duration policy.
STS is a CAP advertisement, not a requestable capability.

## Bouncer

```clojure
(require '[clojure-libs.protocols.irc.bouncer :as bouncer])

(def bnc
  (bouncer/start!
    {:ssl-context server-tls :port 6698
     :users {"alice"
             {:password-hash (sasl/password-hash "choose-a-new-password")
              :networks {"work"
                          {:host "irc.example.org" :port 6697 :tls? true
                           :nick "alice" :channels ["#clojure"]}}}}}))
```

Downstreams authenticate with `PASS alice/work:password`. Each `[account network]`
owns a separate upstream connection, membership state and history ring.
Networks are never implicitly shared between accounts. Two users can both name
a network `work` without sharing a connection or reading each other's private
messages. They must choose distinct upstream nicknames if using the same ircd.

The first authenticated downstream starts its upstream. Set `:auto-connect? true`
on a network to start it with the bouncer instead. It stays connected when all
downstreams detach and automatically reconnects after failure. Configured and
downstream-requested channels are rejoined, retaining keys from downstream JOINs.
JOIN 0 clears the desired channel list. Downstream QUIT detaches only that
device. All devices for one account/network share the upstream nickname, channel
membership and nick changes. The initially requested downstream nick is replaced
by that shared identity in `001`.

Attach replay includes JOIN, cached topic and NAMES, followed by the last 50
stored PRIVMSG/NOTICE messages across that network. The history ring holds 500
messages per account/network by default, not 500 per target. `:history-limit` and
`:replay-limit` adjust these bounds. Detached private messages are retained too.
Local CHATHISTORY queries select one conversation from that account's ring.
Channel queries require current membership. Automatic attach replay is unbatched.
Explicit CHATHISTORY replies use BATCH and keep the original message IDs.
TARGETS lists recent conversations within exclusive timestamp bounds, excluding
channels the user has left. Completion markers depend on `draft/chathistory`,
not on the separate `message-tags` capability.
History disappears when the process stops.

The bouncer advertises `server-time`, `message-tags`, `echo-message`, `multi-prefix`,
`batch`, `draft/chathistory`, `away-notify`, `extended-join`, `setname`, `cap-notify`,
`invite-notify`, `account-notify`, `account-tag` and `chghost`.
Authentication is downstream PASS, not downstream SASL.
Upstream SASL supports all four client mechanisms.
CAP is terminated separately on both sides, not blindly proxied.
Notifications, batches and extended JOIN data are rendered for each downstream's
capabilities. Registered commands are forwarded upstream except for local
authentication, CAP, keepalive, detach and history handling.
While the upstream is reconnecting, forwarding returns `263` instead of silently
queuing commands.
Each upstream registration's initial MOTD is suppressed. Explicit MOTD replies
are forwarded, including repeated requests after a reconnect.
The nickname cache tracks JOIN, PART, QUIT, NICK, KICK, NAMES and MODE q/a/o/h/v.
It does not promise a full mode snapshot for every upstream ircd dialect.
Call `bouncer/stop!` to close downstreams and all owned upstream connections.

## DCC and XDCC

```clojure
(require '[clojure-libs.protocols.irc.dcc :as dcc]
         '[clojure-libs.protocols.irc.xdcc :as xdcc])

(dcc/parse-send "file.txt 3232235777 1234 102400")
(dcc/parse-resume "RESUME file.txt 1234 4096")
(xdcc/parse-list-notice "#3 12x [45.6M] some.movie.mkv")

(def sending (dcc/send! "public-file.txt" {:bind "127.0.0.1" :timeout-ms 10000}))
(:ctcp sending)

(def receiving (dcc/receive! offer "downloads" {:max-bytes 1073741824}))
(dcc/await! receiving)
(dcc/cancel! sending)
```

`send!` and `receive!` return sessions immediately. `:state` records status and
transferred bytes. `await!` throws on failure, cancellation or its wait timeout.
Send the returned `:ctcp` body to the intended recipient with PRIVMSG.
The destination directory must exist. The default receive policy rejects
private, loopback and local-link addresses.
Cancel the session if a caller stops waiting. Socket I/O and accept time out too.
Transfers validate cumulative four-byte big-endian ACKs, exact advertised
size, configured byte limits and resume offsets. New downloads use CREATE_NEW,
so existing files and symlinks are not overwritten. Explicit `:offset` requires
an existing regular destination of exactly that size and does not follow symlinks.
Partial files are kept on failure for inspection or explicit resume.
Use a trusted destination directory, not one another local user can replace.

Offers support quoted filenames, integer or dotted IPv4, unknown sizes and
passive tokens. Filenames cannot contain path separators, controls or quotes.
Sizes and offsets support signed 64-bit values. ACKs wrap at 32 bits and are
checked against the actual progress. Downloads default to a 1 GiB maximum.
IPv6 DCC addresses remain unsupported.
Provide an explicit `:allow-address?` predicate only for an intentionally accepted
private-address transfer. Offers never trigger automatic downloads in the library.
DCC is unauthenticated plaintext. A listening offer can be claimed by another
reachable peer, so bind narrowly and share only intended files.

For passive transfers or negotiated RESUME/ACCEPT, create one `dcc/manager` per
IRC connection and route incoming messages through `dcc/handle-message!`.
Pass the same `:manager`, the remote `:peer` nickname, current `:local-nick` and
`:send-message! #(client/send! c %)` to `send!` or `receive!`.
`:origin` can pin the expected prefix from the accepted offer.
`:passive? true` on `send!` creates a token-owned passive offer.
An explicit receive `:offset` negotiates RESUME/ACCEPT when these options are
present. Without negotiation options, both sides must already agree on the offset.
Responses must match the peer, origin, filename, token, port and offset as applicable.
Unsolicited offers do not start transfers. `dcc/close!` cancels a manager's sessions.

`xdcc/bot`, `add-pack!`, `handle-request!` and `close!` provide opt-in pack serving
with bounded concurrent slots. The bot serves only local files explicitly added
by the application. LIST notices use the iroffer/SysReset pack format.
The bot's Gets counter counts started offers, not confirmed completed downloads.
`xdcc/handle-message!` routes negotiation responses and direct pack requests.
Send each returned response map. Its callback sends later negotiation replies.

## Configuration

EDN keys match the library options. TOML uses underscore field names and boolean
fields without a question mark. Account and network names are preserved exactly,
apart from account authentication's case-insensitive lookup.
TOML TLS tables create JDK contexts. For example:

```toml
[server]
name = "irc.example.org"
bind = "127.0.0.1"
port = 6697
history_limit = 500

[server.tls]
key_store = "server.p12"
key_password = "replace-me"
```

Bouncer EDN has the same `:bouncer` map shown in the library example, with
`:tls {:key-store "server.p12" :key-password "replace-me"}` replacing the live
`:ssl-context`. Store generated bcrypt hashes under `:password-hash`.
Networks are nested under each user's `:networks`, not in a shared top-level list.
Use `:tls? true` in EDN or `tls_enabled = true` in TOML for upstream JVM CA trust.
An upstream `:tls` table also enables TLS and can supply private trust/client keys.

Example `download.edn` for ircx:

```clojure
{:client {:host "irc.example.org" :port 6697 :tls? true :nick "downloader"}
 :xdcc {:bot "PackBot" :pack 42 :channel "#files"
        :dest "downloads" :timeout-ms 60000}}
```

Replace `:pack` with `:list? true` to collect LIST notices until the timeout.
The downloader accepts DCC offers only from the requested bot nick.
`:allow-private-dcc? true` explicitly permits private-address offers.
`:offset` resumes an existing exact-size prefix, and `:max-bytes` sets the download
limit. `:bind`, `:port` and `:advertise-address` configure the passive receiver's
listener. The downloader routes passive and RESUME/ACCEPT responses automatically.
Configuration files are limited to 1 MiB. EDN reader evaluation and custom tags
are disabled. Unknown fields fail explicitly. The Go TOML schema, global network
list and PEM options are not accepted as aliases. Server OPER accounts and STS
use the maps described above, with underscore keys in TOML.

## Limits and failure behaviour

- Network lines require CRLF and valid UTF-8. NUL, embedded CR/LF, invalid commands,
  more than 15 parameters and unsafe output parameters are rejected.
- The command/prefix/parameter portion is at most 510 UTF-8 bytes. IRCv3 tag data
  is at most 4,094 bytes. Readers cap total frame allocation before parsing.
  Escaped CR/LF inside tag values are safe and round-trip correctly.
- Defaults are 128 peers, 256 queued writes, a 10-second connect/TLS/registration
  timeout and a 180-second read-idle timeout. A full writer queue closes that peer.
  Socket close interrupts blocked I/O. There is no separate per-write deadline.
  Server closes drain queued replies in order for up to 1 second, including final
  ERROR delivery. Full queues, write failures and expiry still force closure and
  can discard queued output. Immediate stop remains immediate.
- The server limits channels to 1,024 globally and 32 per client, with 100 entries
  per channel list mode. Bouncer networks default to 32 channels and cap cached
  NAMES membership at 4,096 per channel. Oversized upstream state closes and
  reconnects only that upstream.
- Nicknames are ASCII RFC-style names up to 30 characters. Usernames are ASCII
  tokens up to 16. Channels are at most 50 UTF-8 bytes, using `#` or `&`.
- A server reply or relay that cannot fit the wire limit returns `417` and leaves
  routing state unchanged. It does not disconnect an innocent recipient.
- Network CHATHISTORY limits are 1 to 100. Pure `history/select-history` supports
  limits up to 1,000 and returns `:complete?`. Selectors are exclusive and results
  stay ascending, including reverse BETWEEN.
- The standalone history store uses `[account network target]` vector keys, a
  bounded ring per key and a global target-count limit. Callers should casefold
  target names before using this low-level store.
- There is no proactive keepalive scheduler or production flood/rate limiting.
  Silent peers are closed at the read timeout. No public-network load test or
  third-party ircd compatibility test has been run.

## Parity matrix

| Go area | Clojure status |
| --- | --- |
| RFC messages, prefixes, tags | Ported as immutable data, with stricter framing, validation and deterministic tag ordering |
| RFC case mapping and mode parser | Ported. o/O/h/v/b/e/I/q/a/k consume args, l consumes only when added |
| Generic Go clone/accessor/constant wrappers | Not translated. Use immutable maps, strings and normal Clojure collection functions |
| Mode sets | Pure flag, argument and list updates, plus deterministic formatting |
| CHATHISTORY selectors | LATEST, BEFORE, AFTER, AROUND, BETWEEN, timestamp and msgid references |
| Ring buffer and memory history | Thread-safe fixed-capacity ring, snapshots and bounded account/network/target store |
| Client | TCP/TLS, CAP LS continuation, ACK/NAK/NEW/DEL, PING/PONG, callbacks, receive queue, reconnect and shutdown |
| Client SASL | PLAIN, EXTERNAL, SCRAM-SHA-256 and SCRAM-SHA-512, chunk framing and fail-closed required authentication |
| Client nick collision recovery | Bounded numbered retries during registration only, including maximum-length nicknames |
| Server registration | PASS, NICK, USER, CAP LS 302/REQ/LIST/END, sticky cap-notify, SASL PLAIN, required auth, PING/PONG and QUIT. Pending nicks stay reserved but cannot receive user traffic or appear online |
| Server chat/channels | JOIN/PART lists, JOIN 0, multi-target PRIVMSG/NOTICE/TAGMSG, TOPIC with setter/time, NAMES, LIST, INVITE and KICK. Message targets are limited to 32 per request |
| Server channel modes | Enforced i/m/n/p/s/t, k/l and b/e/I masks. Membership roles q/a/o/h/v render as ~&@%+. Remaining Go channel flags retain mode state only, without invented enforcement policies or ISUPPORT advertisement |
| Server queries | WHOIS account/oper/away/idle/signon/channel replies, visible channel and wildcard WHO, oper-only WHO, AWAY, MOTD, VERSION, TIME, ISON, USERHOST and bounded WHOWAS. Pending users and private channels stay hidden |
| Server history | Channel membership and per-session private conversation history, all five selectors, TARGETS, batches, completion markers and labeled requests. Account tags are captured at send time, never rewritten on replay. Private histories are bounded to 128 conversation rings per session |
| Server IRCv3 caps | All 19 concrete Go caps: server-time, message-tags, batch, draft/chathistory, echo-message, multi-prefix, away-notify, extended-join, setname, cap-notify, invite-notify, userhost-in-names, no-implicit-names, standard-replies, account-tag, account-notify, chghost, extended-monitor, labeled-response. SASL PLAIN and STS are conditional |
| Server administrative commands | OPER, KILL, WALLOPS, STATS u, ADMIN, INFO and LUSERS are implemented. Other STATS selectors return the Go-style empty report terminator. Operator privileges require OPER, not a self-granted user mode. Final ERROR delivery uses bounded FIFO draining |
| Other server extensions | User modes, MONITOR +/-/C/L/S with a 100-nick limit, SETNAME, account/vhost login, CHGHOST and legacy QUIT/JOIN/mode restoration, deduplicated shared/extended-monitor notifications, extended JOIN and per-recipient NAMES. r/z are server-managed user modes. Server-side SASL EXTERNAL/SCRAM are absent in Go too |
| Server RFC variants | JOIN 0, multi-target messaging and wildcard WHO are implemented. Native channel names retain the 50-byte bound rather than Go's 64. WHOX fields, ELIST filters, CALLERID, EXTBAN matching, federation and service commands have no Go handlers and remain unadvertised or return 421 |
| Server configuration | :opers maps names to bcrypt :password-hash. :accounts additionally accepts distinct :name and :host. Existing :ssl-context keeps TLS-only behaviour, optional :tls-port/:tls-bind add a second TLS listener beside plaintext. :sts requires :port, :duration-seconds and :hostnames, with optional :preload?. TLS policy is SNI-gated and cannot be CAP REQ'd |
| Bouncer | Account-owned upstreams, multiple devices, lazy/eager connect, reconnect/rejoin with saved JOIN keys, cached roles and notifications, bounded offline chat, local CHATHISTORY/TARGETS and per-device capability rendering |
| Bouncer limits | History remains in memory, as upstream. Capability bridging is explicit, not an arbitrary capability proxy. Account-owned networks replace the shared global network list |
| DCC | CTCP, IPv4 SEND, quoted names, active/passive send/receive, owned-token negotiation, RESUME/ACCEPT, signed-64-bit sizes and offsets, wrapping ACK validation, cancellation and timeouts |
| Advanced DCC | IPv6 is unsupported. DCC remains unauthenticated plaintext |
| XDCC | Pack parsing/formatting, SEND/LIST requests, opt-in bot serving and slot limits |
| Config and CLIs | EDN/TOML with explicit supported schema, PKCS12 TLS, ircd, ircb and ircx entry points |
| Packaging | Go containers, Makefiles and standalone native binaries are not translated |

Unsupported server commands return `421`, unsupported channel modes return `472`,
and malformed peer framing closes only that connection. WHO supports visible
channels, nickname/user/host wildcards and an operator-only filter.

Tests cover source parser examples, history selectors, concurrent rings, real
client/server chat, mode permissions, authentication isolation, TLS certificate
and hostname checks, all four SASL mechanisms, capability transitions, bouncer
detach/replay/reconnect, malformed-peer isolation, shutdown, real DCC transfers,
resume, bad ACKs, truncation and the XDCC downloader entry point.
The ircd and ircb aliases are also exercised as real subprocesses.
All network tests use ephemeral loopback listeners. TLS fixtures use JDK keytool.
