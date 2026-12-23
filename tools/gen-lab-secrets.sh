#!/bin/bash
# W15 lab secrets generator — the repo is public, so no credential may live in it.
#
# Writes the git-ignored .env at the repo root with one fresh random value per
# credential. docker compose reads it automatically for the root compose files
# (project dir = repo root); pass --env-file .env for freeswitch/docker-compose.yml.
# For an Elisa started from Maven on the host (./run.sh) export the same file:
#
#   tools/gen-lab-secrets.sh
#   docker compose up -d --build                                   # 1-node lab
#   set -a; . ./.env; set +a; ./run.sh                             # mvn lab variant
#
# Idempotent: existing values are kept (passwords stay stable across re-runs);
# new keys (added later) are appended. Never print, commit or mail this file.
set -euo pipefail
cd "$(dirname "$0")/.." || exit 2
ENV=.env

umask 077
touch "$ENV"
gen() { openssl rand -hex 16; }

# key → what opens when it is public (also the refusal message at node start)
add() {  # add KEY
  grep -q "^$1=" "$ENV" 2>/dev/null && return 0
  echo "$1=$(gen)" >> "$ENV"
  echo "  $1 (generated)"
}

echo "generating lab secrets into $ENV (git-ignored)"
# Elisa: DB, admin console (api key / session HMAC / first-login bootstrap), IMS KEK.
add SF_DB_PASSWORD
add SF_ADMIN_API_KEY
add SF_ADMIN_SESSION_HMAC_SECRET
add SF_ADMIN_BOOTSTRAP_PASSWORD
add SF_IMS_SECRET_KEK_HEX
# FreeSWITCH ESL control password (rendered into event_socket.conf.xml at FS start).
add SF_ESL_PASSWORD
# coturn media relay credential (shared by coturn and the Elisa media policy).
add SF_MEDIA_TURN_CREDENTIAL
# EPC (profile epc): dedicated epc DB + the HSS/AuC KEK that wraps Ki/OPc at rest.
add EPC_DB_PASSWORD
add EPC_KEK_HEX

chmod 600 "$ENV"
cat <<EOF

Done. Start the labs:
  docker compose up -d --build
  docker compose -f docker-compose.yml -f docker-compose.services.yml --profile services up -d --build --scale elisa=0 --scale nginx=0
  docker compose -f freeswitch/docker-compose.yml --env-file .env up -d

For an Elisa from Maven on the host, export the same file first:
  set -a; . ./.env; set +a; ./run.sh

The admin console: log in as admin with SF_ADMIN_BOOTSTRAP_PASSWORD from $ENV —
the first login may only set a new password (/admin/account).
EOF
