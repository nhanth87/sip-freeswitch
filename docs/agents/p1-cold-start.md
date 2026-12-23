# P1 cold start: where the first seconds go

Work package W30 (P1-7 / P1-24). This note is the offline attribution: it reads the archived
node logs and verdicts, and the one capture still on disk. No stack was run for it.

## Method and sources

- Archived evidence: `loadtest/pcaps/p1/logs-*/` and `logs-up-*/` of the merged tree, and the
  verdicts next to them. Node log timestamps are **UTC**; the archive directory names are
  **local time (UTC+7)**, so `logs-20261219-171210` is the 10:09-10:12 UTC run.
- The only capture still on disk is `loadtest/pcaps/p1/p1.pcap` of that same run
  (`logs-20261219-171210`). Frame times are absolute epoch; every time below is UTC.
- `started in Xs` is Quarkus's own JVM + application init time. The container start itself
  is not logged, so boot-to-first-line is not attributed.
- Solid = a timestamp or frame printed by a log or the capture. Inference = a conclusion
  drawn from the order of lines (marked as such).

## First transactions of the run with a capture (171210)

Startup before any traffic: EPC nodes `started in` 29.7 s (HSS, `epc-hss.log:59`), 29.2 s
(PCRF, `epc-pcrf.log:52`), 29.4 s (PGW-C, `epc-pgwc.log:76`); Elisa 22.2 s (P-CSCF,
`pcscf.log:84`), 25.7 s (I-CSCF, `icscf.log:125`), 25.8 s (S-CSCF, `scscf.log:121`).

| First transaction | Time | Delta | What precedes it (file:line) | Attributed to |
|---|---|---|---|---|
| MME-HSS Diameter Device-Watchdog (DWR/DWA) | 10:09:15.038 / .039 | - | MME started 10:06:57; `CONNECTED TO 'epc-hss'` 10:07:45.650 (`mme.log:11`) | Diameter watchdog (pcap frames 21/22; the capture holds no CER/CEA) |
| PCRF-PGW-C Diameter Device-Watchdog (DWR/DWA) | 10:09:46.436 / .766 | **120.47 / 120.80 s after TCP connect** | TCP connected 10:07:45.964 (`epc-pcrf.log:55`), "awaiting CER/CEA" 10:07:46.031 (`:57`), same line again 10:09:46.771 (`:58`) | vendor `ra-diameter` CEA wait - not ours to change (frames 58/60; no CER/CEA in the capture) |
| Attach request | 10:09:49.979 | - | eNB S1 up 10:09:11 (`mme.log`), UE attach after `up`+seed | test harness |
| S6a AIR -> AIA | 10:09:50.305 -> 10:09:51.706 | **1.401 s** | HSS Quarkus up 10:07:44.672; S6a DWA 10:09:15.039 (frame 22; not a CEA) | HSS first S6a call (frames 71/74) |
| S6a ULR -> ULA | 10:09:51.865 -> 10:09:51.885 | 20 ms | directly after AIA | HSS (frames 80/82) |
| S11 Create Session -> response | 10:09:51.928 -> 10:09:53.011 | 1.083 s | after ULA (`mme.log:27`) | SGW-C + PGW-C chain (frames 86/98) |
| S5-C Create Session -> response | 10:09:51.964 -> 10:09:52.881 | 917 ms | inside the S11 one | PGW-C (frames 87/95) |
| Gx CCR -> CCA | 10:09:52.169 -> 10:09:52.372 | 203 ms | Gx DWA 10:09:46.766 (frame 60), 5.4 s earlier | PCRF (frames 89/91) |
| Attach complete | 10:09:53.264 | 3.285 s after the request | - | MME (`mme.log:30`) |
| SIP REGISTER -> 401 | 10:10:07.981 -> 10:10:09.162 | **1.181 s** | `Elisa Ready ... cxPeerReady=false` 10:08:42-46 (`pcscf.log:79`, `icscf.log:121`, `scscf.log:117`) | P/I/S-CSCF first SIP call |
| - P-CSCF -> I-CSCF | 10:10:08.449 | +468 ms | frame 5586 -> 5587 | P-CSCF SBB work |
| - Cx UAR -> UAA | 10:10:08.619 -> 10:10:08.787 | 168 ms | frames 5591/5593 | HSS |
| - I-CSCF -> S-CSCF | 10:10:08.896 | - | frame 5595 | I-CSCF |
| - Cx MAR -> MAA | 10:10:09.088 -> 10:10:09.115 | 27 ms | frames 5597/5599 | HSS |
| - 401 to the UE | 10:10:09.162 | - | frame 5603 | S-CSCF |
| REGISTER (auth) -> 200 | 10:10:09.207 -> 10:10:09.686 | 479 ms | frames 5608/5620 | P/I/S-CSCF + Cx SAR/SAA (30 ms, 5615/5616) |
| INVITE -> 200 | 10:10:42.223 -> 10:10:44.701 | **2.478 s** | - | P/I/S-CSCF + FreeSWITCH |
| - P-CSCF -> I-CSCF | 10:10:42.628 | +405 ms | frame 5698 | P-CSCF |
| - I-CSCF -> S-CSCF | 10:10:42.913 | +285 ms | frame 5703 | I-CSCF |
| - S-CSCF -> FreeSWITCH | 10:10:43.295 | +382 ms | frame 5705 | S-CSCF |
| - first MRF/ESL command (`uuid_transfer ... answer^playback inline`) | 10:10:44.643 | - | pcap frame 5737 on the ESL stream (tcp.stream 9) | S-CSCF `CallSessionSbb` |
| - FreeSWITCH 200 | 10:10:44.672 | 1.377 s after the INVITE reached it | frame 5742 | FreeSWITCH first call |

