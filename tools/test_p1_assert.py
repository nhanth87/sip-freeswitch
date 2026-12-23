"""Verdict logic of tools/p1_assert.py on synthetic frames: python3 tools/test_p1_assert.py"""
import json
import os
import socket
import struct
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from p1_assert import Checker, Frame, read_pcap  # noqa: E402

with open(os.path.join(HERE, "..", "deploy", "p1", "topology.json"), encoding="utf-8") as fh:
    TOPO = json.load(fh)
IP, UE, S = TOPO["roles"], "10.64.0.2", str


def plain(a, b, **kw):
    return Frame(src=[IP.get(a, a)], dst=[IP.get(b, b)], **kw)


def gtpu(a, b, teid, src, dst, **kw):
    return Frame(src=[IP[a], src], dst=[IP[b], dst], gtpmsg=["0xff"], teid=[S(teid)], **kw)


def diam(a, b, cmd, code=2001, avps=("263", "260", "264", "296", "277", "268")):
    return [plain(a, b, dcmd=[S(cmd)], dreq=["1"]), plain(b, a, dcmd=[S(cmd)], dreq=["0"], dres=[S(code)],
                                                          davp=list(avps))]


def pair(a, b, field, seqf, causef, mtype, seq, cause, req=None, rsp=None):
    return [plain(a, b, **{field: [S(mtype)], seqf: [S(seq)]}, **(req or {})),
            plain(b, a, **{field: [S(mtype + 1)], seqf: [S(seq)], causef: [S(cause)]}, **(rsp or {}))]


def gtpc(a, b, mtype, seq, cause=16, req=None, rsp=None):
    return pair(a, b, "g2", "g2seq", "g2cause", mtype, seq, cause, req, rsp)


def pfcp(a, b, req, seq, cause=1):
    return pair(a, b, "pf", "pfseq", "pfcause", req, seq, cause)


def ft(itype, teid, ip):
    return {"ftype": [S(itype)], "fteid": [S(teid)], "fip": [IP[ip]]}


def pfcp_fteid(a, b, teid, ip, mtype=51, seq=1):
    """A PFCP response from a UP function carrying a Created PDR F-TEID (TS 29.244 §7.5.3.2)."""
    return [plain(a, b, pf=[S(mtype)], pfseq=[S(seq)], pfteid=[S(teid)], pfip=[IP[ip]])]


def pfcp_ie(itype, body):
    return struct.pack("!HH", itype, len(body)) + body


def pfcp_session_msg(mtype, seid, seq, ies):
    """PFCP session-related message: S=1 header (TS 29.244 §7.2.2.3) + IE list."""
    payload = struct.pack("!Q", seid) + seq.to_bytes(3, "big") + b"\x00" + ies
    return bytes([0x21, mtype]) + struct.pack("!H", len(payload)) + payload


def write_udp_pcap(path, payloads, src, dst, port=8805):
    """Minimal Ethernet/IPv4/UDP pcap (no checksums needed, tshark does not verify them)."""
    def packet(payload):
        ip = struct.pack("!BBHHHBBH4s4s", 0x45, 0, 20 + 8 + len(payload), 1, 0, 64, 17, 0,
                         socket.inet_aton(src), socket.inet_aton(dst))
        udp = struct.pack("!HHHH", port, port, 8 + len(payload), 0)
        return bytes(12) + b"\x08\x00" + ip + udp + payload
    with open(path, "wb") as fh:
        fh.write(struct.pack("<IHHiIII", 0xa1b2c3d4, 2, 4, 0, 0, 65535, 1))
        for i, payload in enumerate(payloads):
            data = packet(payload)
            fh.write(struct.pack("<IIII", 1700000000 + i, 0, len(data), len(data)))
            fh.write(data)


def user(up, proto, **kw):
    """One user packet on every leg of the path, uplink or downlink, to/from `proto` node."""
    n = IP[proto]
    if up:
        return [gtpu("enb", "sgwu", 11, UE, n, **kw), gtpu("sgwu", "pgwu", 55, UE, n, **kw), plain(UE, proto, **kw)]
    return [plain(proto, UE, **kw), gtpu("pgwu", "sgwu", 44, n, UE, **kw), gtpu("sgwu", "enb", 10, n, UE, **kw)]


