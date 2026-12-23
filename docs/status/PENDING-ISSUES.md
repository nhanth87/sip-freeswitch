# PENDING ISSUES — MVNO improve plan (W1/W2/W3) + Log4j2-only landing

**Refreshed:** 2026-11-20 (added § HSS links; every older item below is unchanged from 2026-08-26) · **Updated:** 2026-08-26 · Plan: [`docs/agents/mvno-improve-plan.md`](../agents/mvno-improve-plan.md)
**Landed so far:** W1-a, W1-b, W2-a (Sprint 1) · W3-a, W3-b (Sprint 2 core) · Log4j2-only sweep (elisa 19 files + both poms + dist scripts).
**Test policy:** full test runs are **deferred to the end-of-features batch test** per owner — compile + enforcer green only until then.

## Production P1 (2026-12-18) — plan: [`p1-plan.md`](../agents/p1-plan.md)

Work is in separate worktrees, not merged, not proven end to end. Deviations from the specs are listed as such.

| # | Item | State |
|---|------|-------|
| P1-1 | S1-U / S5-U F-TEIDs carry the SGW-C / PGW-C address; PFCP responses ignored; no URR | in work |
| P1-2 | SGW-U / PGW-U forward nothing (`UpfPfcpSbb` never runs its commands) | in work (`epc/upd`) |
| P1-3 | Cx down → silent HSS-lite fallback; Cx blocks an SBB thread up to 3 s | in work |
| P1-4 | `/epc/config` and `/epc/pcrf/rules` writable without authentication | in work |
| P1-5 | ra-sip-servlet: a BYE from the called side went back to it, the UA was never told (RFC 3261 §15); no CANCEL handling (§9), 183 lost its SDP, no PRACK (RFC 3262) / UPDATE (RFC 3311), re-INVITE opened a second dialog (§14), ACK of a non-2xx was relayed (§17.2.1) | fixed in the library with wire tests; CSCF SBBs still to adopt it |
| P1-6 | Two nodes booting on an empty database both inserted the `admin` user; the losers failed to start | fixed, checked with three CSCFs booting together |
| P1-7 | First attach after a cold start: Create Session answered after 11.6 s, MME gave up at 7.5 s | open |
| P1-8 | **Spec deviation:** P- / I- / S-CSCF must act as SIP proxies (TS 24.229 §4.1, Record-Route §5.2.6.3.3, §5.4.3.2). Ours re-originate every call with new tags and Contact (B2BUA per hop), copy only a whitelist of headers, and the S-CSCF drops `Route` | open |
| P1-9 | Near-leg local To tag is not in the portable dialog: after an S-CSCF failover a BYE toward the UA has the wrong From tag (RFC 3261 §12.2.1.1) | open |
| P1-12 | **Spec deviation:** a PDN connection is identified by IMSI + EPS Bearer ID (TS 29.274 §7.2.1). SGW-C / PGW-C use IMSI + APN and hard-code EBI 5; the IP pool is keyed on the IMSI alone, so a second PDN connection would share the address | open, needed before the `ims` APN |
| P1-13 | **Spec deviation:** no End Marker support. The UP sends them only when the CP sets SNDEM with the new F-TEID and the UP announced EMPU (TS 29.244 §5.3.2); ra-pfcp has neither | open, needed for handover |
| P1-14 | ra-pfcp has no Measurement Period IE, so PERIO reporting is not possible; time + volume thresholds are used (TS 29.244 Table 7.5.2.4-1) | open |
| P1-15 | After an SGW-C failover a Downlink Data Notification lacks the ARP (TS 29.274 Table 7.2.11.1-1): it is kept per node, not in the session checkpoint | open |
| P1-16 | SGW-C ignores Error Indication reports from the SGW-U, DL Buffering Duration and Throttling from the MME (TS 29.274 §7.2.11) | open |
| P1-17 | `docs/3gpp/pdf` and `docs/3gpp/md` hold ETSI / 3GPP documents marked "do not redistribute" in a public repo | closed: the owner decided on 2026-12-18 that the documents stay |
| P1-18 | **Spec deviation:** PGW S5/S8 TEIDs must be assigned in a non-predictable manner (TS 29.281 §5.1, TS 33.250); `TeidAllocator` counts up | open |
| P1-19 | **Spec deviation:** QERs are not enforced at the UP: gate status, MBR and APN-AMBR (TS 29.244 §7.5.2.5) never reach the daemon, because ra-pfcp drops Create QER from the session state | open |
| P1-20 | **Silent fallback:** the PCRF's first Gx CCA took longer than the 2 s timer and the PGW-C went on with a policy of its own; the run still looked green. Now the Create Session is rejected; `EPC_PCRF_NO_ANSWER=local` is an explicit choice. `p1_assert.py` fails a run whose CCA comes after the Sxb establishment | fixed, unit-tested |
| P1-21 | P-CSCF, I-CSCF and S-CSCF answered a BYE themselves, before the far end (TS 24.229 §5.2.8.2, §5.4.5.2: the dialog ends with the 2xx to the BYE), and forwarded 100 Trying (RFC 3261 §16.7). Three tests asserted the wrong behaviour | fixed, unit-tested |
| P1-22 | The S-CSCF sends a terminating INVITE straight to the UE instead of along the registered Path, and has no original dialog identifier (TS 24.229 §5.4.3.3, §5.4.3.4) | in work |
| P1-23 | 200 (OK) to REGISTER lacks P-Charging-Vector / P-Charging-Function-Addresses, GRUU and Feature-Caps (TS 24.229 §5.4.1.2.2F d, e, g, j to l) | open |
| P1-24 | First transaction on a freshly started node is slow (2.9 s for the first AIR, 4.3 s between SAA and 200 OK), so GTPv2 and SIP retransmit. Seen on a 4-core machine shared with builds **2026-12-23:** cause measured (JFR): first transactions loaded classes from jars on the lab's rotational docker disk; S-CSCF stores built inside the first REGISTER. Fixed in int: eager stores (w47), per-role class preload (w48), SIPp Call-ID/branch reuse in the harness. Run 113233: AIR 620 ms (was 3187), CCR 138 ms (823), REGISTER->401 2.49 s (5.25), GTPv2 retransmissions 0. Still FAIL: genuine SIP retransmissions (cold CSCF REGISTER 1.5 s, FreeSWITCH third-party REGISTER 3.08 s). See `docs/agents/p1-cold-start.md`. **Owner decision 2026-12-23:** the remaining SIP retransmissions are accepted on this lab host (HDD + swap, srsRAN at ~75% CPU); retest on a stronger machine. The verdict row stays FAIL until then; this is a deferral, not a fix. | open, see P1-7 |
| P1-25 | **Spec deviations in Cx (TS 29.229), hidden for months by the HSS-lite fallback:** the SAA carried a Public-Identity with the M-bit, so a conforming S-CSCF drops it and no registration completes (seen on the wire 2026-12-18); every answer lacked Vendor-Specific-Application-Id; RAND‖AUTN, XRES and RAND‖AUTS were hex text instead of binary (§6.3.10, §6.3.11); the MAA named the private identity as Public-Identity; a failed resync used the S6a code 4181 (TS 29.228 §6.3.1: UNABLE_TO_COMPLY); epc-host ignored AUTS in a MAR; RTR / PPR were untyped | fixed on both ends, `p1_assert.py` checks every Cx answer |
| P1-26 | Cx: the HSS does not store the S-CSCF name at MAR (TS 29.228 §6.3.1 step 5), and RTR / PPR are addressed to the host in the Server-Name, not to the Origin-Host the S-CSCF used, so they may not be deliverable | open |
| P1-27 | micro-jainslee warns at runtime that the CSCF and call SBBs have no `@InitialEventSelect`, so "every event creates a new entity that is never removed". Whether entities pile up must be measured in the soak test | open |
| P1-28 | The profile from the SAA was cached for 7200 ms instead of 7200 s (Infinispan `lifespan(long)` counts milliseconds): every call more than 7 s after the registration got 403. Its lifetime now follows the registration | fixed, tested on a real cache |
| P1-29 | ra-sip-servlet: a response with a header list (`Allow: INVITE, ACK, ...`, what FreeSWITCH sends) could not be relayed; the call hung with an error in the log. A BYE matching no dialog went back to its sender instead of 481 (RFC 3261 §12.2.2) | fixed, wire tests |
| P1-30 | I-CSCF sent a second BYE to `scscf-2` by default, after a blocking TCP probe. Now only with `SF_IMS_SCSCF_PEER_URI` set. The probe still blocks an SBB thread for up to 200 ms when it is set | open |
| P1-73 | w31 (IES convergence) had four bugs, found on the P1 stack and fixed: (1) CMP SBBs made concrete were auto-deployed as bare instances before the RAs (`Unresolved @InjectRa`), every Cx answer lost — SBB classes abstract again, `$Concrete` carries CMP + IES and is registered/mapped; (2) I-CSCF dropped REGISTER responses — responses `initial` (RFC 3261 §16.7); (3) P-CSCF dropped the callee's 200 to BYE — BYE not terminal (§15.1.1); (4) I-CSCF leaked an entity per registration and per answered call — not record-routed (§16.6 step 4). Guards: `SbbComponentWiringContainerTest`, `CscfEntityLeakContainerTest`. Run 2026-12-23 00:25: 48/49 (retransmission only, P1-24), 0 `Unresolved @InjectRa`. JSR 240 text not on this machine | fixed (int) |
| P1-74 | One I-CSCF SBB entity left after the first registration + call of a run (not the SIP IES: a replay of the run's SIP events leaves none); suspect Cx at cold start; needs a key dump | open |
| P1-75 | Every Cx answer at a Diameter client logs Corsac `Session with this ID not found` (icscf 12, scscf 8, pgwc 4 per run, same before w31); answers still reach the SBB via the RA's pending map. RFC 6733 §8 session handling not checked Cause (2026-12-23): vendor ra-diameter sends requests as pre-encoded bytes (`CorsacDiameterTransport.send` -> `link.sendEncodedMessage`), outside Corsac's session layer, so Corsac's provider finds no session for the answer, throws and logs; the link listener still delivers it. Cold, this held the first UAA 1.7 s at the I-CSCF. The same transport calls `onPeerConnected` on every inbound message (log noise, resets the side tracker; `isPeerReady()` reads Corsac's OPEN state first). Fix in vendor ra-diameter, not yet done. | open |
| P1-76 | `SoftHangWatchdog` (enabled by default) and `PendingChargeSweeper` never start: `@ApplicationScoped` with the scheduler in `@PostConstruct` and nobody calls them. Starting the watchdog would flag stable calls older than 60 s; decide `onEntitySuspect` for long calls first. Listed as lazy on purpose in `StartupOrderTest` | open |
| P1-10 | FreeSWITCH ESL password is the vendor default and is committed | open |
| P1-11 | Private key of the lab MME certificate was committed. Now created locally by `epc/loadtest/open5gs/gen-lab-certs.sh` and git-ignored; the old key stays in the git history and must not be used | removed from the tree |

