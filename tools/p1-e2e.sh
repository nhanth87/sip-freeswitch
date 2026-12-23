#!/bin/bash
# One P1 stack, one end-to-end run, verdict from the capture (docs/agents/p1-e2e.md).
#
#   tools/p1-e2e.sh all     build + up + test + down
#   tools/p1-e2e.sh build   package the EPC and Elisa, build the images
#   tools/p1-e2e.sh up      fresh databases, start every core node, seed the lab subscriber
#   tools/p1-e2e.sh test    UE attach, ping, download, REGISTER, call, detach: one attempt each, pcap, verdict
#   tools/p1-e2e.sh down    stop everything this script started
#   tools/p1-e2e.sh auth    unauthenticated /epc/config and /epc/pcrf/rules writes are refused (needs up)
#
# External clients: open5gs MME, srsENB + srsUE, SIPp. Every other node is ours. Exit 0 = every hop PASS.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 2
# A caller (the W16 tools) may give each run its own directory: the srsENB/srsUE
# containers mount ${P1_OUT} and would otherwise overwrite the shared one.
OUT=${P1_OUT:-$PWD/loadtest/pcaps/p1}
export P1_OUT=$OUT
NET=elisa-p1
DC=(docker compose --env-file deploy/p1/.env -f docker-compose.p1.yml)
JDK=$HOME/.local/share/mise/installs/java/zulu-25
[ -d "$JDK" ] && export JAVA_HOME=$JDK PATH=$JDK/bin:$PATH
SGI=172.28.10.50 PCSCF=172.28.10.20 FS=172.28.10.25

say() { printf '== %s %s\n' "$(date +%T)" "$*"; }
die() { say "ABORT: $*"; exit 2; }
cname() { echo "elisa-p1-$1-1"; }

secrets() {
  epc/loadtest/open5gs/gen-lab-certs.sh || die "MME lab certificate"
  umask 077
  # Idempotent: keys already present keep their value (passwords stay stable across
  # re-runs); missing keys — e.g. P1_ESL_PASSWORD on a pre-W15 .env — are appended.
  touch deploy/p1/.env
  for k in P1_EPC_DB_PASSWORD P1_ELISA_DB_PASSWORD P1_EPC_KEK_HEX P1_IMS_KEK_HEX P1_EPC_ADMIN_API_KEY \
           P1_ADMIN_API_KEY P1_ADMIN_HMAC_SECRET P1_ADMIN_PASSWORD P1_ESL_PASSWORD; do
    grep -q "^$k=" deploy/p1/.env || echo "$k=$(openssl rand -hex 16)" >> deploy/p1/.env
  done
  # UE credentials: the public TS 35.208 test set that epc-seed-subscriber.sh seeds by default.
  local ki opc
  ki=$(sed -n 's/^KI="${KI:-\([0-9A-F]*\)}"$/\1/p' epc/loadtest/scripts/epc-seed-subscriber.sh)
  opc=$(sed -n 's/^OPC="${OPC:-\([0-9A-F]*\)}"$/\1/p' epc/loadtest/scripts/epc-seed-subscriber.sh)
  [ -n "$ki" ] && [ -n "$opc" ] || die "no UE test keys in epc-seed-subscriber.sh"
  printf 'UE1_IMSI=001010000000001\nUE1_KI=%s\nUE1_OP=%s\n' "$ki" "$opc" > deploy/p1/ue.env
}

build() {
  secrets
  (cd epc && mvn -o -B -q -pl epc-host -am package -DskipTests) || die "epc build"
  (cd elisa && mvn -o -B -q package -DskipTests) || die "elisa build"
  "${DC[@]}" build epc-hss sgwu pcscf || die "image build"
}

sql_epc() { docker exec -i "$(cname postgres-epc)" psql -v ON_ERROR_STOP=1 -q -U epc -d epc; }

