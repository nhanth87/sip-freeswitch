"""Verdict logic of tools/p1_stats.py on synthetic input: python3 tools/test_p1_stats.py"""
import contextlib
import io
import json
import os
import struct
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from p1_stats import (Frame, analyze_calls, analyze_rtp, aot_report, aot_state, calls_report,  # noqa: E402
                      kill_report, latency_report, lost_running_calls, main,
                      parse_sipp_response_ms, parse_sipp_stats, percentile, read_pcap,
                      render_aot, render_calls, render_kill, soak_report, tolerance,
                      unbounded_growth)

TOPO = {"roles": {"fs": "172.28.10.25", "pcscf": "172.28.10.20"}}
UE, FS = "10.64.0.2", TOPO["roles"]["fs"]


def sipp_csv(success=1000, attempts=1000, retrans=0, delimiter=";"):
    names = "StartTime;SuccessfulCall(C);FailedCall(C);OutgoingCall(C);TotalCallCreated;Retransmissions(C)"
    row = "2026-01-01 00:00:00;%d;%d;%d;%d;%d" % (success, attempts - success,
                                                   attempts, attempts, retrans)
    return names.replace(";", delimiter) + "\n" + row.replace(";", delimiter) + "\n"


def invite(cid, t=100.0, branch="b1", method="INVITE", status=None, cseq=1,
           src=UE, dst=FS, seq=None, ssrc=None, icmp=None):
    media = seq is not None
    return Frame(time=[str(t)], src=[src], dst=[dst], callid=[] if media else [cid],
                 branch=[] if media else [branch],
                 sip=[] if (media or status is not None) else [method],
                 status=[str(status)] if status else [],
                 cseq=[] if media else [str(cseq)], cseqm=[] if media else [method],
                 rtpseq=[str(seq)] if media else [],
                 ssrc=[str(ssrc)] if ssrc is not None else [],
                 icmp=[str(icmp)] if icmp is not None else [])


def good_frames(n=1000):
    f = []
    for i in range(n):
        base = 100.0 + i
        cid, br = "c%d" % i, "b%d" % i
        f.append(invite(cid, base, br))
        f.append(invite(cid, base + 0.05, br, status=180))
        f.append(invite(cid, base + 0.20, br, status=200))
        f.append(invite(cid, base + 30.0, br, method="BYE", cseq=2))
        f.append(invite(cid, base + 30.1, br, method="BYE", status=200, cseq=2))
        f.append(invite(cid, base + 0.5, "m%d" % i, ssrc="0x1", seq=100))
        f.append(invite(cid, base + 0.6, "m%d" % i, ssrc="0x1", seq=101, src=FS, dst=UE))
    return f


def sample(phase, pairs):
    return {"phase": phase,
            "metrics": [{"node": n, "metric": m, "value": v} for n, m, v in pairs]}


def write_pcap(path, messages):
    """A minimal Ethernet/IPv4/UDP pcap of raw SIP lines (no checksums needed)."""
    def packet(payload):
        ip = struct.pack("!BBHHHBBH4s4s", 0x45, 0, 20 + 8 + len(payload), 1, 0,
                         64, 17, 0, bytes([10, 64, 0, 2]), bytes([172, 28, 10, 20]))
        udp = struct.pack("!HHHH", 5060, 5060, 8 + len(payload), 0)
        return bytes(12) + b"\x08\x00" + ip + udp + payload
    with open(path, "wb") as fh:
        fh.write(struct.pack("<IHHiIII", 0xa1b2c3d4, 2, 4, 0, 0, 65535, 1))
        for i, msg in enumerate(messages):
            data = packet(msg)
            fh.write(struct.pack("<IIII", 1700000000 + i, 0, len(data), len(data)))
            fh.write(data)


def sip_lines(method, cid, branch, status=None):
    first = ("SIP/2.0 %d OK" % status) if status else "%s sip:1000@ims.lab SIP/2.0" % method
    return (first + "\r\nVia: SIP/2.0/UDP 10.64.0.2:5060;branch=" + branch +
            "\r\nFrom: <sip:a@ims.lab>;tag=1\r\nTo: <sip:1000@ims.lab>\r\n" +
            "Call-ID: " + cid + "\r\nCSeq: 1 " + method +
            "\r\nContent-Length: 0\r\n\r\n").encode()


