# FreeSWITCH control plane

Source of truth = **PostgreSQL**. Runtime = FreeSWITCH. Control = **ESL** + **mod_xml_curl**.

## Live truth

| Field | Meaning |
|-------|---------|
| `eslLive` | ESL auth + successful command |
| `sofia` | Raw `sofia status` (do not invent UP) |
| `channels` | Parsed `show channels count` |

## Apply / Start / Stop

- `POST /admin/apply` → `reloadxml`
- `POST /admin/start` → `sofia profile external start`
- `POST /admin/stop` → `sofia profile external stop`

## xml_curl

FreeSWITCH → `POST http://elisa:8088/fs/xml` with `section=directory|dialplan`.
Elisa renders XML from `sf_extension` / `sf_dialplan_rule`.

## SIP ingress ACL (Elisa)

Default: **deny** (`sf.sip.acl.enabled=true`, `sf.sip.acl.default-action=deny`).

| Action | Meaning |
|--------|---------|
| `allow` | Approved peer CIDR/IP — INVITE/REGISTER accepted |
| `deny` | Explicit block (wins over overlapping allow) |

Rules live in `sf_acl_entry` with `list_name=sip-ingress`. Admin UI: `/admin/acl`.
Unapproved INVITE → SIP **403 Forbidden**. Peer IP from top Via `received=` / host (INVITE) or Contact host (REGISTER).

Each node also reloads on a **2 s TTL** (`sf.sip.acl.reload-seconds`, `AclReloadScheduler`):
a rule added through node-1 is enforced by node-2 within seconds without a restart. The
POST handlers still call `sipAcl.reload()` immediately on the serving node.

## Node scope

Every FS view (`/admin/sofia`, `/admin/fs-control`, ESL) talks to the FreeSWITCH paired
with **this** Elisa node (Elisa-i ↔ FS-i) and says so on the page. There is no fleet view.

## Conf editor

`/admin/fs-control` writes under `sf.fs.conf-dir` → `APP_HOME` → cwd. The console shows
the resolved root, its source and whether it is a real FreeSWITCH conf tree; read, write,
mkdir and list are **refused visibly** when it is not (a packaged runtime used to point it
at the HTML directory and still toast "Saved"). Paths are jailed lexically and against the
real path (`toRealPath`), so a symlink inside the tree cannot escape it.

## Dialplan

`/admin/dialplan` has create/delete for `sf_dialplan_rule` (name, destination regex, action,
priority 1-9999, optional tenant). `FsCallControl` evaluates them as routing rules on
`CHANNEL_PARK` with a 2 s cache, so a saved rule is live without Apply; there is no
FreeSWITCH bridge action to reload.

## Inventory-only pages

Conferences, Callcenter queues and Recordings only list rows
(`sf_conference_profile`, `sf_queue`, `sf_recording`); no writer or ESL control exists in
Elisa, and the pages say so. Recording rows show the call UUID, never the file path.
