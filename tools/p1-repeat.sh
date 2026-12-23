#!/bin/bash
# W16 target 1: the P1 end-to-end test green N times IN A ROW from a cold start.
#
#   tools/p1-repeat.sh [runs]        # default 10
#   tools/p1-repeat.sh race [runs]   # P1-35: repeat 'up' on fresh databases until it aborts
#
# Green mode: p1-e2e.sh owns the stack, the capture filter and the per-hop
# verdict; this script only repeats it. Each iteration starts with
# 'p1-e2e.sh up', which does '--profile ran down -v' and reseeds both databases,
# i.e. a cold start of the stack (built images and the AOT cache are reused, as
# in p1-e2e.sh all). The capture of each run is copied out of the shared p1-e2e
# output directory; only the last P1_KEEP_PCAPS (default 3) captures are kept,
# all verdict logs stay. A failed iteration stops the streak: that is not
# "10 times in a row".
#
# Race mode (P1-35): every run boots the three Elisa nodes against a fresh
# database, which re-fires the ImsSecretMigrator check-then-act window if it can
# fire at all. One run = one printed result. The first abort stops the loop and
# keeps that run's node logs; a failure is never retried away. Exit 0 means the
# race re-fired, exit 1 means it did not (or another abort happened).
# Budget: P1_RACE_BUDGET (default 1800 s); runs: the positional argument (default 10).
set -uo pipefail
cd "$(dirname "$0")/.." || exit 2
ROOT=$PWD
DRY=0
args=()
for a in "$@"; do
  if [ "$a" = --dry-run ]; then DRY=1; else args+=("$a"); fi
done
if [ ${#args[@]} -gt 0 ]; then set -- "${args[@]}"; else set --; fi
MODE=green
if [ "${1:-}" = race ] || [ "${P1_RACE:-0}" = 1 ]; then
  MODE=race
  [ "${1:-}" = race ] && shift
fi
RUNS=${1:-10}
KEEP=${P1_KEEP_PCAPS:-3}
OUT=$ROOT/loadtest/pcaps/p1
REPEAT=$OUT/repeat
RACE=$OUT/race
DC=(docker compose --env-file deploy/p1/.env -f docker-compose.p1.yml)
case $RUNS in ''|*[!0-9]*) echo "runs must be a positive integer" >&2; exit 2;; esac
[ "$RUNS" -ge 1 ] || { echo "runs must be a positive integer" >&2; exit 2; }
if [ "$DRY" = 1 ]; then
  echo "dry run: mode=$MODE runs=$RUNS"
  if [ "$MODE" = race ]; then
    echo "  repeat: P1_OUT=$RACE/run-NN tools/p1-e2e.sh up   (fresh databases, no build)"
    echo "  after each: docker logs of pcscf/icscf/scscf -> run-NN/*.log; one line per run"
    echo "  stop at the first abort; exit 0 only if ImsSecretMigrator re-fired"
    echo "  budget: ${P1_RACE_BUDGET:-1800}s"
  else
    echo "  build once: tools/p1-e2e.sh build"
    echo "  repeat $RUNS: P1_OUT=$REPEAT/run-NN tools/p1-e2e.sh up|test|down"
  fi
  exit 0
fi

say() { printf '== %s %s\n' "$(date -u +%T)" "$*"; }
sayf() { printf '%s\n' "$*" >> "$SUMMARY"; }
die() { say "ABORT: $*"; exit 2; }
cleanup() {
  docker rm -f p1-cap >/dev/null 2>&1
  "${DC[@]}" --profile ran down -v --remove-orphans >/dev/null 2>&1
  docker rm -f p1-cap >/dev/null 2>&1
}
rotate() {  # keep the last KEEP captures, keep every verdict/log
  local d keep
  keep=$(find "$REPEAT" -maxdepth 1 -type d -name 'run-*' | sort | tail -n "$KEEP" | tr '\n' ' ')
  for d in $(find "$REPEAT" -maxdepth 1 -type d -name 'run-*' | sort); do
    case " $keep " in
      *" $d "*) ;;
      *) rm -f "$d"/p1.pcap*; sayf "rotated out $d/p1.pcap" ;;
    esac
  done
}