class StatsTest(unittest.TestCase):
    def test_percentile_nearest_rank(self):
        self.assertEqual(2, percentile([1, 2, 3, 4], 50))
        self.assertEqual(4, percentile([1, 2, 3, 4], 99))
        self.assertIsNone(percentile([], 50))

    def test_sipp_stats_reads_last_cumulative_row(self):
        r = parse_sipp_stats(sipp_csv(success=997, attempts=1000, retrans=3))
        self.assertEqual({"attempts": 1000, "successes": 997, "failures": 3,
                          "retransmissions": 3}, r)
        self.assertEqual(1000, parse_sipp_stats(sipp_csv(delimiter="|"), "|")["attempts"])

    def test_sipp_stats_without_header_is_unmeasured(self):
        self.assertEqual({}, parse_sipp_stats("no header here\n"))

    def test_calls_from_pcap(self):
        r = analyze_calls(good_frames(3))
        self.assertEqual(3, r["attempts"])
        self.assertEqual(3, r["successes"])
        self.assertEqual({"200": 3}, r["codes"])
        self.assertEqual(0, r["retransmissions"])
        self.assertAlmostEqual(50.0, r["setup_ms"]["p50"])
        self.assertEqual(3, r["setup_ms"]["n"])

    def test_failed_code_and_retransmission_are_counted(self):
        # RFC 3261 §13.2.2.3: a non-2xx final response ends the INVITE; no 200
        # for that Call-ID means the call was not established.
        f = good_frames(2)
        f.append(invite("c0", 100.0, "b0"))  # repeated INVITE, same branch
        f = [x for x in f if not (x.callid == ["c1"] and x.status == ["200"])]
        r = analyze_calls(f)
        self.assertEqual(2, r["attempts"])
        self.assertEqual(1, r["successes"])
        self.assertEqual({"200": 1, "NO_RESPONSE": 1}, r["codes"])
        self.assertEqual(1, r["retransmissions"])

    def test_rtp_loss_and_direction(self):
        f = [invite("r", 1, ssrc="0x1", seq=1, src=UE, dst=FS),
             invite("r", 2, ssrc="0x1", seq=3, src=UE, dst=FS),
             invite("r", 3, ssrc="0x2", seq=10, src=FS, dst=UE),
             invite("r", 4, ssrc="0x2", seq=12, src=FS, dst=UE)]
        r = analyze_rtp(f, TOPO)
        self.assertEqual({"seen": 2, "lost": 1, "loss_pct": 33.3333},
                         {k: r["ue_to_fs"][k] for k in ("seen", "lost", "loss_pct")})
        self.assertEqual(1, r["fs_to_ue"]["lost"])
        self.assertNotIn("unknown", r)

    def test_rtp_sequence_wrap_is_not_a_loss(self):
        f = [invite("r", 1, ssrc="0x1", seq=65535, src=UE, dst=FS),
             invite("r", 2, ssrc="0x1", seq=0, src=UE, dst=FS),
             invite("r", 3, ssrc="0x1", seq=1, src=UE, dst=FS)]
        r = analyze_rtp(f, TOPO)
        self.assertEqual(0, r["ue_to_fs"]["lost"])

    def test_pcap_and_sipp_must_agree(self):
        frames = good_frames(10)
        r = calls_report(frames, parse_sipp_stats(sipp_csv(10, 10)), TOPO,
                         expected=10, dropped=0)
        self.assertEqual("PASS", r["verdict"])
        self.assertTrue("VERDICT            PASS" in render_calls(r))
        r2 = calls_report(frames, parse_sipp_stats(sipp_csv(9, 10)), TOPO,
                          expected=10, dropped=0)
        self.assertEqual("FAIL", r2["verdict"])
        self.assertTrue(any("successes disagree" in x for x in r2["reasons"]))

    def test_success_threshold_and_expected_count(self):
        frames = good_frames(200)
        for x in frames:
            if x.callid == ["c0"] and x.status == ["200"] and "INVITE" in x.cseqm:
                x.status = ["486"]
        s = parse_sipp_stats(sipp_csv(199, 200))
        self.assertEqual("PASS", calls_report(frames, s, TOPO, dropped=0)["verdict"])
        self.assertEqual("FAIL", calls_report(frames, s, TOPO, expected=201, dropped=0)["verdict"])
        self.assertEqual("FAIL", calls_report(frames, s, TOPO, min_success=99.9,
                                              dropped=0)["verdict"])

    def test_dropped_capture_or_no_invite_is_never_pass(self):
        frames = good_frames(3)
        s = parse_sipp_stats(sipp_csv(3, 3))
        self.assertEqual("FAIL", calls_report(frames, s, TOPO, dropped=12)["verdict"])
        self.assertEqual("FAIL", calls_report(frames, s, TOPO, dropped=-1)["verdict"])
        self.assertEqual("FAIL", calls_report([], parse_sipp_stats(sipp_csv(0, 0)),
                                              TOPO, dropped=0)["verdict"])

    def test_since_counts_answers_after_a_restart(self):
        r = calls_report(good_frames(3), parse_sipp_stats(sipp_csv(3, 3)), TOPO,
                         dropped=0, since=100.0)
        self.assertEqual(3, r["pcap"]["invite_200_after_since"])
        self.assertEqual(3, r["pcap"]["bye_200_after_since"])

    def test_first_200_after_since_ignores_an_old_dialog_retransmission(self):
        # A pre-restart dialog whose 200 is retransmitted after `since` is not a
        # new call's answer: its INVITE transaction started before the restart.
        f = [invite("old", 90.0), invite("old", 105.0, status=200),
             invite("new", 110.0), invite("new", 111.0, status=200)]
        self.assertEqual(111.0, analyze_calls(f, since=100.0)["first_invite_200_epoch"])
        self.assertIsNone(analyze_calls(f[:2], since=100.0)["first_invite_200_epoch"])
        # Without `since` the plain mode is unchanged: the first 200 overall.
        self.assertEqual(105.0, analyze_calls(f)["first_invite_200_epoch"])

    def test_first_200_ignores_a_reinvite_and_a_failed_call(self):
        # A 200 answering a re-INVITE (CSeq 2) and a 200 of a call that ended 408
        # are not a new call's answer either.
        f = [invite("c", 101.0),  # initial INVITE, never answered
             invite("c", 110.0, cseq=2), invite("c", 111.0, status=200, cseq=2),
             invite("new", 120.0), invite("new", 121.0, status=408)]
        self.assertIsNone(analyze_calls(f, since=100.0)["first_invite_200_epoch"])

    def test_first_200_ignores_a_stale_200_of_a_reused_call_id(self):
        # A 200 retransmitted from an older dialog can share the reused Call-ID
        # and CSeq of a new call; only the Via branch ties a response to its
        # transaction (RFC 3261 §17.1.3). The old 200 here has no INVITE of its
        # own left in the capture.
        f = [invite("c", 105.0, "old", status=200),
             invite("c", 110.0, "new"), invite("c", 111.0, "new", status=200)]
        self.assertEqual(111.0, analyze_calls(f, since=100.0)["first_invite_200_epoch"])
        self.assertEqual(111.0, analyze_calls(f)["first_invite_200_epoch"])

    def test_soak_returns_to_baseline_passes(self):
        pairs = [("scscf", "heap_bytes", 100.0), ("scscf", "threads", 40),
                 ("scscf", "dialogs", 0), ("sgwu", "pfcp_sessions", 1),
                 ("postgres", "db_rows", 3), ("freeswitch", "fs_channels", 0)]
        with tempfile.TemporaryDirectory() as d:
            for phase, mul in (("before", 0), ("during", 1), ("after", 0)):
                vals = [(n, m, v + (8 if mul and m == "dialogs" else 0))
                        for n, m, v in pairs]
                with open(os.path.join(d, phase + ".json"), "w", encoding="utf-8") as fh:
                    json.dump(sample(phase, vals), fh)
            self.assertEqual("PASS", soak_report(d)["verdict"])

    def test_soak_leak_and_missing_measurement(self):
        pairs = [("scscf", "heap_bytes", 100.0), ("scscf", "threads", 40),
                 ("scscf", "dialogs", 0), ("sgwu", "pfcp_sessions", 1),
                 ("postgres", "db_rows", 3), ("freeswitch", "fs_channels", 0)]
        with tempfile.TemporaryDirectory() as d:
            for phase in ("before", "during", "after"):
                vals = [(n, m, v + (50000000 if phase == "after" and m == "heap_bytes" else 0))
                        for n, m, v in pairs]
                with open(os.path.join(d, phase + ".json"), "w", encoding="utf-8") as fh:
                    json.dump(sample(phase, vals), fh)
            self.assertEqual("FAIL", soak_report(d)["verdict"])
            vals = [p for p in pairs if p[1] != "fs_channels"]
            for phase in ("before", "during", "after"):
                with open(os.path.join(d, phase + ".json"), "w", encoding="utf-8") as fh:
                    json.dump(sample(phase, vals), fh)
            r = soak_report(d)
            self.assertEqual("NOT TESTED", r["verdict"])
            self.assertTrue(any("FreeSWITCH channels not measured" in x
                                for x in r["reasons"]))

    def test_soak_entity_growth_fails_even_when_after_returns(self):
        # P1-27: entity count climbing through the whole load and only dropping
        # after the last call is a leak the after-only rule cannot see.
        base = [("scscf", "heap_bytes", 100.0), ("scscf", "threads", 40),
                ("scscf", "sbb_entities", 1), ("sgwu", "pfcp_sessions", 1),
                ("postgres", "db_rows", 3), ("freeswitch", "fs_channels", 0)]
        with tempfile.TemporaryDirectory() as d:
            for phase, entity in (("before", 1), ("during", None), ("after", 1)):
                if phase == "during":
                    for i, n in enumerate((3, 8, 15, 30)):
                        vals = [(k, m, n if m == "sbb_entities" else v) for k, m, v in base]
                        with open(os.path.join(d, "during-%d.json" % i), "w", encoding="utf-8") as fh:
                            json.dump(sample("during", vals), fh)
                    continue
                vals = [(k, m, entity if m == "sbb_entities" else v) for k, m, v in base]
                with open(os.path.join(d, phase + ".json"), "w", encoding="utf-8") as fh:
                    json.dump(sample(phase, vals), fh)
            r = soak_report(d)
        self.assertEqual("FAIL", r["verdict"], "growth during the load must fail the soak")
        self.assertTrue(any("grew without bound" in x for x in r["reasons"]), r["reasons"])

    def test_soak_info_metric_is_reported_but_not_judged(self):
        # Idle slots legitimately stay high after a load (pool keeps borrowed slots).
        pairs = [("scscf", "heap_bytes", 100.0), ("scscf", "threads", 40),
                 ("scscf", "dialogs", 0), ("sgwu", "pfcp_sessions", 1),
                 ("postgres", "db_rows", 3), ("freeswitch", "fs_channels", 0)]
        with tempfile.TemporaryDirectory() as d:
            with open(os.path.join(d, "before.json"), "w", encoding="utf-8") as fh:
                json.dump(sample("before", pairs + [("scscf", "sbb_idle_slots", 2)]), fh)
            with open(os.path.join(d, "during.json"), "w", encoding="utf-8") as fh:
                json.dump(sample("during", pairs + [("scscf", "sbb_idle_slots", 200)]), fh)
            with open(os.path.join(d, "after.json"), "w", encoding="utf-8") as fh:
                json.dump(sample("after", pairs + [("scscf", "sbb_idle_slots", 500)]), fh)
            r = soak_report(d)
        self.assertEqual("PASS", r["verdict"], r["reasons"])
        idle = next(x for x in r["rows"] if x["metric"] == "sbb_idle_slots")
        self.assertEqual("INFO", idle["verdict"])

    def test_unbounded_growth_needs_a_climbing_series(self):
        self.assertIsNone(unbounded_growth([1, 20, 2, 1], "sbb_entities", 1),
                          "a series that came back down is not unbounded growth")
        self.assertIsNone(unbounded_growth([1, 3], "sbb_entities", 1),
                          "two samples cannot show a trend")
        self.assertIsNone(unbounded_growth([1, 2, 3], "sbb_entities", 1),
                          "growth inside the tolerance is not a leak")
        self.assertIsNone(unbounded_growth([1, 10, 20, 20, 21, 20], "sbb_entities", 1),
                          "a ramp-up that plateaus is not unbounded growth")
        self.assertEqual((15, 30), unbounded_growth([1, 5, 15, 30], "sbb_entities", 1))
        self.assertEqual((20, 30), unbounded_growth([5, 10, 15, 20, 25, 30], "sbb_entities", 1))

    def test_kill_reports_lost_calls_and_sbb_counts(self):
        o = {"node": "scscf", "killed_at": "2026-01-01T00:00:00Z", "running_before": 8,
             "running_bye200_after": 5, "new_attempted": 5, "new_success": 5,
             "recovery_seconds": 12.0, "sbb_entities_before": 12, "sbb_entities_after": 14}
        self.assertEqual(3, lost_running_calls(o))
        self.assertIsNone(lost_running_calls({"running_before": 8}))
        with tempfile.TemporaryDirectory() as d:
            with open(os.path.join(d, "scscf.json"), "w", encoding="utf-8") as fh:
                json.dump(o, fh)
            r = kill_report(d, ("scscf",))
        row = r["rows"][0]
        self.assertEqual(3, row["lost_running_calls"])
        self.assertEqual(12, row["sbb_entities_before"])
        self.assertEqual(14, row["sbb_entities_after"])
        text = render_kill(r)
        self.assertIn("SBB entities before=12 after restart=14", text)
        self.assertIn("scscf", text)

    def test_tolerance_has_fraction_and_floor(self):
        self.assertEqual(4 * 1024 * 1024, tolerance("heap_bytes", 0))
        self.assertEqual(10_000_000.0, tolerance("heap_bytes", 40_000_000.0))
        self.assertEqual(8, tolerance("threads", 0))

    def test_kill_observations(self):
        good = {"killed_at": "2026-01-01T00:00:00Z", "running_before": 4,
                "running_bye200_after": 4, "new_attempted": 10, "new_success": 10,
                "recovery_seconds": 42.0}
        with tempfile.TemporaryDirectory() as d:
            for node in ("scscf", "freeswitch"):
                with open(os.path.join(d, node + ".json"), "w", encoding="utf-8") as fh:
                    json.dump(dict(good, node=node), fh)
            self.assertEqual("PASS", kill_report(d, ("scscf", "freeswitch"))["verdict"])
            slow = dict(good, node="freeswitch", recovery_seconds=200.0)
            with open(os.path.join(d, "freeswitch.json"), "w", encoding="utf-8") as fh:
                json.dump(slow, fh)
            self.assertEqual("FAIL", kill_report(d, ("scscf", "freeswitch"))["verdict"])
            self.assertEqual("NOT TESTED", kill_report(d, ("scscf", "hss"))["verdict"])
            with open(os.path.join(d, "hss.json"), "w", encoding="utf-8") as fh:
                json.dump(dict(good, node="hss", hss_down_register_200=True), fh)
            r = kill_report(d, ("hss",))
            self.assertEqual("FAIL", r["verdict"])
            self.assertTrue(any("HSS was down" in x for x in r["reasons"]))
            with open(os.path.join(d, "hss.json"), "w", encoding="utf-8") as fh:
                json.dump(dict(good, node="hss", hss_down_register_200=False), fh)
            self.assertEqual("PASS", kill_report(d, ("hss",))["verdict"])

    def test_icmp_quoted_sip_is_not_counted(self):
        # An ICMP error quotes the SIP it rejected: the quote must not add a dialog
        # event or a retransmission (same exclusion as tools/p1_assert.py).
        f = good_frames(1) + [invite("c0", 100.05, "b0", status=200, icmp=3)]
        r = analyze_calls(f)
        self.assertEqual(1, r["attempts"])
        self.assertEqual(1, r["successes"])
        self.assertEqual(0, r["retransmissions"])

    def test_sipp_response_time_parser(self):
        self.assertEqual(12.5, parse_sipp_response_ms("StartTime;ResponseTime1(C)\nx;12.5\n"))
        self.assertEqual(7.0, parse_sipp_response_ms("  Response Time 1 [ms]: 7.0"))
        self.assertIsNone(parse_sipp_response_ms("no response time here"))

    def aot_run(self, label, p50, p95, p99, mx, retrans=0, ok=1, verdict="PASS", modes=None):
        r = {"label": label, "verdict": verdict, "attempts": 1, "successes": ok,
             "setup_ms": {"n": 1, "p50": p50, "p95": p95, "p99": p99, "max": mx},
             "retransmissions": retrans}
        if modes is not None:
            r["aot_modes"] = ["n%d=%s" % (i, m) for i, m in enumerate(modes)]
        return r

    def test_aot_state_classification(self):
        self.assertEqual("unknown", aot_state({}))
        self.assertEqual("unknown", aot_state({"aot_modes": ["scscf=unknown"]}))
        self.assertEqual("partial", aot_state({"aot_modes": ["scscf=use", "icscf=unknown"]}))
        self.assertEqual("use", aot_state({"aot_modes": ["scscf=use", "icscf=use"]}))
        self.assertEqual("record", aot_state({"aot_modes": ["scscf=record", "icscf=record"]}))
        self.assertEqual("mixed", aot_state({"aot_modes": ["scscf=record", "icscf=use"]}))

    def test_aot_comparison_of_a_cold_to_warm_pair(self):
        r = aot_report([self.aot_run("run-1", 20, 30, 40, 50, modes=["record"] * 9),
                        self.aot_run("run-2", 15, 25, 35, 45, modes=["use"] * 9)])
        self.assertEqual("improved", r["verdict"])
        self.assertEqual({"first": "record", "second": "use"}, r["states"])
        self.assertTrue("cache state" in render_aot(r))

    def test_aot_comparison_of_two_warm_runs_is_inconclusive(self):
        r = aot_report([self.aot_run("run-1", 20, 30, 40, 50, modes=["use"] * 9),
                        self.aot_run("run-2", 15, 25, 35, 45, modes=["use"] * 9)])
        self.assertEqual("inconclusive", r["verdict"])
        self.assertTrue(any("existing cache" in x for x in r["reasons"]), r["reasons"])

    def test_aot_comparison_when_run_two_did_not_reuse_the_cache(self):
        r = aot_report([self.aot_run("run-1", 20, 30, 40, 50, modes=["record"] * 9),
                        self.aot_run("run-2", 15, 25, 35, 45, modes=["record"] * 9)])
        self.assertEqual("inconclusive", r["verdict"])
        self.assertTrue(any("did not reuse" in x for x in r["reasons"]), r["reasons"])

    def test_aot_comparison_when_the_cache_vanished(self):
        r = aot_report([self.aot_run("run-1", 20, 30, 40, 50, modes=["use"] * 9),
                        self.aot_run("run-2", 15, 25, 35, 45, modes=["record"] * 9)])
        self.assertEqual("inconclusive", r["verdict"])
        self.assertTrue(any("gone at run 2" in x for x in r["reasons"]), r["reasons"])

    def test_aot_comparison_of_a_mixed_pair_is_inconclusive(self):
        r = aot_report([self.aot_run("run-1", 20, 30, 40, 50, modes=["record"] * 8 + ["use"]),
                        self.aot_run("run-2", 15, 25, 35, 45, modes=["use"] * 9)])
        self.assertEqual("inconclusive", r["verdict"])
        self.assertTrue(any("not a cold->warm pair" in x for x in r["reasons"]), r["reasons"])

    def test_aot_comparison_without_cache_modes_is_inconclusive(self):
        r = aot_report([self.aot_run("run-1", 20, 30, 40, 50),
                        self.aot_run("run-2", 15, 25, 35, 45)])
        self.assertEqual("inconclusive", r["verdict"])
        self.assertEqual({"first": "unknown", "second": "unknown"}, r["states"])
        self.assertTrue(any("not a cold->warm pair" in x for x in r["reasons"]), r["reasons"])

    def test_aot_comparison_improved_with_raw_numbers(self):
        r = aot_report([self.aot_run("run-1", 20, 30, 40, 50, modes=["record"] * 9),
                        self.aot_run("run-2", 15, 25, 35, 45, modes=["use"] * 9)])
        self.assertEqual("improved", r["verdict"])
        p95 = next(x for x in r["rows"] if x["metric"] == "setup_ms.p95")
        self.assertEqual(-5, p95["delta"])
        self.assertTrue("VERDICT            improved" in render_aot(r))

    def test_aot_comparison_not_improved_when_p95_is_equal_or_higher(self):
        self.assertEqual("not improved", aot_report(
            [self.aot_run("run-1", 20, 30, 40, 50, modes=["record"] * 9),
             self.aot_run("run-2", 20, 30, 40, 50, modes=["use"] * 9)])["verdict"])
        self.assertEqual("not improved", aot_report(
            [self.aot_run("run-1", 20, 30, 40, 50, modes=["record"] * 9),
             self.aot_run("run-2", 20, 31, 40, 50, modes=["use"] * 9)])["verdict"])

    def test_aot_comparison_without_a_call_is_inconclusive(self):
        r = aot_report([self.aot_run("run-1", 20, 30, 40, 50),
                        self.aot_run("run-2", None, None, None, None, ok=0)])
        self.assertEqual("inconclusive", r["verdict"])
        self.assertTrue(any("no call reached" in x for x in r["reasons"]))
        self.assertEqual("NOT TESTED", aot_report([self.aot_run("run-1", 20, 30, 40, 50)])["verdict"])

    def test_aot_comparison_against_the_previous_run_on_disk(self):
        r = aot_report([self.aot_run("run-1", 20, 30, 40, 50),
                        self.aot_run("run-2", 15, 25, 35, 45)],
                       baseline=self.aot_run("previous", 18, 28, 38, 48))
        self.assertEqual("previous", r["baseline"]["label"])
        self.assertEqual(-3.0, r["baseline"]["delta_p95"])
        self.assertTrue("previous on disk" in render_aot(r))

    def test_latency_report_needs_no_sipp_counters(self):
        r = latency_report(good_frames(2))
        self.assertEqual(2, r["attempts"])
        self.assertTrue(r["call_reached"])
        self.assertAlmostEqual(50.0, r["setup_ms"]["p50"])

    def test_latency_cli_writes_json(self):
        with tempfile.TemporaryDirectory() as d:
            pcap, out = d + "/one.pcap", d + "/latency.json"
            write_pcap(pcap, [sip_lines("INVITE", "c1", "b1"),
                              sip_lines("INVITE", "c1", "b1", status=200)])
            with contextlib.redirect_stdout(io.StringIO()):
                rc = main(["latency", pcap, "--json", out])
            self.assertEqual(0, rc)
            with open(out, encoding="utf-8") as fh:
                r = json.load(fh)
            self.assertEqual(1, r["attempts"])
            self.assertTrue(r["call_reached"])

    def test_aot_cli_writes_json(self):
        with tempfile.TemporaryDirectory() as d:
            paths = []
            for i, p95, mode in ((1, 30, "record"), (2, 25, "use")):
                path = d + "/run-%d.json" % i
                with open(path, "w", encoding="utf-8") as fh:
                    json.dump(self.aot_run("run-%d" % i, 20, p95, 40, 50, modes=[mode] * 9), fh)
                paths.append(path)
            out = d + "/aot.json"
            with contextlib.redirect_stdout(io.StringIO()):
                rc = main(["aot", *paths, "--json", out])
            self.assertEqual(0, rc)
            with open(out, encoding="utf-8") as fh:
                self.assertEqual("improved", json.load(fh)["verdict"])

    def test_aot_cli_exits_nonzero_when_the_cache_state_is_unknown(self):
        with tempfile.TemporaryDirectory() as d:
            paths = []
            for i, p95 in ((1, 30), (2, 25)):
                path = d + "/run-%d.json" % i
                with open(path, "w", encoding="utf-8") as fh:
                    json.dump(self.aot_run("run-%d" % i, 20, p95, 40, 50), fh)
                paths.append(path)
            with contextlib.redirect_stdout(io.StringIO()):
                rc = main(["aot", *paths])
            self.assertEqual(1, rc)

    def test_read_pcap_extracts_sip_fields(self):
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "one.pcap")
            write_pcap(path, [sip_lines("INVITE", "c1", "z9hG4bK1")])
            frames = read_pcap([path])
        self.assertEqual(1, len(frames))
        self.assertEqual(["INVITE"], frames[0].sip)
        self.assertEqual(["c1"], frames[0].callid)
        self.assertEqual(["z9hG4bK1"], frames[0].branch)

    def test_calls_cli_writes_json_and_exit_code(self):
        with tempfile.TemporaryDirectory() as d:
            pkt = d + "/sipp.csv"
            pcap = d + "/one.pcap"
            with open(pkt, "w", encoding="utf-8") as fh:
                fh.write(sipp_csv(1, 1))
            write_pcap(pcap, [sip_lines("INVITE", "c1", "b1"),
                              sip_lines("INVITE", "c1", "b1", status=200)])
            out = d + "/verdict.json"
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = main(["calls", pcap, "--sipp", pkt, "--topology",
                           HERE + "/../deploy/p1/topology.json",
                           "--expected", "1", "--dropped", "0", "--json", out])
            self.assertEqual(0, rc)
            with open(out, encoding="utf-8") as fh:
                self.assertEqual("PASS", json.load(fh)["verdict"])
            with contextlib.redirect_stdout(buf):
                rc = main([pcap, "--sipp", pkt, "--topology",
                           HERE + "/../deploy/p1/topology.json", "--dropped", "0"])
            self.assertEqual(0, rc)  # historical spelling without the 'calls' word


if __name__ == "__main__":
    unittest.main()
