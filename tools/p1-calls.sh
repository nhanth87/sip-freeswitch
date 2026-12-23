#!/bin/bash
# W16 target 2: 1000 calls, >= 99.5 % success, counted from the pcap AND SIPp.
#
#   P1_CALLS=1000 P1_RATE=20 tools/p1-calls.sh [run-dir]
#
# Reuses docker-compose.p1.yml, its node names and deploy/p1/topology.json.
# The capture uses the filter of tools/p1-e2e.sh (the srsRAN ZMQ ports are left
# out) and rotates at P1_CAP_MB * P1_CAP_FILES so it cannot fill the disk.
# Exit 0 only when p1_stats.py accepts both counters; a lost capture is a FAIL.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 2
ROOT=$PWD
CALLS=${P1_CALLS:-1000}
RATE=${P1_RATE:-20}
LIMIT=${P1_LIMIT:-200}
MIN=${P1_MIN_SUCCESS:-99.5}
CAP_MB=${P1_CAP_MB:-200}
CAP_FILES=${P1_CAP_FILES:-4}
RUN=${1:-$ROOT/loadtest/pcaps/p1/calls/$(date -u +%Y%m%dT%H%M%SZ)}
# srsENB/srsUE mount ${P1_OUT} (docker-compose.p1.yml): keep this run's logs in RUN,
# not in the shared loadtest/pcaps/p1 directory of the previous run.
export P1_OUT=$RUN
NET=elisa-p1
# Same filter as p1-e2e.sh: no PostgreSQL chatter, no ARP, no raw radio samples.
CAP_FILTER='not port 5432 and not arp and not (tcp and (port 2000 or port 2001) and host 172.28.10.41 and host 172.28.10.42)'
DC=(docker compose --env-file deploy/p1/.env -f docker-compose.p1.yml)
SGI=$(jq -r .roles.sgi deploy/p1/topology.json)
PCSCF=$(jq -r .roles.pcscf deploy/p1/topology.json)
FS=$(jq -r .roles.fs deploy/p1/topology.json)
case $CALLS in ''|*[!0-9]*) echo "P1_CALLS must be a positive integer" >&2; exit 2;; esac
[ "$CALLS" -ge 1 ] || { echo "P1_CALLS must be a positive integer" >&2; exit 2; }

say() { printf '== %s %s\n' "$(date -u +%T)" "$*"; }
die() { say "ABORT: $*"; exit 2; }
cname() { echo "elisa-p1-$1-1"; }
cleanup() {
  docker rm -f p1-cap >/dev/null 2>&1
  docker kill -s INT "$(cname srsue)" >/dev/null 2>&1
  "${DC[@]}" --profile ran down -v --remove-orphans >/dev/null 2>&1
  "$ROOT/tools/p1-e2e.sh" down >/dev/null 2>&1
}
trap cleanup EXIT

# SIPp runs inside the srsUE namespace, from the UE address, with /out writable
# for -stf. Everything else is mounted read-only, as in p1-e2e.sh.
sipp_ue() {
  docker run --rm --net "container:$(cname srsue)" \
    -v /usr:/host/usr:ro -v "$ROOT:/w:ro" -v "$RUN:/out:rw" --tmpfs /tmp -w /w \
    --entrypoint /host/usr/lib/ld-linux-x86-64.so.2 nicolaka/netshoot:latest \
    --library-path /host/usr/lib "/host$(command -v sipp)" "$@" -nostdin
}
in_ue() { docker exec "$(cname srsue)" "$@"; }