def call_ab():
    """User A calls user B through FreeSWITCH: two dialogs, Call-IDs "ab" and "fs"."""
    odi = "<sip:tok1@" + IP["scscf"] + ":5060;lr>"
    mw = (("pcscf", "icscf"), ("icscf", "scscf"), ("scscf", "fs"))
    f, n = [], 0

    def a_leg(up, **kw):
        out = user(True, "pcscf", callid=["ab"], **kw) if up else []
        out += [plain(a, b, callid=["ab"], **kw) if up else plain(b, a, callid=["ab"], **kw) for a, b in mw]
        return out if up else out + user(False, "pcscf", callid=["ab"], **kw)

    def b_leg(down, **kw):
        out = [plain("fs", "scscf", callid=["fs"], **kw), plain("scscf", "pcscf", callid=["fs"], **kw)]
        if not down:
            out = [plain("pcscf", "scscf", callid=["fs"], **kw), plain("scscf", "fs", callid=["fs"], **kw)]
        return out + user(not down, "pcscf", callid=["fs"], **kw)
    for n, m in enumerate(("INVITE", "ACK", "BYE")):
        br = {"branch": ["x" + S(n)]}
        kw = dict(sip=[m], cseqm=[m], **br)
        if m == "INVITE":
            kw.update(ruri=["sip:bobsipp@ims.lab"], route=["<sip:" + IP["fs"] + ";lr>," + odi], pcpid=["sip:bobsipp@ims.lab"])
        f += a_leg(True, **kw)
        if m == "INVITE":
            kw["route"] = [odi]
            f += [plain("fs", "scscf", callid=["fs"], **kw)]
            kw["route"] = ["<sip:" + IP["pcscf"] + ";lr>"]
            f += [plain("scscf", "pcscf", callid=["fs"], **kw)] + user(False, "pcscf", callid=["fs"], **kw)
            f += b_leg(False, status=["183"], cseqm=[m], sdp=["audio"], **br) + a_leg(False, status=["183"], cseqm=[m], sdp=["audio"], **br)
        else:
            f += b_leg(True, **kw)
        if m != "ACK":
            f += b_leg(False, status=["200"], cseqm=[m], **br) + a_leg(False, status=["200"], cseqm=[m], **br)
    for _ in range(100):
        for port, ssrc in (("16200", "3"), ("16300", "4")):
            f += user(True, "fs", ssrc=["0x" + ssrc], sport=["2152", port], dport=["2152", "20000"])
            f += user(False, "fs", ssrc=["0x9" + ssrc], sport=["2152", "20000"], dport=["2152", port])
    return f


def good():
    f = [plain("enb", "mme", emm=["0x41"]), plain("enb", "mme", emm=["0x43"])]
    f += diam("mme", "hss", 318) + diam("mme", "hss", 316) + diam("pgwc", "pcrf", 272)
    f += gtpc("mme", "sgwc", 32, 1, rsp=ft(1, 11, "sgwu"))
    f += gtpc("sgwc", "pgwc", 32, 2, req=ft(4, 44, "sgwu"), rsp=ft(5, 55, "pgwu"))
    f += gtpc("mme", "sgwc", 34, 3, req=ft(0, 10, "enb"))
    f += pfcp("pgwc", "pgwu", 50, 1) + pfcp("sgwc", "sgwu", 50, 1) + pfcp("sgwc", "sgwu", 52, 2)
    # Created PDR F-TEIDs of the two UP functions: S1-U/S5-U of sgwu, S5-U of pgwu.
    f += pfcp_fteid("sgwu", "sgwc", 11, "sgwu", 51, 101) \
        + pfcp_fteid("sgwu", "sgwc", 44, "sgwu", 53, 102) \
        + pfcp_fteid("pgwu", "pgwc", 55, "pgwu", 51, 103)
    # URR usage report PGW-U -> PGW-C (TS 29.244 §7.5.8): URR id + Volume Measurement.
    f += [plain("pgwu", "pgwc", pf=["56"], pfseq=["9"], pfurr=["1"], pfvol=["1200"])]
    # Downlink probe to an unallocated address of the UE pool: the PGW-U must drop it.
    f += [plain("sgi", "10.64.255.254")]
    for i in range(10):
        ic = {"icmpid": ["7"], "icmpseq": [S(i)]}
        f += user(True, "sgi", icmp=["8"], **ic) + user(False, "sgi", icmp=["0"], **ic)
    f += user(True, "sgi", tport=["40000", "80"]) + user(False, "sgi", tport=["80", "40000"])
    for node, cmd in (("icscf", 300), ("scscf", 303), ("scscf", 301), ("icscf", 302)):
        f += diam(node, "hss", cmd)

    def sip(i, **kw):
        return dict(callid=["c"], branch=["b" + S(i)], **kw)
    f += user(True, "pcscf", **sip(1, sip=["REGISTER"], cseqm=["REGISTER"]))
    f += user(False, "pcscf", **sip(1, status=["401"], cseqm=["REGISTER"]))
    f += user(True, "pcscf", **sip(2, sip=["REGISTER"], cseqm=["REGISTER"]))
    f += user(False, "pcscf", **sip(2, status=["200"], cseqm=["REGISTER"]))
    mw = (("pcscf", "icscf"), ("icscf", "scscf"), ("scscf", "fs"))
    for i, m in enumerate(("INVITE", "ACK", "BYE"), 3):
        f += user(True, "pcscf", **sip(i, sip=[m], cseqm=[m]))
        f += [plain(a, b, **sip(i, sip=[m], cseqm=[m])) for a, b in mw]
        if m != "ACK":
            f += [plain(b, a, **sip(i, status=["200"], cseqm=[m])) for a, b in mw]
            f += user(False, "pcscf", **sip(i, status=["200"], cseqm=[m]))
    for _ in range(100):
        f += user(True, "fs", ssrc=["0x1"]) + user(False, "fs", ssrc=["0x2"])
    f += call_ab()
    f += gtpc("mme", "sgwc", 36, 8) + gtpc("sgwc", "pgwc", 36, 9)
    f += pfcp("sgwc", "sgwu", 54, 5) + pfcp("pgwc", "pgwu", 54, 5)
    for i, x in enumerate(f, 1):
        x.num = [S(i)]
    return f