seed() {
  . deploy/p1/.env
  # 1. the SIM in the UE: data line
  KEK_HEX=$P1_EPC_KEK_HEX epc/loadtest/scripts/epc-seed-subscriber.sh || die "seed UE"
  # 2. the IMS identity SIPp uses. SIPp copies K / OP / AMF as raw string bytes: Ki = hex(K), OPc = AES_Ki(OP) xor OP.
  local k op ki oph opc
  k=$(grep -o 'aka_K=[^ ]*' loadtest/sipp/uac_register_aka.xml | cut -d= -f2)
  op=$(grep -o 'aka_OP=[^ ]*' loadtest/sipp/uac_register_aka.xml | cut -d= -f2)
  ki=$(printf %s "$k" | xxd -p); oph=$(printf %s "$op" | xxd -p)
  opc=$(python3 -I -c 'import sys;print(bytes(x^y for x,y in zip(bytes.fromhex(sys.argv[1]),bytes.fromhex(sys.argv[2]))).hex())' \
        "$(printf %s "$op" | openssl enc -aes-128-ecb -K "$ki" -nopad | xxd -p)" "$oph")
  IMSI=001010000000009 MSISDN=251911000009 APN=ims KI=$ki OPC=$opc AMF16=38300000000000000000000000000000 \
    KEK_HEX=$P1_EPC_KEK_HEX epc/loadtest/scripts/epc-seed-subscriber.sh || die "seed IMS"
  IMSI=001010000000010 MSISDN=251911000010 APN=ims KI=$ki OPC=$opc AMF16=38300000000000000000000000000000 \
    KEK_HEX=$P1_EPC_KEK_HEX epc/loadtest/scripts/epc-seed-subscriber.sh || die "seed IMS user B"
  sql_epc <<'SQL' || die "seed identities"
UPDATE epc_subscriber SET impi='akasipp@ims.lab', impu_csv='sip:akasipp@ims.lab' WHERE imsi='001010000000009';
-- Originating iFC for user A: the FreeSWITCH AS (TS 24.229 §5.4.3.2). Without this the
-- SAA carries no ApplicationServer, the S-CSCF skips the AS and the A-B call is never anchored.
UPDATE epc_subscriber SET service_profile_json='{"as":["sip:1000@172.28.10.25:5060"]}' WHERE imsi='001010000000009';
UPDATE epc_subscriber SET impi='bobsipp@ims.lab', impu_csv='sip:bobsipp@ims.lab' WHERE imsi='001010000000010';
INSERT INTO epc_subscriber (imsi, enabled, mcc, mnc, default_apn, apns_csv, key_ref, impi, impu_csv)
VALUES ('001010000001000', TRUE, '001', '01', 'ims', 'ims', 'psi', '1000@ims.lab', 'sip:1000@ims.lab') ON CONFLICT DO NOTHING;
SQL
  # 3. the P-CSCF accepts signalling from the UE pool
  docker exec -i "$(cname postgres)" psql -v ON_ERROR_STOP=1 -q -U elisa -d elisa <<'SQL' || die "seed ACL"
INSERT INTO sf_acl_entry (list_name, cidr, action, enabled) SELECT 'sip-ingress','10.64.0.0/16','allow',true
WHERE NOT EXISTS (SELECT 1 FROM sf_acl_entry WHERE list_name='sip-ingress' AND cidr='10.64.0.0/16');
SQL
  docker exec "$(cname pcscf)" curl -fsS -o /dev/null -X POST -H "X-SF-Admin-Key: $P1_ADMIN_API_KEY" \
    http://127.0.0.1:8088/admin/acl/reload || die "P-CSCF ACL reload"
}

