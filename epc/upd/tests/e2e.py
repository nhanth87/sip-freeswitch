#!/usr/bin/env python3
"""End-to-end tests for epc-upd.

Two daemons (SGW-U and PGW-U roles) run on distinct 127.0.0.x addresses and
are driven with real UDP GTP-U sockets and the real Unix control socket.
The SGi/TUN leg re-executes this file under `unshare -Urn` because creating
and configuring a TUN device needs CAP_NET_ADMIN.

Only the Python standard library is used.
"""
import argparse
import os
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import time
import traceback

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
BIN = os.environ.get("EPC_UPD_BIN", os.path.join(ROOT, ".tmp", "epc-upd"))
GTPU_PORT = 2152

GPDU = 255
ECHO_REQ = 1
ECHO_RSP = 2
ERR_IND = 26      # TS 29.281 Table 6.1-1
EXT_NOTIF = 31
END_MARK = 254

# TEIDs used by the scenarios (the control protocol takes decimal numbers).
S1U = 0x1111
S5U = 0x2222
SGI_DL = 0x3333
SGW_DL = 0x4444
ENB_DL = 0x5555
VOICE_DL = 0x6666
VOICE_SGW = 0x6677
VOICE_ENB = 0x6688
OLD_A = 0x9999
OLD_B = 0xAAAA

passed = 0
failed = 0
skipped = 0


def check(cond, msg):
    global passed, failed
    if cond:
        passed += 1
    else:
        failed += 1
        print("FAIL: " + msg)


def skip(msg):
    global skipped
    skipped += 1
    print("SKIP: " + msg)


def must(cond, msg):
    if not cond:
        raise RuntimeError(msg)


def report():
    print("e2e: %d passed, %d failed, %d skipped" % (passed, failed, skipped))
    return 0 if failed == 0 else 1


# ---------------------------------------------------------------- packets

def gtp_u(msg_type, teid, payload=b"", seq=None):
    flags = 0x30
    extra = b""
    if seq is not None:
        flags |= 0x02                      # S flag, TS 29.281 Figure 5.1-1
        extra = struct.pack("!HBB", seq, 0, 0)
    return struct.pack("!BBHI", flags, msg_type, len(extra) + len(payload),
                       teid) + extra + payload


def gtp_u_parse(data):
    must(data is not None and len(data) >= 8, "short GTP-U message")
    flags, msg_type, length, teid = struct.unpack("!BBHI", data[:8])
    must(flags >> 5 == 1, "not GTP version 1")
    off = 8
    seq = None
    if flags & 0x07:                       # E, S, PN
        must(len(data) >= 12, "truncated optional header")
        seq = struct.unpack("!H", data[8:10])[0] if flags & 0x02 else None
        nxt = data[11] if flags & 0x04 else 0
        off = 12
        while nxt:
            must(len(data) > off and data[off], "truncated extension header")
            off += data[off] * 4
            must(len(data) >= off, "truncated extension header")
            nxt = data[off - 1]
    must(off <= 8 + length <= len(data), "GTP-U length out of range")
    return {"type": msg_type, "teid": teid, "seq": seq,
            "payload": data[off:8 + length]}