Reading of this run: the first S6a answer (1.4 s) and the first SIP call (1.2 s to the 401,
2.5 s to the INVITE 200) are one to three orders of magnitude above the same exchanges once
warm (ULA 20 ms, MAA 27 ms, CCA 203 ms). The time is in first-call work of each JVM (class
loading, JIT, SBB wiring) and in FreeSWITCH's first call - not in Diameter answers, which
are fast as soon as the peer association is usable. P1-24 recorded 2.9 s for the first AIR
and 4.3 s between SAA and the 200 OK on a 4-core machine shared with builds; that capture
is not on disk, so those two numbers cannot be re-measured here. The shape (first
transaction slow, later ones fast) is the same.

## The 10:16 attach failure (P1-7 model case)

Run `logs-20261219-101618` (03:04-03:08 UTC), verdict `verdict-20261219-101618.txt`
(5 PASS / 10 FAIL / 28 NOT TESTED because the capture did not hold the attach).

| Event | Time | Source | Note |
|---|---|---|---|
| Quarkus up, EPC host | 03:04:42.175 | `epc-hss.log:55` | 80.4 s |
| Quarkus up, PCRF | 03:04:41.524 | `epc-pcrf.log:49` | 79.6 s |
| Quarkus up, PGW-C | 03:04:42.282 | `epc-pgwc.log:89` | 87.4 s |
| Quarkus up, P/I/S-CSCF | 03:05:33-40 | `pcscf.log:84`, `icscf.log:118`, `scscf.log:120` | 64-70 s |
| PCRF TCP connected to PGW-C | 03:04:43.309 | `epc-pcrf.log:52` | "Peer is up" 03:04:43.645 (`:53`), then "awaiting CER/CEA" (`:54`) |
| MME Diameter connected to HSS | 03:04:43.405 | `mme.log:11` | - |
| Attach request | 03:07:35.301 | `mme.log:24` | 3 min after the nodes were up |
| IMSI known | 03:07:35.585 | `mme.log:27` (`emm-handler.c:523`) | - |
| First S6a session at HSS (`mme.epc.lab;...;1`) | 03:07:41.431 | `epc-hss.log:135` | 5.85 s after IMSI known |
| Second S6a session (`;2`) | 03:07:48.217 | `epc-hss.log:139` | 6.79 s later (retry interval) |
| EBI allocated | 03:07:48.228 | `mme.log:28` | S6a/AIA done before this |
| Gx CCR sent | ~03:07:48.99 | derived: "no answer ... within 2000 ms" at 03:07:50.989 (`epc-pgwc.log:97`) | - |
| Gx timeout, Create Session rejected | 03:07:50.989 / .993 | `epc-pgwc.log:97-98` | - |
| MME sees the rejection | 03:07:52.484 | `mme.log:31-32` | Cause 73 / 103 |
| Late CCA, session gone | 03:07:57.016 | `epc-pgwc.log:99-100` | `DiameterException: Session with this ID not found` |
| Second attach request | 03:08:02.005 | `mme.log:50` | - |
| CCA for the second attempt | 03:08:02.297 | `epc-pgwc.log:117` | 200 ms |
| Attach complete | 03:08:04.975 | `mme.log:57` | first attempt already failed |

Which node was "ready" before its Diameter peer was? **Every node whose healthcheck only
tested HTTP.**

- The **PCRF** answered `GET /epc/status` (`"status":"UP"`) and its Docker healthcheck was
  green while its own log still printed `peer TCP connected ... (awaiting CER/CEA)` at
  03:07:55.175 (`epc-pcrf.log:56`) - 20 s **after** the attach started. The PGW-C Gx CCR at
  03:07:48.99 hit that cold association and its 2000 ms timer fired. The first CCA that
  reached a live session is 03:08:02.297 (`epc-pgwc.log:117`); the exact CEA time is
  inference (no capture of this run), the not-ready-at-03:07:55 is solid.
