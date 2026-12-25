# Benchmarks

Run from the repository root with Java 21 or newer:

```sh
clojure -M:bench -rff target/head.json
clojure -M:bench-report target/base.json target/head.json
```

JMH 1.37 handles forks, warmup, result consumption and allocation profiling.
The default is one thread, one fork with a 256 MiB heap, three 1-second warmup
iterations and five 1-second measurement iterations per case. Standard JMH
arguments work, for example `-f 3 -wi 5 -i 10 -w 2s -r 2s` for a longer run.
Use `-p operation=json-decode` to select one case. Build output stays in `target/`.

Each operation is one complete public-API call or materialised pipeline:

| Case | Work per operation |
| --- | --- |
| json-decode | Decode one JSON document containing 64 records |
| json-stream | Decode and collect 64 consecutive records from a fresh Reader |
| yaml-format | Format a small commented document with flow and block scalar styles |
| irc-parse | Parse one tagged PRIVMSG with a user prefix |
| bencode-decode | Decode one dictionary with a 256-byte binary value |
| task-pipeline | Filter/map a 1024-item source, take 128 results and collect them |

Fixtures are constructed outside measurement and validated before each trial.
Returned results are consumed by JMH. Measurements include one Clojure function
dispatch per operation. B/op is allocated bytes, not retained heap size.

Every PR runs base and head sequentially on the same runner, using the head's
identical harness and fixtures with each revision's own runtime dependencies.
The benchmark check's job summary shows time, confidence intervals, allocation
and relative time changes. Performance numbers are informational, not a blocking
threshold on shared GitHub runners. Execution or comparison errors still fail.
Cases must work against the PR base to allow a meaningful comparison.

Compare identical JMH/JDK/run settings on the same otherwise-idle machine.
These are in-process microbenchmarks, not network load tests or Go comparisons.
