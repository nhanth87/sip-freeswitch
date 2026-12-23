# P1 load, soak and kill tests (W16)

`tools/p1-e2e.sh` proves one attach and one call. The P1 targets additionally
need ten consecutive green end-to-end runs from a cold start, 1 000 calls at
at least 99.5 % success, two hours without a leak, and one kill of each node.
The tools below produce those results. **They were written and their logic unit
tested but not executed against containers in the worktree** — nobody ran a
load, soak or kill here, so no target is claimed as PASS. A person with Docker
runs them on the lab host. `NOT TESTED` is the honest starting verdict.

## Files

| File | Target |
|------|--------|
| `tools/p1-repeat.sh` | 10 green runs in a row, cold start each time |
| `tools/p1-calls.sh` | 1 000 calls, success from pcap **and** SIPp |
| `tools/p1-soak.sh` | two hours, before/during/after leak samples |
| `tools/p1-kill.sh` | each core node killed once under calls |
| `tools/p1-aot-compare.sh` | two no-build runs: does the AOT cache remove cold-JVM slowness |
| `tools/p1_stats.py` | all counting and verdict logic (`calls`, `soak`, `kill`, `latency`, `aot`) |
| `tools/test_p1_stats.py` | 41 stdlib unit tests with synthetic frames/CSV/samples |
| `loadtest/sipp/p1_uac_call.xml` | one short call (3 s media) per SIPp call |
| `loadtest/sipp/p1_uac_long_call.xml` | 30 s media, for soak and kill |

All of them reuse `docker-compose.p1.yml`, the container names
`elisa-p1-<service>-1`, the capture filter of `p1-e2e.sh` and
`deploy/p1/topology.json`. Nothing new is deployed. ZMQ ports 2000/2001 between
srsENB and srsUE stay out of the filter (raw radio samples, ~200 MB/s). Each
capture uses `tcpdump -C P1_CAP_MB -W P1_CAP_FILES` and therefore has a hard
ceiling (default 200 MB × 4 = 800 MB for calls/soak, 100 MB × 3 = 300 MB per
kill phase). If rotation happened, the verdict is conservative: the oldest
frames were overwritten, so pcap counts can be lower than SIPp's and the run
fails rather than being silently trusted. tcpdump's `N packets dropped by
kernel` is parsed at capture stop; any positive or unreadable value fails the
run.

## Run

```bash
# 0. logic only, no containers
python3 tools/test_p1_stats.py
for f in tools/p1-{repeat,calls,soak,kill}.sh; do bash -n "$f"; done

# 1. ten consecutive green end-to-end runs (about 20 min)
tools/p1-repeat.sh 10

# 2. 1000 calls (rate/concurrency are configurable)
P1_CALLS=1000 P1_RATE=20 tools/p1-calls.sh

# 3. two-hour soak (baseline, 5-min samples, +60 s and +300 s after)
P1_SOAK_SECONDS=7200 P1_SOAK_RATE=2 tools/p1-soak.sh

# 4. kill each core node once
tools/p1-kill.sh

# 5. boot-race re-proof (P1-35): one line per 'up', stops at the first abort
tools/p1-repeat.sh race 20

