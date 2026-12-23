#!/usr/bin/env python3
"""End-to-end tests for gm-ipsecd.

Drives the real daemon over a real unix socket and checks the resulting
`ip xfrm` state/policy in a user+network namespace (unshare -Urn), because
programming xfrm needs CAP_NET_ADMIN. Only the Python standard library is
used. The unix-socket protocol is this project's internal design (no 3GPP
wire claim); the SA parameters follow TS 33.203 clause 6/7 and Annex H/I.
"""
import argparse
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import traceback

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
BIN = os.environ.get("GM_IPSECD_BIN", os.path.join(ROOT, ".tmp", "gm-ipsecd"))

# Key material used by the scenarios. The daemon must never echo these.
CK = "00112233445566778899aabbccddeeff"           # AES-CBC 128-bit
IK = "000102030405060708090a0b0c0d0e0f10111213"   # HMAC-SHA-1-96 160-bit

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


def ip(*args):
    return subprocess.run(["ip"] + list(args), capture_output=True,
                          text=True).stdout


def xfrm_state():
    return ip("xfrm", "state")


def xfrm_state_stats():
    return ip("-s", "xfrm", "state")


def xfrm_policy():
    return ip("xfrm", "policy")


class Control:
    def __init__(self, path, timeout=10.0):
        self.path = path
        self.buf = b""
        self.sock = None
        deadline = time.time() + timeout
        while True:
            self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            try:
                self.sock.connect(path)
                break
            except (FileNotFoundError, ConnectionRefusedError):
                self.sock.close()
                if time.time() > deadline:
                    raise
                time.sleep(0.02)
        self.send("HELLO 1\n")
        line = self.read_line()
        must(line.startswith("OK version="), "handshake: " + line)

    def send(self, text):
        self.sock.sendall(text.encode())

    def read_line(self, timeout=10.0):
        deadline = time.time() + timeout
        while b"\n" not in self.buf:
            left = deadline - time.time()
            if left <= 0:
                raise socket.timeout("no reply")
            self.sock.settimeout(left)
            chunk = self.sock.recv(4096)
            if not chunk:
                raise EOFError("connection closed")
            self.buf += chunk
        line, self.buf = self.buf.split(b"\n", 1)
        return line.decode()

    def cmd(self, text, timeout=10.0):
        self.send(text + "\n")
        return self.read_line(timeout)

    def read_until_end(self, timeout=10.0):
        out = []
        while True:
            line = self.read_line(timeout)
            if line == "END":
                return out
            out.append(line)

    def close(self):
        if self.sock is not None:
            self.sock.close()


class Daemon:
    def __init__(self, sock, workdir, extra_args=None):
        self.sock = sock
        args = [BIN, "--sock", sock] + (extra_args or [])
        self.log_path = os.path.join(workdir, "gm-ipsecd.log")
        self.log = open(self.log_path, "w+")
        self.proc = subprocess.Popen(args, stdout=self.log,
                                     stderr=subprocess.STDOUT)
        deadline = time.time() + 10.0
        while not os.path.exists(sock):
            if self.proc.poll() is not None:
                raise RuntimeError("daemon exited:\n%s" % self.tail())
            if time.time() > deadline:
                raise RuntimeError("daemon did not create %s:\n%s"
                                   % (sock, self.tail()))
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
        check(rc == 0, "daemon exited with %s:\n%s" % (rc, self.tail()))
        check(not os.path.exists(self.sock), "daemon left its socket behind")
        self.log.close()


def pair_line(pid, src, dst, lport, rport, spi_in, spi_out,
              ealg="aes-cbc", ialg="hmac-sha-1-96", ck=CK, ik=IK):
    return ("ADD pair=%d src=%s dst=%s lport=%d rport=%d "
            "spi_in=%d spi_out=%d ealg=%s ialg=%s ck=%s ik=%s"
            % (pid, src, dst, lport, rport, spi_in, spi_out, ealg, ialg,
               ck, ik))


