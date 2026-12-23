#!/bin/sh
# W15 ESL render — the FreeSWITCH ESL password comes from the environment at start.
#
# FreeSWITCH reads plain XML, so a throwaway container of the same image (entrypoint
# overridden — it only renders and exits) copies the image's own vanilla
# /etc/freeswitch/autoload_configs, applies the repo overlays mounted at /fs-overlays,
# writes event_socket.conf.xml with SF_ESL_PASSWORD, and writes .fs_cli_conf so the
# container-local fs_cli used by healthchecks authenticates with the same password.
# The shared volume /fs-out is then mounted by the real freeswitch container at
# /etc/freeswitch/autoload_configs (the rendered files) and at /root (.fs_cli_conf).
#
# The password is never echoed, never written to a repo file.
set -eu

DEST=/fs-out

log() { echo "fs-render: $*" >&2; }

# 1. The password must come from the environment; unset or the public default is fatal.
if [ -z "${SF_ESL_PASSWORD:-}" ]; then
  log "SF_ESL_PASSWORD is unset — refusing to start FreeSWITCH."
  log "Generate the lab secrets with tools/gen-lab-secrets.sh (docker compose reads the"
  log "git-ignored .env), or export SF_ESL_PASSWORD for the mvn lab."
  exit 1
fi
case "${SF_ESL_PASSWORD}" in
  ClueCon)
    log "SF_ESL_PASSWORD is the public FreeSWITCH default — refusing to start."
    exit 1
    ;;
esac
case "${SF_ESL_PASSWORD}" in
  *[!A-Za-z0-9_.,:@+-]*)
    log "SF_ESL_PASSWORD carries characters the XML render cannot carry"
    log "(allowed: letters, digits, _ . , : @ + -)."
    exit 1
    ;;
esac

# 2. The image's own vanilla autoload_configs + this node's overlays.
# The safarov image may keep its conf under /usr/local/freeswitch/conf, with only its
# entrypoint linking /etc/freeswitch (this render container overrides the entrypoint,
# so /etc/freeswitch/autoload_configs may not exist here at all — proved by the
# 2026-12-19 up abort: "cp: can't stat '/etc/freeswitch/autoload_configs/.'").
# The FS entrypoint then copies that same vanilla tree over /etc/freeswitch at start,
# which would overwrite this volume's rendered files — hence the compose files mount
# the volume READ-ONLY in the freeswitch service (2026-12-19 logs-up-20261219-115723:
# vanilla event_socket.conf.xml overwrote the render, ESL bind to :: failed).
# Resolve whichever vanilla dir the image ships; if there is none, render the
# overlays alone (the p1 overlays cover modules/switch/event_socket/acl/xml_curl).
mkdir -p "$DEST"
SRC=""
for d in /usr/share/freeswitch/conf/vanilla/autoload_configs /etc/freeswitch/autoload_configs /usr/local/freeswitch/conf/autoload_configs; do
  if [ -d "$d" ]; then SRC=$d; break; fi
done
if [ -n "$SRC" ]; then
  cp -a "$SRC/." "$DEST"/
else
  log "fs-render: no vanilla autoload_configs in the image — overlays only"
fi
if [ -d /fs-overlays ]; then
  cp -a /fs-overlays/. "$DEST"/
fi
if [ ! -f "$DEST/event_socket.conf.xml" ]; then
  log "no event_socket.conf.xml overlay mounted at /fs-overlays — nothing to render."
  exit 1
fi

# 3. Render the password into the template, then prove both directions.
sed "s/@ESL_PASSWORD@/${SF_ESL_PASSWORD}/g" \
  "$DEST/event_socket.conf.xml" > "$DEST/event_socket.conf.xml.tmp"
mv "$DEST/event_socket.conf.xml.tmp" "$DEST/event_socket.conf.xml"
if grep -q '@ESL_PASSWORD@' "$DEST/event_socket.conf.xml"; then
  log "event_socket.conf.xml still carries the password placeholder — render failed."
  exit 1
fi
if ! grep -Fq "value=\"${SF_ESL_PASSWORD}\"" "$DEST/event_socket.conf.xml"; then
  log "event_socket.conf.xml does not carry the rendered password."
  exit 1
fi

# 4. fs_cli (the compose healthchecks run it inside the container) uses the same secret.
# host/port must be in the file: a config without them makes fs_cli connect to an
# empty host ('Error Connecting []', proved 2026-12-19 logs-up-20261219-125032)
# instead of falling back to the 127.0.0.1:8021 defaults it uses with no file at all.
umask 022
cat > "$DEST/.fs_cli_conf" <<EOF
<configuration name="fs_cli.conf" description="Network Client">
  <settings>
    <param name="log-level" value="info"/>
    <param name="host" value="127.0.0.1"/>
    <param name="port" value="8021"/>
    <param name="password" value="${SF_ESL_PASSWORD}"/>
  </settings>
</configuration>
EOF

log "rendered FreeSWITCH autoload_configs + fs_cli credentials from SF_ESL_PASSWORD"
