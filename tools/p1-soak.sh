#!/bin/bash
# W16 target 3: two hours under calls without a leak of sessions, bearers or SBB
# entities. Samples are taken before, during and after the load, per node:
#   JVM heap after GC + threads (jcmd), SBB/dialog entities (/admin/status) and
#   the SBB_ENTITIES log line (pool size, idle slots, lifecycle tracked count,
#   IES convergence entries), PFCP sessions of both epc-upd daemons (STATS on
#   their control socket), rows of the session tables in both PostgreSQL,
#   FreeSWITCH channels.
# A metric that cannot be sampled is recorded as null -> NOT TESTED, never PASS.
#
#   P1_SOAK_SECONDS=7200 P1_SOAK_RATE=2 tools/p1-soak.sh [run-dir]
#
# The capture uses the p1-e2e.sh filter and rotates at P1_CAP_MB * P1_CAP_FILES.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 2
ROOT=$PWD
DURATION=${P1_SOAK_SECONDS:-7200}
RATE=${P1_SOAK_RATE:-2}
LIMIT=${P1_SOAK_LIMIT:-80}
EVERY=${P1_SAMPLE_EVERY:-300}
POST2=${P1_POST_SECONDS:-300}
MIN=${P1_MIN_SUCCESS:-99.5}
CAP_MB=${P1_CAP_MB:-200}
CAP_FILES=${P1_CAP_FILES:-4}
RUN=${1:-$ROOT/loadtest/pcaps/p1/soak/$(date -u +%Y%m%dT%H%M%SZ)}
# srsENB/srsUE mount ${P1_OUT} (docker-compose.p1.yml): keep this run's logs in RUN.
export P1_OUT=$RUN
SAMPLES=$RUN/samples
NET=elisa-p1
CAP_FILTER='not port 5432 and not arp and not (tcp and (port 2000 or port 2001) and host 172.28.10.41 and host 172.28.10.42)'
DC=(docker compose --env-file deploy/p1/.env -f docker-compose.p1.yml)
PCSCF=$(jq -r .roles.pcscf deploy/p1/topology.json)
JAVA_NODES=(epc-hss epc-pcrf epc-sgwc epc-pgwc sgwu pgwu pcscf icscf scscf)
ELISA_NODES=(pcscf icscf scscf)
UP_NODES=(sgwu pgwu)
case $DURATION in ''|*[!0-9]*) echo "P1_SOAK_SECONDS must be an integer" >&2; exit 2;; esac
[ "$DURATION" -ge 60 ] || { echo "soak must last at least 60 s" >&2; exit 2; }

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

sipp_ue() {
  docker run --rm --net "container:$(cname srsue)" \
    -v /usr:/host/usr:ro -v "$ROOT:/w:ro" -v "$RUN:/out:rw" --tmpfs /tmp -w /w \
    --entrypoint /host/usr/lib/ld-linux-x86-64.so.2 nicolaka/netshoot:latest \
    --library-path /host/usr/lib "/host$(command -v sipp)" "$@" -nostdin
}
in_ue() { docker exec "$(cname srsue)" "$@"; }

METRICS=()
SAMPLE_SEQ=0
add_metric() { METRICS+=("$1|$2|$3"); }
flush_sample() {
  local phase=$1
  local f="$SAMPLES/$(printf '%05d' "$SAMPLE_SEQ")-$phase.json"
  local first=1 rec node metric value
  SAMPLE_SEQ=$((SAMPLE_SEQ + 1))
  {
    printf '{"phase":"%s","t":%s,"metrics":[' "$phase" "$(date +%s)"
    for rec in "${METRICS[@]}"; do
      IFS='|' read -r node metric value <<< "$rec"
      [ "$first" -eq 1 ] || printf ','
      first=0
      if [ -n "$value" ]; then
        printf '{"node":"%s","metric":"%s","value":%s}' "$node" "$metric" "$value"
      else
        printf '{"node":"%s","metric":"%s","value":null}' "$node" "$metric"
      fi
    done
    printf ']}'
  } > "$f"
  METRICS=()
}

jvm_pid() {
  timeout 20 docker exec "$1" sh -c 'jcmd -l 2>/dev/null' 2>/dev/null \
    | awk '/^[ \t]*[0-9]+/ {print $1; exit}'
}

jvm_heap() {  # sum 'used <n>[KMG]' outside Metaspace, after a full GC
  local c=$1 pid raw
  pid=$(jvm_pid "$c")
  [ -n "$pid" ] || return 0
  raw=$(timeout 30 docker exec "$c" sh -c "jcmd $pid GC.run >/dev/null 2>&1; jcmd $pid GC.heap_info 2>&1" 2>/dev/null) || return 0
  printf '%s\n' "$raw" | grep -vi metaspace | grep -oE 'used [0-9]+[KMG]' \
    | awk '{v=substr($2,1,length($2)-1); u=substr($2,length($2),1);
            if(u=="M") v*=1048576; else if(u=="G") v*=1073741824; else v*=1024; s+=v}
           END {if(s>0) printf "%.0f", s}'
}

