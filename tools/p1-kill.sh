#!/bin/bash
# W16 target 4: kill each core node once while calls are running and state what
# happened to the running calls, to new calls, and how long restart took.
#
#   tools/p1-kill.sh [run-dir]
#
# Nodes come from docker-compose.p1.yml / deploy/p1/topology.json. Databases are
# NOT killed: losing PostgreSQL is a data-integrity event, outside this HA claim
# (override with P1_KILL_NODES if an operator wants that test explicitly).
# Per node it records which node was killed, when, how many running calls were
# before the kill and how many got their BYE 200 after it (p1_stats.py kill derives
# what was lost), how many new calls succeeded, the recovery time, and the SBB
# entity count before the kill / after the restart (SBB_ENTITIES log line).
# Captures use the p1-e2e.sh filter and rotate. A node whose observation is not
# measured is NOT TESTED, never PASS; the final verdict comes from p1_stats.py.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 2
ROOT=$PWD
NODES=${P1_KILL_NODES:-epc-hss,epc-pcrf,epc-sgwc,epc-pgwc,sgwu,pgwu,pcscf,icscf,scscf,freeswitch}
LIMIT=${P1_RECOVERY_LIMIT:-180}
NEW_CALLS=${P1_KILL_NEW_CALLS:-5}
CAP_MB=${P1_CAP_MB:-100}
CAP_FILES=${P1_CAP_FILES:-3}
RUN=${1:-$ROOT/loadtest/pcaps/p1/kill/$(date -u +%Y%m%dT%H%M%SZ)}
# srsENB/srsUE mount ${P1_OUT} (docker-compose.p1.yml): keep this run's logs in RUN.
export P1_OUT=$RUN
OBS=$RUN/observations
NET=elisa-p1
CAP_FILTER='not port 5432 and not arp and not (tcp and (port 2000 or port 2001) and host 172.28.10.41 and host 172.28.10.42)'
DC=(docker compose --env-file deploy/p1/.env -f docker-compose.p1.yml)
PCSCF=$(jq -r .roles.pcscf deploy/p1/topology.json)

say() { printf '== %s %s\n' "$(date -u +%T)" "$*"; }
die() { say "ABORT: $*"; exit 2; }
cname() { echo "elisa-p1-$1-1"; }
cleanup() {
  docker rm -f p1-sipplong >/dev/null 2>&1
  for c in $(docker ps -aq --filter name=p1-cap-); do docker rm -f "$c" >/dev/null 2>&1; done
  # REVIEW-20261220-0148 finding 1: a discarded down error left the whole stack running.
  local downout
  downout=$("${DC[@]}" --profile ran down -v --remove-orphans 2>&1) || printf 'teardown: compose down FAILED:\n%s\n' "$downout" >&2
  downout=$("$ROOT/tools/p1-e2e.sh" down 2>&1) || printf 'teardown: p1-e2e.sh down FAILED:\n%s\n' "$downout" >&2
}
trap cleanup EXIT

sipp_ue() {
  local name=$1 outdir=$2; shift 2
  docker rm -f "$name" >/dev/null 2>&1
  docker run --rm --name "$name" --net "container:$(cname srsue)" \
    -v /usr:/host/usr:ro -v "$ROOT:/w:ro" -v "$outdir:/out:rw" --tmpfs /tmp -w /w \
    --entrypoint /host/usr/lib/ld-linux-x86-64.so.2 nicolaka/netshoot:latest \
    --library-path /host/usr/lib "/host$(command -v sipp)" "$@" -nostdin
}
in_ue() { docker exec "$(cname srsue)" "$@"; }

