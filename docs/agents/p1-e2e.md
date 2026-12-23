# P1 end-to-end stack and test

`docker-compose.p1.yml` runs every core node as its own container, all ours: HSS, PCRF, SGW-C, PGW-C, SGW-U, PGW-U, P- / I- / S-CSCF,
FreeSWITCH, two PostgreSQL. External clients only: open5gs MME, srsENB, srsUE, SIPp.

```bash
tools/p1-e2e.sh all      # build + up + test + down; exit 0 only when every hop is PASS
tools/p1-e2e.sh up       # fresh databases, generated secrets in deploy/p1/.env (git-ignored)
tools/p1-e2e.sh test     # one attempt per step; pcap, logs and verdict in loadtest/pcaps/p1/
tools/p1-e2e.sh auth     # admin surface fail-closed probes (no pcap; needs a started stack)
tools/p1-e2e.sh down
python3 tools/test_p1_assert.py
```

`P1_OUT` selects the output directory (`loadtest/pcaps/p1` by default). The W16 tools
give every run its own directory; the srsENB/srsUE containers mount it, so two runs
can no longer overwrite each other's pcap, verdict and logs.

- The verdict comes from the capture only (`tools/p1_assert.py`): one line per hop, PASS / FAIL / NOT TESTED. A second attach
  attempt, a retransmission, a TEID that was never signalled, GTP-U sent to a control node or an unknown address is a FAIL.
- `up` waits on the HTTP healthchecks: `/q/health` (Elisa) and HTTP 200 on `/epc/status` (EPC). `/q/health/ready`
  (Elisa) and `"ready":true` on `/epc/status` (EPC) are diagnostics only: the CEA-gated healthchecks that read them
  were taken back (P1-46 - the vendor readiness flag stayed false while the Diameter association was established).
  Evidence and limits: `docs/agents/p1-cold-start.md`.
- The UE pool 10.64.0.0/16 is routed to the PGW-U, not NATed: the P-CSCF and FreeSWITCH see the UE's own address.
- SIPp runs in the srsUE network namespace with the UE address, so REGISTER, INVITE and RTP ride the GTP-U bearer.
- The UE's SIM (IMSI …001, TS 35.208 test set) and the IMS identity SIPp authenticates (`akasipp`, IMSI …009) are two
  subscribers, because SIPp can only use printable keys. They share the bearer, not the IMSI.
- Call between two users (stage `ab`, off with `P1_AB=`): `akasipp` calls `bobsipp`. Both are SIPp users on ports 16120 and
  16130 of the same UE address, so both ends ride the same bearer. Two UEs with a bearer each are not covered yet.
- The capture leaves out the ZMQ link between srsENB and srsUE (raw radio samples, about 200 MB/s). Packets dropped by the
  capture make the run fail: a missing packet would look like a missing hop.
- The stack needs about 5 GB of RAM and all four cores for two minutes while the JVMs start. Do not build at the same time.
- Negative user-plane case (P1-2): during `data`, `sgi-server` sends one UDP datagram to an address of the UE pool that no
  UE holds (it routes 10.64.0.0/16 via the PGW-U). `p1_assert.py` requires that probe in the capture and requires that the
  PGW-U never forwards it into S5-U/S1-U: a packet a UP must not forward.
- `auth` (P1-4) probes the EPC admin surface from inside `epc-pgwc`: `/epc/status` is open; unauthenticated GET
  `/epc/config`, PUT `/epc/config/{key}`, PUT/DELETE `/epc/pcrf/rules/{apn}/{name}` are refused (401, or 503 when no key
  is configured); a wrong key is refused; a refused write changes nothing; with the key a rule can be created, read and
  deleted. It prints one PASS/FAIL line per probe and an `AUTH PASS|FAIL` verdict, no pcap involved.

## Rows this harness does not prove yet

### P1-12 second PDN connection - open

The lab UE cannot bring up a second PDN connection, so no stage asserts one:

- `epc/loadtest/ran/ue_zmq.conf` has one `[nas] apn = internet`, no `[pdn]` block and no second APN field;
  `srslte_init.sh` copies exactly that file and substitutes one IMSI/Ki/OP set (`UE1_*` from `deploy/p1/ue.env`).
- `docker-compose.p1.yml` starts one `srsue` process (`COMPONENT_NAME: ue_zmq`).
- The image is `docker_srslte` with no tag (Docker resolves `latest`) and its build context is not in this tree, so the
  exact srsUE release cannot be named from here.

What is proven: this configuration has no way to configure a second PDN. What is not proven: whether a
network-requested PDN would be accepted. The row stays open and `p1_assert.py` does not simulate a second connection.

### P1-15 failover DDN with the checkpoint ARP - blocked, not asserted

A Downlink Data Notification after a failover needs a second SGW-C that takes a session over. In this tree:

- `docker-compose.p1.yml` defines one `epc-sgwc` (and one `sgwu`); `deploy/p1/topology.json` has one `sgwc` address.
  There is no `sgwc-2` service.
- `SessionCheckpoint` carries `arp`, and `SgwControl.buildDownlinkNotification` puts EBI + ARP into the DDN
  (TS 29.274 Table 7.2.11.1-1). A second SGW-C could in principle answer from the Postgres checkpoint
  (`SessionStore.findByPfcpSeid` reads it), but the P1 stack has no second service and the SGW-U's PFCP
  association to a replacement SGW-C is not exercised.

So the lab cannot do a real failover yet and no harness stage asserts the DDN ARP. When a second SGW-C and a restore
path exist, the stage is: kill `sgwc-1` mid-session, start `sgwc-2`, send downlink data to the UE, capture the S11 DDN and
assert that its EBI and ARP Priority Level equal the checkpoint's.
