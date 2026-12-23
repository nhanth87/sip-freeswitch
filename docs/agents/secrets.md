# Secrets policy — no default credentials in a public repo

The repo is public. A node that starts with a password or key everyone can read is open.
This file is the inventory of what used to be open, the rule that replaced it, and how
every lab starts today. No secret value is ever printed here — the values below are the
*removed public defaults*, named so the reader can recognise them, not usable credentials.

## The rule (one rule for all)

1. **No default in the code.** No `defaultValue="ClueCon"`, no `${SF_ESL_PASSWORD:ClueCon}`,
   no constant that a node silently starts with. `elisa/src/main/resources/application.properties`
   and `epc/epc-host/src/main/resources/application.properties` carry every protected setting
   as `${ENV:}` — the value must arrive from the environment.
2. **A missing or known-default value stops the node at start** with a message that names the
   setting and its env var:
   - Elisa: `et.elisa.bootstrap.StartupSecrets` (observer of `StartupEvent`).
   - Admin bootstrap credential: `et.elisa.admin.PortalAuthService.requireBootstrapPassword`.
   - EPC HSS KEK: `et.epc.hss.JdbcSecretStore` constructor (used by both the standalone
     `epc-hss` process and every `epc-host` role with the datastore on).
3. **One explicit lab switch, off by default, WARN when used:** `sf.lab` / `SF_LAB=true`
   (Elisa) and `hss.lab` / `epc.lab` (`HSS_LAB` / `EPC_LAB`, EPC). The switch *accepts a
   supplied public lab value with a WARN at every start* — it never invents one: a blank
   value is still a start refusal.
4. **The secret value is never logged, never echoed in a refusal message, never printed in a
   test or report.** Messages name the setting; tests assert exactly that.

## Inventory of what used to be open (W15 audit)

| Where (before W15) | Value | What it opened |
|---|---|---|
| `freeswitch/conf/autoload_configs/event_socket*.conf.xml` | `ClueCon` | Full FreeSWITCH control (ESL `:8021`) — originate, eavesdrop, kill calls |
| `docker-compose.yml` / `.services.yml` / `.p1.yml` (`SF_ESL_PASSWORD`, `POSTGRES_PASSWORD`, `SF_ADMIN_*`, `SF_MEDIA_TURN_CREDENTIAL`) | `ClueCon`, `elisa`, `sf-admin`, `change-me-sf(-lab)`, `admin`, `elisaturn` | ESL control, both Postgres DBs, the admin console and its cookie HMAC, the TURN relay |
| `elisa/src/main/resources/application.properties` + `@ConfigProperty defaultValue` in `ElisaBootstrap`, `FsPairRegistry`, `PortalAuthService`, `ImsSecretStore`, `MediaIceTurnPolicy`, `EpcRuntime`/`EpcConfigResource` | same values | Same, on every bare start (incl. packaged prod without env) |
| `ImsAdminRoutes` / `ProfileAdminRoutes` `LAB_KI`/`LAB_OPC` fallback | TS 35.208 test pair | Any test USIM with the public K could register as any provisioned subscriber when ki/opc were left blank in the console form |
| `sf.ims.secret.kek-hex` (Elisa) / `epc.hss.secret.kek-hex` (epc-host) | public 32-hex KEK | Ki/OPc "encrypted at rest" was wrapped with a key printed in this repo |
| ESL bind | `listen-ip 0.0.0.0`, ACL `10/8 + 172.16/12 + 192.168/16`, host publish `8021:8021` | ESL reachable from every RFC1918 host and from the docker host |
| Admin console | `admin`/`admin` bootstrap, `sf.admin.dev-login=true` | Anyone reading the repo could log in as ADMIN |
| `deploy/k8s/lab.sh` | extracted the ESL password from the (public) event_socket XML | the k8s lab FS ran the public password too |