capture_start() {  # $1 container name, $2 output directory
  mkdir -p "$2"
  docker rm -f "$1" >/dev/null 2>&1
  docker run -d --name "$1" --net host -v "$2:/cap" nicolaka/netshoot:latest \
    tcpdump -U -B 65536 -C "$CAP_MB" -W "$CAP_FILES" -i "$NET" -s 0 \
    -w /cap/cap.pcap "$CAP_FILTER" >/dev/null || die "capture $1 did not start"
  # tcpdump -C/-W rotates from the first file on (cap.pcap0, cap.pcap1, ...) and
  # opens the savefile lazily at the first packet, so assert the capture process
  # is running, not the file (an idle network has no file yet).
  for _ in $(seq 1 20); do [ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null)" = true ] && break; sleep 0.5; done
  [ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null)" = true ] || die "capture $1 did not start"
}
capture_stop() {  # $1 container name, $2 output directory
  docker stop -s INT "$1" >/dev/null 2>&1
  for _ in $(seq 1 10); do
    docker logs "$1" 2>&1 | grep -q 'packets dropped by kernel' && break
    sleep 0.5
  done
  CAP_DROPPED=$(docker logs "$1" 2>&1 | grep -oE '[0-9]+ packets dropped by kernel' \
                | tail -1 | cut -d' ' -f1)
  say "capture $1: dropped=${CAP_DROPPED:-unknown}"
  docker rm "$1" >/dev/null 2>&1
}

dialogs() {  # active SBB dialogs exposed by /admin/status of the S-CSCF
  local raw v
  # /admin/status needs an operator principal (AdminAccess.requireOperator), so
  # send the key. It is expanded inside the container from its own environment
  # (docker-compose.p1.yml passes SF_ADMIN_API_KEY): never on this host's
  # command line, in the log or in the observation file.
  raw=$(timeout 15 docker exec "$(cname scscf)" sh -c \
        'curl -fsS -H "X-SF-Admin-Key: ${SF_ADMIN_API_KEY:?SF_ADMIN_API_KEY is unset}" \
         http://127.0.0.1:8088/admin/status') \
    || { say "dialogs: /admin/status did not answer with a body (see above)" >&2; return 1; }
  v=$(printf '%s' "$raw" | python3 -c \
    'import json,sys
try:
    v=json.load(sys.stdin).get("dialogs")
    print(int(v) if isinstance(v,(int,float)) else "")
except Exception: pass' 2>/dev/null)
  case $v in
    ''|*[!0-9]*) say "dialogs: no integer 'dialogs' in the /admin/status answer" >&2; return 1 ;;
  esac
  printf '%s' "$v"
}

# SBB entity count of one Elisa node, from its own SBB_ENTITIES log line (the
# admin page belongs to another work package):
#   SBB_ENTITIES node=<id> entities=<n> idle_slots=<n> tracked=<n> convergence=<n>
# Empty when the node logged none (not an Elisa node, or too early) -> null.
sbb_entities() {
  timeout 15 docker logs --tail 400 "$(cname "$1")" 2>&1 \
    | grep -oE 'SBB_ENTITIES node=[^ ]+ entities=-?[0-9]+' | tail -1 \
    | sed -E 's/.*entities=(-?[0-9]+)/\1/'
}

ensure_ue() {  # re-attach and re-REGISTER if a killed node took the bearer down
  if ! in_ue ip -4 -o addr show tun_srsue 2>/dev/null | grep -q '10\.64\.'; then
    say "UE lost its bearer: re-attaching"
    docker rm -f p1-sipplong >/dev/null 2>&1
    docker kill -s INT "$(cname srsue)" >/dev/null 2>&1
    "${DC[@]}" --profile ran rm -sf srsue >/dev/null 2>&1
    "${DC[@]}" --profile ran up -d --no-deps srsue >/dev/null 2>&1
    for _ in $(seq 1 180); do
      docker logs "$(cname srsue)" 2>&1 | grep -qE 'Network attach successful|Attach failed' && break
      sleep 1
    done
    docker logs "$(cname srsue)" 2>&1 | grep -q 'Attach failed' && return 1
  fi
  UE_IP=$(in_ue ip -4 -o addr show tun_srsue 2>/dev/null | grep -oE '10\.64\.[0-9.]+' | head -1)
  [ -n "$UE_IP" ] || return 1
  for r in $(jq -r '.roles.sgi, .roles.pcscf, .roles.fs' deploy/p1/topology.json); do
    in_ue ip route replace "$r/32" dev tun_srsue src "$UE_IP" || return 1
  done
  sipp_ue p1-register "$RUN" -sf loadtest/sipp/uac_register_aka.xml \
    -inf loadtest/sipp/users-aka.csv "$PCSCF:5060" -i "$UE_IP" -p 16120 \
    -m 1 -timeout 20s -stf /out/register-stats.csv > "$RUN/sipp-register.log" 2>&1 \
    || return 1
}

