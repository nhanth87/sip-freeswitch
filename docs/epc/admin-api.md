# EPC admin API (epc-host :8099)

Management API for the EPC control plane (HSS / PCRF policy), used by the Elisa
admin UI. Every path is on the EPC host HTTP port (`quarkus.http.port`, 8099),
never on the Elisa SIP edge.

Source: `epc/epc-host/src/main/java/et/epc/host/admin/` plus
`EpcConfigResource`, `EpcPcrfRuleResource`, `EpcStatusResource`, `EpcSessionResource`.

## Authentication

| Item | Value |
|------|-------|
| Header | `X-EPC-Admin-Key` |
| Configured key | `epc.admin.api-key` (env `EPC_ADMIN_API_KEY`) |
| Actor (optional) | `X-EPC-Actor`, recorded in the audit row |
| Open path | `GET /epc/status` only |

- The key is compared in constant time (`MessageDigest.isEqual`).
- No key configured: every protected path answers **503**, never open.
- Missing or wrong key: **401**.
- `/epc/status` reveals only up/down: `{"status":"UP","links":{"s6a":{"live":true},...}}`
  where `live` is peer evidence (CEA / GTP Echo / PFCP Association), never LISTEN.

## Audit

Every admin write appends one row to `epc_admin_audit` (Flyway `V11`):
`time, actor, action, target, result, changed_fields`. `changed_fields` is JSON
with Ki / OPc / AMF and any secret-looking key replaced by `***redacted***`.

Subscriber writes insert the audit row **in the same transaction** as the data
change: if the audit insert fails, the action is rolled back and refused.

`GET /epc/admin/audit?limit=20&offset=0` returns newest first:
`{items:[{id,time,actor,action,target,result,changedFields}],limit,offset,total}`.
`limit` is capped by `epc.admin.page.max` (default 200).

## Subscribers

Base path `/epc/admin/subscribers`. Bodies are JSON.

| Method | Path | Meaning |
|--------|------|---------|
| GET | `/` | paged list; `?limit=&offset=&q=` searches IMSI, MSISDN, IMPI, IMPU |
| POST | `/` | create; duplicate IMSI -> **409** |
| GET | `/{imsi}` | one subscriber; unknown -> **404** |
| PUT | `/{imsi}` | update; unknown -> **404** |
| POST | `/{imsi}/suspend` | suspend (CLR + RTR) |
| POST | `/{imsi}/resume` | resume (IDR + PPR) |
| DELETE | `/{imsi}` | delete (CLR + RTR, every row) |
| POST | `/{imsi}/sim` | change SIM (`newImsi`, `ki`, `opc`, `amf`, `resetSqn`) |
| PUT | `/{imsi}/apn/{apn}` | APN profile (QCI, ARP, AMBR, default flag) |
| DELETE | `/{imsi}/apn/{apn}` | APN profile delete |
| PUT | `/{imsi}/ims` | IMPI, IMPUs, iFC (`serviceProfileJson`) |
| GET | `/{imsi}/registration` | serving MME + IMPU registration state |

### Create body

```json
{
  "imsi": "001010000000001",
  "msisdn": "+251911000001",
  "mcc": "001",
  "mnc": "01",
  "enabled": true,
  "defaultApn": "internet",
  "qci": 9,
  "arpPriority": 8,
  "preemptionCapability": false,
  "preemptionVulnerability": true,
  "ueAmbrUlBps": 1000000000,
  "ueAmbrDlBps": 1000000000,
  "chargingCharacteristics": 0,
  "ki": "465b5ce8b199b49faa5f0a2ee238a6bc",
  "opc": "cd63cb71954a9f4e48a5994e37a02baf",
  "amf": "8000",
  "apns": [
    {"apn": "internet", "qci": 9, "arpPriority": 8,
     "apnAmbrUlBps": 100000000, "apnAmbrDlBps": 100000000}
  ],
  "impi": "001010000000001@ims.lab",
  "impus": ["sip:001010000000001@ims.lab"],
  "serviceProfileJson": "{\"ifc\":[]}"
}
```

`msisdn` is required. `ki`/`opc` are write-only; a half-given pair is accepted
only when the other half already exists for that IMSI. They are AES-wrapped by
the secret store (`epc_secret`) and never returned, logged or audited.

### Validation (400 with the field name)

