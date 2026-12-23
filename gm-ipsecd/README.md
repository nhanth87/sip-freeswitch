# gm-ipsecd — the Gm IPsec SA daemon (slice A)

`gm-ipsecd` programs the Linux kernel xfrm SAD/SPD for the two pairs of
unidirectional ESP security associations that TS 33.203 clause 6 establishes
between a UE and the P-CSCF on the Gm interface. It is a C17 daemon driven by
the JVM (Elisa) over a versioned text protocol on a unix socket; **no SIP
packet passes through this process**. The SIP security-mode set-up itself
(RFC 3329 `Security-Client/Server/Verify`, CK/IK handling, key expansion) is a
later slice (B) and is **not** in this tree.

## Scope

- `src/` — the daemon (C17, libmnl, NETLINK_XFRM).
- `tests/unit.c` — ASan/UBSan unit tests (parsing, validation, backend
  selection, key wipe, expire decode).
- `tests/e2e.py` — drives the real daemon over a real unix socket and checks
  the resulting `ip xfrm` state/policy in a `unshare -Urn` namespace.
- `Makefile` — `all` / `unit` / `e2e` / `e2e-san` / `test` / `check`.

## Build and test

```bash
make all          # .tmp/gm-ipsecd
make unit         # ASan/UBSan unit binary
make test         # unit + e2e (netns under unshare -Urn where available)
make check        # test + e2e against an ASan/UBSan daemon
```

Requires `gcc`/`clang`, `libmnl`, `iproute2` and `unshare` (util-linux). The
daemon needs `CAP_NET_ADMIN` in its network namespace to program xfrm.

Run: `gm-ipsecd --sock /run/gm-ipsecd.sock --backend xfrm [--max-pairs N]`.

## Backend contract

A backend programs a full **SA pair** and reports the daemon's capabilities.
The backend is selected once at start; the SIP side must not know which one
runs.

| Backend       | Built | Notes                                        |
|---------------|-------|----------------------------------------------|
| `xfrm`        | yes   | NETLINK_XFRM, software crypto, transport mode |
| `xfrm-offload`| no    | named setting; selecting it is **refused at start** |
| `qat`         | no    | named setting; refused at start               |
| `dpdk`        | no    | named setting; refused at start               |

Selecting a backend that is not built fails with a clear message and exit
code 2 — never a silent fallback to `xfrm`. `CAPS` reports `built=0` for the
unbuilt ones. The backend interface is `struct gm_backend` in `src/gmid.h`:
`init/close`, `add_pair`, `delete_pair`, `flush`, `refresh_all` (per-SA
stats), `dump` (kernel re-read) and `mon_fd`/`poll_events` (SA expiry
notifications).

### SA pair

One pair = two unidirectional ESP SAs protecting traffic between one P-CSCF
protected port and one UE protected port (TS 33.203 clause 6.2 lines
1463–1466):

- **inbound** SA — remote→local, SPI `spi_in` (allocated by the P-CSCF);
- **outbound** SA — local→remote, SPI `spi_out` (allocated by the UE).

Both share the same endpoints and keys but differ in SPI (clause 7.1 note 3).
The transport-protocol selector allows **UDP and TCP** (clause 7.1 line
1642), so each direction installs one policy for UDP and one for TCP.

The link from a decrypted SIP message to its SA is by **protected port +
address + SPI**, carried explicitly by the protocol — not by a mechanism only
one backend has.

## Protocol (version 1)

Newline-terminated UTF-8 text over a unix stream socket; one response per
request; multi-line responses end with a line `END`. A client must send
`HELLO 1` first; a version mismatch is refused and the connection closed.

```
HELLO 1
  -> OK version=1            (mismatch: ERR VERSION want=1 got=N, then close)

PING                         -> OK version=1 pairs=N
CAPS                         -> CAP ... lines, then END
ADD pair=N src=A dst=B lport=P rport=Q spi_in=S spi_out=T ealg=... ialg=... [ck=HEX] [ik=HEX]
  -> OK pair=N | ERR CODE text
UPD  (same fields)           -> replace an existing pair (ERR NOTFOUND if absent)
DEL pair=N                   -> OK | ERR NOTFOUND
BATCH
  PAIR <fields as ADD>
  ...
  END                        -> OK added=N | ERR (all-or-nothing)
STATS [pair=N]               -> STATS ... lines, then END
FLUSH                        -> OK
DUMP                         -> D state ... / D policy ... lines, then END
WATCH                        -> OK (subscribe to asynchronous events)
```

Fields:

- `src`/`dst` — IPv4 addresses (local P-CSCF / remote UE); must differ.
- `lport`/`rport` — protected ports, 1..65535.
- `spi_in`/`spi_out` — 32-bit SPIs, `>= 0x100` (RFC 4303 clause 2.1: 0 and
  1..255 reserved), and `spi_in != spi_out`.
- `ealg` — `aes-cbc` | `aes-gcm` | `null`.
- `ialg` — `hmac-sha-1-96` | `aes-gmac` | `null`.
- `ck`/`ik` — hex key material.

Algorithm combinations (TS 33.203 Annex H) and key lengths (Annex I):

| ealg      | ialg            | ck    | ik    |
|-----------|-----------------|-------|-------|
| `aes-cbc` | `hmac-sha-1-96`| 16    | 20    |
| `aes-gcm` | `null`          | 20*   | —     |
| `null`    | `hmac-sha-1-96`| —     | 20    |
| `null`    | `aes-gmac`      | —     | 20*   |

\* 128-bit key + 32-bit salt (RFC 4106 / RFC 4543). The key expansion from
IK/CK to these ESP keys (TS 33.203 Annex I) is done by the SIP side (slice B);
the daemon programs the already-expanded keys.

Events (pushed to `WATCH` clients):

```
EVENT SOFT_EXPIRE [pair=N] spi=S          (XFRM_MSG_EXPIRE, soft)
EVENT HARD_EXPIRE [pair=N] spi=S          (XFRM_MSG_EXPIRE, hard)
EVENT SEQ_NEAR_END pair=N spi=S count=C   (outbound SA near 2^32, RFC 4303 2.2)
EVENT INTEGRITY_FAILURE pair=N spi=S count=C (per-SA integrity_failed)
```

## Key hygiene

Keys are accepted only over the socket, validated against the algorithm
length, programmed into the kernel, then wiped (`gm_wipe`) from every buffer.
They never appear in a log, a command line, an error, statistics, `DUMP` or
`CAPS` output. `DUMP` reports key *lengths* only. `tests/e2e.py` asserts the
key bytes are absent from the daemon log and from `STATS`/`DUMP` replies.
