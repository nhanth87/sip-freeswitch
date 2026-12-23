#!/usr/bin/env bash
# epc-upd container entry point: GTP-U user plane daemon + EPC host JVM.
# Either process dying stops the other and exits non-zero.
set -euo pipefail

log() { echo "epc-upd: $*" >&2; }

first_ipv4() {
    if command -v ip >/dev/null 2>&1; then
        ip -4 -o addr show scope global 2>/dev/null |
            awk '$2 != "lo" { split($4, a, "/"); print a[1]; exit }'
    elif command -v hostname >/dev/null 2>&1; then
        hostname -I 2>/dev/null | awk '{ print $1 }'
    fi
}

UPD_BIN="${EPC_UPD_BIN:-epc-upd}"
JAR="${EPC_HOST_JAR:-/work/quarkus-run.jar}"
SOCK="${EPC_UPD_SOCK:-/run/epc-upd.sock}"
TUN="${EPC_UPD_TUN:-}"
POOL="${EPC_UPD_UE_POOL:-}"

GTPU_ADDR="${EPC_UPD_GTPU_ADDR:-}"
if [ -z "$GTPU_ADDR" ]; then
    GTPU_ADDR="$(first_ipv4)"
fi
if [ -z "$GTPU_ADDR" ]; then
    log "no IPv4 address found; set EPC_UPD_GTPU_ADDR"
    exit 1
fi

args=(--gtpu-addr "$GTPU_ADDR" --sock "$SOCK")
if [ -n "$TUN" ]; then
    args+=(--tun "$TUN")
    if [ -z "$POOL" ]; then
        log "EPC_UPD_TUN needs EPC_UPD_UE_POOL"
        exit 1
    fi
    args+=(--ue-pool "$POOL")
fi
if [ -n "${EPC_UPD_MTU:-}" ]; then
    args+=(--mtu "$EPC_UPD_MTU")
fi
if [ -n "${EPC_UPD_MAX_SESSIONS:-}" ]; then
    args+=(--max-sessions "$EPC_UPD_MAX_SESSIONS")
fi

if [ "${EPC_UPD_NAT:-0}" = "1" ]; then
    if [ -z "$TUN" ] || [ -z "$POOL" ]; then
        log "EPC_UPD_NAT=1 needs EPC_UPD_TUN and EPC_UPD_UE_POOL"
        exit 1
    fi
    NAT_IF="${EPC_UPD_NAT_IF:-eth0}"
    echo 1 > /proc/sys/net/ipv4/ip_forward
    if ! iptables -t nat -C POSTROUTING -s "$POOL" -o "$NAT_IF" \
            -j MASQUERADE 2>/dev/null; then
        iptables -t nat -A POSTROUTING -s "$POOL" -o "$NAT_IF" \
            -j MASQUERADE
    fi
fi

"$UPD_BIN" "${args[@]}" &
UPD_PID=$!

tries=0
while [ ! -S "$SOCK" ]; do
    if ! kill -0 "$UPD_PID" 2>/dev/null; then
        wait "$UPD_PID" || true
        log "GTP-U daemon exited before creating $SOCK"
        exit 1
    fi
    tries=$((tries + 1))
    if [ "$tries" -gt 150 ]; then
        log "timed out waiting for $SOCK"
        kill -TERM "$UPD_PID" 2>/dev/null || true
        wait "$UPD_PID" 2>/dev/null || true
        exit 1
    fi
    sleep 0.1
done

AOT=
if [ -r /usr/local/bin/jvm-aot.sh ]; then
    . /usr/local/bin/jvm-aot.sh
    AOT="$(jvm_aot_opts "$(dirname "$JAR")")"
    AOT="$AOT $(jvm_preload_opts)"
fi
# shellcheck disable=SC2086
java $AOT -jar "$JAR" &
JVM_PID=$!

stopping=0
trap 'stopping=1; kill -TERM "$UPD_PID" "$JVM_PID" 2>/dev/null || true' \
    TERM INT

while kill -0 "$UPD_PID" 2>/dev/null && kill -0 "$JVM_PID" 2>/dev/null; do
    wait -n "$UPD_PID" "$JVM_PID" || true
done

if [ "$stopping" = "1" ]; then
    wait "$UPD_PID" 2>/dev/null || true
    wait "$JVM_PID" 2>/dev/null || true
    exit 0
fi
if kill -0 "$UPD_PID" 2>/dev/null; then
    log "EPC host exited; stopping the GTP-U daemon"
    kill -TERM "$UPD_PID" 2>/dev/null || true
else
    log "GTP-U daemon exited; stopping the EPC host"
    kill -TERM "$JVM_PID" 2>/dev/null || true
fi
wait "$UPD_PID" 2>/dev/null || true
wait "$JVM_PID" 2>/dev/null || true
exit 1