## HSS links (2026-11-20)

Standalone `HssMain` with Diameter S6a/Cx, SS7 MAP SAI (SCTP only) and HTTP/2 Nudm-UEAU on one AuC.
Doc: [`docs/agents/hss-links.md`](../agents/hss-links.md). Changes are in the working tree, not committed.

**Done (unit / integration proven, not wire-proven):**

| # | Item |
|---|------|
| H1 | `epc-crypto` `FiveGAka`: KDF (TS 33.220 B.2), KAUSF (TS 33.501 A.2), XRES* (A.4, low 128 bits), HXRES* (A.5) — `FiveGAkaTest` 20 |
| H2 | `epc-hss` `UeauService`: Nudm-UEAU generate-auth-data, SUPI + null-scheme SUCI, resync, causes per cached TS 29.503 v16.5.0 — `UeauServiceTest` 14 |
| H3 | `UdmUeauSbb` on `ra-http-server`; HTTP/2 h2c prior knowledge proven on loopback (`UdmUeauHttp2Test`); `jackson-bom` 2.21.8 in epc-hss pom |
| H4 | `HssLinks` / `HssApp` / `HssBootstrap` / `HssMain`: only enabled links boot, `Bound.verify()`, exit 2 on link failure, SS7 non-SCTP refused, public KEK refused unless `hss.lab=true`; no-arg SBB constructors removed (auto-deploy trap) |
| H5 | `mise.toml` (root + `epc/`): `java = "zulu-25"` (the pinned `zulu-25.34.17` was not installed) |
| H6 | Full `epc` reactor `mvn -o test` (2026-11-20, exit 0, 0 fail/err/skip): epc-api 363 · epc-crypto 448 · epc-hss 185 · epc-sgwc 27 · epc-pgwc 28 · epc-pcef 49 · epc-pcrf 47 · epc-up-linux 50 · epc-host 104 = **1301** |

