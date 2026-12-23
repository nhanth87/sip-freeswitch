# EPC admin console (W11)

Operator UI for the EPC control plane inside the Elisa admin: topology, subscribers, PCC
policy, node configuration and audit - no CLI and no SQL. It talks to the EPC admin API
([`docs/epc/admin-api.md`](../epc/admin-api.md)) over HTTP; it never opens the EPC database.

## Pages and API calls

| Page | Node used | EPC API call |
|------|-----------|--------------|
| `/admin/epc` (topology, refresh 10 s) | every configured node | `GET /epc/status` (open path, no key) |
| `/admin/epc/subscribers` (search, page, create) | `hss` | `GET/POST /epc/admin/subscribers` |
| `/admin/epc/subscribers/{imsi}` (edit, suspend, resume, delete, SIM, APN, IMS identity, registration) | `hss` | `GET/PUT/DELETE /epc/admin/subscribers/{imsi}`, `.../suspend`, `.../resume`, `.../sim`, `.../apn/{apn}`, `.../ims`, `.../registration` |
| `/admin/epc/sessions` (live PDN connections, disconnect with confirmation) | every configured node | `GET /epc/admin/sessions`, `POST /epc/admin/sessions/disconnect` |
| `/admin/epc/policy` (PCC rules) | `pcrf` | `GET /epc/pcrf/rules`, `PUT/DELETE /epc/pcrf/rules/{apn}/{name}` |
| `/admin/epc/config` (per node) | every configured node | `GET /epc/config`, `PUT /epc/config/{key}` |
| `/admin/epc/audit` (paged) | `hss` | `GET /epc/admin/audit` |

A node named in the setting but absent from the deployment is reported as
`NOT CONFIGURED`; nothing is silently redirected to another node.

## Settings

```properties
sf.epc.nodes=${SF_EPC_NODES:}                  # hss=http://epc-hss:8099,sgwc=...,pcrf=...
sf.epc.admin-key=${EPC_ADMIN_API_KEY:}         # environment only
sf.epc.timeout-ms=${SF_EPC_TIMEOUT_MS:4000}
sf.epc.connect-timeout-ms=${SF_EPC_CONNECT_TIMEOUT_MS:2000}
sf.epc.page.max=${SF_EPC_PAGE_MAX:50}
```

- Node entries are `name=base URL`. Names are lower-case, unique and limited to
  `[a-z0-9_-]`. Only `http(s)://host[:port][/prefix]` is accepted: user info, a query or a
  fragment is refused so a key can never ride inside a node URL. A malformed entry is
  listed under "Configuration warnings" on the topology page and is never echoed (it
  could contain a secret).
- `sf.epc.admin-key` is sent only as `X-EPC-Admin-Key`; the logged-in operator goes in
  `X-EPC-Actor` (the audit actor). The key is never put in a URL, page, log line or error,
  and any text a node sends back is redacted of it before it is rendered.
- Calls use `java.net.http` with a connect and a request timeout. The console routes are
  blocking JAX-RS worker methods; nothing runs on an SBB event thread.

## Failure states

`GET /epc/status` is the only open EPC path; every other call carries the key. The
console renders, per node:

| State | Meaning |
|-------|---------|
| `● UP` | HTTP 2xx |
| `○ DOWN` | a reported link whose `live` is false (no peer evidence) |
| `✕ UNAUTHORIZED` | 401 - missing/wrong key |
| `✕ UNAVAILABLE` | 503 - no key configured on the node, or node not ready |
| `✕ NOT FOUND` / `✕ CONFLICT` / `✕ BAD REQUEST` | 404 / 409 / 400 |
| `? UNREACHABLE` / `? TIMEOUT` | no HTTP answer: refused or no answer in time |

Text and a marker carry the state; colour only repeats it. A failed call renders the
state and the reason, never an empty list, and never an old payload: the only remembered
thing is the timestamp of the last successful answer, printed as `last answer ... (STALE)`
when the current call failed.

## Roles