| Field | Rule | Reference |
|-------|------|-----------|
| `imsi` | 6-15 digits (MCC 3 + MNC 2/3 + at least one MSIN digit) | S6a User-Name formatted per TS 23.003 §2.2 (TS 29.272 §7.3.2) |
| `msisdn` | E.164: optional `+`, 1-15 digits, no leading 0 | ITU-T Rec. E.164 (referenced by TS 29.272) |
| `ki`, `opc` | 32 hex characters (16 octets) | TS 33.102 Annex B |
| `qci` | 1-255 | TS 29.212 §5.3.17 (standard values: TS 23.203 table 6.1.7) |
| `arpPriority` | 1-15 | TS 29.212 §5.3.45 |
| bit rates | >= 0 | TS 29.212 §5.3.32 (AMBR) |
| `apn` | letters/digits/`-`/`.`, <= 100, no `*` | TS 29.272 §5.2.2 (TS 23.003 §9.2) |
| `mcc` / `mnc` | 3 digits / 2-3 digits | TS 23.003 (Visited-PLMN-Id) |

Duplicate -> 409, unknown -> 404, bad input -> 400. Every write invalidates the
`CachingHssRepository` entry for the IMSI.

### Network effect (reported in the response)

The response carries:

```json
"diameter": {
  "linkUp": true,
  "messages": [
    {"command": "CLR", "sent": true},
    {"command": "RTR", "sent": false, "reason": "no S-CSCF bound"}
  ]
}
```

| Action | Messages |
|--------|----------|
| suspend / delete | S6a CLR (TS 29.272 §7.2.7, Cancellation-Type SUBSCRIPTION_WITHDRAWAL=2 per §7.3.24), Cx RTR (TS 29.229 §6.1.9, Reason-Code PERMANENT_TERMINATION=0 per §6.3.17) |
| resume / profile update / APN / IMS identity | S6a IDR (TS 29.272 §7.2.9), Cx PPR (TS 29.229 §6.1.11) |

CLR/IDR need a serving MME and RTR/PPR a bound S-CSCF; without a destination the
message is reported `sent:false` with the reason, never silently dropped.
`linkUp` is the Diameter peer state (`isPeerReady()`), not a listening socket.

## Sessions (live PDN connections)

Base path `/epc/admin/sessions` (`EpcSessionResource`). A session row is one
`SessionCheckpoint` of a PDN connection as this node's session store holds it -
one row per role (`sgw` at the SGW-C, `pgw` at the PGW-C). With `epc-cluster`
Infinispan every node lists the same rows; in `LOCAL` mode each node lists its own.

| Method | Path | Meaning |
|--------|------|---------|
| GET | `/` | paged list: `?limit=&offset=&q=&role=sgw\|pgw`; `q` searches IMSI, APN and session id |
| POST | `/disconnect` | body `{"sessionId":"pgw|001010000000001/5"}`; starts the Delete Bearer procedure, answers **202** |

Item shape:

```json
{"sessionId":"pgw|001010000000001/5","role":"pgw","imsi":"001010000000001","apn":"internet",
 "ebi":5,"ueIpv4":"10.64.0.2","state":"ACTIVE","ownerNodeId":"epc-pgw-1","generation":3,
 "chargingId":268435456,"pfcpSeid":"4294967297","s11cTeid":"","s5cTeid":"0x7777",
 "mmeS11":"4097@192.0.2.50","sgwS5c":"30583@192.0.2.50","pgwS5c":"...","pgwcPeer":"192.0.2.30:2123",
 "arp":100,"bearers":[{"ebi":5,"kind":"default"},{"ebi":6,"kind":"dedicated"}]}
```

`state` is `ACTIVE`, `DISCONNECTING` (a Delete Bearer Request is in flight) or
`RELEASING` (the Sxb Session Deletion awaits the final usage). `bearers` lists
the default bearer plus the dedicated bearers this node knows.

### Disconnect is a procedure, not a store delete

The row is normalized to its PDN connection [IMSI, default EBI] and the PGW-C
sends the **Delete Bearer Request** of the PGW-initiated bearer deactivation:

- TS 23.401 §5.4.4.1 step 2: the PDN GW sends a Delete Bearer Request (PTI, EPS
  Bearer Identity, Cause, ...) to the Serving GW, which relays it to the MME.
- TS 29.274 §7.2.9.2, Table 7.2.9.2-1 :1733: with the whole PDN connection to be
  released the message carries the **Linked EPS Bearer ID** and no EPS Bearer IDs IE.