- The **PGW-C** was likewise UP before Gx was usable; it rejected the S5-C Create Session
  after the CCR timeout (`epc-pgwc.log:98`).
- The **HSS** was UP at 03:04:42 while its first S6a request took 5.85 s to appear at the
  HSS and the whole AIR/ULR phase delayed EBI allocation by 12.6 s (35.585 -> 48.228).
- The **CSCFs** logged `=== Elisa Ready ... cxPeerReady=false ===` (`icscf.log:115`,
  `scscf.log:117` in this run) - the word "Ready" with the peer not ready.

The Gx CCR timeout is the trigger; the cold HSS is what made the attach start late enough
to overlap it. Both are the same class: traffic starts before the Diameter associations are
usable.

## The two-minute wait before the first Diameter exchange - solid observation

In 171210 the PCRF TCP connection to the PGW-C was established at 10:07:45.964
(`epc-pcrf.log:55`). The first PCRF Diameter exchange in the capture is a Device-Watchdog
Request 120.47 s later (frame 58, 10:09:46.436), answered at 10:09:46.766 (frame 60,
+120.80 s); frames 21/22 (MME-HSS) are Device-Watchdog too. The capture holds no CER/CEA
(command 257 appears nowhere in it), so it cannot show when CEA completed: the Gx exchange at
10:09:52.169/.372 (CCR/CCA) only bounds CEA to before it. In 101618 the "awaiting CER/CEA" line repeats at
2-minute steps (`epc-pcrf.log:54-57`: 03:04:43, 03:06:43, 03:07:55, 03:08:02) - each line
is evidence the association was still waiting then, so the last one is a lower bound, not
the CEA time. So under a cold start the Diameter association needs at least about two
minutes after TCP connect before it is usable, and nothing in the stack waits for it. Why
is inside the vendor `ra-diameter` retry behaviour; W30 does not change a timer.

## Up-abort runs (`logs-up-*`)

These have no call and no capture; they show the phases before traffic. Two of them
(`092054`, `121123`) aborted on a Postgres lock wait: the Flyway PostgreSQL advisory lock
(`../int/loadtest/pcaps/p1/logs-up-20261219-121123/elisa-p1-epc-pgwc-1.log:65-74`). In
`101618` no Postgres lock wait appears. The up-abort runs also show that a JVM which fails
during startup still writes its AOT cache at exit (`logs-up-092054/elisa-p1-epc-hss-1.log:136`),
which is why an up abort can leave a warm cache behind (REPORT section 4, Q3).

## What is solid and what is inference

Solid: every timestamp in the tables; frame numbers and their times; `started in Xs`;
the presence of "awaiting CER/CEA" at a given time; TCP connect -> Device-Watchdog
120.47/120.80 s in 171210; the 2000 ms Gx timeout and the late CCA; attach complete/failure lines.

Inference: the exact CEA time in 101618 (no capture); the split of the 1.401 s AIR/AIA
between JIT, JDBC and Milenage (no profile exists in the archive); the 1.377 s inside
FreeSWITCH (no FS profile); that the `;1`/`;2` session lines are the AIR and its retry.
P1-24's 2.9 s / 4.3 s cannot be re-measured (capture not archived).

## Readiness gate (code diagnostics; the compose gate was taken back, P1-46)

Evidence above points at the ordering, not at a protocol timer. The gate in code is:

- Elisa: `et.elisa.bootstrap.PeerReadiness`, required in `ElisaBootstrap.wireDiameterRa` when a
  Diameter peer host is configured, probed by `isPeerReady()`; `HealthResource` keeps
  `/q/health` (liveness) and adds `/q/health/ready` (503 with the waiting peer while cold).
- EPC: `et.epc.host.ReadinessGate`, required in `EpcBootstrap.bindDiameter` from
  `DiameterPeerPort::live` (`isPeerReady()`); `/epc/status` stays HTTP 200 and carries
  `"ready"` (and `"waiting"`) as a diagnostic. `docker-compose.p1.yml` does not check that
  field: the CEA-gated healthchecks were taken back (P1-46 - the vendor readiness flag
  stayed false for 14 min while the Diameter association was established, DWR/DWA on the
  wire), so the Dockerfile HTTP checks apply again.
- Tests: `PeerReadinessTest` (6), `HealthResourceTest` (4), `ReadinessGateTest` (6). No timer,
  retry count or timeout was changed; the existing health budgets do the waiting.

Limitation to know: `ra-diameter` exposes `isPeerReady()` as "any peer is CEA-ready"
(`DiameterPeerTracker.isPeerReady()`), so a node with several Diameter peers (the HSS with
MME + I-CSCF + S-CSCF) is gated on its first ready peer, not on all of them. Per-association
readiness is not in the vendor API; the P1 case that failed (PCRF/PGW-C, one peer) is exact.

## AOT comparison