up() {
  secrets
  mkdir -p "$OUT"
  # REVIEW-20261220-0148 finding 1: a silent pre-down left a whole stack running twice.
  # Keep it quiet on success, but show the error when it fails.
  local downout
  downout=$("${DC[@]}" --profile ran down -v --remove-orphans 2>&1) || {
    printf '%s\n' "$downout"
    say "pre-down FAILED - containers of an earlier run may still be running"
  }
  docker volume create elisa-p1-aot >/dev/null  # JVM caches of earlier runs; `docker volume rm elisa-p1-aot` for a first start
  say "starting the core"
  # 900s: cold JVMs on this 4-core box intermittently exceed 240s to healthy (turn 7, two
  # aborts with every node healthy seconds later; P1-24), and the vendor ra-diameter CEA
  # wait runs a ~120s retry cycle per peer (docs/agents/p1-cold-start.md) - three up
  # aborts at 480s on 2026-12-19 20:21/20:30/20:40 with peers still awaiting CER/CEA.
  # Startup patience only — no verdict assertion depends on it.
  "${DC[@]}" up -d --wait --wait-timeout 900 || {
    "${DC[@]}" ps -a
    # Archive every started node's log before dying (REVIEW-20261219-0628 finding 3):
    # the next run overwrites docker logs, leaving an up-abort unverifiable.
    local d="$OUT/logs-up-$(date +%Y%m%d-%H%M%S)"; mkdir -p "$d" 2>/dev/null || true
    for c in $(docker ps -a --format '{{.Names}}' | grep '^elisa-p1-' || true); do docker logs "$c" > "$d/$c.log" 2>&1 || true; done
    # FS healthcheck triage (2026-12-19 w15 merge): capture what the healthcheck sees
    # before teardown — a passing ESL link (scscf heartbeats) with sofia never RUNNING
    # leaves no trace in the FS log otherwise.
    docker exec "$(cname freeswitch)" fs_cli -x 'sofia status' > "$d/fs-sofia-status.txt" 2>&1 || true
    docker exec "$(cname freeswitch)" fs_cli -x 'status' > "$d/fs-status.txt" 2>&1 || true
    docker exec "$(cname freeswitch)" sh -c 'id; echo HOME=$HOME; ls -la $HOME/.fs_cli_conf /root/.fs_cli_conf 2>&1; grep -h "name=.host.\|name=.port." $HOME/.fs_cli_conf /root/.fs_cli_conf 2>/dev/null' \
      > "$d/fs-cli-env.txt" 2>&1 || true
    say "up-failure logs archived in $d"
    die "a node is not healthy"
  }
  seed
  for _ in $(seq 1 30); do docker logs "$(cname mme)" 2>&1 | grep -q "CONNECTED TO 'epc-hss" && { say "core up"; return; }; sleep 2; done
  die "the MME has no S6a link to epc-hss"
}

in_ue() { docker exec "$(cname srsue)" "$@"; }

sipp_ue() {  # SIPp in the UE's network namespace, from the UE address. The host binary and its libraries are mounted.
  # --pid: SIPp builds Call-ID (%u-%p@%s) and Via branch from its pid. As pid 1 of a fresh container every run of it
  # sent Call-ID 1-1@<ue> and branch z9hG4bK-1-1-0 again, against RFC 3261 §8.1.1.4 / §8.1.1.7, and the verdict counted
  # the next stage's REGISTER as a retransmission. In the UE container's pid namespace each run gets a pid of its own.
  docker run --rm --net "container:$(cname srsue)" --pid "container:$(cname srsue)" -v /usr:/host/usr:ro -v "$PWD:/w:ro" -v "$OUT:/out" --tmpfs /tmp -w /w \
    --entrypoint /host/usr/lib/ld-linux-x86-64.so.2 nicolaka/netshoot:latest \
    --library-path /host/usr/lib "/host$(command -v sipp)" "$@" -nostdin
}