- TS 29.274 §7.2.10.2: the Delete Bearer Response comes back through the SGW-C;
  then the PGW-C removes the bearer context (Sxb Session Deletion, final usage
  charged) - so the checkpoint disappears only after the peer answered.

Answer of an accepted disconnect:

```json
{"sessionId":"pgw|001010000000001/5","imsi":"001010000000001","ebi":5,
 "procedure":{"message":"Delete Bearer Request","sent":true,"sequence":9,
              "spec":"TS 23.401 §5.4.4.1 step 2; TS 29.274 §7.2.9.2 (LBI)"}}
```

Errors: **400** blank or malformed `sessionId`; **404** no such session;
**409** this node cannot run the procedure (no PGW-C role, no PGW-C context for
the IMSI/EBI, no S5-C peer recorded, or one is already in progress) - the reason
is in `error`. A rejected or unanswered Delete Bearer Response keeps the session
and is logged; the operator can retry. Each accepted request writes the audit row
`session_disconnect` (target = session id, result `requested`) on its own
connection: the Delete Bearer Request has already left the node, so a failed
audit insert answers an error but cannot unsend it.

### Inbound Delete Bearer Command / Failure Indication

The EPC also implements the *messages without explicit response* procedure
(TS 29.274 §4.2.5 :309) where its roles are the receivers:

- **SGW-C**, S11 from the MME: Delete Bearer Command (66) → forwarded on S5/S8
  with the SGW S5-C Sender F-TEID (Table 7.2.17.1-1 :2389). The PGW's answer
  (Delete Bearer Request, or Failure Indication 67) is relayed back to the MME.
  If the SGW cannot name the PDN connection it answers 67 itself (Cause 64
  "Context not found" for an unknown tunnel, 72 "System failure" when the EBIs
  select none of several PDN connections on the tunnel).
- **PGW-C**, S5/S8 from the SGW-C: Delete Bearer Command (66) → the usable
  dedicated EBIs are deleted by a Delete Bearer Request whose sequence is the
  Command's (TS 29.274 §7.6 :3641) and whose Failed Bearer Contexts list the
  ones that could not be deleted (Table 7.2.9.2-1 :1736). If none can be deleted
  the PGW answers **Delete Bearer Failure Indication** (67, Table 7.2.17.2-1/-2:
  Cause + the failed Bearer Contexts); for an unknown PDN connection with
  header TEID 0 and Cause 64 (TS 29.274 §7.2.17.2 :2422).

This stack has no MME role (the host operator owns the MME), so the S11 leg is
the peer's: the EPC only forwards it.

## PCC rules
Base path `/epc/pcrf/rules` (TS 29.212 §4.5.2, PCRF-initiated provisioning).

| Method | Path | Meaning |
|--------|------|---------|
| GET | `/` | list; `?apn=` filter |
| GET | `/{apn}/{name}` | one rule; unknown -> 404 |
| PUT | `/{apn}/{name}` | create/replace (form fields `qci,arp,preemptCap,preemptVuln,mbrUl,mbrDl,gbrUl,gbrDl,ratingGroup,serviceId,flowDescription,gatingOpen`) + Gx RAR fan-out |
| DELETE | `/{apn}/{name}` | delete + PCC cache invalidation |

## Configuration

`GET /epc/config` - effective configuration.
`PUT /epc/config/{key}` - only the runtime-mutable keys
`epc.pcrf.usage-monitor-threshold`, `epc.up.urr.mode`, `epc.up.urr.poll-ms`;
anything else is 404. Every accepted PUT is audited.

## Properties

```properties
epc.admin.api-key=${EPC_ADMIN_API_KEY:}
epc.admin.page.max=${EPC_ADMIN_PAGE_MAX:200}
```

## Known limitations

- Listing subscribers reads `findAll()` and pages in memory; the admin API is
  for pilot-scale provisioning, not a bulk import path.
- The PCC rule PUT persists through `EpcBootstrap.updatePccRule` and then writes
  its audit row; a failed audit write answers 503 but cannot roll the rule back.
  Subscriber writes are fully transactional.
- Suspend/delete send CLR/RTR before the database transaction (the MME/S-CSCF
  must still be readable). If the transaction then fails, the peer was already
  told to cancel - the safe direction, and the action can be retried.
- RAR fan-out on PCC rule delete is not wired; cached decisions for the APN are
  invalidated so the next Gx decision re-reads the rule set.
- The static dashboard page at `/epc/` is served by Quarkus static resources and
  cannot send `X-EPC-Admin-Key`; its `/epc/config` fetch now answers 401.
