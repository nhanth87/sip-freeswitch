#!/usr/bin/env python3
"""W16 verdict logic for the P1 load, soak and kill runs.

    python3 tools/p1_stats.py [calls] PCAP [PCAP ...] --sipp STATS.csv \
        --topology deploy/p1/topology.json [--expected N] [--min-success 99.5] \
        [--since EPOCH] [--dropped N] [--json OUT.json]

    python3 tools/p1_stats.py soak SAMPLE_DIR [--json OUT.json]
    python3 tools/p1_stats.py kill OBS_DIR [--nodes node,node,...] [--json OUT.json]
    python3 tools/p1_stats.py latency PCAP [PCAP ...] [--sipp-log LOG] [--json OUT.json]
    python3 tools/p1_stats.py aot RUN.json RUN.json [--baseline PREV.json] [--json OUT.json]

calls/soak/kill exit 0 only when every target that was asked for is met; an
unmeasured target is NOT TESTED, never PASS. latency always prints a report; aot
exits 0 only when a comparison was produced (a run that reached no call is
inconclusive). Success is counted twice: once from the SIP of the pcap, once from
the cumulative counters of SIPp's -stf file; the two must agree.
Standard library only (docs/agents/p1-load.md).
"""
import argparse
import collections
import json
import os
import re
import subprocess
import sys

FIELDS = {
    "num": "frame.number", "time": "frame.time_epoch",
    "src": "ip.src", "dst": "ip.dst", "sport": "udp.srcport", "dport": "udp.dstport",
    "sip": "sip.Method", "status": "sip.Status-Code", "cseq": "sip.CSeq.seq",
    "cseqm": "sip.CSeq.method", "callid": "sip.Call-ID", "branch": "sip.Via.branch",
    "ruri": "sip.r-uri", "rtpseq": "rtp.seq", "ssrc": "rtp.ssrc", "icmp": "icmp.type",
}
PASS, FAIL, NOT_TESTED = "PASS", "FAIL", "NOT TESTED"

# Core nodes of docker-compose.p1.yml. Databases are NOT in this list: killing
# PostgreSQL destroys its on-disk state, which is outside the P1 HA claim.
KILL_NODES = ("epc-hss", "epc-pcrf", "epc-sgwc", "epc-pgwc", "sgwu", "pgwu",
              "pcscf", "icscf", "scscf", "freeswitch")

# (fraction of baseline, absolute floor) -> tolerated growth after the load.
TOLERANCE = {
    "heap_bytes": (0.25, 4 * 1024 * 1024),
    "threads": (0.10, 8),
    "dialogs": (0.10, 3),
    "sbb_entities": (0.10, 3),
    "activities": (0.10, 3),
    "pfcp_sessions": (0.05, 2),
    "db_rows": (0.05, 2),
    "fs_channels": (0.05, 2),
}
# Every kind of leak the soak target talks about must have been measured.
CATEGORIES = {
    "heap": lambda m: m == "heap_bytes",
    "threads": lambda m: m == "threads",
    "sbb/activities": lambda m: m in ("dialogs", "sbb_entities", "activities"),
    "pfcp sessions": lambda m: m == "pfcp_sessions",
    "session rows": lambda m: m.startswith("db_rows"),
    "FreeSWITCH channels": lambda m: m == "fs_channels",
}

# Gauges whose growth across the load is itself a leak signal: a count that keeps
# climbing while calls run and only drops after the last one is not proven
# bounded by the after sample alone.
GROWTH_METRICS = ("sbb_entities", "sbb_tracked", "sbb_convergence")

# Sampled and reported, but not a leak: the idle slot count of the entity pool
# legitimately stays high after a load (the pool keeps the slots it borrowed).
INFO_METRICS = ("sbb_idle_slots",)


def number(v):
    """First integer of a tshark value ('0xff', '255', '1.0'), else None."""
    v = str(v).strip()
    try:
        return int(v, 16) if v.lower().startswith("0x") else int(float(v))
    except ValueError:
        return None


class Frame:
    """One captured frame; each field is the list of all its occurrences."""

    def __init__(self, **kw):
        for k in FIELDS:
            v = kw.get(k, [])
            setattr(self, k, v if isinstance(v, list) else [v])

    def ints(self, k):
        return [n for n in (number(x) for x in getattr(self, k)) if n is not None]

    def first(self, k):
        v = getattr(self, k)
        return v[0] if v else None

    @property
    def epoch(self):
        try:
            return float(self.first("time"))
        except (TypeError, ValueError):
            return None

    @property
    def inner(self):
        """Inner (user) addresses: inside GTP-U the outer header comes first."""
        if self.src and self.dst:
            return str(self.src[-1]), str(self.dst[-1])
        return None, None