run_test() {
  local ran=attach rc=0 ip dropped
  docker ps --format '{{.Names}}' | grep -q "^$(cname epc-hss)$" || die "run 'up' first"
  rm -f "$OUT"/*.pcap "$OUT"/*.log
  docker rm -f p1-cap >/dev/null 2>&1
  docker run -d --name p1-cap --net host -v "$OUT:/cap" nicolaka/netshoot:latest \
    tcpdump -U -B 65536 -i "$NET" -s 0 -w /cap/p1.pcap "not port 5432 and not arp and not (tcp and (port 2000 or port 2001) and host 172.28.10.41 and host 172.28.10.42)" >/dev/null || die "capture"
  # left out: the ZMQ link between srsENB and srsUE. It carries raw radio samples (about 200 MB/s), no core interface.
  for _ in $(seq 1 20); do [ -s "$OUT/p1.pcap" ] && break; sleep 0.5; done
  [ -s "$OUT/p1.pcap" ] || die "capture did not start"

  say "attach (one attempt)"
  "${DC[@]}" --profile ran up -d --no-deps srsenb >/dev/null 2>&1
  for _ in $(seq 1 30); do docker logs "$(cname mme)" 2>&1 | grep -q 'Number of eNBs is now 1' && break; sleep 1; done
  "${DC[@]}" --profile ran up -d --no-deps srsue >/dev/null 2>&1
  for _ in $(seq 1 60); do docker logs "$(cname srsue)" 2>&1 | grep -qE 'Network attach successful|Attach failed' && break; sleep 1; done
  if docker logs "$(cname srsue)" 2>&1 | grep -q 'Attach failed'; then
    say "attach: first attempt FAILED (later attempts do not count)"
  elif ip=$(in_ue ip -4 -o addr show tun_srsue 2>/dev/null | grep -oE '10\.64\.[0-9.]+' | head -1) && [ -n "$ip" ]; then
    say "attached, UE address $ip"
    for d in $SGI $PCSCF $FS; do in_ue ip route replace "$d/32" dev tun_srsue src "$ip" || rc=1; done
    sleep 2
    ran+=,data
    in_ue ping -I "$ip" -c 12 -i 0.5 -W 2 "$SGI" | tail -3
    in_ue curl -sS --interface tun_srsue -m 40 -o /tmp/blob -w 'download http=%{http_code} bytes=%{size_download}\n' "http://$SGI/blob" \
      || { say "download FAILED"; rc=1; }
    # Negative user-plane case (P1-2): a downlink packet for an address of the UE pool
    # that no UE holds must be dropped by the PGW-U, not forwarded into S5-U/S1-U.
    # sgi-server routes 10.64.0.0/16 via the PGW-U (docker-compose.p1.yml), so this
    # really arrives on its SGi interface. p1_assert.py checks the capture.
    NEG=10.64.255.254
    [ "$NEG" = "$ip" ] && NEG=10.64.255.253
    say "negative probe: SGi -> $NEG (no bearer: the PGW-U must drop it)"
    docker exec "$(cname sgi-server)" python3 -c \
      "import socket; socket.socket(socket.AF_INET, socket.SOCK_DGRAM).sendto(b'p1-negative-probe', ('$NEG', 9))" \
      || { say "negative probe could not be sent"; rc=1; }
    ran+=,ims
    say "REGISTER (AKA)"
    if sipp_ue -sf loadtest/sipp/uac_register_aka.xml -inf loadtest/sipp/users-aka.csv "$PCSCF:5060" -i "$ip" -p 16120 -m 1 \
         -timeout 20s -trace_err -error_file /out/sipp-register-errors.log > "$OUT/sipp-register.log" 2>&1; then
      say "call sip:1000"
      sipp_ue -sf loadtest/sipp/uac_volte_call.xml -inf loadtest/sipp/users-aka.csv -s 1000 "$PCSCF:5060" -i "$ip" -p 16120 \
        -mi "$ip" -mp 16200 -m 1 -timeout 40s -trace_err -error_file /out/sipp-call-errors.log > "$OUT/sipp-call.log" 2>&1 || { say "call FAILED"; rc=1; }
    else
      say "REGISTER FAILED"; rc=1
    fi
    if [ -n "${P1_AB-1}" ] && [ $rc -eq 0 ]; then
      ran+=,ab
      say "REGISTER of the called user (AKA)"
      if sipp_ue -sf loadtest/sipp/uac_register_aka_b.xml -inf loadtest/sipp/users-aka-b.csv "$PCSCF:5060" -i "$ip" -p 16130 \
           -m 1 -timeout 20s -trace_err -error_file /out/sipp-register-b-errors.log > "$OUT/sipp-register-b.log" 2>&1; then
        sipp_ue -sf loadtest/sipp/uas_volte_answer.xml "$PCSCF:5060" -i "$ip" -p 16130 -mi "$ip" -mp 16300 -m 1 \
          -timeout 60s -trace_err -error_file /out/sipp-called-errors.log > "$OUT/sipp-called.log" 2>&1 &
        sleep 2
        say "call A to B"
        # Distinct Call-ID: SIPp [call_id] resets to the same value as the SIP:1000 call above,
        # and the P-CSCF RA matches dialogs by Call-ID, answering the retained MRF dialog.
        sipp_ue -sf loadtest/sipp/uac_volte_call_ab.xml -cid_str 'ab-%u-%p@%s' -inf loadtest/sipp/users-aka.csv -s bobsipp "$PCSCF:5060" -i "$ip" \
          -p 16120 -mi "$ip" -mp 16200 -m 1 -timeout 40s -trace_err -error_file /out/sipp-call-ab-errors.log \
          > "$OUT/sipp-call-ab.log" 2>&1 || { say "call A to B FAILED"; rc=1; }
        wait $! || { say "called user: scenario FAILED"; rc=1; }
      else
        say "REGISTER of the called user FAILED"; rc=1
      fi
    fi
    ran+=,detach
    say "detach"
    docker kill -s INT "$(cname srsue)" >/dev/null
    for _ in $(seq 1 15); do [ "$(docker inspect -f '{{.State.Running}}' "$(cname srsue)")" = false ] && break; sleep 1; done
    sleep 3
  else
    say "attach: no result in 60 s"
  fi
  docker stop -s INT p1-cap >/dev/null
  dropped=$(docker logs p1-cap 2>&1 | grep -oE '[0-9]+ packets dropped by kernel' | cut -d' ' -f1); docker rm p1-cap >/dev/null
  say "capture dropped: ${dropped:-unknown} packets"
  [ "${dropped:-x}" = 0 ] || { say "capture incomplete: ${dropped:-unknown} packets dropped, the verdict below cannot be trusted"; rc=1; }
  for s in $("${DC[@]}" --profile ran ps -a --services); do docker logs "$(cname "$s")" > "$OUT/$s.log" 2>&1; done
  "${DC[@]}" --profile ran rm -sf srsue srsenb >/dev/null 2>&1
  say "verdict (stages run: $ran)"
  python3 -I tools/p1_assert.py "$OUT/p1.pcap" --topology deploy/p1/topology.json --ran "$ran" | tee "$OUT/verdict.txt"
  [ "${PIPESTATUS[0]}" -eq 0 ] || rc=1
  # Keep a per-run verdict copy: verdict.txt/p1.pcap are overwritten by the next run
  # (REVIEW-20261219-0435 finding 8), which made earlier runs' evidence unverifiable.
  # Archive this run's node logs and the pcap next to that copy (REVIEW-20261219-0628
  # finding 3; REVIEW-20261222-0752 finding 1): OUT/*.log are deleted at the start of
  # the next run and p1.pcap is overwritten, which made a red run unverifiable after
  # the fact (e.g. the w46 retry pcap lost, turn 113).
  local ts logdir
  ts=$(date +%Y%m%d-%H%M%S)
  cp "$OUT/verdict.txt" "$OUT/verdict-$ts.txt" 2>/dev/null || true
  logdir="$OUT/logs-$ts"; mkdir -p "$logdir" 2>/dev/null || true
  cp "$OUT"/*.log "$logdir/" 2>/dev/null || true
  cp "$OUT/p1.pcap" "$logdir/p1.pcap" 2>/dev/null || true
  for p in enb_s1ap.pcap enb_mac.pcap ue_nas.pcap ue_mac.pcap; do cp "$OUT/$p" "$logdir/$p" 2>/dev/null || true; done
  grep -hE ' (ERROR|WARN) ' "$OUT"/{epc-*,sgwu,pgwu,pcscf,icscf,scscf}.log 2>/dev/null | cut -c14-150 | sort | uniq -c | sort -rn | head -12
  [ $rc -eq 0 ] && say "RESULT PASS" || say "RESULT FAIL"
  return $rc
}

# A JVM that records its AOT cache writes it when it stops. Nine at once on four cores take too long and get killed, so
# each one stops alone. Only after a run with new images.
record_aot() {
  local s c
  for s in epc-hss epc-pcrf epc-sgwc epc-pgwc sgwu pgwu pcscf icscf scscf; do
    c=$(cname "$s")
    docker exec "$c" sh -c 'cat /proc/[0-9]*/cmdline 2>/dev/null | tr "\0" " "' 2>/dev/null | grep -q AOTCacheOutput || continue
    docker stop -t 240 "$c" >/dev/null && say "recorded the JVM cache of $s"
  done
}