**Open:**

| # | Item | Detail |
|---|------|--------|
| H-W1 | **Wire proof — SS7 only** | ✅ MAP SAI over M3UA/SCTP against a jSS7 VLR, quintuplets verified (2026-11-24, `hss-links.md` §8.3). Open: Diameter S6a/Cx against `HssMain`, a real AUSF, a real STP/SG; no 3GPP-published 5G AKA vector (self-derived KAT only) |
| H-R1 | Blocking JDBC on the SBB event thread | `JdbcHssRepository` (`reserveSqn`) runs on the event thread |
| ~~H-R2~~ | `HssSbb` / `HlrSbb` have no catch-all in `onEvent` | JDBC error or an S6a AIR with bad AUTS / missing RAND throws → no AIA / no MAP answer; peer waits for its own timer (`UdmUeauSbb` already answers 500) — **done 2026-11-24** |
| ~~H-R3~~ | Startup status printed once | `peerReady` / `m3uaRouteReady` are read `false` at boot; no live link status afterwards — **done 2026-11-24** |
| ~~H-R4~~ | Diameter default peer 127.0.0.1 | empty `hss.diameter.peers` = one server-role peer on loopback → set `hss.diameter.peers` for a real MME/S-CSCF — **done 2026-11-24** |
| ~~H-R5~~ | Home PLMN hard-coded 001/01 in `HssMain` | AIR without Visited-PLMN-Id → KASME bound to 001/01 — **done 2026-11-24** |
| H-R6 | `hss.jdbc.password` default `epc` | require it outside a lab |
| H-R7 | **epc-host KEK default** | compose `epc-hss` (epc-host) still defaults `epc.hss.secret.kek-hex` to the public KEK: `epc/epc-host/src/main/resources/application.properties`, `dist/epc/configs/application.properties`, `EpcRuntime.java` — not covered by the new `hss.lab` rule |
| H-R8 | Jackson BOM | any module that puts Vert.x next to `ra-jss7` needs `jackson-bom` 2.21.8 |
| H-R9 | SBB factory rule | SBBs registered via `registerSbbType` must not have a no-arg constructor |
| H-R10 | 3GPP gaps vs `epc-hss-pcrf-full3gpp.md` Phase A.3 | AIR returns one vector (ignores Number-Of-Requested-Vectors); no Δ window on resync; Cx MAR has no AUTS resync — vectors + MAR resync **done 2026-11-24**; Δ window on resync still open |
| ~~H-R11~~ | PUR has no MME allowlist check | any Diameter peer can mark a subscriber purged — **done 2026-11-24** |
| H-P1 | `HssMain` packaging | no dist / run script / compose service starts it; prove-the-artifact not done |
| H-D1 | Owner decisions pending | Elisa `HssLiteService` (second AuC + SQN space) · ~~GitHub repo visibility~~ decided 2026-11-24: **public** |