def verdicts(frames, ran=("attach", "data", "ims", "ab", "detach")):
    return {hop: v for v, hop, _ in Checker(frames, TOPO, ran).run()}


def failing(frames, **kw):
    return sorted(h for h, v in verdicts(frames, **kw).items() if v != "PASS")


class VerdictTest(unittest.TestCase):
    def test_complete_run_passes_every_hop(self):
        self.assertEqual([], failing(good()))

    def test_empty_capture_never_passes_a_hop(self):
        v = verdicts([])
        positive = [h for h in v if not h.startswith(("no ", "only "))]
        self.assertTrue(positive and all(v[h] == "FAIL" for h in positive))

    def test_stage_not_run_is_not_tested(self):
        v = verdicts(good(), ran=("attach",))
        self.assertEqual("NOT TESTED", v["GTP-U S1-U uplink  eNB-SGW-U"])
        self.assertEqual("PASS", v["S6a AIR/AIA  MME-HSS"])

    def drop(self, pred):
        return failing([x for x in good() if not pred(x)])

    def test_each_missing_hop_is_reported(self):
        cases = {
            "Gx CCR/CCA  PGW-C-PCRF": lambda x: "272" in x.dcmd,
            "Sxb Establishment  PGW-C-PGW-U": lambda x: x.outer == (IP["pgwu"], IP["pgwc"]) and "51" in x.pf,
            "GTP-U S5-U downlink  PGW-U-SGW-U": lambda x: x.outer == (IP["pgwu"], IP["sgwu"]) and x.tunnel,
            "Cx SAR/SAA  S-CSCF-HSS": lambda x: "301" in x.dcmd,
            "INVITE and its 200 on UE-P-I-S-FreeSWITCH":
                lambda x: x.outer == (IP["scscf"], IP["fs"]) and "INVITE" in x.sip,
            "RTP both ways inside GTP-U, UE-FreeSWITCH": lambda x: x.ssrc == ["0x2"] and x.tunnel,
            "S5-C Delete Session  SGW-C-PGW-C": lambda x: x.outer == (IP["sgwc"], IP["pgwc"]) and "36" in x.g2,
        }
        for hop, pred in cases.items():
            with self.subTest(hop=hop):
                self.assertIn(hop, self.drop(pred))

    def test_call_that_skips_freeswitch_fails(self):
        hop = "A to B: RTP of both users through FreeSWITCH"
        self.assertIn(hop, self.drop(lambda x: x.ssrc == ["0x4"]))
        media = [gtpu("enb", "sgwu", 11, UE, UE, ssrc=["0x5"], sport=["2152", "16200"], dport=["2152", "16300"])]
        self.assertIn(hop, failing(good() + media))

    def test_lost_dialog_identifier_fails(self):
        f = good()
        for x in f:
            if x.outer == (IP["fs"], IP["scscf"]) and "INVITE" in x.sip:
                x.route = []
        self.assertIn("A to B: original dialog identifier returned by FS", failing(f))

    def test_second_attach_attempt_fails(self):
        self.assertIn("S1AP/NAS attach, first attempt", failing(good() + [plain("enb", "mme", emm=["0x41"])]))

    def test_rejected_cause_fails(self):
        f = [x for x in good() if not (x.outer == (IP["sgwu"], IP["sgwc"]) and "51" in x.pf)]
        f.append(plain("sgwu", "sgwc", pf=["51"], pfseq=["1"], pfcause=["73"]))
        self.assertIn("Sxa Establishment  SGW-C-SGW-U", failing(f))

    def test_sip_outside_the_tunnel_does_not_count(self):
        f = [x for x in good() if not (x.tunnel and (x.sip or x.status))]
        self.assertIn("REGISTER 401 then 200 inside GTP-U", failing(f))

    def test_icmp_quoted_sip_is_not_counted_as_a_request(self):
        # An ICMP port-unreachable quotes the SIP it rejected: tshark parses the quote,
        # but that request was not sent by this hop (REVIEW-20261219-1615 finding 5).
        quote = plain("pcscf", "enb", icmp=["3"], sip=["BYE"], cseqm=["BYE"], callid=["fs"])
        c = Checker([quote], TOPO)
        self.assertEqual([], c.sip(c.f, "BYE"))
        real = plain("pcscf", "enb", sip=["BYE"], cseqm=["BYE"], callid=["fs"])
        self.assertEqual(1, len(Checker([real], TOPO).sip([real], "BYE")))

    def test_icmp_quoted_datagram_is_not_a_malformed_packet(self):
        # tshark flags the truncated quote inside an ICMP error as malformed; the node
        # did not send a malformed packet (same rule as the SIP rows).
        self.assertNotIn("no malformed packet", failing(good() + [plain("pcscf", "enb", icmp=["3"], bad=["1"])]))
        self.assertIn("no malformed packet", failing(good() + [plain("pcscf", "enb", bad=["1"])]))

    def test_unsignalled_teid_fails(self):
        f = good() + [gtpu("enb", "sgwu", 99, UE, IP["sgi"])]
        self.assertIn("GTP-U S1-U uplink  eNB-SGW-U", failing(f))

    def test_pfcp_created_pdr_is_the_source_of_the_user_plane_fteid(self):
        # TS 29.244 §7.5.3.2 (Created PDR) and TS 29.274 §8.22 (interface types 1/4/5).
        no_s5u = [x for x in good() if not (x.outer == (IP["sgwu"], IP["sgwc"]) and x.pfteid == ["44"])]
        bad = failing(no_s5u)
        self.assertIn("GTP-U S5-U downlink uses a PFCP-negotiated F-TEID", bad)
        self.assertIn("S11/S5-C user-plane F-TEIDs were negotiated over PFCP", bad)

    def test_cp_pdr_fteid_is_equally_negotiated(self):
        # Table 7.5.3.1-1: Created PDR is present only when the UP was asked to allocate.
        # A F-TEID the CP itself put into a PDR is negotiated just the same.
        no_s5u = [x for x in good() if not (x.outer == (IP["sgwu"], IP["sgwc"]) and x.pfteid == ["44"])]
        f = no_s5u + [plain("sgwc", "sgwu", pf=["50"], pfseq=["7"],
                            pfteid=["44"], pfip=[IP["sgwu"]])]
        bad = failing(f)
        self.assertNotIn("GTP-U S5-U downlink uses a PFCP-negotiated F-TEID", bad)
        self.assertNotIn("S11/S5-C user-plane F-TEIDs were negotiated over PFCP", bad)

    def test_outer_header_creation_names_the_peer_fteid(self):
        # TS 29.244 §8.2.56: the FAR's Outer Header Creation carries the peer F-TEID.
        new_leg = gtpu("sgwu", "pgwu", 77, UE, IP["sgi"])
        self.assertIn("GTP-U S5-U uplink uses a PFCP-negotiated F-TEID",
                      failing(good() + [new_leg]))
        f = good() + [new_leg, plain("pgwc", "pgwu", pf=["52"], pfseq=["5"],
                                     ohcteid=["77"], ohcip=[IP["pgwu"]])]
        self.assertNotIn("GTP-U S5-U uplink uses a PFCP-negotiated F-TEID", failing(f))

    def test_gtpu_teid_that_pfcp_never_announced_fails(self):
        f = good() + [gtpu("pgwu", "sgwu", 99, IP["sgi"], UE)]
        self.assertIn("GTP-U S5-U downlink uses a PFCP-negotiated F-TEID", failing(f))

    def test_missing_urr_usage_report_fails(self):
        # TS 29.244 §7.5.5.2 / §7.5.7.2 / §7.5.8.3 (Usage Report) and §8.2.44 (Volume Measurement).
        f = [x for x in good() if not x.pfvol]
        self.assertIn("PFCP usage report PGW-U-PGW-C (URR volume)", failing(f))

    def test_usage_report_from_the_cp_side_is_not_counted(self):
        f = [x for x in good() if not x.pfvol]
        f.append(plain("pgwc", "pgwu", pf=["52"], pfseq=["9"], pfurr=["1"], pfvol=["1200"]))
        self.assertIn("PFCP usage report PGW-U-PGW-C (URR volume)", failing(f))

    def test_usage_report_with_only_directional_volume_counts(self):
        # TS 29.244 §8.2.44: TOVOL, ULVOL and DLVOL are separate flags; a report that
        # carries only uplink/downlink volume is still a usage report.
        f = [x for x in good() if not x.pfvol]
        f.append(plain("pgwu", "pgwc", pf=["56"], pfseq=["9"], pfurr=["1"],
                       pfvolul=["800"], pfvoldl=["400"]))
        self.assertNotIn("PFCP usage report PGW-U-PGW-C (URR volume)", failing(f))

    def test_forwarded_downlink_to_an_unallocated_ue_fails(self):
        # TS 29.244 §5.27: user plane packets not matching any PDR shall be dropped.
        leak = gtpu("pgwu", "sgwu", 44, IP["sgi"], "10.64.255.254")
        self.assertIn("PGW-U drops downlink to an unallocated UE address", failing(good() + [leak]))

    def test_negative_probe_that_never_reached_the_capture_fails(self):
        f = [x for x in good() if x.outer != (IP["sgi"], "10.64.255.254")]
        self.assertIn("PGW-U drops downlink to an unallocated UE address", failing(f))

    def test_uplink_to_the_probe_address_is_not_a_forwarding_leak(self):
        # Only a downlink copy is the leak; the UE may send to the same address.
        up = gtpu("enb", "sgwu", 11, UE, "10.64.255.254")
        self.assertNotIn("PGW-U drops downlink to an unallocated UE address",
                         failing(good() + [up]))

    def test_gtpu_to_a_control_node_fails(self):
        self.assertEqual(["no GTP-U sent to a control node"], failing(good() + [gtpu("enb", "sgwc", 11, UE, IP["sgi"])]))

    def test_saa_with_public_identity_fails(self):
        bad = diam("scscf", "hss", 301, avps=("263", "260", "264", "296", "277", "268", "601"))
        self.assertEqual(["Cx answers as defined in TS 29.229"], failing(good() + bad))

    def test_cx_answer_without_application_id_fails(self):
        bad = diam("icscf", "hss", 300, avps=("263", "264", "296", "277", "297"))
        self.assertEqual(["Cx answers as defined in TS 29.229"], failing(good() + bad))

    def test_one_lost_echo_reply_fails(self):
        bad = self.drop(lambda x: x.outer == (IP["sgwu"], IP["enb"]) and x.icmpseq == ["4"])
        self.assertEqual(["same ping on S1-U, S5-U, SGi and back"], bad)

    def test_retransmission_fails(self):
        dup = plain("mme", "sgwc", g2=["32"], g2seq=["1"])
        self.assertEqual(["no GTPv2 / PFCP / SIP retransmission"], failing(good() + [dup]))

    def test_unknown_node_fails(self):
        self.assertEqual(["only nodes of the topology talk"], failing(good() + [plain("172.28.10.99", "hss")]))

    def test_tshark_fields_of_a_created_pdr_and_a_usage_report(self):
        # Field names of P1-1 pinned on a real PFCP message: a Session Report Request
        # (TS 29.244 §7.5.8) with one F-TEID (§8.2.3) and a Usage Report (§7.5.8.3)
        # holding URR ID (§8.2.54) and Volume Measurement (§8.2.44).
        fteid = pfcp_ie(21, b"\x01" + struct.pack("!I", 11) + socket.inet_aton(IP["sgwu"]))
        volume = pfcp_ie(66, b"\x07" + struct.pack("!QQQ", 1200, 800, 400))
        urr_id = pfcp_ie(81, struct.pack("!I", 1))
        usage = pfcp_ie(78, urr_id + volume)
        msg = pfcp_session_msg(56, 0x1234, 9, fteid + usage)
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "pfcp.pcap")
            write_udp_pcap(path, [msg], IP["sgwu"], IP["sgwc"])
            frames = read_pcap(path)
        self.assertEqual(1, len(frames))
        self.assertEqual([11], frames[0].ints("pfteid"))
        self.assertEqual([IP["sgwu"]], frames[0].pfip)
        self.assertEqual([1], frames[0].ints("pfurr"))
        self.assertEqual([1200], frames[0].ints("pfvol"))
        self.assertEqual([800], frames[0].ints("pfvolul"))
        self.assertEqual([400], frames[0].ints("pfvoldl"))


if __name__ == "__main__":
    unittest.main()