# 6. AOT no-build comparison: two runs, then the latency deltas
tools/p1-aot-compare.sh
```

Every script gives each run its own `P1_OUT` directory (the srsENB/srsUE containers
mount it), so a run never overwrites the previous run's pcap, verdict or logs.

The soak reads the SBB counts from each Elisa node's log, so the nodes must have
logged at least one `SBB_ENTITIES` line: either lower
`sf.sbb.counts.interval-seconds` (default 60) below `P1_SAMPLE_EVERY` (default
300), or wait a minute after the stack is up. A saved run's verdict can be
re-computed without containers:
`python3 -I tools/p1_stats.py soak <run>/samples` or
`python3 -I tools/p1_stats.py kill <run>/observations`.
The stack-facing steps that were added in W29 print their plan without touching
Docker: `tools/p1-e2e.sh auth --dry-run`, `tools/p1-repeat.sh race --dry-run`,
`tools/p1-aot-compare.sh --dry-run`.

Every script that needs a new image builds it only when missing (the race and AOT
modes never build), calls `p1-e2e.sh up` (fresh databases, seeded lab subscribers, S6a
link up), attaches the UE and REGISTERs `akasipp` from the same SIPp port used for
INVITE. All stop the stack they started via an EXIT trap, including the RAN profile and
the capture container. Results land under
`loadtest/pcaps/p1/{repeat,calls,soak,kill,race,aot-compare}/`, each with
`verdict.json`, SIPp logs, node logs and the capture.

## Success and the two counting sources

`tools/p1_stats.py calls` reads the pcap with tshark and the last cumulative
row of the SIPp `-stf` CSV (`sipp -h stat`) and prints:

```
attempts           pcap=... sipp=...
successes          pcap=... sipp=... (xx%, min 99.50%)
failures           sipp=...
codes (final)      200=... 486=... NO_RESPONSE=...
retransmissions    pcap=... sipp=...
setup delay ms     p50=... p95=... p99=... max=... (n=...)
RTP loss           ue_to_fs seen=... lost=... (...%) ; fs_to_ue ...
dropped packets    ...
VERDICT            PASS | FAIL
```

* Attempts = INVITE dialogs in the capture (grouped by `sip.Call-ID`); SIPp's
  `OutgoingCall(C)` (falls back to `TotalCallCreated`).
* A success = the final INVITE response is 200 (RFC 3261 §13.2.2.1 provisional
  vs §13.2.2.3 final vs §13.2.2.4 2xx; read in `.agent/specs/rfc3261.txt`).
  Both counters must agree; a mismatch, fewer attempts than `--expected`, a
  success rate below 99.5 %, no INVITE, or dropped capture frames is FAIL.
* Codes are the last final status per dialog; `NO_RESPONSE` means the INVITE
  never got a final answer.
* Retransmissions are repeated (Call-ID, CSeq, method, branch) tuples in the
  capture next to SIPp's `Retransmissions(C)`.
* Setup delay is INVITE → first 180 or 200 in `frame.time_epoch`, nearest-rank
  p50/p95/p99 and max, in milliseconds.
* RTP loss counts 16-bit `rtp.seq` gaps in capture order per direction, with
  wrap-around handled. RTP/AVP sequence numbers are RFC 3550; that RFC is not
  in `.agent/specs`, so no clause is quoted here — this is the one clause I
  could not check. The GTP-U bearer that carries RTP is TS 29.281 (G-PDU);
  a quote about GTP-U sequence numbers (§4.3.1) does **not** apply to RTP seq.

`SIPp says ok` is never a verdict by itself. The call is to the real answering
MRF `sip:1000` — calling a *registered* subscriber would fork the terminating
INVITE back to the SIPp UAC and loop.

## Leak check and verdict rule

`tools/p1-soak.sh` writes `samples/<seq>-{before,during,after}.json`, each with
`{"node", "metric", "value"}` records. A metric that cannot be sampled is
`null`; `p1_stats.py soak` treats it as NOT TESTED, never PASS.

| Source | Metric |
|--------|--------|
| `jcmd <pid> GC.run` then `GC.heap_info` | `heap_bytes` (sum of `used <n>[KMG]` outside Metaspace) |
| `jcmd <pid> Thread.print` | `threads` (lines starting with `"`) |
| `/admin/status` of P/I/S-CSCF | `dialogs` (active SBB/dialog entities exposed by the node) |
| `SBB_ENTITIES` log line of P/I/S-CSCF (`SbbEntityCountReporter`, every `sf.sbb.counts.interval-seconds`, default 60) | `sbb_entities` (`VirtualThreadSbbEntityPool.size()`), `sbb_tracked` (`SbbLifecycleManager.trackedCount()`), `sbb_convergence` (`InitialEventSelectorDispatcher.activeConvergenceCount()`), `sbb_idle_slots` (`idleSlotCount()`) |
| `STATS` on `/run/epc-upd.sock` of sgwu/pgwu | `pfcp_sessions` (distinct `seid` of `URR` lines; PFCP session TS 29.244 §6.3.2.1, read in `.agent/specs/TS_29.244.md`; the local `STATS` text protocol is `docs/epc/epc-upd.md`) |
| PostgreSQL `sf_dialog_checkpoint`, `ims_binding`, `epc_session_checkpoint` | `db_rows_*` (session rows) |
| `fs_cli -x 'show channels count'` | `fs_channels` |