def read_pcap(paths):
    """Read each pcap separately (tshark takes one -r), concatenate the frames."""
    out = []
    for path in paths:
        cmd = ["tshark", "-n", "-r", path, "--enable-heuristic", "rtp_udp",
               "-T", "fields", "-E", "separator=\x01", "-E", "occurrence=a",
               "-E", "aggregator=\x02"]
        for f in FIELDS.values():
            cmd += ["-e", f]
        p = subprocess.run(cmd, capture_output=True, text=True, errors="replace")
        if p.returncode != 0 and not p.stdout:
            raise SystemExit("tshark failed on %s: %s" % (path, p.stderr.strip()))
        for line in p.stdout.splitlines():
            cols = line.split("\x01")
            if len(cols) == len(FIELDS):
                out.append(Frame(**{k: (c.split("\x02") if c else [])
                                    for k, c in zip(FIELDS, cols)}))
    return out


def percentile(values, pct):
    """Nearest-rank percentile (p50/p95/p99) of a list of numbers."""
    if not values:
        return None
    v = sorted(values)
    return v[max(0, -(-len(v) * pct // 100) - 1)]


def analyze_calls(frames, since=None):
    """Count SIP dialogs, response codes, retransmissions and setup delay.

    RFC 3261 §13.2.2.1: 1xx are provisional; §13.2.2.3: one non-2xx final
    response ends the INVITE; §13.2.2.4: each 2xx is a distinct dialog. This
    lab has no forking proxy, so one 200 per Call-ID is the success criterion.
    """
    # An ICMP error quotes the SIP message it rejected: tshark dissects the quote,
    # but that message was not sent by this hop (same exclusion as p1_assert.py).
    frames = [f for f in frames if not f.ints("icmp")]
    dialogs = collections.defaultdict(list)
    for f in frames:
        for cid in set(f.callid):
            dialogs[cid].append(f)
    codes, setup, first200, after200, afterbye = collections.Counter(), [], None, 0, 0
    invites = 0
    answered = []  # (initial INVITE start, its CSeq, its Via branches, rows) if ended 200
    for rows in dialogs.values():
        inv = [(f.epoch, f.ints("cseq")) for f in rows
               if "INVITE" in f.sip and f.epoch is not None]
        if not inv:
            continue
        invites += 1
        t0 = min(t for t, _ in inv)
        # The lowest CSeq number is the call's initial INVITE; a re-INVITE on the
        # same dialog increments it (RFC 3261 §12.2.1.1).
        cseq0 = min((c[0] for _, c in inv if c), default=None)
        finals = [number(f.first("status")) for f in rows
                  if f.first("status") and number(f.first("status")) is not None
                  and number(f.first("status")) >= 200 and "INVITE" in f.cseqm]
        code = finals[-1] if finals else "NO_RESPONSE"
        codes[str(code)] += 1
        if code == 200 and cseq0 is not None:
            # Branches of the initial INVITE transaction(s): a response belongs
            # to it only with one of these (RFC 3261 §17.1.3).
            branches = {b for f in rows
                        if "INVITE" in f.sip and f.ints("cseq")[:1] == [cseq0]
                        for b in f.branch}
            answered.append((t0, cseq0, branches, rows))
        marks = [f.epoch - t0 for f in rows
                 if f.epoch is not None and f.epoch >= t0
                 and number(f.first("status")) in (180, 200) and "INVITE" in f.cseqm]
        if marks:
            setup.append(min(marks) * 1000.0)
    # first200 is the first 200 answering an initial INVITE that started after
    # `since`, and only for a call that ended 200 (RFC 3261 §13.2.2.4: a 2xx is
    # the call's answer; §13.2.2.3: a non-2xx final ends it). A re-INVITE 200 or
    # a 200 of a dialog that later failed is not a new call's answer and must
    # not set the recovery time. A 200 also has to match the INVITE's Via branch
    # (§17.1.3): a retransmitted 200 of an older dialog that reused the Call-ID
    # carries that dialog's branch, not this call's.
    for t0, cseq0, branches, rows in answered:
        if since is not None and t0 < since:
            continue
        for f in rows:
            if "200" not in f.status or "INVITE" not in f.cseqm or f.epoch is None:
                continue
            if f.ints("cseq")[:1] != [cseq0]:
                continue
            if branches and not branches & set(f.branch):
                continue
            if first200 is None or f.epoch < first200:
                first200 = f.epoch
    keys = collections.Counter()
    for f in frames:
        if f.sip or f.status:
            keys[(tuple(f.callid), tuple(f.cseq), tuple(f.cseqm), tuple(f.sip),
                  tuple(f.status), tuple(f.branch))] += 1
    retrans = sum(n - 1 for n in keys.values() if n > 1)
    for f in frames:
        if "200" not in f.status or "INVITE" not in f.cseqm:
            continue
        t = f.epoch
        if t is None:
            continue
        if since is not None and t >= since:
            after200 += 1
    # A BYE 200 is a different frame from an INVITE 200; count it independently.
    if since is not None:
        afterbye = sum(1 for f in frames if "200" in f.status and "BYE" in f.cseqm
                       and f.epoch is not None and f.epoch >= since)
    return {
        "attempts": invites, "codes": dict(codes), "retransmissions": retrans,
        "setup_ms": {"n": len(setup), "p50": percentile(setup, 50),
                     "p95": percentile(setup, 95), "p99": percentile(setup, 99),
                     "max": max(setup) if setup else None},
        "first_invite_200_epoch": first200,
        "invite_200_after_since": after200 if since is not None else None,
        "bye_200_after_since": afterbye if since is not None else None,
        "successes": codes.get("200", 0),
    }


def analyze_rtp(frames, topo):
    """Per-direction RTP sequence-number gaps, counted on the wire.

    RTP/AVP sequence numbers are RFC 3550; that RFC is not vendored in
    .agent/specs, so no clause is quoted (noted in docs/agents/p1-load.md).
    The GTP-U bearer that carries them is TS 29.281 (G-PDU), not RTP.
    """
    fs = topo["roles"]["fs"]
    streams = collections.defaultdict(list)
    for f in frames:
        if not f.rtpseq:
            continue
        src, dst = f.inner
        if fs and src == fs:
            direction = "fs_to_ue"
        elif fs and dst == fs:
            direction = "ue_to_fs"
        else:
            direction = "unknown"
        streams[(direction, src, dst, f.first("ssrc") or "")].append(
            (f.epoch if f.epoch is not None else 0.0, f.ints("rtpseq")[0]))
    out = {}
    for (direction, _, _, _), samples in streams.items():
        seen = set(seq for _, seq in samples)
        # Walk in capture order so a 65535 -> 0 rollover is not a gap.
        ordered = [seq for _, seq in sorted(samples)]
        lost = sum(d - 1 for a, b in zip(ordered, ordered[1:])
                   for d in [((b - a) & 0xffff)] if 0 < d < 0x8000)
        d = out.setdefault(direction, {"seen": 0, "lost": 0})
        d["seen"] += len(seen)
        d["lost"] += lost
    for d in out.values():
        d["loss_pct"] = round(100.0 * d["lost"] / (d["seen"] + d["lost"]), 4) \
            if d["seen"] + d["lost"] else None
    return out


def parse_sipp_stats(text, delimiter=";"):
    """Read the last cumulative row of a SIPp -stf CSV (sipp -h stat)."""
    lines = [l for l in text.splitlines() if l.strip()]
    header = next((l for l in lines if l.lstrip().strip('"').startswith("StartTime")), None)
    if header is None or len(lines) < 2:
        return {}
    names = [n.strip().strip('"') for n in header.split(delimiter)]
    values = [v.strip().strip('"') for v in lines[-1].split(delimiter)]
    row = dict(zip(names, values))

    def counter(name):
        v = row.get(name + "(C)", row.get(name))
        try:
            return int(float(v))
        except (TypeError, ValueError):
            return 0

    return {
        "attempts": counter("OutgoingCall") or counter("TotalCallCreated"),
        "successes": counter("SuccessfulCall"),
        "failures": counter("FailedCall"),
        "retransmissions": counter("Retransmissions"),
    }


def calls_report(frames, sipp, topo, expected=None, min_success=99.5,
                 dropped=None, since=None):
    """The two counting sources and one verdict; never 'SIPp says ok' alone."""
    pcap = analyze_calls(frames, since)
    pcap["rtp"] = analyze_rtp(frames, topo)
    reasons = []
    if dropped is None or dropped < 0:
        reasons.append("dropped packets not measured (capture log unreadable)")
    elif dropped > 0:
        reasons.append("%d packets dropped by kernel" % dropped)
    if pcap["attempts"] == 0:
        reasons.append("no INVITE dialog in the capture")
    if pcap["attempts"] != sipp.get("attempts"):
        reasons.append("attempts disagree: pcap=%d sipp=%s" %
                       (pcap["attempts"], sipp.get("attempts")))
    if pcap["successes"] != sipp.get("successes"):
        reasons.append("successes disagree: pcap=%d sipp=%s" %
                       (pcap["successes"], sipp.get("successes")))
    if expected is not None and pcap["attempts"] != expected:
        reasons.append("attempts=%d, expected %d" % (pcap["attempts"], expected))
    if pcap["attempts"]:
        pct = 100.0 * pcap["successes"] / pcap["attempts"]
        if pct < min_success:
            reasons.append("success %.2f%% < %.2f%%" % (pct, min_success))
    return {
        "verdict": FAIL if reasons else PASS,
        "reasons": reasons,
        "pcap": pcap,
        "sipp": sipp,
        "dropped": dropped,
        "expected": expected,
        "min_success": min_success,
        "success_pct": round(100.0 * pcap["successes"] / pcap["attempts"], 3)
        if pcap["attempts"] else None,
    }


def render_calls(r):
    p, s = r["pcap"], r["sipp"]
    out = [
        "attempts           pcap=%d sipp=%s" % (p["attempts"], s.get("attempts")),
        "successes          pcap=%d sipp=%s (%s%%, min %.2f%%)" %
        (p["successes"], s.get("successes"), r["success_pct"], r["min_success"]),
        "failures           sipp=%s" % s.get("failures"),
        "codes (final)      " + " ".join("%s=%d" % kv for kv in sorted(p["codes"].items())),
        "retransmissions    pcap=%d sipp=%s" % (p["retransmissions"], s.get("retransmissions")),
        "setup delay ms     p50=%s p95=%s p99=%s max=%s (n=%d)" %
        (p["setup_ms"]["p50"], p["setup_ms"]["p95"], p["setup_ms"]["p99"],
         p["setup_ms"]["max"], p["setup_ms"]["n"]),
    ]
    for direction in ("ue_to_fs", "fs_to_ue", "unknown"):
        if direction in p["rtp"]:
            d = p["rtp"][direction]
            out.append("RTP loss %-11s seen=%d lost=%d (%s%%)" %
                       (direction, d["seen"], d["lost"], d["loss_pct"]))
    out.append("dropped packets    %s" % r["dropped"])
    if p["invite_200_after_since"] is not None:
        out.append("after --since      INVITE 200=%d BYE 200=%d first200=%s" %
                   (p["invite_200_after_since"], p["bye_200_after_since"],
                    p["first_invite_200_epoch"]))
    out.append("VERDICT            " + r["verdict"] +
               ("  " + "; ".join(r["reasons"]) if r["reasons"] else ""))
    return "\n".join(out)


def latency_report(frames):
    """Transaction latency of one capture, without SIPp counters (for the AOT comparison)."""
    c = analyze_calls(frames)
    return {"attempts": c["attempts"], "successes": c["successes"],
            "retransmissions": c["retransmissions"], "setup_ms": c["setup_ms"],
            "call_reached": c["successes"] > 0}


LAT_KEYS = ("p50", "p95", "p99", "max")


def aot_state(run):
    """Cache state of one run from its per-node modes: record, use, mixed, partial or unknown.

    A comparison only measures the AOT effect when run 1 started with no cache
    (record) and run 2 started from the cache run 1 left (use). Modes are the
    strings 'node=record' / 'node=use' / 'node=unknown' (p1-aot-compare.sh).
    """
    entries = [str(m).split("=", 1)[-1].strip() for m in (run.get("aot_modes") or [])]
    known = [e for e in entries if e in ("record", "use")]
    if not known:
        return "unknown"
    if len(known) != len(entries):
        return "partial"
    if all(e == "use" for e in known):
        return "use"
    if all(e == "record" for e in known):
        return "record"
    return "mixed"


def aot_report(runs, baseline=None):
    """Compare two AOT runs (and the previous run on disk): improved or not, with raw numbers.

    Only a run that reached a call is compared. 'improved' means the INVITE setup
    p95 is lower than in the previous run; equal or higher is 'not improved'. The
    threshold is deliberately none: the raw delta decides, no minimum gain is
    invented. A pair that is not cold->warm (run 1 recording, run 2 using what run
    1 left) is inconclusive, however the numbers look: two warm runs say nothing
    about AOT, and so does a pair whose cache state could not be read (unknown,
    partial or mixed modes).
    """
    if len(runs) < 2:
        return {"verdict": NOT_TESTED, "reasons": ["two runs are needed"],
                "runs": list(runs), "rows": [], "baseline": None, "states": {}}
    a, b = runs[-2], runs[-1]
    states = {"first": aot_state(a), "second": aot_state(b)}
    reasons = []
    for r in (a, b):
        if not r.get("successes"):
            reasons.append("%s: no call reached" % r.get("label", "run"))
    if states["first"] == "use" and states["second"] == "use":
        reasons.append("both runs started from an existing cache: no cold run "
                       "(remove elisa-p1-aot for a cold/warm comparison)")
    elif states["first"] == "record" and states["second"] == "record":
        reasons.append("run 2 did not reuse run 1's cache (rejected, or the cache key changed)")
    elif states["first"] == "use" and states["second"] == "record":
        reasons.append("the cache was gone at run 2 (removed, or a new image key)")
    elif not (states["first"] == "record" and states["second"] == "use"):
        reasons.append("not a cold->warm pair: run 1 %s, run 2 %s"
                       % (states["first"], states["second"]))
    rows = []
    for k in LAT_KEYS:
        va = (a.get("setup_ms") or {}).get(k)
        vb = (b.get("setup_ms") or {}).get(k)
        if isinstance(va, (int, float)) and isinstance(vb, (int, float)):
            rows.append({"metric": "setup_ms." + k, "first": va, "second": vb,
                         "delta": vb - va,
                         "delta_pct": round(100.0 * (vb - va) / va, 1) if va else None,
                         "verdict": "improved" if vb < va else ("worse" if vb > va else "equal")})
        else:
            rows.append({"metric": "setup_ms." + k, "first": va, "second": vb,
                         "delta": None, "delta_pct": None, "verdict": NOT_TESTED})
    for k in ("retransmissions", "sipp_response_ms"):
        va, vb = a.get(k), b.get(k)
        if isinstance(va, (int, float)) and isinstance(vb, (int, float)):
            rows.append({"metric": k, "first": va, "second": vb, "delta": vb - va,
                         "delta_pct": round(100.0 * (vb - va) / va, 1) if va else None,
                         "verdict": "improved" if vb < va else ("worse" if vb > va else "equal")})
        else:
            rows.append({"metric": k, "first": va, "second": vb,
                         "delta": None, "delta_pct": None, "verdict": NOT_TESTED})
    p95 = next((r for r in rows if r["metric"] == "setup_ms.p95"), None)
    if reasons:
        verdict = "inconclusive"
    elif p95 is None or p95["delta"] is None:
        verdict, reasons = "inconclusive", ["no setup p95 in both runs"]
    else:
        verdict = "improved" if p95["delta"] < 0 else "not improved"
    base = None
    if baseline:
        base = {"label": baseline.get("label", "previous"),
                "p95": (baseline.get("setup_ms") or {}).get("p95")}
        if base["p95"] is not None and p95 and p95["second"] is not None:
            base["delta_p95"] = p95["second"] - base["p95"]
    return {"verdict": verdict, "reasons": reasons,
            "verdict_changed": a.get("verdict") != b.get("verdict"),
            "runs": [a, b], "rows": rows, "baseline": base, "states": states}


def render_aot(r):
    out = ["%-18s %-8s %5s %5s %8s %8s %8s %8s" %
           ("run", "verdict", "att", "ok", "p50", "p95", "p99", "max")]
    for x in r["runs"]:
        s = x.get("setup_ms") or {}
        out.append("%-18s %-8s %5s %5s %8s %8s %8s %8s" %
                   (x.get("label", "run"), x.get("verdict", "-"), x.get("attempts", "-"),
                    x.get("successes", "-"), s.get("p50"), s.get("p95"), s.get("p99"), s.get("max")))
    states = r.get("states") or {}
    if states:
        out.append("cache state        run 1 %s, run 2 %s (a comparison needs record -> use)"
                   % (states.get("first", "unknown"), states.get("second", "unknown")))
    if r.get("baseline"):
        out.append("previous on disk  %s  p95=%s%s" %
                   (r["baseline"]["label"], r["baseline"]["p95"],
                    "" if r["baseline"].get("delta_p95") is None
                    else " (this run %+.1f ms)" % r["baseline"]["delta_p95"]))
    for row in r["rows"]:
        unit = "ms" if row["metric"].startswith("setup_ms") else ""
        out.append("%-18s %8s -> %-8s %+8s %-2s %-9s %s" %
                   (row["metric"], row["first"], row["second"],
                    row["delta"] if row["delta"] is not None else "-", unit,
                    row["verdict"],
                    "" if row["delta_pct"] is None else "%+.1f%%" % row["delta_pct"]))
    if r.get("verdict_changed"):
        out.append("note               the per-hop verdict changed between the two runs")
    out.append("VERDICT            " + r["verdict"] +
               ("  " + "; ".join(r["reasons"]) if r.get("reasons") else ""))
    return "\n".join(out)


def tolerance(metric, baseline):
    frac, floor = TOLERANCE.get(metric, (0.10, 2))
    if metric.startswith("db_rows") and metric not in TOLERANCE:
        frac, floor = 0.05, 2
    return max(frac * baseline, floor)


def unbounded_growth(series, metric, baseline):
    """(first, last) of the second half when a gauge is still climbing at the end.

    A leak that is still growing when the load stops and only falls back after
    the last call would pass an after-only comparison. The shape tells a leak
    from a ramp-up or from steady state: look at the second half of the during
    samples, require it to end at the series maximum (the climb did not stop
    earlier) and to have risen from its own minimum by more than the tolerance
    (steady-state jitter stays inside it, a linear leak does not). Fewer than
    four samples cannot show a trend and return None; the after rule still
    decides NOT TESTED there.
    """
    if len(series) < 4:
        return None
    tol = tolerance(metric, baseline)
    tail = series[len(series) // 2:]
    if series[-1] < max(series) - tol:
        return None
    if tail[-1] - min(tail) <= tol:
        return None
    return tail[0], tail[-1]


def soak_report(sample_dir):
    """Compare before / during / after samples; only 'after' decides a leak."""
    samples = []
    for name in sorted(os.listdir(sample_dir)):
        if not name.endswith(".json"):
            continue
        with open(os.path.join(sample_dir, name), encoding="utf-8") as fh:
            samples.append(json.load(fh))
    before = [s for s in samples if s.get("phase") == "before"]
    during = [s for s in samples if s.get("phase") == "during"]
    after = [s for s in samples if s.get("phase") == "after"]
    if not before or not after:
        return {"verdict": NOT_TESTED, "reasons": ["no before/after samples"], "rows": []}

    def values(group):
        out = collections.defaultdict(list)
        for s in group:
            for m in s.get("metrics", []):
                if isinstance(m.get("value"), (int, float)):
                    out[(m["node"], m["metric"])].append(float(m["value"]))
        return out

    b, d, a = values(before), values(during), values(after)
    pairs = sorted(b)
    found = set()
    rows = []
    for key in pairs:
        node, metric = key
        base = sum(b[key]) / len(b[key])
        for label, test in CATEGORIES.items():
            if test(metric):
                found.add(label)
        if metric in INFO_METRICS:
            # Reported for the operator, never a leak: see INFO_METRICS.
            rows.append((node, metric, base, max(d.get(key), default=base),
                         max(a.get(key), default=base), "INFO", "reported only"))
            continue
        if key not in a:
            rows.append((node, metric, base, None, None, NOT_TESTED, "no after sample"))
            continue
        last = sum(a[key][-2:]) / len(a[key][-2:])
        tol = tolerance(metric, base)
        verdict = PASS if last <= base + tol else FAIL
        rows.append((node, metric, base, max(d.get(key), default=base), last,
                     verdict, "allowed +%.0f" % tol))
    growth = []
    for key in pairs:
        node, metric = key
        if metric not in GROWTH_METRICS:
            continue
        base = sum(b[key]) / len(b[key])
        climbed = unbounded_growth(d.get(key, []), metric, base)
        if climbed is not None:
            growth.append((node, metric, climbed))
    for i, row in enumerate(rows):
        for node, metric, (first, last) in growth:
            if row[0] == node and row[1] == metric:
                rows[i] = (row[0], row[1], row[2], row[3], row[4], FAIL,
                           "grew without bound %.0f -> %.0f during the load" % (first, last))
    reasons = []
    for label in CATEGORIES:
        if label not in found:
            reasons.append("%s not measured" % label)
    if any(r[5] == FAIL and not r[6].startswith("grew without bound") for r in rows):
        reasons.append("values did not return to baseline")
    for node, metric, (first, last) in growth:
        reasons.append("%s %s grew without bound during the load (%.0f -> %.0f)"
                       % (node, metric, first, last))
    verdict = FAIL if any(r[5] == FAIL for r in rows) else (
        NOT_TESTED if reasons else PASS)
    return {"verdict": verdict, "reasons": reasons,
            "rows": [{"node": r[0], "metric": r[1], "baseline": r[2],
                      "during_max": r[3], "after": r[4], "verdict": r[5],
                      "note": r[6]} for r in rows]}


def render_soak(r):
    out = ["%-14s %-16s %10s %10s %10s  %-11s %s" %
           ("node", "metric", "before", "during", "after", "verdict", "note")]
    for x in r["rows"]:
        out.append("%-14s %-16s %10.1f %10s %10.1f  %-11s %s" %
                   (x["node"], x["metric"], x["baseline"],
                    "%.1f" % x["during_max"] if x["during_max"] is not None else "-",
                    x["after"], x["verdict"], x["note"]))
    out.append("VERDICT            " + r["verdict"] +
               ("  " + "; ".join(r["reasons"]) if r["reasons"] else ""))
    return "\n".join(out)


def lost_running_calls(o):
    """Running calls that did not get a BYE 200 after the kill (None when unmeasured)."""
    before, after = o.get("running_before"), o.get("running_bye200_after")
    if isinstance(before, (int, float)) and isinstance(after, (int, float)):
        return max(0, before - after)
    return None


def kill_report(obs_dir, nodes=KILL_NODES, recovery_limit=180):
    """One killed node at a time: running calls, what was lost, new calls, recovery time."""
    observations = {}
    for name in sorted(os.listdir(obs_dir)):
        if not name.endswith(".json"):
            continue
        with open(os.path.join(obs_dir, name), encoding="utf-8") as fh:
            o = json.load(fh)
        observations[o.get("node")] = o
    rows = []
    for node in nodes:
        o = observations.get(node)
        need = ("killed_at", "running_before", "running_bye200_after",
                "new_attempted", "new_success", "recovery_seconds")
        evidence = {"node": node,
                    "lost_running_calls": lost_running_calls(o) if o else None,
                    "sbb_entities_before": o.get("sbb_entities_before") if o else None,
                    "sbb_entities_after": o.get("sbb_entities_after") if o else None}
        if o is None or any(o.get(k) is None for k in need):
            rows.append(dict(evidence, verdict=NOT_TESTED,
                             observation=o, reason="not measured"))
            continue
        if o["recovery_seconds"] > recovery_limit:
            rows.append(dict(evidence, verdict=FAIL, observation=o,
                             reason="recovery %.1fs > %ss" %
                             (o["recovery_seconds"], recovery_limit)))
        elif o.get("hss_down_register_200") is True:
            # P1-3: the AKA REGISTER got its 200 while the HSS was down: a silent
            # HSS-lite fallback (or a cached vector). The verdict must say it.
            rows.append(dict(evidence, verdict=FAIL, observation=o,
                             reason="REGISTER got 200 while the HSS was down"))
        elif o["new_success"] <= 0:
            rows.append(dict(evidence, verdict=FAIL, observation=o,
                             reason="no new call succeeded after restart"))
        else:
            rows.append(dict(evidence, verdict=PASS, observation=o, reason=""))
    bad = [r["node"] for r in rows if r["verdict"] != PASS]
    return {"verdict": FAIL if any(r["verdict"] == FAIL for r in rows) else
            (NOT_TESTED if bad else PASS),
            "recovery_limit_s": recovery_limit,
            "rows": rows,
            "reasons": ["%s: %s" % (r["node"], r["reason"] or r["verdict"])
                        for r in rows if r["verdict"] != PASS]}


def render_kill(r):
    out = ["%-12s %-11s %6s %6s %6s %6s %9s %5s  %s" %
           ("node", "verdict", "run-b", "bye200", "new-at", "new-ok", "recover", "lost", "reason")]
    for x in r["rows"]:
        o = x["observation"] or {}
        out.append("%-12s %-11s %6s %6s %6s %6s %9s %5s  %s" %
                   (x["node"], x["verdict"], o.get("running_before", "-"),
                    o.get("running_bye200_after", "-"), o.get("new_attempted", "-"),
                    o.get("new_success", "-"),
                    "%.1fs" % o["recovery_seconds"] if isinstance(o.get("recovery_seconds"), (int, float)) else "-",
                    "-" if x["lost_running_calls"] is None else x["lost_running_calls"],
                    x["reason"]))
    for x in r["rows"]:
        if x["sbb_entities_before"] is not None or x["sbb_entities_after"] is not None:
            out.append("%-12s SBB entities before=%s after restart=%s" %
                       (x["node"], x["sbb_entities_before"], x["sbb_entities_after"]))
    out.append("VERDICT            " + r["verdict"] +
               ("  " + "; ".join(r["reasons"]) if r["reasons"] else ""))
    return "\n".join(out)


def parse_sipp_response_ms(text):
    """Mean INVITE response time (ms) from a SIPp log or -stf CSV, or None when absent."""
    lines = [line for line in (text or "").splitlines() if line.strip()]
    for delim in (";", ",", "|", "\t"):
        header = next((line for line in lines if "ResponseTime1" in line and delim in line), None)
        if header is None:
            continue
        names = [n.strip().strip('"') for n in header.split(delim)]
        idx = next((i for i, n in enumerate(names) if n.startswith("ResponseTime1")), None)
        values = [v.strip().strip('"') for v in lines[-1].split(delim)]
        try:
            return float(values[idx]) if idx is not None else None
        except (IndexError, ValueError):
            return None
    m = re.search(r"Response Time 1 \[ms\]\s*[:=]?\s*([0-9.]+)", text or "")
    try:
        return float(m.group(1)) if m else None
    except (TypeError, ValueError):
        return None


def read_json(path):
    with open(path, encoding="utf-8") as fh:
        return json.load(fh)


def write_json(path, data):
    if path:
        with open(path, "w", encoding="utf-8") as fh:
            json.dump(data, fh, indent=2, sort_keys=True)
            fh.write("\n")


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = ap.add_subparsers(dest="mode")

    c = sub.add_parser("calls", help="pcap + SIPp counts and verdict (default)")
    c.add_argument("pcap", nargs="+")
    c.add_argument("--sipp", required=True, help="SIPp -stf CSV file")
    c.add_argument("--topology", default=os.path.join(os.path.dirname(__file__), "..",
                                                      "deploy", "p1", "topology.json"))
    c.add_argument("--expected", type=int)
    c.add_argument("--min-success", type=float, default=99.5)
    c.add_argument("--since", type=float, help="epoch: count answers after a kill/restart")
    c.add_argument("--dropped", type=int, help="packets dropped by the capture")
    c.add_argument("--json")

    s = sub.add_parser("soak", help="before/during/after leak verdict")
    s.add_argument("sample_dir")
    s.add_argument("--json")

    k = sub.add_parser("kill", help="per-node kill observation verdict")
    k.add_argument("obs_dir")
    k.add_argument("--nodes", default=",".join(KILL_NODES))
    k.add_argument("--recovery-limit", type=float, default=180)
    k.add_argument("--json")

    l = sub.add_parser("latency", help="INVITE setup delay and retransmissions of a capture")
    l.add_argument("pcap", nargs="+")
    l.add_argument("--sipp-log", action="append", default=[],
                   help="SIPp log or -stf CSV whose ResponseTime1 is recorded (repeatable)")
    l.add_argument("--json")

    t = sub.add_parser("aot", help="compare two AOT runs (and the previous run on disk)")
    t.add_argument("runs", nargs="+", help="metrics JSON of each run, oldest first")
    t.add_argument("--baseline", help="metrics JSON of an earlier run recorded on disk")
    t.add_argument("--json")

    raw = list(sys.argv[1:] if argv is None else argv)
    if not raw or raw[0] not in ("calls", "soak", "kill", "latency", "aot"):
        # Allow the historical 'p1_stats.py PCAP --sipp ...' spelling.
        raw = ["calls"] + raw
    a = ap.parse_args(raw)

    if a.mode == "calls":
        with open(a.topology, encoding="utf-8") as fh:
            topo = json.load(fh)
        with open(a.sipp, encoding="utf-8") as fh:
            sipp = parse_sipp_stats(fh.read())
        r = calls_report(read_pcap(a.pcap), sipp, topo, a.expected,
                         a.min_success, a.dropped, a.since)
        print(render_calls(r))
        rc = 0 if r["verdict"] == PASS else 1
    elif a.mode == "soak":
        r = soak_report(a.sample_dir)
        print(render_soak(r))
        rc = 0 if r["verdict"] == PASS else 1
    elif a.mode == "kill":
        r = kill_report(a.obs_dir, [n for n in a.nodes.split(",") if n],
                        a.recovery_limit)
        print(render_kill(r))
        rc = 0 if r["verdict"] == PASS else 1
    elif a.mode == "latency":
        r = latency_report(read_pcap(a.pcap))
        for path in a.sipp_log:
            with open(path, encoding="utf-8", errors="replace") as fh:
                v = parse_sipp_response_ms(fh.read())
            if v is not None:
                r["sipp_response_ms"] = v
        print(json.dumps(r, indent=2, sort_keys=True))
        rc = 0
    else:
        runs = [read_json(p) for p in a.runs]
        r = aot_report(runs, read_json(a.baseline) if a.baseline else None)
        print(render_aot(r))
        rc = 0 if r["verdict"] in ("improved", "not improved") else 1
    write_json(a.json, r)
    return rc


if __name__ == "__main__":
    sys.exit(main())