def ip_checksum(hdr):
    s = sum(struct.unpack("!%dH" % (len(hdr) // 2), hdr))
    while s >> 16:
        s = (s & 0xFFFF) + (s >> 16)
    return (~s) & 0xFFFF


def inner_packet(src, dst, sport=4000, dport=5000, payload=b"payload"):
    udp = struct.pack("!HHHH", sport, dport, 8 + len(payload), 0) + payload
    total = 20 + len(udp)
    ip = struct.pack("!BBHHHBBH4s4s", 0x45, 0, total, 0x1234, 0, 64, 17, 0,
                     socket.inet_aton(src), socket.inet_aton(dst))
    ip = ip[:10] + struct.pack("!H", ip_checksum(ip)) + ip[12:]
    return ip + udp


# ---------------------------------------------------------------- sockets

class Net:
    """Second octet from the pid, so parallel runs do not share addresses."""

    def __init__(self):
        self.b = 1 + (os.getpid() % 200)
        self.n = 0

    def addr(self):
        self.n += 1
        return "127.%d.0.%d" % (self.b, self.n)


class UdpPeer:
    def __init__(self, addr):
        self.addr = addr
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind((addr, GTPU_PORT))

    def send(self, data, dst):
        self.sock.sendto(data, (dst, GTPU_PORT))

    def recv(self, timeout=2.0):
        self.sock.settimeout(timeout)
        try:
            return self.sock.recv(65535)
        except socket.timeout:
            return None

    def none(self, timeout=0.4):
        return self.recv(timeout) is None

    def close(self):
        self.sock.close()


class Control:
    def __init__(self, path, timeout=10.0):
        self.path = path
        self.buf = b""
        deadline = time.time() + timeout
        while True:
            self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            try:
                self.sock.connect(path)
                return
            except (FileNotFoundError, ConnectionRefusedError):
                self.sock.close()
                if time.time() > deadline:
                    raise
                time.sleep(0.02)

    def send(self, text):
        self.sock.sendall(text.encode())

    def read_line(self, timeout=10.0):
        deadline = time.time() + timeout
        while b"\n" not in self.buf:
            left = deadline - time.time()
            if left <= 0:
                raise socket.timeout("no control reply")
            self.sock.settimeout(left)
            chunk = self.sock.recv(4096)
            if not chunk:
                raise EOFError("control connection closed")
            self.buf += chunk
        line, self.buf = self.buf.split(b"\n", 1)
        return line.decode()

    def line_or(self, timeout, default="<timeout>"):
        try:
            return self.read_line(timeout)
        except socket.timeout:
            return default

    def cmd(self, text, timeout=10.0):
        self.send(text + "\n")
        return self.read_line(timeout)

    def put(self, seid, rules):
        """One PUT on a throw-away connection.

        After an error the daemon leaves PUT state and answers every
        remaining line as an unknown command; a fresh connection keeps those
        replies out of the next request.
        """
        c = Control(self.path, timeout=5.0)
        try:
            c.send("PUT seid=%d\n" % seid + "\n".join(rules) + "\nEND\n")
            return c.read_line(timeout=30.0)
        finally:
            c.close()

    def stats(self):
        self.send("STATS\n")
        out = []
        while True:
            line = self.read_line()
            if line == "END":
                return out
            out.append(line)

    def counters(self):
        line = self.cmd("COUNTERS")
        must(line.startswith("OK "), "COUNTERS: " + line)
        return {k: int(v) for k, v in
                (f.split("=", 1) for f in line[3:].split())}

    def close(self):
        self.sock.close()


class Daemon:
    def __init__(self, name, gtpu_addrs, sock, tun=None, pool=None, mtu=None,
                 max_sessions=None, workdir=None):
        self.name = name
        self.sock = sock
        args = [BIN]
        for a in gtpu_addrs:
            args += ["--gtpu-addr", a]
        args += ["--sock", sock]
        if tun is not None:
            args += ["--tun", tun, "--ue-pool", pool]
        if mtu is not None:
            args += ["--mtu", str(mtu)]
        if max_sessions is not None:
            args += ["--max-sessions", str(max_sessions)]
        self.log_path = os.path.join(workdir or tempfile.gettempdir(),
                                     name + ".log")
        self.log = open(self.log_path, "w+")
        self.proc = subprocess.Popen(args, stdout=self.log,
                                    stderr=subprocess.STDOUT)
        deadline = time.time() + 10.0
        while not os.path.exists(sock):
            if self.proc.poll() is not None:
                raise RuntimeError("%s exited:\n%s" % (name, self.tail()))
            if time.time() > deadline:
                raise RuntimeError("%s did not create %s:\n%s"
                                   % (name, sock, self.tail()))
            time.sleep(0.02)

    def tail(self):
        try:
            self.log.flush()
            self.log.seek(0)
            return self.log.read()[-8000:]
        except OSError:
            return ""

    def stop(self):
        if self.proc.poll() is None:
            self.proc.terminate()
        try:
            rc = self.proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self.proc.kill()
            rc = self.proc.wait()
        check(rc == 0, "%s exited with %s:\n%s" % (self.name, rc, self.tail()))
        check(not os.path.exists(self.sock),
              "%s left its control socket behind" % self.name)
        self.log.close()


# ---------------------------------------------------------------- helpers

def ip(*args):
    subprocess.run(["ip"] + list(args), check=True,
                   stdout=subprocess.DEVNULL)


def expect(peer, teid=None, msg_type=None, timeout=2.0, what=""):
    data = peer.recv(timeout)
    if data is None:
        check(False, "no packet received (%s)" % what)
        return None
    msg = gtp_u_parse(data)
    if teid is not None:
        check(msg["teid"] == teid,
              "%s: TEID 0x%x != 0x%x" % (what, msg["teid"], teid))
    if msg_type is not None:
        check(msg["type"] == msg_type,
              "%s: type %d != %d" % (what, msg["type"], msg_type))
    return msg


def drain(peer):
    while peer.recv(0.05) is not None:
        pass


def try_recv(sock, timeout=2.0):
    sock.settimeout(timeout)
    try:
        return sock.recv(65535)
    except socket.timeout:
        return None


def delta(before, after, key):
    return after[key] - before[key]


# ---------------------------------------------------------------- GTP-U only

def sgw_rules(sgw, pgw, enb, far2=None):
    rules = [
        f"PDR id=1 prec=100 src=access far=1 teid={S1U} addr={sgw} "
        f"ue=10.45.0.2 urr=1 qer=1",
        f"PDR id=2 prec=100 src=core far=2 teid={SGW_DL} addr={sgw} "
        f"ue=10.45.0.2 urr=2",
        f"FAR id=1 action=forw teid={S5U} addr={pgw}",
        f"FAR id=2 action=forw teid={ENB_DL} addr={enb}",
        "URR id=1",
        "URR id=2",
        "QER id=1 gate=open",
    ]
    if far2 is not None:
        rules = [r for r in rules if not r.startswith("FAR id=2")]
        rules.insert(3, far2)
    return rules


def test_control_errors(ctl):
    check(ctl.cmd("BOGUS") == "ERR SYNTAX unknown command", "unknown command")
    check(ctl.cmd("PUT seid=x").startswith("ERR SYNTAX"), "bad seid")
    check(ctl.cmd("DEL seid=424242").startswith("ERR NOTFOUND"), "DEL missing")
    check(ctl.cmd("PING").startswith("OK version=1 sessions="), "PING")


def test_echo(enb, sgw):
    # TS 29.281 §4.4.2.2: the response goes to the source port of the request.
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as other:
        other.bind((enb.addr, 0))
        other.settimeout(2.0)
        other.sendto(gtp_u(ECHO_REQ, 0, seq=7), (sgw, GTPU_PORT))
        raw, src = other.recvfrom(2048)
    check(src == (sgw, GTPU_PORT), "echo response from port 2152")
    check(raw == bytes([0x32, ECHO_RSP, 0, 6, 0, 0, 0, 0, 0, 7, 0, 0, 14, 0]),
          "echo response octets: S flag, TEID 0, sequence, Recovery TV = 0")


def test_mandatory_extension(enb, sgw):
    # §5.2.1: type 0x85 has bit 8 set, so it must be understood.
    body = struct.pack("!HBB", 0, 0, 0x85) + bytes([1, 0, 0, 0]) + inner_packet("10.45.0.2", "8.8.8.8")
    enb.send(struct.pack("!BBHI", 0x34, GPDU, len(body), S1U) + body, sgw)
    msg = expect(enb, teid=0, msg_type=EXT_NOTIF, what="supported extension headers notification")
    if msg is not None:
        check(msg["payload"] == bytes([141, 0]), "empty Extension Header Type List")


def test_error_indication(enb, sgw, sgw_ctl):
    before = sgw_ctl.counters()
    enb.send(gtp_u(GPDU, 0, inner_packet("10.45.0.2", "8.8.8.8")), sgw)
    check(enb.none(), "no Error Indication for TEID 0 (§7.3.1)")
    enb.send(gtp_u(GPDU, 0xdeadbeef, inner_packet("10.45.0.2", "8.8.8.8")),
             sgw)
    msg = expect(enb, teid=0, msg_type=ERR_IND, what="error indication")
    if msg is not None:
        check(msg["seq"] is not None, "Error Indication has the S flag")
        check(msg["payload"] == b"\x10\xde\xad\xbe\xef\x85\x00\x04" + socket.inet_aton(sgw),
              "Error Indication: TEID Data I (TV) and GTP-U Peer Address (TLV)")
    after = sgw_ctl.counters()
    check(delta(before, after, "drop_unknown_teid") == 2,
          "drop_unknown_teid counted")


def test_relay(enb, sgw, pgw, sgw_ctl, pgw_ctl):
    drain(enb)
    pkt = inner_packet("10.45.0.2", "8.8.8.8", 4000, 5000, b"hello-relay")
    before = sgw_ctl.counters()
    enb.send(gtp_u(GPDU, 0x1111, pkt), sgw)
    msg = expect(enb, teid=0x3333, msg_type=GPDU, what="relay hop 2")
    if msg is not None:
        check(msg["payload"] == pkt, "relayed payload is unchanged")
    after = sgw_ctl.counters()
    check(delta(before, after, "rx_gtpu") == 1, "SGW rx_gtpu")
    check(delta(before, after, "tx_gtpu") == 1, "SGW tx_gtpu")

    ul = [l for l in sgw_ctl.stats() if l.startswith("URR seid=100 id=1 ")]
    check(len(ul) == 1 and "ul_bytes=%d " % len(pkt) in ul[0],
          "SGW URR 1 counts uplink inner bytes: %s" % ul)
    pg = [l for l in pgw_ctl.stats() if l.startswith("URR seid=200 id=1 ")]
    check(len(pg) == 1 and "ul_bytes=%d " % len(pkt) in pg[0],
          "PGW URR 1 counts uplink inner bytes: %s" % pg)


def test_error_indication_report(enb, sgw, watch):
    # TS 29.244 §5.10: a GTP-U Error Indication from the peer is reported to the CP as the
    # remote F-TEID it names (TS 29.281 §7.3.1: TEID Data I + GTP-U Peer Address).
    payload = bytes([16]) + struct.pack("!I", ENB_DL) + bytes([133, 0, 4]) + \
        socket.inet_aton(enb.addr)
    enb.send(gtp_u(ERR_IND, 0, payload, seq=0), sgw)
    line = watch.line_or(timeout=2.0)
    check(line == "EI seid=100 teid=%d addr=%s" % (ENB_DL, enb.addr),
          "Error Indication Report of the remote F-TEID: %r" % line)
    # An unknown remote F-TEID has no session to report.
    payload = bytes([16]) + struct.pack("!I", 0x1234) + bytes([133, 0, 4]) + \
        socket.inet_aton(enb.addr)
    enb.send(gtp_u(ERR_IND, 0, payload, seq=0), sgw)
    check(watch.line_or(timeout=0.3, default="") == "",
          "no report for an unknown remote F-TEID")


def test_spoof(enb, sgw, sgw_ctl):
    drain(enb)
    before = sgw_ctl.counters()
    enb.send(gtp_u(GPDU, 0x1111, inner_packet("10.45.0.99", "8.8.8.8")), sgw)
    check(enb.none(), "spoofed uplink is not relayed")
    after = sgw_ctl.counters()
    check(delta(before, after, "drop_spoof") == 1, "drop_spoof counted")


def test_atomic_put(sgw_ctl, enb, sgw_addr, pgw_addr):
    drain(enb)
    rules = [r for r in sgw_rules(sgw_addr, pgw_addr, enb.addr)
             if not r.startswith("PDR id=1")]
    rules.insert(0, f"PDR id=1 prec=100 src=access far=99 teid={S1U} "
                    f"addr={sgw_addr}")
    reply = sgw_ctl.put(100, rules)
    check(reply.startswith("ERR"), "PUT with an unknown FAR is rejected")
    enb.send(gtp_u(GPDU, S1U, inner_packet("10.45.0.2", "8.8.8.8")), sgw_addr)
    expect(enb, teid=SGI_DL, timeout=1.0, what="old session still works")


def test_buffer_ddn(enb, core, sgw, sgw_ctl, watch, sgw_addr, pgw_addr):
    rules = sgw_rules(sgw_addr, pgw_addr, enb.addr,
                      far2="FAR id=2 action=buff")
    check(sgw_ctl.put(100, rules) == "OK", "PUT with a buffering FAR")
    payloads = [b"buf-1", b"buf-2", b"buf-3"]
    for pl in payloads:
        core.send(gtp_u(GPDU, 0x4444,
                        inner_packet("8.8.8.8", "10.45.0.2", 5000, 4000, pl)),
                  sgw)
    ddn = watch.line_or(timeout=2.0)
    check(ddn == "DDN seid=100 pdr=2",
          "one DDN for the buffering period: %r" % ddn)
    check(enb.none(), "buffered packets are not sent yet")
    check(watch.line_or(timeout=0.3, default="") == "",
          "DDN is pushed once, not per packet")

    check(sgw_ctl.put(100, sgw_rules(sgw_addr, pgw_addr, enb.addr)) == "OK",
          "PUT that opens the FAR")
    for i, pl in enumerate(payloads):
        msg = expect(enb, teid=0x5555, what="buffered packet %d" % i)
        if msg is not None:
            check(msg["payload"].endswith(pl),
                  "buffered packets flush in order (%d)" % i)


def test_gate(enb, sgw, sgw_ctl, sgw_addr, pgw_addr):
    rules = [r if not r.startswith("QER") else "QER id=1 gate=closed"
             for r in sgw_rules(sgw_addr, pgw_addr, enb.addr)]
    check(sgw_ctl.put(100, rules) == "OK", "PUT with a closed gate")
    before = sgw_ctl.counters()
    enb.send(gtp_u(GPDU, 0x1111, inner_packet("10.45.0.2", "8.8.8.8")), sgw)
    check(enb.none(), "closed gate drops")
    after = sgw_ctl.counters()
    check(delta(before, after, "drop_gate") == 1, "drop_gate counted")


def test_end_marker(enb, peer, sgw, sgw_ctl, sgw_addr, pgw_addr):
    drain(enb)
    drain(peer)

    def target(teid, flag=""):
        return [(f"FAR id=2 action=forw teid={teid} addr={peer.addr}{flag}")
                if r.startswith("FAR id=2") else r
                for r in sgw_rules(sgw_addr, pgw_addr, enb.addr)]
    check(sgw_ctl.put(100, target(OLD_A)) == "OK", "PUT new FAR target")
    check(enb.none(), "no End Marker unless the CP asked (TS 29.244 §5.3.2)")
    check(sgw_ctl.put(100, target(OLD_B, " sndem=1")) == "OK", "PUT with SNDEM")
    msg = expect(peer, teid=OLD_A, msg_type=END_MARK, what="end marker on the old tunnel")
    if msg is not None:
        check(msg["payload"] == b"" and msg["seq"] is None,
              "End Marker: no IE, S flag 0 (TS 29.281 §5.1)")
    check(sgw_ctl.put(100, target(OLD_B, " sndem=1")) == "OK", "PUT, same target")
    check(peer.none(), "no End Marker when the target did not change")


def test_del_flush(enb, sgw, sgw_ctl):
    drain(enb)
    check(sgw_ctl.cmd("DEL seid=100") == "OK", "DEL")
    check(sgw_ctl.cmd("DEL seid=100").startswith("ERR NOTFOUND"), "DEL twice")
    before = sgw_ctl.counters()
    enb.send(gtp_u(GPDU, 0x1111, inner_packet("10.45.0.2", "8.8.8.8")), sgw)
    expect(enb, msg_type=ERR_IND, what="unknown TEID after DEL")
    after = sgw_ctl.counters()
    check(delta(before, after, "drop_unknown_teid") == 1, "unknown TEID")
    check(sgw_ctl.cmd("FLUSH") == "OK", "FLUSH")
    check(sgw_ctl.cmd("PING").endswith("sessions=0"), "FLUSH empties sessions")


def run_gtpu_tests(tmp):
    net = Net()
    sgw_addr, pgw_addr, enb_addr, core_addr, peer_addr = \
        net.addr(), net.addr(), net.addr(), net.addr(), net.addr()
    sgw_sock = os.path.join(tmp, "sgw.sock")
    pgw_sock = os.path.join(tmp, "pgw.sock")
    sgw = pgw = None
    enb = core = peer = None
    controls = []
    try:
        sgw = Daemon("sgw", [sgw_addr], sgw_sock, workdir=tmp,
                     max_sessions=16)
        pgw = Daemon("pgw", [pgw_addr], pgw_sock, workdir=tmp)
        enb = UdpPeer(enb_addr)
        core = UdpPeer(core_addr)
        peer = UdpPeer(peer_addr)

        sgw_ctl = Control(sgw_sock)
        pgw_ctl = Control(pgw_sock)
        watch = Control(sgw_sock)
        controls += [sgw_ctl, pgw_ctl, watch]

        test_control_errors(sgw_ctl)
        test_echo(enb, sgw_addr)
        test_mandatory_extension(enb, sgw_addr)
        test_error_indication(enb, sgw_addr, sgw_ctl)

        check(watch.cmd("WATCH") == "OK", "WATCH")
        check(sgw_ctl.put(100, sgw_rules(sgw_addr, pgw_addr, enb_addr)) == "OK",
              "PUT SGW session")
        check(pgw_ctl.put(200, [
            f"PDR id=1 prec=100 src=access far=1 teid={S5U} addr={pgw_addr} "
            f"ue=10.45.0.2 urr=1",
            f"FAR id=1 action=forw teid={SGI_DL} addr={enb_addr}",
            "URR id=1",
        ]) == "OK", "PUT PGW session")

        test_relay(enb, sgw_addr, pgw_addr, sgw_ctl, pgw_ctl)
        test_error_indication_report(enb, sgw_addr, watch)
        test_spoof(enb, sgw_addr, sgw_ctl)
        test_atomic_put(sgw_ctl, enb, sgw_addr, pgw_addr)
        test_buffer_ddn(enb, core, sgw_addr, sgw_ctl, watch, sgw_addr,
                        pgw_addr)
        test_gate(enb, sgw_addr, sgw_ctl, sgw_addr, pgw_addr)
        test_end_marker(enb, peer, sgw_addr, sgw_ctl, sgw_addr, pgw_addr)
        test_del_flush(enb, sgw_addr, sgw_ctl)
    finally:
        for c in controls:
            try:
                c.close()
            except OSError:
                pass
        for d in (sgw, pgw):
            if d is not None:
                d.stop()
        for p in (enb, core, peer):
            if p is not None:
                p.close()


# ---------------------------------------------------------------- SGi / TUN

def run_tun_tests(tmp):
    must(shutil.which("ip") is not None, "iproute2 is needed")
    ip("link", "set", "lo", "up")
    net = Net()
    sgw_addr, pgw_addr, enb_addr = net.addr(), net.addr(), net.addr()
    sgw_sock = os.path.join(tmp, "tun-sgw.sock")
    pgw_sock = os.path.join(tmp, "tun-pgw.sock")
    tun = "upd%d" % (os.getpid() % 10000)
    pool = "10.45.0.0/16"
    sgw = pgw = None
    enb = None
    controls = []
    rx = tx = None
    try:
        sgw = Daemon("tun-sgw", [sgw_addr], sgw_sock, workdir=tmp)
        pgw = Daemon("tun-pgw", [pgw_addr], pgw_sock, tun=tun, pool=pool,
                     mtu=1400, workdir=tmp)
        enb = UdpPeer(enb_addr)
        sgw_ctl = Control(sgw_sock)
        pgw_ctl = Control(pgw_sock)
        watch = Control(pgw_sock)
        controls += [sgw_ctl, pgw_ctl, watch]

        out = subprocess.run(["ip", "-4", "addr", "show", "dev", tun],
                             capture_output=True, text=True).stdout
        check("10.45.0.1/16" in out, "TUN got the pool gateway address")
        out = subprocess.run(["ip", "link", "show", "dev", tun],
                             capture_output=True, text=True).stdout
        check("mtu 1400" in out, "TUN got the configured MTU")
        # No IPv6 chatter on the SGi interface (RS/MLD would land in
        # drop_malformed and make the counters below non-deterministic).
        try:
            with open("/proc/sys/net/ipv6/conf/%s/disable_ipv6" % tun,
                      "w") as f:
                f.write("1\n")
        except OSError:
            pass

        ip("addr", "add", "8.8.8.8/32", "dev", "lo")
        rx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        rx.bind(("8.8.8.8", 9999))
        rx.settimeout(2.0)
        tx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        tx.bind(("10.45.0.1", 5000))
        tx.settimeout(2.0)

        check(sgw_ctl.put(100, [
            f"PDR id=1 prec=100 src=access far=1 teid={S1U} addr={sgw_addr} "
            f"ue=10.45.0.2 urr=1",
            f"PDR id=2 prec=100 src=core far=2 teid={SGW_DL} addr={sgw_addr} "
            f"ue=10.45.0.2 urr=2",
            f"FAR id=1 action=forw teid={S5U} addr={pgw_addr}",
            f"FAR id=2 action=forw teid={ENB_DL} addr={enb_addr}",
            "URR id=1",
            "URR id=2",
        ]) == "OK", "PUT SGW")
        check(pgw_ctl.put(200, [
            f"PDR id=1 prec=100 src=access far=1 teid={S5U} addr={pgw_addr} "
            f"ue=10.45.0.2 urr=1",
            "PDR id=2 prec=100 src=core far=2 ue=10.45.0.2 urr=2",
            "FAR id=1 action=forw",
            f"FAR id=2 action=forw teid={SGW_DL} addr={sgw_addr}",
            "URR id=1",
            "URR id=2",
        ]) == "OK", "PUT PGW")

        # UE -> SGW -> PGW -> TUN -> kernel socket
        payload = b"up-through-tun"
        pkt = inner_packet("10.45.0.2", "8.8.8.8", 4000, 9999, payload)
        enb.send(gtp_u(GPDU, S1U, pkt), sgw_addr)
        data = try_recv(rx)
        check(data is not None and data.endswith(payload),
              "uplink reached the SGi socket")

        # TUN -> PGW -> SGW -> eNB
        down = b"down-through-tun"
        tx.sendto(down, ("10.45.0.2", 5000))
        msg = expect(enb, teid=ENB_DL, what="downlink through TUN")
        if msg is not None:
            check(msg["payload"].endswith(down), "downlink payload")

        # SDF filter (TS 29.244 §8.2.5): among core PDRs of the same UE the lowest
        # precedence whose filter matches wins; a non-matching packet falls through.
        check(sgw_ctl.put(100, [
            f"PDR id=1 prec=100 src=access far=1 teid={S1U} addr={sgw_addr} "
            f"ue=10.45.0.2 urr=1",
            f"PDR id=2 prec=100 src=core far=2 teid={SGW_DL} addr={sgw_addr} "
            f"ue=10.45.0.2 urr=2",
            f"PDR id=3 prec=100 src=core far=3 teid={VOICE_SGW} addr={sgw_addr} "
            f"ue=10.45.0.2 urr=2",
            f"FAR id=1 action=forw teid={S5U} addr={pgw_addr}",
            f"FAR id=2 action=forw teid={ENB_DL} addr={enb_addr}",
            f"FAR id=3 action=forw teid={VOICE_ENB} addr={enb_addr}",
            "URR id=1",
            "URR id=2",
        ]) == "OK", "PUT SGW with a second DL tunnel")
        check(pgw_ctl.put(200, [
            f"PDR id=1 prec=100 src=access far=1 teid={S5U} addr={pgw_addr} "
            f"ue=10.45.0.2 urr=1",
            "PDR id=2 prec=10 src=core far=2 ue=10.45.0.2 flow=17,any,any,any,5000-5000",
            "PDR id=3 prec=100 src=core far=3 ue=10.45.0.2 urr=2",
            "FAR id=1 action=forw",
            f"FAR id=2 action=forw teid={VOICE_SGW} addr={sgw_addr}",
            f"FAR id=3 action=forw teid={SGW_DL} addr={sgw_addr}",
            "URR id=1",
            "URR id=2",
        ]) == "OK", "PUT PGW with an SDF-filtered PDR")
        tx.sendto(b"sdf-voice", ("10.45.0.2", 5000))
        msg = expect(enb, teid=VOICE_ENB, what="SDF-matching downlink")
        if msg is not None:
            check(msg["payload"].endswith(b"sdf-voice"),
                  "matching flow takes the filtered PDR's FAR")
        tx.sendto(b"sdf-web", ("10.45.0.2", 6000))
        msg = expect(enb, teid=ENB_DL, what="SDF non-matching downlink")
        if msg is not None:
            check(msg["payload"].endswith(b"sdf-web"),
                  "non-matching flow falls through to the catch-all PDR")

        # Buffering on the SGi side: DDN once, then ordered flush.
        check(watch.cmd("WATCH") == "OK", "WATCH")
        check(pgw_ctl.put(200, [
            f"PDR id=1 prec=100 src=access far=1 teid={S5U} addr={pgw_addr} "
            f"ue=10.45.0.2 urr=1",
            "PDR id=2 prec=100 src=core far=2 ue=10.45.0.2 urr=2",
            "FAR id=1 action=forw",
            "FAR id=2 action=buff",
            "URR id=1",
            "URR id=2",
        ]) == "OK", "PUT PGW buffering")
        for i in range(3):
            tx.sendto(b"tun-buf-%d" % i, ("10.45.0.2", 5000))
        ddn = watch.line_or(timeout=2.0)
        check(ddn == "DDN seid=200 pdr=2", "TUN DDN: %r" % ddn)
        check(enb.none(), "TUN buffered packets are held")
        check(pgw_ctl.put(200, [
            f"PDR id=1 prec=100 src=access far=1 teid={S5U} addr={pgw_addr} "
            f"ue=10.45.0.2 urr=1",
            "PDR id=2 prec=100 src=core far=2 ue=10.45.0.2 urr=2",
            "FAR id=1 action=forw",
            f"FAR id=2 action=forw teid={SGW_DL} addr={sgw_addr}",
            "URR id=1",
            "URR id=2",
        ]) == "OK", "PUT PGW flush")
        for i in range(3):
            msg = expect(enb, teid=ENB_DL, what="TUN buffered %d" % i)
            if msg is not None:
                check(msg["payload"].endswith(b"tun-buf-%d" % i),
                      "TUN buffered order %d" % i)

        # An oversized inner packet cannot be carried on the 1400-byte SGi.
        before = pgw_ctl.counters()
        big = inner_packet("10.45.0.2", "8.8.8.8", 4000, 9999, b"x" * 1400)
        enb.send(gtp_u(GPDU, S1U, big), sgw_addr)
        check(try_recv(rx) is None, "oversized SGi packet is dropped")
        after = pgw_ctl.counters()
        check(delta(before, after, "drop_malformed") == 1,
              "oversized SGi packet counted")
    finally:
        for c in controls:
            try:
                c.close()
            except OSError:
                pass
        for s in (rx, tx):
            if s is not None:
                s.close()
        for d in (sgw, pgw):
            if d is not None:
                d.stop()
        if enb is not None:
            enb.close()


# ---------------------------------------------------------------- main

def want_tun_ns():
    if shutil.which("unshare") is None:
        return False
    probe = subprocess.run(["unshare", "-Urn", "--", "true"],
                           stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL)
    return probe.returncode == 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--no-tun", action="store_true",
                    help="skip the SGi/TUN tests")
    ap.add_argument("--inner", action="store_true", help=argparse.SUPPRESS)
    args = ap.parse_args()

    if not os.path.exists(BIN):
        print("e2e: binary %s not found (run make)" % BIN)
        return 2
    with tempfile.TemporaryDirectory(prefix="epc-upd-e2e-") as tmp:
        if args.inner:
            run_tun_tests(tmp)
            return report()
        run_gtpu_tests(tmp)
        if not args.no_tun:
            if want_tun_ns():
                rc = subprocess.call(["unshare", "-Urn", "--", sys.executable,
                                      os.path.abspath(__file__), "--inner"])
                check(rc == 0, "TUN tests under unshare -Urn")
            else:
                skip("user+network namespaces are not available "
                     "(unshare -Urn)")
        return report()


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception:
        traceback.print_exc()
        sys.exit(1)