The epc-upd image has a JDK but no Python or socat, so the socket client is a
single-file Java program written into the run directory and copied into the
container at sample time (`java /tmp/UpdStats.java`). No extra image is pulled.

**Verdict:** for every measured pair the baseline is the mean of `before`, the
return level is the mean of the last two `after` samples. PASS requires
`after <= baseline + max(fraction × baseline, floor)`; `during` is reported but
does not decide a leak (calls are legitimately up during the load). Tolerances:
heap 25 %/4 MiB, threads 10 %/8, dialogs 10 %/3, SBB entities 10 %/3, PFCP
sessions 5 %/2, DB rows 5 %/2, FS channels 5 %/2. If any kind of leak (heap,
threads, SBB/activities, PFCP sessions, session rows, FS channels) was not
measured at all, the soak is NOT TESTED even if everything else returned to
baseline. SBB entities are only available where the node exposes them
(`/admin/status` → `dialogs`, and the `SBB_ENTITIES` line); an EPC node with no
such endpoint is not silently counted as PASS.

**Unbounded growth:** `sbb_entities`, `sbb_tracked` and `sbb_convergence` are
also checked across the `during` samples. A gauge that is still climbing in the
second half of the load (it ends at the series maximum and rose from its own
minimum by more than the tolerance) fails the soak even when the `after` sample
returned to baseline: a leak that is still growing when the load stops and drops
only afterwards would otherwise pass. A ramp-up that plateaus and steady-state
jitter stay inside the tolerance; at least four `during` samples are needed to
show a trend.

**Reported, not judged:** `sbb_idle_slots` is printed with verdict `INFO`. The
entity pool keeps the slots it borrowed during the load, so a high idle count
afterwards is not a leak.

## Kill test and verdict rule
`tools/p1-kill.sh` kills, one at a time and in this order:
`epc-hss, epc-pcrf, epc-sgwc, epc-pgwc, sgwu, pgwu, pcscf, icscf, scscf,
freeswitch`. For each node it:

1. starts 8 long calls, waits 8 s, records active dialogs from `/admin/status`
   and the SBB entity count of the node's `SBB_ENTITIES` line;
2. `docker kill`s the node at a recorded epoch, waits 20 s, counts BYE 200 in
   the pcap after that epoch (what happened to running calls);
3. restarts the node, waits for health (or for "running" where no healthcheck
   exists), re-attaches/re-REGISTERs the UE if the bearer was lost, then places
   `--expected 5` new calls and reads their attempts/successes and the first
   INVITE 200 epoch from the pcap;
4. records `recovery_seconds` = first INVITE 200 epoch − restart epoch, plus the
   dropped-packet counts and the SBB entity count before the kill / after the
   restart, into `observations/<node>.json`.

`p1_stats.py kill` requires every node to have all six fields measured.
Missing fields → NOT TESTED; recovery over 180 s (`P1_RECOVERY_LIMIT`) or zero
new successes → FAIL. It also reports, per node, `lost_running_calls`
(`running_before − running_bye200_after`, the running calls that never got their
BYE 200) and the SBB entity count before/after restart. Losing running calls is
a *reported result*, not an automatic failure: these are abrupt kills of a
single lab node, not a claim of transparent HA. The verdict answers "was each
node killed once and was the result measured", not "did the stack survive
everything transparently".

## HSS down during the kill test (P1-3)

