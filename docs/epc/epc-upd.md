# epc-upd — GTP-U user plane daemon

**Status:** C17 user plane of the EPC. One binary plays SGW-U and PGW-U; the
provisioned rules decide the role. It is not a JVM and it does not run inside
Elisa: the EPC control plane (SGW-C/PGW-C) drives it over a Unix socket.

**Spec:** GTP-U TS 29.281. Rule model follows the PFCP concepts of TS 29.244
(PDR/FAR/URR/QER) but the wire protocol to the daemon is the small v1 text
protocol below, not PFCP.

## Role

```text
UE ──S1-U──► SGW-U ──S5-U──► PGW-U ──SGi(TUN)──► PDN
               ▲               │
               └── control ────┴── /run/epc-upd.sock (SGW-C / PGW-C)
```

| Plane | Owner |
|-------|-------|
| GTP-U encapsulation, TEID demux, buffering, URR/QER | `epc-upd` |
| Session/rule decisions, PFCP, charging records | `epc-sgwc` / `epc-pgwc` |

The daemon never allocates UE addresses and never speaks PFCP. It receives
the full rule set of a session in one atomic `PUT`.

## Command line

```text
epc-upd --gtpu-addr A [--gtpu-addr B] [--sock PATH]
        [--tun NAME --ue-pool CIDR] [--mtu 1400] [--max-sessions 20000]
```

| Option | Meaning |
|--------|---------|
| `--gtpu-addr A` | Local IPv4 for GTP-U (UDP 2152). Repeat for multi-homing, max 4. Required. |
| `--sock PATH` | Control socket, default `/run/epc-upd.sock`. |
| `--tun NAME` | SGi side as a TUN device. Without it there is no SGi side. |
| `--ue-pool CIDR` | UE pool of the TUN. The daemon assigns `<network>|1` with the pool prefix to the TUN, sets its MTU and brings it up, so the pool is routed over SGi. Required with `--tun`. |
| `--mtu N` | TUN MTU and maximum inner packet on SGi, default 1400. |
| `--max-sessions N` | Session table limit, default 20000. |

`SIGTERM`/`SIGINT` stop the event loop, close the sockets and remove the
control socket. Fatal errors (bad arguments, bind/TUN failure) exit non-zero
with a message on stderr.

## Data path

All matching is by hash index (TEID or UE address); there is no scan over
sessions. UDP uses `recvmmsg`/`sendmmsg` in batches and one epoll loop
services both the data and control fds.

### Uplink (GTP-U in)

1. Decode the GTP-U header (optional S/PN/E fields and chained extension
   headers, every length bounds-checked).
2. Look up `(local address, TEID)`, then pick the matching PDR with the
   lowest `prec` whose `flow` matches (a PDR without `addr` matches every
   local address). Several PDRs may share a TEID or a UE: dedicated bearers.
3. Anti-spoofing: if the PDR has `ue`, an inner source address that differs
   is dropped and counted (`drop_spoof`). On a core-side PDR the inner
   *destination* is checked instead.
4. Apply QERs (gate, then token bucket), then the FAR:
   `forw` + `teid`/`addr` encapsulates, `forw` without TEID writes to SGi,
   `buff` queues, `drop` discards. URRs of the PDR are counted on egress.

### Downlink (SGi in)

A packet read from the TUN is matched by inner destination address against
core-side PDRs (`src=core`), lowest `prec` first, then the same QER/FAR/URR
steps. A GTP-U packet that carries downlink traffic is matched by its TEID
like any other GTP-U input; `src` decides the direction used for flow,
anti-spoofing and counters.

### GTP-U control messages

| Message | Behaviour |
|---------|-----------|
| Echo Request (1) | Echo Response (2) with Recovery IE (type 14); TEID 0, sequence number echoed. |
| G-PDU (255) | Forwarded as above. Unknown TEID → Error Indication (3) with TEID IE (type 16) to the sender, counted `drop_unknown_teid`. |
| End Marker (31) | Sent (empty payload) to the previous peer when a PUT changes a FAR target. |

### Buffering and DDN

`buff` keeps at most 64 packets per session, in order. The first buffered
downlink packet of a session pushes one `DDN seid= pdr=` to every `WATCH`
connection; no further DDN is pushed until the buffer is flushed. When a PUT
makes the FAR `forw`, the buffer is flushed in order. A PUT that keeps the FAR
buffering keeps the queued packets (and does not push another DDN).

### QER

`gate=closed` drops and counts `drop_gate`. `mbr_ul`/`mbr_dl` are token
buckets in bit/s, one bucket and one clock per direction, burst = one second
of credit. Over-limit packets are dropped and counted `drop_mbr`. Bucket
state of a QER id survives a `PUT` when its rate is unchanged.

### URR

