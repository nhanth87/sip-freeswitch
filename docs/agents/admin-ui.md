# Admin UI (OTA sim-push standard)

- Disk templates: `app/html/admin/` + `app/html/partials/` with `{{TOKEN}}` substitution (no Qute).
- Vendored HTMX 2.0.4 + Alpine + `sf-shell.js` (Alpine.store `sf`, header `X-SF-Admin-Key`).
- Auth: HMAC cookie `sf_session` **or** `sf.admin.api-key` in the `X-SF-Admin-Key` header only (a key in the query string is refused with 400, S7).
- Dev login: retired (W15) — the bootstrap ADMIN comes from `SF_ADMIN_BOOTSTRAP_PASSWORD` and must change its password on first login.
- Every admin answer (page or fragment, except public `/admin/static`) carries
  `Cache-Control: no-store`, `Vary: HX-Request`, `X-Content-Type-Options: nosniff`,
  `X-Frame-Options: DENY` and a CSP (`default-src 'self'`, `frame-ancestors 'none'`,
  `object-src 'none'`) from `AdminResponseHeadersFilter`; no third-party origin
  (fonts are a local stack, HTMX/Alpine are vendored).
- Console passwords: at least 8 characters (`PortalUserService.requirePolicy`).
- Dashboard shows **rates only** — FreeSWITCH status lives on `/admin/sofia` via `/admin/links/fs`.
- Design brief (grill closed): [`admin-ui-design.md`](admin-ui-design.md) — ELISA rail, amber/blue, FS Control, `/admin/ice`.
- Poll interval: **10s**. Shell: toast + postJson + copyText + theme (`sf-shell.js`).
- FS conf jail: `sf.fs.conf-dir` (default `freeswitch/conf`); hard restart: `sf.fs.hard-restart-cmd`.
- TENANT portal: `/admin/portal`. ESL / ACL / Tenants / Users / Sofia Apply: ADMIN/OPS only.
- **SIP ingress ACL** (`/admin/acl`): only approved IPs; unapproved → 403. See [`fs-control.md`](fs-control.md).
- **Media ICE/TURN** (mandatory): SDP must include ICE; TURN `typ relay` required by default → else 488. See [`media-ice-turn.md`](media-ice-turn.md). Coturn in `docker compose`.

HTTP currently on Quarkus `:8088` (pragmatic); same UX contracts as OTA `ra-http` admin.
