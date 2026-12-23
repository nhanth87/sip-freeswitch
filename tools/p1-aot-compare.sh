#!/bin/bash
# AOT no-build comparison (W29): does the AOT cache remove cold-JVM slowness?
#
#   tools/p1-aot-compare.sh [--runs N] [--cold] [--dry-run]
#
# No build: every run is 'p1-e2e.sh up', 'test', 'down' with the images and the
# elisa-p1-aot volume as they are (--cold removes the volume first, so run 1
# records from nothing and run 2 uses what run 1 left: the real comparison).
# The first run starts from the cache recorded
# by earlier runs; 'down' records the cache of this run (record_aot in
# p1-e2e.sh), so the second run starts from a cache that includes the first.
# Each run keeps its pcap, verdict, node logs and latency JSON under
# loadtest/pcaps/p1/aot-compare/<stamp>/run-N/. The last two runs are compared
# (setup p50/p95/p99/max, retransmissions, SIPp ResponseTime1 when present) and
# the result is also compared with the previous run recorded on disk. Every
# node's JVM cache mode is recorded per run (aot-modes.txt): only a cold->warm
# pair (run 1 records, run 2 uses) is a real AOT comparison; warm->warm says
# nothing about AOT and is reported as inconclusive.
# Exit 0 when a comparison was produced, 2 when a run reached no call.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 2
ROOT=$PWD
RUNS=2
DRY=0
COLD=0
while [ $# -gt 0 ]; do
  case $1 in
    --runs) RUNS=${2:-}; shift 2 ;;
    --runs=*) RUNS=${1#--runs=}; shift ;;
    --cold) COLD=1; shift ;;
    --dry-run) DRY=1; shift ;;
    -h|--help) sed -n '2,19p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done
case $RUNS in ''|*[!0-9]*) echo "--runs must be a positive integer" >&2; exit 2;; esac
[ "$RUNS" -ge 2 ] || { echo "--runs must be at least 2 (one comparison needs two runs)" >&2; exit 2; }

ARCH=$ROOT/loadtest/pcaps/p1/aot-compare
STAMP=$(date -u +%Y%m%dT%H%M%SZ)
BASE=$ARCH/$STAMP
DC=(docker compose --env-file deploy/p1/.env -f docker-compose.p1.yml)
say() { printf '== %s %s\n' "$(date -u +%T)" "$*"; }
die() { say "ABORT: $*"; exit 2; }

if [ "$DRY" = 1 ]; then
  cat <<EOF
dry run, nothing executed:
  refuse if 'docker ps' shows an elisa-p1-* container or a build is running
  archive       $BASE/run-1 .. run-$RUNS
  --cold        docker volume rm elisa-p1-aot first (p1-e2e.sh recreates it empty)
  each run      P1_OUT=<run dir> tools/p1-e2e.sh up
                (record every node's AOT mode: record = no usable cache yet,
                 use = started from the cache an earlier run left)
                P1_OUT=<run dir> tools/p1-e2e.sh test
                python3 -I tools/p1_stats.py latency <run>/p1.pcap --sipp-log <run>/sipp-call.log --json <run>/latency.json
                tools/p1-e2e.sh down
  stop early    a run that reached no call: no comparison is printed
  compare       python3 -I tools/p1_stats.py aot run-1/metrics.json run-2/metrics.json [--baseline <previous metrics.json>]
                (only a cold->warm pair is compared: run 1 record, run 2 use)
EOF
  exit 0
fi

stack_up() { docker ps --format '{{.Names}}' 2>/dev/null | grep -q '^elisa-p1-'; }
# Best effort, conservative: refuse rather than compete for the four cores. A
# Maven or BuildKit process of another project also refuses; no process is killed.
build_running() {
  # The buildx daemon container is permanently present on this host (idle), so
  # its existence proves nothing; refuse only on an actual build client or Maven.
  pgrep -f 'docker( compose)? .*build|docker buildx? build' >/dev/null 2>&1 && return 0
  pgrep -f 'org.codehaus.plexus.classworlds.launcher.Launcher' >/dev/null 2>&1 && return 0
  return 1
}

stack_up && die "the P1 stack is up: run tools/p1-e2e.sh down first"
build_running && die "a build is running: wait for it (this script never builds)"