In the `epc-hss` pass of `p1-kill.sh`, after the HSS is killed and the long calls are
stopped, one AKA REGISTER is attempted while the HSS is still down. The scenario
(`loadtest/sipp/uac_register_aka.xml`) exits 0 only after its final 200, so an exit 0 is
recorded as `hss_down_register_200` in `observations/epc-hss.json` and
`p1_stats.py kill` rules that node FAIL with "REGISTER got 200 while the HSS was down".
That is a silent HSS-lite fallback or a cached authentication vector; either way the
verdict says it instead of leaving it in a log line. When no 200 arrives the field is
false and does not decide anything.

## Boot-race re-proof (P1-35)

`tools/p1-repeat.sh race [runs]` repeats `tools/p1-e2e.sh up` with the fresh-database
teardown that `up` does first. Each run boots the three Elisa nodes at the same time
against a database whose legacy plaintext columns still exist (Flyway V1 creates them,
V10 does not drop them), which is the check-then-act window of `ImsSecretMigrator`. One
run is one printed result (`run NN: PASS|ABORT`); the first abort stops the loop and the
node logs of that run stay under `loadtest/pcaps/p1/race/run-NN/`. A failed run is never
retried away. Exit 0 means the race re-fired; exit 1 means it did not re-fire within
`P1_RACE_BUDGET` (default 1800 s) or the abort was something else. "Did not re-fire" is
not "fixed".

## AOT no-build comparison

`tools/p1-aot-compare.sh [--runs N] [--dry-run]` refuses to run while the stack is up
or a build is running, then runs `up` + `test` + `down` N times (default 2) with no
`mvn` and no `docker compose build`. It reuses the existing `elisa-p1-aot` volume: the
first run starts from the cache of earlier runs, `down` records this run's cache
(`record_aot` in `p1-e2e.sh`), so the second run starts warmer. Every run keeps its
pcap, verdict, node logs, `aot-modes.txt` (one `node=record|use|unknown` line per
core node: `record` = started without a usable cache, `use` = started from one) and
`metrics.json` under `loadtest/pcaps/p1/aot-compare/<stamp>/run-N/`. `tools/p1_stats.py aot`
then compares the last two runs' INVITE setup p50/p95/p99/max, retransmissions and SIPp
`ResponseTime1` when present, and also prints the previous run recorded on disk. A
run that reached no call stops the script: no comparison is produced. "Improved" means
a strictly lower p95 - no minimum gain is invented.
Only a cold->warm pair counts: run 1 must have recorded and run 2 must have used what
run 1 left. Two warm runs (the volume already held a cache) or two recording runs (run 2
did not pick the cache up) are reported as inconclusive, however the numbers look - they
say nothing about AOT. The volume is never removed by the script: for the cold case,
`docker volume rm elisa-p1-aot` first (the script deliberately does not do that).

## What the soak still cannot see (W29)

| Metric | Why it stays blind | Consequence for a soak claim |
|--------|--------------------|------------------------------|
| native / direct-buffer / Metaspace memory, GC count and pause | only post-GC heap (`jcmd GC.heap_info`) is sampled | a native or direct-buffer leak can pass as "heap returned to baseline" |
| SBB entities / activities of EPC nodes | only Elisa exposes `/admin/status` → `dialogs` and the `SBB_ENTITIES` line; EPC nodes have no such endpoint | an EPC SBB/activity leak is invisible; the soak's sbb/activities category only covers P/I/S-CSCF |
| PFCP sessions without a URR | `STATS` lists `URR` lines only | a session with no URR is not counted as a PFCP session leak |
| ISPN cache entries, Diameter pending requests, running timers, file descriptors | no endpoint or sampler exposes them | a timer, request or socket leak shows only indirectly (heap/threads) or not at all |
| PostgreSQL tables other than `sf_dialog_checkpoint`, `ims_binding`, `epc_session_checkpoint` | only these three are counted | a leak in another table (audit, PCC rules, bindings of another kind) is not seen |
| FreeSWITCH sessions, registrations, ESL queue | only `show channels count` is sampled | a channel-less FS leak is invisible |
| SIPp call length / jitter | only the SIPp CSV counters and pcap setup delay are read | a media-path slowdown without packet loss is not a soak verdict |