def run_netns(tmp):
    must(shutil.which("ip") is not None, "iproute2 is needed")
    ip("link", "set", "lo", "up")
    sock = os.path.join(tmp, "gm.sock")
    d = Daemon(sock, tmp)
    ctl = Control(sock)
    watch = Control(sock)
    try:
        # --- protocol basics --------------------------------------------
        check(ctl.cmd("PING").startswith("OK version=1 pairs=0"), "PING")
        check(ctl.cmd("BOGUS") == "ERR SYNTAX unknown command",
              "unknown command")
        ctl.send("CAPS\n")
        caps = "\n".join(ctl.read_until_end())
        check("CAP backend=xfrm built=1" in caps, "xfrm built")
        check("CAP backend=qat built=0" in caps, "qat not built")
        check("CAP ealg=aes-cbc ck_len=16" in caps, "aes-cbc cap")
        check("CAP mode=transport" in caps, "transport cap")

        # --- version mismatch (separate connection) ----------------------
        raw = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        raw.connect(sock)
        raw.sendall(b"HELLO 2\n")
        raw.settimeout(5.0)
        resp = raw.recv(4096).decode()
        check(resp.startswith("ERR VERSION want=1 got=2"), "version mismatch")
        raw.close()

        # --- ADD a valid pair -------------------------------------------
        a = pair_line(1, "10.0.0.1", "10.0.0.2", 5062, 5063, 0x1111, 0x2222)
        check(ctl.cmd(a) == "OK pair=1", "ADD pair 1")
        st = xfrm_state()
        check("spi 0x00001111" in st and "spi 0x00002222" in st,
              "two states installed")
        check(st.count("mode transport") >= 2, "transport mode")
        check("replay-window 32" in st, "anti-replay window (TS 33.203 6.3)")
        pol = xfrm_policy()
        check(pol.count("tmpl") == 4, "four policies (TCP+UDP per direction)")
        check("dir in" in pol and "dir out" in pol, "both directions")
        check("proto udp" in pol and "proto tcp" in pol, "UDP and TCP share the SA")
        sts = xfrm_state_stats()
        check("hard 4294967295(sec)" in sts, "SA duration 2^32-1 (TS 33.203 7.1)")

        # --- stats -------------------------------------------------------
        ctl.send("STATS\n")
        stats = "\n".join(ctl.read_until_end())
        check("STATS pair=1 spi_in=4369" in stats, "STATS reports the pair")
        check("out_pkts=0" in stats, "zero packets so far")

        # --- dump re-reads the kernel, no keys ---------------------------
        ctl.send("DUMP\n")
        dump = "\n".join(ctl.read_until_end())
        check(any(l.startswith("D state spi=4369") for l in dump.splitlines()),
              "dump shows the state")
        check("ealg=aes-cbc" in dump and "ialg=hmac-sha-1-96" in dump,
              "dump shows algorithms")
        check(CK not in dump and IK not in dump, "dump has no keys")

        # --- key hygiene across every channel ----------------------------
        secret = CK + " " + IK
        check(CK not in d.tail() and IK not in d.tail(), "log has no keys")
        check(CK not in stats and IK not in stats, "stats has no keys")

        # --- atomic rollback on SPI conflict (real xfrm state) -----------
        b = pair_line(2, "10.0.0.1", "10.0.0.2", 5064, 5065, 0x7777, 0x2222)
        check(ctl.cmd(b).startswith("ERR CONFLICT"), "SPI collision conflicts")
        st = xfrm_state()
        check("spi 0x00007777" not in st, "failed 2nd SA rolled back (no 0x7777)")
        check("spi 0x00001111" in st and "spi 0x00002222" in st,
              "existing pair untouched")

        # --- validation atomicity (nothing reaches the kernel) -----------
        bad = pair_line(3, "10.0.0.1", "10.0.0.2", 5066, 5067, 0x3333, 0)
        check(ctl.cmd(bad).startswith("ERR SYNTAX"), "bad spi_out rejected")
        check("spi 0x00003333" not in xfrm_state(), "nothing installed")

        # --- update (replace) --------------------------------------------
        upd = pair_line(1, "10.0.0.1", "10.0.0.2", 5062, 5063, 0x4444, 0x5555)
        check(ctl.cmd(upd.replace("ADD ", "UPD ", 1)) == "OK pair=1", "UPD pair 1")
        st = xfrm_state()
        check("spi 0x00004444" in st and "spi 0x00005555" in st, "UPD installed")
        check("spi 0x00001111" not in st and "spi 0x00002222" not in st,
              "UPD removed the old SPIs")

        # --- batch (many UEs, atomic) ------------------------------------
        check(watch.cmd("WATCH") == "OK", "WATCH")
        lines = ["BATCH"]
        lines.append("PAIR " + pair_line(10, "10.0.0.1", "10.0.0.10", 6000, 6001,
                                         0x1010, 0x1111)[4:])
        lines.append("PAIR " + pair_line(11, "10.0.0.1", "10.0.0.11", 6002, 6003,
                                         0x1212, 0x1313)[4:])
        lines.append("END")
        ctl.send("\n".join(lines) + "\n")
        check(ctl.read_line() == "OK added=2", "batch of two")
        st = xfrm_state()
        check("spi 0x00001010" in st and "spi 0x00001313" in st, "batch installed")

        # --- del / flush --------------------------------------------------
        check(ctl.cmd("DEL pair=1") == "OK", "DEL pair 1")
        check("spi 0x00004444" not in xfrm_state(), "DEL removed the state")
        check(ctl.cmd("DEL pair=1").startswith("ERR NOTFOUND"), "DEL twice")
        check(ctl.cmd("FLUSH") == "OK", "FLUSH")
        check(xfrm_state().strip() == "", "FLUSH emptied states")
        check(ctl.cmd("PING").endswith("pairs=0"), "FLUSH emptied pairs")
    finally:
        ctl.close()
        watch.close()
        d.stop()