mkdir -p "$BASE"
cleanup() { "${DC[@]}" --profile ran down -v --remove-orphans >/dev/null 2>&1; }
trap cleanup EXIT
# The run recorded on disk before this one, for the third comparison.
previous=$(find "$ARCH" -mindepth 3 -maxdepth 3 -name metrics.json -not -path "$BASE/*" 2>/dev/null | sort | tail -1)
say "archive $BASE (previous on disk: ${previous:-none})"
if [ "$COLD" = 1 ]; then
  docker volume rm elisa-p1-aot >/dev/null 2>&1 && say "cold: elisa-p1-aot removed" \
    || say "cold: elisa-p1-aot was already absent"
fi

for i in $(seq 1 "$RUNS"); do
  d=$BASE/run-$i
  mkdir -p "$d"
  say "run $i/$RUNS: up (no build)"
  P1_OUT=$d "$ROOT/tools/p1-e2e.sh" up > "$d/up.txt" 2>&1 \
    || die "run $i: up failed (see $d/up.txt); no comparison"
  # Which JVM mode did each node start in? record = it started without a usable
  # cache (AOTCacheOutput=), use = it started from one (AOTCache=). A comparison
  # only means something when run 1 recorded and run 2 used what run 1 left.
  : > "$d/aot-modes.txt"
  for n in epc-hss epc-pcrf epc-sgwc epc-pgwc sgwu pgwu pcscf icscf scscf; do
    opts=$(docker exec "elisa-p1-$n-1" sh -c 'cat /proc/[0-9]*/cmdline 2>/dev/null | tr "\0" " "' 2>/dev/null || true)
    case $opts in
      *AOTCacheOutput=*) echo "$n=record" >> "$d/aot-modes.txt" ;;
      *AOTCache=*) echo "$n=use" >> "$d/aot-modes.txt" ;;
      *) echo "$n=unknown" >> "$d/aot-modes.txt" ;;
    esac
  done
  say "run $i/$RUNS: test"
  P1_OUT=$d "$ROOT/tools/p1-e2e.sh" test > "$d/test.txt" 2>&1
  test_rc=$?
  if [ -s "$d/p1.pcap" ]; then
    lat=(latency "$d/p1.pcap" --json "$d/latency.json")
    [ -f "$d/sipp-call.log" ] && lat+=(--sipp-log "$d/sipp-call.log")
    python3 -I tools/p1_stats.py "${lat[@]}" > "$d/latency.txt" 2>&1 || true
  fi
  if [ ! -s "$d/latency.json" ]; then
    printf '{"attempts":0,"successes":0,"retransmissions":0,"setup_ms":{},"call_reached":false}\n' \
      > "$d/latency.json"
  fi
  hops=$(awk '$1=="PASS"{p++} $1=="FAIL"{f++} $1=="NOT"{n++}
              END{printf "{\"PASS\":%d,\"FAIL\":%d,\"NOT TESTED\":%d}", p, f, n}' "$d/verdict.txt" 2>/dev/null)
  [ -n "$hops" ] || hops='{"PASS":0,"FAIL":0,"NOT TESTED":0}'
  [ "$test_rc" -eq 0 ] && v=PASS || v=FAIL
  aot=$(jq -R -s 'split("\n") | map(select(length > 0))' "$d/aot-modes.txt" 2>/dev/null) || aot='[]'
  jq -n --arg label "run-$i" --arg verdict "$v" --argjson hops "$hops" --argjson aot "$aot" \
    --slurpfile lat "$d/latency.json" \
    '{label:$label, verdict:$verdict, hops:$hops, aot_modes:$aot} + $lat[0]' > "$d/metrics.json" \
    || die "run $i: could not build $d/metrics.json"
  if ! jq -e '.call_reached == true' "$d/metrics.json" >/dev/null 2>&1; then
    say "run $i reached no call (verdict $v): no comparison is produced (kept in $d)"
    exit 2
  fi
  say "run $i/$RUNS: down (records the AOT cache of this run)"
  "$ROOT/tools/p1-e2e.sh" down > "$d/down.log" 2>&1 || say "run $i: down returned non-zero"
done

last=$((RUNS - 1))
args=("$BASE/run-$last/metrics.json" "$BASE/run-$RUNS/metrics.json")
[ -n "$previous" ] && args+=(--baseline "$previous")
say "comparing the last two runs"
python3 -I tools/p1_stats.py aot "${args[@]}" --json "$BASE/aot-verdict.json" \
  | tee "$BASE/aot-verdict.txt"
rc=${PIPESTATUS[0]}
[ "$rc" -eq 0 ] && say "RESULT comparison produced" || say "RESULT no comparison"
exit "$rc"