# P1-35 re-proof: one 'up' per run on fresh databases. The race is a check-then-act
# between columnExists() and the SELECT/DROP of ImsSecretMigrator; it needs the
# three Elisa nodes to boot at the same time against a database that still has the
# legacy plaintext columns (Flyway V1 creates them, V10 does not drop them).
race() {
  docker image inspect elisa-p1/elisa >/dev/null 2>&1 \
    || die "no elisa-p1/elisa image: run tools/p1-e2e.sh build once (race mode never builds)"
  local budget=${P1_RACE_BUDGET:-1800} start now i d rc done_runs=0
  start=$(date +%s)
  for i in $(seq -w 1 "$RUNS"); do
    now=$(date +%s)
    if [ $((now - start)) -ge "$budget" ]; then
      say "race NOT re-fired: ${budget}s budget used after $done_runs runs"
      sayf "RESULT NOT RE-FIRED (budget ${budget}s, $done_runs runs)"
      return 1
    fi
    d=$RACE/run-$i
    mkdir -p "$d"
    say "race run $i/$RUNS: up (fresh databases)"
    # Each run gets its own P1_OUT: the srsENB/srsUE containers and the up-failure
    # log archive write there, so one run can never overwrite another's evidence.
    P1_OUT=$d "$ROOT/tools/p1-e2e.sh" up > "$d/up.log" 2>&1
    rc=$?
    for n in pcscf icscf scscf; do
      docker logs "elisa-p1-$n-1" > "$d/$n.log" 2>&1 || true
    done
    done_runs=$((done_runs + 1))
    if [ "$rc" -eq 0 ]; then
      sayf "run $i  PASS"
      say "run $i: PASS"
      continue
    fi
    sayf "run $i  ABORT"
    say "run $i: ABORT"
    if grep -qE 'ImsSecretMigrator failed|refusing plaintext-at-rest boot|42703|undefined_column' \
         "$d"/*.log "$d"/logs-up-*/*.log 2>/dev/null; then
      say "RACE RE-FIRED: the abort names ImsSecretMigrator (logs kept in $d)"
      sayf "RESULT RE-FIRED: run $i aborted in ImsSecretMigrator"
      return 0
    fi
    say "ABORT was not the boot race (see $d/up.log); not counted as a re-fire"
    sayf "RESULT ABORT (not the race): run $i"
    return 1
  done
  say "race NOT re-fired in $RUNS runs"
  sayf "RESULT NOT RE-FIRED in $RUNS runs"
  return 1
}

if [ "$MODE" = race ]; then
  mkdir -p "$RACE"
  SUMMARY=$RACE/summary.txt
  : > "$SUMMARY"
  trap cleanup EXIT
  race
  exit $?
fi

mkdir -p "$REPEAT"
SUMMARY=$REPEAT/summary.txt
: > "$SUMMARY"
trap cleanup EXIT

# Build once, then N cold stack starts. build also creates the lab secrets.
say "building the stack once"
"$ROOT/tools/p1-e2e.sh" build > "$REPEAT/build.log" 2>&1 \
  || die "build failed (see $REPEAT/build.log)"

green=0
for i in $(seq -w 1 "$RUNS"); do
  d=$REPEAT/run-$i
  mkdir -p "$d"
  say "run $i/$RUNS: cold start"
  P1_OUT=$d "$ROOT/tools/p1-e2e.sh" up > "$d/e2e-up.txt" 2>&1 || {
    sayf "run $i  FAIL  up (see $d/e2e-up.txt)"
    say "RESULT FAIL: run $i did not start"
    exit 1
  }
  say "run $i/$RUNS: end-to-end test"
  P1_OUT=$d "$ROOT/tools/p1-e2e.sh" test > "$d/e2e-test.txt" 2>&1
  rc=$?
  # p1-e2e.sh writes p1.pcap, the verdict and the node logs into P1_OUT ($d).
  dropped=$(grep -oE 'capture dropped: [0-9]+' "$d/e2e-test.txt" | tail -1 | grep -oE '[0-9]+')
  dropped=${dropped:-unknown}  # no evidence of a clean capture is not a PASS
  if [ "$rc" -eq 0 ] && [ "$dropped" = 0 ]; then
    verdict=PASS
    green=$((green + 1))
  else
    verdict=FAIL
  fi
  sayf "run $i  $verdict  dropped=$dropped  pcap=$d/p1.pcap"
  say "run $i/$RUNS: $verdict (dropped=$dropped)"
  "$ROOT/tools/p1-e2e.sh" down > "$d/e2e-down.log" 2>&1
  [ "$verdict" = PASS ] || {
    sayf "RESULT FAIL: the green streak broke at run $i ($green consecutive PASS)"
    say "RESULT FAIL: the green streak broke at run $i"
    exit 1
  }
done

# Rotation: keep all verdicts/logs, drop old captures so disk use is bounded.
rotate
sayf "RESULT PASS: $green/$RUNS consecutive runs green from a cold start (kept $KEEP pcaps)"
say "RESULT PASS: $green/$RUNS consecutive runs green from a cold start"