A missing kind from the six categories that decide the soak (`heap`, `threads`,
`sbb/activities`, `pfcp sessions`, `session rows`, `FreeSWITCH channels`) makes it
NOT TESTED, never PASS. The rows above that are outside those categories are reported
as blind here, not silently trusted.

## Decisions made (no questions asked)

* **Cold start** = `p1-e2e.sh up` (which does `--profile ran down -v` and
  reseeds both DBs) before every repeat. Built images and the AOT cache are
  reused, as in `p1-e2e.sh all`. A failed iteration stops the streak.
* **Databases are not killed** by default. Killing PostgreSQL destroys its
  on-disk state and is outside the P1 HA claim; `P1_KILL_NODES` can override.
* **Only pcaps are rotated.** All verdicts, SIPp logs, per-node logs and
  observation JSON stay on disk. `p1-repeat.sh` keeps the last
  `P1_KEEP_PCAPS` (default 3) captures.
* **SBB/activity metric** = `dialogs` from `/admin/status` plus the
  `SBB_ENTITIES` log line of `SbbEntityCountReporter` (pool size, idle slots,
  lifecycle tracked count, IES convergence entries). The admin page belongs to
  another work package and is not touched: the counts are logged by the SBB
  layer and the soak reads the log. There is no Micrometer endpoint in
  `elisa/src/main/resources/application.properties`.
* **SBB entity growth** is judged on `sbb_entities`/`sbb_tracked`/`sbb_convergence`
  during the load, not only on the after sample: a count still climbing at the
  end of the load is a leak even if it drops after the last call. Idle slots are
  informational because the pool keeps borrowed slots.
* **Heap** is a post-GC proxy (sum of `used` spaces), not an exact
  `HeapMemoryUsage` value; the tolerance absorbs that variance.
* **p50/p95/p99** use nearest-rank, so a reviewer recomputing them from the
  same frames gets the same numbers.

## What is NOT done here

* No live run, no pcaps and no PASS/FAIL from this worktree: containers are not
  available here. `NOT TESTED` is the current state of all four targets.
  **Needs a coordinator stack run:** the 2-hour soak
  (`P1_SOAK_SECONDS=7200 P1_SOAK_RATE=2 tools/p1-soak.sh`, which is also the
  only way to prove the SBB entity growth verdict on real traffic) and the kill
  matrix (`tools/p1-kill.sh`, one kill per core node). Locally only the logic is
  tested: `python3 -I tools/test_p1_stats.py`, `bash -n` on the scripts and
  `python3 -m py_compile tools/p1_stats.py`.
* The `SBB_ENTITIES` sampler needs the nodes to have logged at least one line
  (default every 60 s). A node that has not logged yet is recorded as null, so
  the soak is NOT TESTED rather than PASS.
* The AOT comparison and the P1-35 boot-race re-proof were written and their logic
  tested, but not executed against containers here; the coordinator runs them.
* P1-12 (second PDN) and P1-15 (failover DDN ARP) stay open: see
  `docs/agents/p1-e2e.md` for the exact blocker of each.
* No A–B (two registered users) call load: load uses the MRF `sip:1000`, which
  is the same callee the single-run E2E test uses. A–B for 1 000 calls would
  need two SIPp UACs or a UAS in a second UE and is not part of this target.
* No charging/CDR reconciliation, no 10k CPS, no 1M TPS, no BYE-free leak
  detection beyond the sampled endpoints. EPC HA without a killed-node wire
  observation stays a gap.
* RFC 3550 (RTP sequence numbers) is not vendored in `.agent/specs`; no clause
  from it is quoted. All other references above were read in the local copies
  (`.agent/specs/rfc3261.txt`, `ts_129281v160200p.txt`, `TS_29.244.md`,
  `docs/epc/epc-upd.md`).