setup_stack() {
  if ! docker image inspect elisa-p1/elisa >/dev/null 2>&1; then
    say "building the stack"
    "$ROOT/tools/p1-e2e.sh" build > "$RUN/build.log" 2>&1 || die "build (see $RUN/build.log)"
  fi
  say "starting the stack"
  "$ROOT/tools/p1-e2e.sh" up > "$RUN/up.log" 2>&1 || die "up (see $RUN/up.log)"

  say "attaching the UE"
  "${DC[@]}" --profile ran up -d --no-deps srsenb >/dev/null 2>&1
  for _ in $(seq 1 30); do
    docker logs "$(cname srsenb)" 2>&1 | grep -q 'Number of eNBs is now 1' && break
    sleep 1
  done
  "${DC[@]}" --profile ran up -d --no-deps srsue >/dev/null 2>&1
  for _ in $(seq 1 60); do
    docker logs "$(cname srsue)" 2>&1 | grep -qE 'Network attach successful|Attach failed' && break
    sleep 1
  done
  docker logs "$(cname srsue)" 2>&1 | grep -q 'Attach failed' && die "UE attach failed"
  UE_IP=$(in_ue ip -4 -o addr show tun_srsue 2>/dev/null | grep -oE '10\.64\.[0-9.]+' | head -1)
  [ -n "$UE_IP" ] || die "no UE address on tun_srsue"
  for d in "$SGI" "$PCSCF" "$FS"; do
    in_ue ip route replace "$d/32" dev tun_srsue src "$UE_IP" || die "UE route to $d"
  done
  say "UE address $UE_IP"

  say "REGISTER (AKA) from the port used by the calls"
  sipp_ue -sf loadtest/sipp/uac_register_aka.xml -inf loadtest/sipp/users-aka.csv \
    "$PCSCF:5060" -i "$UE_IP" -p 16120 -m 1 -timeout 20s \
    -stf /out/register-stats.csv > "$RUN/sipp-register.log" 2>&1 \
    || die "REGISTER (see $RUN/sipp-register.log)"
}

capture_start() {
  docker rm -f p1-cap >/dev/null 2>&1
  docker run -d --name p1-cap --net host -v "$RUN:/cap" nicolaka/netshoot:latest \
    tcpdump -U -B 65536 -C "$CAP_MB" -W "$CAP_FILES" -i "$NET" -s 0 \
    -w /cap/p1.pcap "$CAP_FILTER" >/dev/null || die "capture did not start"
  for _ in $(seq 1 20); do [ -s "$RUN/p1.pcap" ] && break; sleep 0.5; done
  [ -s "$RUN/p1.pcap" ] || die "capture produced no file"
}

capture_stop() {
  docker stop -s INT p1-cap >/dev/null 2>&1
  for _ in $(seq 1 10); do
    docker logs p1-cap 2>&1 | grep -q 'packets dropped by kernel' && break
    sleep 0.5
  done
  DROPPED=$(docker logs p1-cap 2>&1 | grep -oE '[0-9]+ packets dropped by kernel' \
            | tail -1 | cut -d' ' -f1)
  CAP_FILES_USED=$(find "$RUN" -maxdepth 1 -name 'p1.pcap*' -type f | wc -l)
  docker rm p1-cap >/dev/null 2>&1
  say "capture: $CAP_FILES_USED file(s), dropped=${DROPPED:-unknown}"
}

mkdir -p "$RUN"
setup_stack
capture_start

say "$CALLS calls at $RATE/s (min success $MIN%)"
sipp_ue -sf loadtest/sipp/p1_uac_call.xml -inf loadtest/sipp/users-aka.csv \
  -s 1000 "$PCSCF:5060" -i "$UE_IP" -p 16120 -mi "$UE_IP" -mp 16200 \
  -m "$CALLS" -r "$RATE" -l "$LIMIT" -timeout 40s \
  -trace_stat -stf /out/stats.csv -fd 5 > "$RUN/sipp-calls.log" 2>&1
sipp_rc=$?
capture_stop

say "verdict from the capture and SIPp statistics"
mapfile -t pcaps < <(find "$RUN" -maxdepth 1 -name 'p1.pcap*' -type f | sort)
python3 -I tools/p1_stats.py calls "${pcaps[@]}" \
  --sipp "$RUN/stats.csv" --topology deploy/p1/topology.json \
  --expected "$CALLS" --min-success "$MIN" --dropped "${DROPPED:--1}" \
  --json "$RUN/verdict.json" | tee "$RUN/verdict.txt"
rc=${PIPESTATUS[0]}
[ "$sipp_rc" -eq 0 ] || { say "SIPp exited $sipp_rc (see $RUN/sipp-calls.log)"; rc=1; }
if [ "$CAP_FILES_USED" -gt 1 ]; then
  say "capture rotated: the oldest frames were overwritten; the verdict is conservative"
fi
[ "$rc" -eq 0 ] && say "RESULT PASS" || say "RESULT FAIL"
exit "$rc"