down() {
  docker rm -f p1-cap >/dev/null 2>&1
  record_aot
  secrets
  "${DC[@]}" --profile ran down -v --remove-orphans 2>&1 | tail -1
}

# P1-4: the admin surface is fail-closed. No pcap is needed for an HTTP answer, so
# this is a plain pass/fail line per probe. Runs against a started stack.
auth() {
  if [ "${1:-}" = --dry-run ]; then
    cat <<'EOF'
auth probes (no stack contact in a dry run):
  GET  /epc/status                         -> 200 (the only open path)
  GET  /epc/config                        -> 401 without a key (503 if none is configured)
  PUT  /epc/config/epc.up.urr.mode         -> refused without a key, value unchanged
  PUT  /epc/pcrf/rules/ims/p1-auth-probe   -> refused without a key, no rule created
  DEL  /epc/pcrf/rules/ims/p1-auth-probe   -> refused without a key
  GET  /epc/config with a wrong key        -> 401
  with the key: PUT/GET/DELETE the probe rule -> 200/200/200, then 404
EOF
    return 0
  fi
  local C; C=$(cname epc-pgwc)
  docker ps --format '{{.Names}}' | grep -qx "$C" || die "run 'up' first"
  local fails=0 unauth=401 before after urr_mode urr_note refused_val
  docker exec "$C" sh -c 'test -n "${EPC_ADMIN_API_KEY:-}"' \
    || { say "EPC_ADMIN_API_KEY is unset in $C: the protected surface must answer 503"; unauth=503; }
  http_code() { docker exec "$C" sh -c "$1" 2>/dev/null; }
  http_body() { docker exec "$C" sh -c "$1" 2>/dev/null; }
  probe() {
    local name=$1 want=$2 got=$3
    if [ "$want" = "$got" ]; then
      printf 'PASS  %-56s %s\n' "$name" "$got"
    else
      printf 'FAIL  %-56s expected %s got %s\n' "$name" "$want" "$got"
      fails=$((fails + 1))
    fi
  }
  urr_mode= urr_note=0
  cfg_urr_mode() {  # P1-47: epc-host has no JSON provider, /epc/config answers Map.toString()
    # Sets urr_mode (and urr_note=1 when the toString fallback was used). No subshell
    # caller: a $(...) call would lose urr_note (REVIEW-20261219-2233 F2).
    local raw v
    raw=$(http_body 'curl -s -H "X-EPC-Admin-Key: $EPC_ADMIN_API_KEY" http://127.0.0.1:8099/epc/config')
    v=$(printf '%s' "$raw" | jq -r '.upUrrMode.value' 2>/dev/null)
    if [ -z "$v" ] || [ "$v" = null ]; then
      v=$(printf '%s' "$raw" | sed -n 's/.*upUrrMode={value=\([^,}]*\).*/\1/p')
      [ -n "$v" ] && urr_note=1
    fi
    urr_mode=$v
  }
  if [ "$unauth" = 401 ]; then
    cfg_urr_mode
    before=$urr_mode
    [ "$urr_note" = 1 ] && say "NOTE  /epc/config is not JSON (OPEN-ISSUES P1-47); upUrrMode parsed from the toString body" >&2
    [ -n "$before" ] || { say "FAIL  could not read upUrrMode before the write"; fails=$((fails + 1)); }
  fi
  # The refused PUT must write a value different from the current one, or the
  # "changed nothing" probe passes even if the write went through
  # (REVIEW-20261219-2233 F3).
  refused_val=off
  [ "$before" = off ] && refused_val=on
  probe "GET /epc/status is open" 200 \
    "$(http_code 'curl -s -o /dev/null -w "%{http_code}" http://127.0.0.1:8099/epc/status')"
  probe "GET /epc/config without a key is refused" "$unauth" \
    "$(http_code 'curl -s -o /dev/null -w "%{http_code}" http://127.0.0.1:8099/epc/config')"
  probe "PUT /epc/config/{key} without a key is refused" "$unauth" \
    "$(http_code "curl -s -o /dev/null -w \"%{http_code}\" -X PUT --data $refused_val http://127.0.0.1:8099/epc/config/epc.up.urr.mode")"
  probe "PUT /epc/pcrf/rules/{apn}/{name} without a key is refused" "$unauth" \
    "$(http_code 'curl -s -o /dev/null -w "%{http_code}" -X PUT -d "qci=9&arp=8" http://127.0.0.1:8099/epc/pcrf/rules/ims/p1-auth-probe')"
  probe "DELETE /epc/pcrf/rules/{apn}/{name} without a key is refused" "$unauth" \
    "$(http_code 'curl -s -o /dev/null -w "%{http_code}" -X DELETE http://127.0.0.1:8099/epc/pcrf/rules/ims/p1-auth-probe')"
  if [ "$unauth" = 401 ]; then
    probe "GET /epc/config with a wrong key is refused" 401 \
      "$(http_code 'curl -s -o /dev/null -w "%{http_code}" -H "X-EPC-Admin-Key: wrong-key" http://127.0.0.1:8099/epc/config')"
    cfg_urr_mode
    after=$urr_mode
    probe "the refused config PUT changed nothing" "$before" "$after"
    probe "the refused rule PUT created no rule" 404 \
      "$(http_code 'curl -s -o /dev/null -w "%{http_code}" -H "X-EPC-Admin-Key: $EPC_ADMIN_API_KEY" http://127.0.0.1:8099/epc/pcrf/rules/ims/p1-auth-probe')"
    probe "PUT rule with the key is accepted" 200 \
      "$(http_code 'curl -s -o /dev/null -w "%{http_code}" -H "X-EPC-Admin-Key: $EPC_ADMIN_API_KEY" -X PUT -d "qci=9&arp=8" http://127.0.0.1:8099/epc/pcrf/rules/ims/p1-auth-probe')"
    probe "GET rule with the key is 200" 200 \
      "$(http_code 'curl -s -o /dev/null -w "%{http_code}" -H "X-EPC-Admin-Key: $EPC_ADMIN_API_KEY" http://127.0.0.1:8099/epc/pcrf/rules/ims/p1-auth-probe')"
    probe "DELETE rule with the key is accepted" 200 \
      "$(http_code 'curl -s -o /dev/null -w "%{http_code}" -H "X-EPC-Admin-Key: $EPC_ADMIN_API_KEY" -X DELETE http://127.0.0.1:8099/epc/pcrf/rules/ims/p1-auth-probe')"
    probe "the rule is gone after DELETE" 404 \
      "$(http_code 'curl -s -o /dev/null -w "%{http_code}" -H "X-EPC-Admin-Key: $EPC_ADMIN_API_KEY" http://127.0.0.1:8099/epc/pcrf/rules/ims/p1-auth-probe')"
    # Best effort: leave the runtime as found even when a probe above failed.
    if [ -n "$before" ] && [ "$after" != "$before" ]; then
      http_code "curl -s -o /dev/null -H \"X-EPC-Admin-Key: \$EPC_ADMIN_API_KEY\" -X PUT --data $before http://127.0.0.1:8099/epc/config/epc.up.urr.mode" >/dev/null
    fi
    http_code 'curl -s -o /dev/null -H "X-EPC-Admin-Key: $EPC_ADMIN_API_KEY" -X DELETE http://127.0.0.1:8099/epc/pcrf/rules/ims/p1-auth-probe' >/dev/null
  else
    say "SKIP  authorized probes: no admin key in the container"
  fi
  if [ "$fails" -eq 0 ]; then
    say "AUTH PASS"
    return 0
  fi
  say "AUTH FAIL: $fails probe(s)"
  return 1
}

case "${1:-}" in
  build) build ;;
  up) up ;;
  test) run_test ;;
  auth) auth "${2:-}" ;;
  down) down ;;
  all) trap down EXIT; build && up && run_test ;;
  *) sed -n '2,11p' "$0"; exit 2 ;;
esac