## Sprint 3 / next code

| # | Item | Detail |
|---|------|--------|
| P1 | **W1-c — Leg A1 keepalived VRRP pair** | compose sidecars (`network_mode: service:scscf-1/2`, `NET_ADMIN`), unicast peers on sf-net static IPs; nginx upstream → VIP-1/VIP-2 (hash semantics untouched). D1 locked: A1 lab / A2 declared prod direction |
| P2 | **W3-c — PCO tier-1 wire prove** | extend gtpc smoke client: CS Request with requested-PCO → tshark asserts IE 78 `0x000C`=VIP on BOTH hops (S11 + S5-C); pcap under `epc/loadtest/pcaps/` |
| P3 | **open5gs MME PCO relay verify** | `epc/loadtest/open5gs/config/mme.yaml` has no PCO/p-cscf lines yet — confirm mmed relays NAS↔GTP PCO before W3-c interop claim |

## Deferred gates (prove-artifact — NOT done)

| # | Gate | Why blocked |
|---|------|-------------|
| G1 | **Batch test run** (owner-mandated single pass at end of features): elisa suite (199 green pre-log4j2-sweep), epc reactor suite (102 green pre-log4j2), first execution of `Log4j2OnlyPolicyTest` ×2 | features still landing |
| G2 | **Repackage artifacts**: `tools/package-dist.sh` + `tools/package-dist-epc.sh` after log4j2/W3-b changes; dist/elisa tracked html+configs in repo are stale vs current poms | ship gate §6 production-p0 |
| G3 | **W1-d live kill prove ×2**: `nn-midcall-kill-1000.sh` BYE 200 post-kill + pcap + ESL remap evidence; destructive hygiene between runs | needs W1-c Leg A first |
| G4 | **W2-d provision prove**: API-provisioned identity → S6a attach → SIPp AKAv1-MD5 REGISTER → INVITE 1000 → CDR, scripted end-to-end | needs W2-b/c |