Counters are per URR id and direction: inner IP bytes and packets. A `PUT`
that keeps a URR id keeps its counters (TS 29.244 usage reporting model).

## Control protocol v1

Unix stream socket, ASCII lines ending in `\n`, `key=value` fields separated
by one space. Several connections may be open; replies on one connection are
in order. Numbers are unsigned decimal, TEID is a decimal u32, addresses are
dotted IPv4.

| Request | Reply |
|---------|-------|
| `PING` | `OK version=1 sessions=<n>` |
| `PUT seid=<u64>` + rule lines + `END` | `OK` or `ERR <code> <text>` |
| `DEL seid=<u64>` | `OK` or `ERR NOTFOUND ...` |
| `FLUSH` | `OK` (drop all sessions) |
| `STATS` | `URR seid= id= ul_bytes= dl_bytes= ul_pkts= dl_pkts=` lines, then `END` |
| `COUNTERS` | `OK rx_gtpu= tx_gtpu= rx_sgi= tx_sgi= drop_unknown_teid= drop_spoof= drop_gate= drop_mbr= drop_buffer= drop_malformed=` |
| `WATCH` | `OK`, then `DDN seid= pdr=` pushes |

Rule lines inside `PUT`:

```text
PDR id= prec= src=access|core far= [teid= addr=] [ue=] [flow=] [urr=<id>[,<id>]] [qer=<id>[,<id>]]
FAR id= action=forw|buff|drop [teid= addr=]
URR id=
QER id= [mbr_ul=<bit/s>] [mbr_dl=<bit/s>] [gate=open|closed]
flow=<proto|any>,<remote ip/len|any>,<remote port lo-hi|any>,<ue port lo-hi|any>
```

`PUT` replaces the whole session atomically: on `ERR` nothing changes.
`teid` without `addr` matches every local address; `addr` requires `teid`.
`FAR ... forw` without `teid` sends the inner packet to SGi. Error codes are
`SYNTAX`, `NOTFOUND`, `CONFLICT` (TEID/address or UE already used by another
session), `LIMIT`. An unknown command, key or value is `ERR SYNTAX`.

## Counters

`COUNTERS` is cumulative since start:

| Counter | Meaning |
|---------|---------|
| `rx_gtpu` / `tx_gtpu` | GTP-U datagrams received / queued for send |
| `rx_sgi` / `tx_sgi` | inner packets read from / written to the TUN |
| `drop_unknown_teid` | no PDR for the TEID (uplink) or UE (downlink) |
| `drop_spoof` | anti-spoofing check failed |
| `drop_gate` | QER gate closed |
| `drop_mbr` | QER token bucket empty |
| `drop_buffer` | buffer full, no SGi side, or GTP-U send queue full |
| `drop_malformed` | bad GTP-U/IP header, or inner packet larger than `--mtu` |

## Deployment

The image is built from the `epc/` context and contains the daemon plus the
EPC host JVM; `upd/entrypoint.sh` starts both and stops both when either
exits. Environment:

| Variable | Meaning |
|----------|---------|
| `EPC_UPD_GTPU_ADDR` | Local GTP-U address; default the container's first IPv4. |
| `EPC_UPD_SOCK` | Control socket path. |
| `EPC_UPD_TUN` | TUN name; empty = no SGi. |
| `EPC_UPD_UE_POOL` | UE pool CIDR for the TUN. |
| `EPC_UPD_MTU` | Optional MTU. |
| `EPC_UPD_MAX_SESSIONS` | Optional session limit. |
| `EPC_UPD_NAT` | `1` = masquerade the UE pool out of `eth0` and enable `ip_forward`. |
| `EPC_UPD_NAT_IF` | Egress interface for NAT, default `eth0`. |

## Tests

```bash
cd epc/upd
make test        # unit (ASan/UBSan) + e2e (TUN leg under unshare -Urn)
make e2e-san     # e2e against an ASan/UBSan build of the daemon
```

`tests/unit.c` covers parsing, GTP-U decode (truncated/malformed), flow
match, token buckets, and the session index/conflict/buffering logic.
`tests/e2e.py` (Python stdlib only) runs real daemons on 127.0.0.x and drives
UE → SGW-U → PGW-U → TUN and back with real UDP sockets, checking payload
bytes, TEIDs per hop, counters, buffering order, DDN, spoof drop, Error
Indication and Echo.

## Limits and decisions

- IPv4 outer and inner only (TS 29.281 §4). IPv6 is rejected as malformed.
- One UE address per session across sessions (`CONFLICT`); several PDRs of
  one session may share it (dedicated bearers).
- Buffered packets are gated when buffered, not again when flushed.
- `--mtu` is enforced on SGi writes; oversized inner packets count as
  `drop_malformed`.
- The SGi/TUN side is optional so the same binary can be a pure SGW-U.