| Role | Access |
|------|--------|
| ADMIN | every EPC page and action |
| API key (`sf.admin.api-key`) | same as ADMIN |
| OPS | no EPC access (not named in the task; the console is more sensitive than the IMS pages, which are also ADMIN-only) |
| GD / TENANT | no access - the EPC subscriber view has no tenant field, so the API cannot scope "its own subscribers" |
| USER | no access |

Every route checks the role itself (page, fragment and write); hiding a rail link is not
the control. Unauthenticated page requests go to `/admin/login`; an authenticated
non-admin gets 403.

## CSRF

The existing admin POST routes rely on the `SameSite=Lax` session cookie only - a gap.
The EPC console does better: every form carries a token
`HMAC-SHA256(material, "elisa-admin-csrf-v1")` where material is the signed session token
(or, for API-key callers, the key). The server recomputes it from the request's own
credentials and compares in constant time; a missing or foreign token is refused with 403
before any EPC call. No server-side state is needed, so any node can validate a form.

## Validation and escaping

Input is validated on the server before a node is called, with the same rules as
[`docs/epc/admin-api.md`](../epc/admin-api.md): IMSI 6-15 digits (TS 29.272 §7.3.2,
TS 23.003 §2.2), MSISDN E.164, Ki/OPc 32 hex (TS 33.102 Annex B), QCI 1-255
(TS 29.212 §5.3.17), ARP 1-15 (TS 29.212 §5.3.45), bit rates >= 0, APN syntax
(TS 29.272 §5.2.2), MCC/MNC digits. A rejected value shows the field name next to the
form; an API 400 is rendered with its `field` and `error`.

Every value that comes from a node is HTML-escaped (`AdminPageRenderer.esc`, which covers
`& < > "`). Ki / OPc / AMF are write-only inputs (`type=password`, `autocomplete=off`,
never pre-filled) and are dropped from write results.

## Writes

Each write is a form post to an Elisa route that calls the EPC API and returns a fragment:
the HTTP state, the API answer and the **network effect** - every Diameter message with
`sent` true, or false and its reason (`linkUp` is the Diameter peer state, not a listening
socket). Destructive actions (suspend, delete, change SIM) use an in-page confirmation
(Alpine `epcConfirm`, no `window.confirm`), require an acknowledgement checkbox, and the
server refuses the action unless the matching `confirm` value is posted.

## Session disconnect

The sessions page lists, per configured node, every PDN connection of that node's session
store (role, IMSI, APN, bearers/EBI, UE address, TEIDs, state, owner). Every row comes from
the node's answer; a failed node renders its state and reason, never an empty table.

Disconnect is the one write on this page and it is a **procedure, not a store delete**:
the Elisa route validates the session id (`<sgw|pgw>|<IMSI>/<EBI>`), posts it to
`/epc/admin/sessions/disconnect`, and the PGW-C sends a Delete Bearer Request with the LBI
(TS 23.401 §5.4.4.1 step 2, TS 29.274 §7.2.9.2 Table 7.2.9.2-1 :1733). The confirmation is
in-page with an acknowledgement checkbox, as for the subscriber actions; the row stays in
the list until the SGW-C's Delete Bearer Response completes the procedure (the next 10 s
refresh shows it). A 409 (no PGW-C context/peer, already in progress) is rendered with its
reason. Details: [`docs/epc/admin-api.md`](../epc/admin-api.md) § Sessions.

## Tests

`EpcAdminClientTest` starts a real local HTTP server (JDK `HttpServer`) that answers as the
API document says - 200, 400, 401, 404, 409, 503, slow and down - and checks headers,
timeouts, redaction and parsing. `EpcAdminRoutesTest` drives every route against a fake
port: rendered content, escaping of a hostile MSISDN / APN / MME, role checks, CSRF,
paging and the never-empty-on-error rule. The session page adds the list and the
confirmed disconnect to it. **No real EPC node was used.**

On the EPC side `EpcSessionAdminServiceTest` drives the session list and the disconnect
against a real `PgwControl` with recording GTP-C/PFCP ports: the Delete Bearer Request is
on the wire, the checkpoint survives a refusal, rejection or timeout, and the audit row is
written. `GtpGatewaySbbTest` carries the 66/67 exchange through the SBB.