## Remaining plan items (not started)

- **W2-b** EPC subscriber REST on epc-host (PUT/GET/suspend, TXN over `epc_subscriber`+`epc_secret`+`epc_apn_profile`, admin-key auth, tenant_id col)
- **W2-c** Elisa fan-out `/api/mvno/v1/subscribers` + HTMX plane badges
- **W3-d** UE/NAS-level PCO delivery — deferred behind epc-p1 Phase-2 attach (G3 attach PCAP)
- **Per-row APN PCO override**: V8 columns `epc_apn_profile.pcscf_csv/dns_csv` exist but emission reads env defaults only (`PcoDefaults`) — wire row override when W2-b provisioning lands

## Cross-tree dependency

- Vendor **ra-gtpv2c PCO codec (IE 78)** lives in `~/ethiopia-working-dir/jain-slee/jain-slee/vendor-ras/ra-gtpv2c` (separate repo, branch `micro-jainslee-2`, remote `nhanth87`). Committed+pushed alongside this repo. epc resolves it from `.m2` as `com.microjainslee:ra-gtpv2c:1.2.0-SNAPSHOT`.

## Known footguns for the batch test

- elisa log4j2 sweep renamed jboss `*f()` calls mechanically (throwable moved last) — watch tests asserting log strings
- `ImsSecretMigrator` drops plaintext `ims_subscriber.ki/.opc` at boot — any test/dev DB with legacy rows migrates once; fresh PG gets V10-only path
- admin POST `/admin/subscribers` now **400s without ki/opc unless dev-login=true** — SIPp harnesses that relied on lab-pair endpoint are unaffected (`dev-login=true` default in lab)