jvm_threads() {
  local c=$1 pid raw
  pid=$(jvm_pid "$c")
  [ -n "$pid" ] || return 0
  raw=$(timeout 30 docker exec "$c" sh -c "jcmd $pid Thread.print 2>&1" 2>/dev/null) || return 0
  printf '%s\n' "$raw" | grep -c '^"'
}

elisa_dialogs() {
  local raw
  # /admin/status needs an operator principal: the key is expanded inside the
  # container from its own environment, never on this host's command line.
  raw=$(timeout 15 docker exec "$(cname "$1")" sh -c \
        'curl -fsS -H "X-SF-Admin-Key: ${SF_ADMIN_API_KEY:?SF_ADMIN_API_KEY is unset}" \
         http://127.0.0.1:8088/admin/status' 2>/dev/null) || return 0
  printf '%s' "$raw" | python3 -c \
    'import json,sys
try:
    v=json.load(sys.stdin).get("dialogs")
    print(int(v) if isinstance(v,(int,float)) else "")
except Exception: pass' 2>/dev/null
}

# SBB entity counts of one Elisa node, logged by SbbEntityCountReporter every
# sf.sbb.counts.interval-seconds (the admin page belongs to another work package):
#   SBB_ENTITIES node=<id> entities=<n> idle_slots=<n> tracked=<n> convergence=<n>
# Echoes "entities idle tracked convergence"; nothing when no line was logged yet.
elisa_sbb_counts() {
  local node=$1 line
  line=$(timeout 15 docker logs --tail 400 "$(cname "$node")" 2>&1 \
        | grep -oE 'SBB_ENTITIES node=[^ ]+ entities=-?[0-9]+ idle_slots=-?[0-9]+ tracked=-?[0-9]+ convergence=-?[0-9]+' \
        | tail -1) || return 0
  [ -n "$line" ] || return 0
  printf '%s\n' "$line" \
    | sed -E 's/.*entities=(-?[0-9]+) idle_slots=(-?[0-9]+) tracked=(-?[0-9]+) convergence=(-?[0-9]+).*/\1 \2 \3 \4/'
}

fs_channels() {
  local raw
  raw=$(timeout 15 docker exec "$(cname freeswitch)" fs_cli -x 'show channels count' 2>/dev/null) || return 0
  case $raw in *ERR*|*"No such command"*) return 0;; esac
  printf '%s\n' "$raw" | grep -oE '[0-9]+' | tail -1
}

sql_scalar() {  # $1 database container, $2 user, $3 db, $4 SQL
  timeout 20 docker exec -i "$(cname "$1")" \
    psql -q -t -A -v ON_ERROR_STOP=1 -U "$2" -d "$3" <<< "$4" 2>/dev/null \
    | tr -d '[:space:]'
}

# The epc-upd image has a JDK but no Python/socat. A Java single-file source
# client speaks the STATS command of the v1 Unix-socket protocol (epc-upd.md).
UPD_STATS_JAVA=$RUN/UpdStats.java
cat > "$UPD_STATS_JAVA" <<'JAVA'
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;

public class UpdStats {
    public static void main(String[] args) throws Exception {
        try (SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            ch.connect(UnixDomainSocketAddress.of(args[0]));
            ch.write(ByteBuffer.wrap("STATS\n".getBytes(StandardCharsets.US_ASCII)));
            StringBuilder sb = new StringBuilder();
            ByteBuffer buf = ByteBuffer.allocate(8192);
            while (true) {
                buf.clear();
                if (ch.read(buf) < 0) break;
                buf.flip();
                sb.append(StandardCharsets.UTF_8.decode(buf));
                if (sb.indexOf("\nEND") >= 0 || sb.indexOf("ERR ") >= 0) break;
            }
            System.out.print(sb);
        }
    }
}
JAVA

upd_sessions() {
  local node=$1 raw
  docker cp "$UPD_STATS_JAVA" "$(cname "$node"):/tmp/UpdStats.java" >/dev/null 2>&1 || return 0
  raw=$(timeout 30 docker exec "$(cname "$node")" java /tmp/UpdStats.java \
        /run/epc-upd.sock 2>/dev/null) || return 0
  case $raw in *ERR*) return 0;; esac
  printf '%s\n' "$raw" | awk '$1=="URR" && $2 ~ /^seid=/ {sub(/^seid=/,"",$2); print $2}' \
    | sort -u | wc -l | tr -d '[:space:]'
}