The AOT cache is the mechanism that addresses the first-call cost; it is coordinator-run
(no docker in this work package). See `.agent/REPORT.md` for the pipeline audit and the exact
commands. Two warm runs are not a comparison: `tools/p1-aot-compare.sh` now records every
node's cache mode and `tools/p1_stats.py aot` refuses a pair that is not cold -> warm.

## 2026-12-23: measured cause and the two fixes (w47, w48)

Measured with JFR on every JVM (`JVM_JFR_DIR`, off by default) and with the pcap of each run.

**Cause on this lab host.** `/var/lib/docker` (image layers, Postgres volumes, the AOT volume) is on a
rotational laptop disk (`sda`, ST1000LM035, `ROTA=1`); the OS is on NVMe. The host has 16 GB with about
7 GB in zram swap, and srsENB/srsUE keep the machine at 60-75 % CPU. During a run the jar pages leave the
page cache; the first transaction of a node then loads its classes from the jars on that disk. JFR of
`logs-20261223-103608`: the PCRF's first Gx CCR spent 1.65 s and the HSS's first S6a AIR 2.1 s (62 reads)
in jar reads of 20-310 ms each, with the JVM at 1-5 % CPU; the PGW-C's 2000 ms Gx timer fired 124 ms
before the CCA (Create Session cause 73, P1-20 behaviour, correct). The AOT cache did not help in the lab
because every build changes its key (jar mtime), so the first run after a build is always cold.

**w47 (eager stores).** `@ApplicationScoped` beans are built on their first call: the S-CSCF opened its
Cx user-data, dialog-checkpoint and registration-home Infinispan caches inside the first REGISTER and the
call-session cache inside the first INVITE (their "ready" lines at 17:20:57-58 in `logs-20261223-002505`).
They are `@Startup(StartupOrder.BEFORE_BOOTSTRAP)` now; `StartupOrderTest` fails for any new lazy bean
with start work (allow-list with reasons; `SoftHangWatchdog` and `PendingChargeSweeper` stay lazy on
purpose, P1-76). 33 log lines that printed `%s` literally (Log4j2 takes `{}`) were fixed.

**w48 (class list).** Each JVM writes the classes it loads (`-Xlog:class+load`, one file per JVM: with
`-XX:AOTCacheOutput` a second JVM assembles the cache at exit, inherits `-Xlog` and would otherwise
overwrite the list). The next start merges the files and `ClassPreloader` (`@Startup`, before the
endpoints are bound) loads those classes without initialising them. The list is keyed by role, not by
jar checksum, so it survives a rebuild. A diagnostic JFR run starts without the AOT cache (the two do not
combine: "JFR will be disabled during CDS dumping"; "Mismatched values for property jdk.module.addmods").

**Harness.** SIPp ran as pid 1 of a fresh container, so every SIPp run sent Call-ID `1-1@<ue>` and branch
`z9hG4bK-1-1-0` again (RFC 3261 §8.1.1.4 / §8.1.1.7) and the verdict counted the next stage's REGISTER as a
retransmission (9 of the 15 "retransmissions" of run 113233). `sipp_ue` now shares the UE container's pid
namespace.

| Run | Preload | First AIR | First CCR | First UAR | REGISTER -> 401 at the UE | Verdict |
|---|---|---|---|---|---|---|
| 002505 (before w47) | - | 3187 ms | 823 ms | 168 ms | 5.25 s | 48/49 |
| 110114 (w47) | none yet | 6088 ms | 2826 ms | 763 ms | 6.12 s | 44/49, attach first attempt FAIL (cause 16, 73) |
| 111912 (w47+w48 v1) | 3 k classes (list overwritten) | 1641 ms | 709 ms | 855 ms | 7.16 s | 48/49 |
| 113233 (w47+w48) | 24-44 k classes, 3-7.7 s at boot | 620 ms | 138 ms | 30 ms | 2.49 s | 48/49, GTPv2 retransmissions 0 |
| 114733 (+ harness pid fix, JFR on, AOT off) | same | 408 ms | 589 ms | 47 ms | 1.50 s | 48/49, SIP retransmissions 20, all genuine |

**Still open (retransmission row stays FAIL).** In 114733 every remaining SIP retransmission is real: the
first REGISTER (1.5 s to the 401) and the authenticated REGISTER (S-CSCF 620 ms from SAA to the 200, with a
107 ms socket read in the window, JFR), the S-CSCF's third-party REGISTER to FreeSWITCH (401 after 3.08 s,
no xml_curl request in that window: inside FreeSWITCH), and the BYE of the call to `sip:1000` towards
FreeSWITCH. The JVMs are not CPU-bound in these windows (5 %); the host is (75 %). 113233 had no GTPv2
retransmission; 114733 has none either. One run each: not yet the 10 green cold-start runs of the
acceptance gate.