def run_refusal(tmp):
    """Selecting a backend that is not built is refused at start."""
    for name in ("qat", "dpdk", "xfrm-offload"):
        sock = os.path.join(tmp, "refuse-%s.sock" % name)
        r = subprocess.run([BIN, "--backend", name, "--sock", sock],
                           capture_output=True, text=True)
        check(r.returncode == 2, "--backend %s refused (rc=%d)"
              % (name, r.returncode))
        check("not built" in r.stderr and "refusing to start" in r.stderr,
              "--backend %s refusal message" % name)
        check(not os.path.exists(sock), "%s did not start" % name)
    r = subprocess.run([BIN, "--backend", "bogus", "--sock", "/nonexistent/x"],
                       capture_output=True, text=True)
    check(r.returncode == 2 and "unknown backend" in r.stderr, "unknown backend")


def want_netns():
    if shutil.which("unshare") is None:
        return False
    probe = subprocess.run(["unshare", "-Urn", "--", "true"],
                           stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL)
    return probe.returncode == 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--inner", action="store_true", help=argparse.SUPPRESS)
    args = ap.parse_args()

    if not os.path.exists(BIN):
        print("e2e: binary %s not found (run make)" % BIN)
        return 2
    with tempfile.TemporaryDirectory(prefix="gm-ipsecd-e2e-") as tmp:
        if args.inner:
            run_netns(tmp)
            return report()
        run_refusal(tmp)
        if want_netns():
            rc = subprocess.call(["unshare", "-Urn", "--", sys.executable,
                                  os.path.abspath(__file__), "--inner"])
            check(rc == 0, "netns tests under unshare -Urn")
        else:
            skip("user+network namespaces not available (unshare -Urn)")
        return report()


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception:
        traceback.print_exc()
        sys.exit(1)