Leftovers that are **lab test data, not node credentials** (unchanged, documented here):
`srsUE`/`SIPp` TS 35.208 test sets in `epc/loadtest/ran/ue.env` + `loadtest/sipp/*`
(git-ignored / spec-published test vectors), the `/admin/subscribers/lab-pair` helper
(creates `alice`/`bob` lab identities; `sf.lab` only, W15), and the openssl lab certs in
`deploy/nginx/gen-certs.sh` (edge TLS for the lab only).

## What every lab runs on now

One script, one git-ignored file:

```bash
tools/gen-lab-secrets.sh          # writes ./.env (git-ignored, 0600, idempotent)
```

- **1-node / services / nn / volte / epc compose labs** — docker compose reads `./.env`
  automatically; every secret is a `${VAR:?run tools/gen-lab-secrets.sh}` interpolation, so a
  missing file stops the stack with that message instead of starting an open node.
- **P1** — `tools/p1-e2e.sh` generates `deploy/p1/.env` (now including `P1_ESL_PASSWORD`).
- **mvn lab** (Elisa from Maven on the host + `freeswitch/docker-compose.yml`):
  ```bash
  tools/gen-lab-secrets.sh
  docker compose -f freeswitch/docker-compose.yml --env-file .env up -d
  set -a; . ./.env; set +a; ./run.sh
  ```
- **k8s** — `deploy/k8s/lab.sh` generates the `elisa-lab` secret (including `esl-password`)
  into the cluster only.

### FreeSWITCH: the ESL password comes from the environment at start

FreeSWITCH reads plain XML, so a one-shot render container of the same image
(`freeswitch/docker/fs-render.sh`) copies the image's own vanilla `autoload_configs`,
applies the repo overlays and writes `event_socket.conf.xml` with `SF_ESL_PASSWORD`
plus `.fs_cli_conf` (so the container-local `fs_cli` healthchecks authenticate). The real
`freeswitch` container mounts the rendered volume at `/etc/freeswitch/autoload_configs`
and `/root`. The template in the repo carries only the `@ESL_PASSWORD@` placeholder — the
render refuses to run when the env var is unset, is the public default, or when the
placeholder survives. The same script is the k8s init container in
`deploy/k8s/charts/elisa-ims/templates/scscf.yaml`.

ESL ACL: `apply-inbound-acl` = `esl_lab` (acl.conf.xml: container loopback for the
fs_cli healthcheck + RFC1918 lab nets). W15's `localnet.auto` attempt was reverted at
merge: it rejects 127.0.0.1, so the compose healthcheck could never pass (wire-proved
2026-12-19). Production should narrow esl_lab to the S-CSCF addresses.
The 1-node compose no longer publishes `8021` to the host.

### The admin console: first login forces a new password

There is no `admin`/`admin`. The bootstrap ADMIN account is created with the
operator-supplied `SF_ADMIN_BOOTSTRAP_PASSWORD` (a missing value or the public lab value
stops the node). Logging in with that credential yields a session that may do exactly one
thing: set a new password at `/admin/account` (`PortalAuthService`). Until it is changed,
`mayOperate`/`isAdmin`/`isGd`/`isUser` are all false, and `ImsAdminRoutes` /
`ProfileAdminRoutes` redirect the session to `/admin/account`. The cookie itself is
unchanged (stateless HMAC); "still the bootstrap credential" is recomputed from the stored
hash, so it survives restarts and works across N–N nodes. The retired
`sf.admin.dev-login` switch is gone — its lab affordances moved under `sf.lab`.

## Adding a new protected setting (checklist)

1. `${ENV:}` in the properties file — never a literal default.
2. Add it to `StartupSecrets.requireSecrets` (or the component's own start check) with a
   refusal that names setting + env var; add the known-public comparators.
3. Compose labs: `${ENV:?run tools/gen-lab-secrets.sh}` + a line in
   `tools/gen-lab-secrets.sh`.
4. A test in `StartupSecretsTest` (refusal + lab switch + message-never-carries-value).
5. Never log the value.