wait_healthy() {
  local node=$1 n health
  for n in $(seq 1 90); do
    [ "$(docker inspect -f '{{.State.Running}}' "$(cname "$node")" 2>/dev/null)" = true ] || break
    health=$(docker inspect -f '{{.State.Health.Status}}' "$(cname "$node")" 2>/dev/null)
    case $health in
      healthy) return 0 ;;
      ''|'<no value>') return 0 ;;  # no healthcheck declared: started is the truth
    esac
    sleep 2
  done
  [ "$(docker inspect -f '{{.State.Running}}' "$(cname "$node")" 2>/dev/null)" = true ]
}

mkdir -p "$OBS"
if ! docker image inspect elisa-p1/elisa >/dev/null 2>&1; then
  "$ROOT/tools/p1-e2e.sh" build > "$RUN/build.log" 2>&1 || die "build"
fi
say "starting the stack"
"$ROOT/tools/p1-e2e.sh" up > "$RUN/up.log" 2>&1 || die "up"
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
ensure_ue || die "initial attach/REGISTER"

IFS=, read -ra NODELIST <<< "$NODES"
for node in "${NODELIST[@]}"; do
  [ -n "$node" ] || continue
  d=$RUN/$node
  mkdir -p "$d"
  say "node $node: start 8 running calls"
  capture_start "p1-cap-kill" "$d"
  sipp_ue p1-sipplong "$d" -sf loadtest/sipp/p1_uac_long_call.xml \
    -inf loadtest/sipp/users-aka.csv -s 1000 "$PCSCF:5060" -i "$UE_IP" -p 16120 \
    -mi "$UE_IP" -mp 16400 -m 8 -r 1 -l 8 -timeout 40s \
    -trace_stat -stf /out/stats.csv -fd 1 > "$d/running-sipp.log" 2>&1 &
  SIPP_BG=$!
  sleep 8
  running_before=$(dialogs) || say "node $node: running dialogs NOT measured"
  sbb_before=$(sbb_entities "$node")
  killed_at=$(date +%s.%N)
  say "node $node: kill (running_before=$running_before sbb_entities_before=${sbb_before:-not measured})"
  docker kill "$(cname "$node")" >/dev/null 2>&1 || say "node $node was already stopped"
  sleep 20
  docker kill -s INT p1-sipplong >/dev/null 2>&1
  wait "$SIPP_BG" 2>/dev/null || true
  # P1-3: with the HSS down a REGISTER must not succeed. The AKA scenario only
  # exits 0 after its final 200, so exit 0 here is a silent HSS-lite fallback (or
  # a cached vector) and the verdict must say so, not a log line.
  hss_down_200=""
  if [ "$node" = epc-hss ]; then
    say "node epc-hss: REGISTER while the HSS is down (a 200 here is a silent fallback)"
    if sipp_ue p1-hssdown "$d" -sf loadtest/sipp/uac_register_aka.xml \
         -inf loadtest/sipp/users-aka.csv "$PCSCF:5060" -i "$UE_IP" -p 16140 \
         -m 1 -timeout 15s > "$d/hssdown-register.log" 2>&1; then
      hss_down_200=true
    else
      hss_down_200=false
    fi
    if [ "$hss_down_200" = true ]; then
      say "node epc-hss: REGISTER while down -> 200 (SILENT FALLBACK)"
    else
      say "node epc-hss: REGISTER while down -> refused or no answer (expected)"
    fi
  fi
  capture_stop "p1-cap-kill" "$d"
  kill_dropped=${CAP_DROPPED:--1}

  say "node $node: restart and wait for health"
  docker start "$(cname "$node")" >/dev/null 2>&1 || say "node $node did not restart"
  node_start=$(date +%s.%N)
  wait_healthy "$node" || say "node $node did not become healthy within $LIMIT s"
  ensure_ue || say "node $node: UE/REGISTER did not recover"
  sbb_after=$(sbb_entities "$node")

  capture_start "p1-cap-new" "$d.new"
  # Distinct Call-ID: SIPp [call_id] resets to the same values as the pre-kill
  # calls, and a dialog is found by Call-ID (P1-45), so the kept old dialog
  # answers a new INVITE (a 200 with the old To tag, e.g. frame 56 of the
  # 2026-12-19T16:27 run). Same remedy and reason as the A-B call in p1-e2e.sh;
  # RFC 3261 §12 identifies a dialog by Call-ID and both tags.
  sipp_ue p1-newcalls "$d.new" -sf loadtest/sipp/p1_uac_call.xml \
    -inf loadtest/sipp/users-aka.csv -s 1000 "$PCSCF:5060" -i "$UE_IP" -p 16120 \
    -cid_str 'killnew-%u-%p@%s' \
    -mi "$UE_IP" -mp 16600 -m "$NEW_CALLS" -r 1 -l "$NEW_CALLS" -timeout 40s \
    -trace_stat -stf /out/new-stats.csv -fd 1 > "$d/new-sipp.log" 2>&1
  capture_stop "p1-cap-new" "$d.new"
  new_dropped=${CAP_DROPPED:--1}

  python3 -I tools/p1_stats.py calls "$d"/cap.pcap* \
    --sipp "$d/stats.csv" --topology deploy/p1/topology.json \
    --since "$killed_at" --dropped "$kill_dropped" \
    --json "$d/kill-verdict.json" > "$d/kill-verdict.txt" 2>&1 || true
  python3 -I tools/p1_stats.py calls "$d.new"/cap.pcap* \
    --sipp "$d.new/new-stats.csv" --topology deploy/p1/topology.json \
    --expected "$NEW_CALLS" --since "$node_start" --dropped "$new_dropped" \
    --json "$d/new-verdict.json" > "$d/new-verdict.txt" 2>&1 || true

  bye200=$(jq -r '.pcap.bye_200_after_since // empty' "$d/kill-verdict.json" 2>/dev/null)
  attempt=$(jq -r '.pcap.attempts // empty' "$d/new-verdict.json" 2>/dev/null)
  success=$(jq -r '.pcap.successes // empty' "$d/new-verdict.json" 2>/dev/null)
  first200=$(jq -r '.pcap.first_invite_200_epoch // empty' "$d/new-verdict.json" 2>/dev/null)
  if [ -n "$first200" ]; then
    recovery=$(python3 -c 'import sys; print(round(float(sys.argv[1])-float(sys.argv[2]),1))' \
               "$first200" "$node_start")
  else
    recovery=""
  fi
  printf '{"node":"%s","killed_at":"%s","running_before":%s,"running_bye200_after":%s,' \
    "$node" "$(date -u -d "@${killed_at%%.*}" +%FT%TZ)" \
    "${running_before:-null}" "${bye200:-null}" >> "$OBS/$node.json"
  printf '"sbb_entities_before":%s,"sbb_entities_after":%s,' \
    "${sbb_before:-null}" "${sbb_after:-null}" >> "$OBS/$node.json"
  printf '"new_attempted":%s,"new_success":%s,"recovery_seconds":%s,' \
    "${attempt:-null}" "${success:-null}" "${recovery:-null}" >> "$OBS/$node.json"
  extra=""
  [ "$node" = epc-hss ] && extra=",\"hss_down_register_200\":${hss_down_200:-null}"
  printf '"kill_dropped":%s,"new_dropped":%s%s}' \
    "${kill_dropped:-null}" "${new_dropped:-null}" "$extra" >> "$OBS/$node.json"
  say "node $node: BYE 200 after kill=${bye200:-not measured}, new calls ${success:-?}/${attempt:-?}, recovery=${recovery:-not measured}s, SBB entities ${sbb_before:-?} -> ${sbb_after:-?}"
done

say "kill verdict"
python3 -I tools/p1_stats.py kill "$OBS" --nodes "$NODES" \
  --recovery-limit "$LIMIT" --json "$RUN/verdict.json" | tee "$RUN/kill-verdict.txt"
rc=${PIPESTATUS[0]}
[ "$rc" -eq 0 ] && say "RESULT PASS" || say "RESULT FAIL"
exit "$rc"