collect() {
  local node h t d
  for node in "${JAVA_NODES[@]}"; do
    h=$(jvm_heap "$(cname "$node")"); t=$(jvm_threads "$(cname "$node")")
    add_metric "$node" heap_bytes "$h"
    add_metric "$node" threads "$t"
  done
  for node in "${ELISA_NODES[@]}"; do
    d=$(elisa_dialogs "$node")
    add_metric "$node" dialogs "$d"
    counts=$(elisa_sbb_counts "$node")
    if [ -n "$counts" ]; then
      read -r ent idle tracked conv <<< "$counts"
      add_metric "$node" sbb_entities "$ent"
      add_metric "$node" sbb_idle_slots "$idle"
      add_metric "$node" sbb_tracked "$tracked"
      add_metric "$node" sbb_convergence "$conv"
    else
      # Not measured stays null -> NOT TESTED for the sbb/activities category.
      add_metric "$node" sbb_entities ""
      add_metric "$node" sbb_idle_slots ""
      add_metric "$node" sbb_tracked ""
      add_metric "$node" sbb_convergence ""
    fi
  done
  for node in "${UP_NODES[@]}"; do
    d=$(upd_sessions "$node")
    add_metric "$node" pfcp_sessions "$d"
  done
  add_metric postgres db_rows_sf_dialog_checkpoint \
    "$(sql_scalar postgres elisa elisa 'SELECT count(*) FROM sf_dialog_checkpoint;')"
  add_metric postgres db_rows_ims_binding \
    "$(sql_scalar postgres elisa elisa 'SELECT count(*) FROM ims_binding;')"
  add_metric postgres-epc db_rows_epc_session_checkpoint \
    "$(sql_scalar postgres-epc epc epc 'SELECT count(*) FROM epc_session_checkpoint;')"
  add_metric freeswitch fs_channels "$(fs_channels)"
  flush_sample "$1"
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
  say "capture: $CAP_FILES_USED file(s), dropped=${DROPPED:-unknown}"
  docker rm p1-cap >/dev/null 2>&1
}

mkdir -p "$SAMPLES"
if ! docker image inspect elisa-p1/elisa >/dev/null 2>&1; then
  "$ROOT/tools/p1-e2e.sh" build > "$RUN/build.log" 2>&1 || die "build"
fi
say "starting the stack"
"$ROOT/tools/p1-e2e.sh" up > "$RUN/up.log" 2>&1 || die "up (see $RUN/up.log)"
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
for d in $(jq -r '.roles.sgi, .roles.pcscf, .roles.fs' deploy/p1/topology.json); do
  in_ue ip route replace "$d/32" dev tun_srsue src "$UE_IP" || die "UE route to $d"
done
sipp_ue -sf loadtest/sipp/uac_register_aka.xml -inf loadtest/sipp/users-aka.csv \
  "$PCSCF:5060" -i "$UE_IP" -p 16120 -m 1 -timeout 20s \
  -stf /out/register-stats.csv > "$RUN/sipp-register.log" 2>&1 \
  || die "REGISTER (see $RUN/sipp-register.log)"

say "baseline sample"
collect before
capture_start
calls=$((DURATION * RATE))
say "soak: $DURATION s, $RATE call/s, $calls calls (30 s media each)"
sipp_ue -sf loadtest/sipp/p1_uac_long_call.xml -inf loadtest/sipp/users-aka.csv \
  -s 1000 "$PCSCF:5060" -i "$UE_IP" -p 16120 -mi "$UE_IP" -mp 16400 \
  -m "$calls" -r "$RATE" -l "$LIMIT" -timeout 40s \
  -trace_stat -stf /out/stats.csv -fd 30 > "$RUN/sipp-soak.log" 2>&1 &
SIPP_PID=$!

end=$(( $(date +%s) + DURATION ))
while [ "$(date +%s)" -lt "$end" ]; do
  sleep "$EVERY"
  say "during sample at $((DURATION - (end - $(date +%s))))/ $DURATION s"
  collect during
done
wait "$SIPP_PID"; SIPP_RC=$?
capture_stop
say "after sample (+60 s)"
sleep 60
collect after
say "after sample (+$POST2 s)"
sleep "$POST2"
collect after

say "leak verdict"
python3 -I tools/p1_stats.py soak "$SAMPLES" --json "$RUN/verdict.json" \
  | tee "$RUN/soak-verdict.txt"
soak_rc=${PIPESTATUS[0]}
say "call verdict"
mapfile -t pcaps < <(find "$RUN" -maxdepth 1 -name 'p1.pcap*' -type f | sort)
python3 -I tools/p1_stats.py calls "${pcaps[@]}" \
  --sipp "$RUN/stats.csv" --topology deploy/p1/topology.json \
  --expected "$calls" --min-success "$MIN" --dropped "${DROPPED:--1}" \
  --json "$RUN/calls-verdict.json" | tee "$RUN/verdict.txt"
calls_rc=${PIPESTATUS[0]}
[ "$SIPP_RC" -eq 0 ] || { say "SIPp exited $SIPP_RC (see $RUN/sipp-soak.log)"; calls_rc=1; }
rc=0
[ "$soak_rc" -eq 0 ] || rc=1
[ "$calls_rc" -eq 0 ] || rc=1
[ "$rc" -eq 0 ] && say "RESULT PASS" || say "RESULT FAIL"
exit "$rc"
