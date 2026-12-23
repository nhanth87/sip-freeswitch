#!/usr/bin/env python3
"""Per-hop verdict of a P1 end-to-end run, taken from the capture only (docs/agents/p1-e2e.md).

    python3 -I tools/p1_assert.py loadtest/pcaps/p1/p1.pcap --topology deploy/p1/topology.json --ran attach,data,ims,detach

One line per hop: PASS | FAIL | NOT TESTED. Exit 0 only when every hop is PASS. A hop whose stage did not run is
NOT TESTED; a hop whose stage ran but left no evidence is FAIL. Logs and "success" strings are never consulted.
"""
import argparse
import collections
import ipaddress
import json
import subprocess
import sys

STAGES = ("attach", "data", "ims", "ab", "detach")
FIELDS = {
    "num": "frame.number", "src": "ip.src", "dst": "ip.dst", "sport": "udp.srcport", "dport": "udp.dstport",
    "tport": "tcp.port", "gtpmsg": "gtp.message", "teid": "gtp.teid",
    "icmp": "icmp.type", "icmpid": "icmp.ident", "icmpseq": "icmp.seq",
    "sip": "sip.Method", "status": "sip.Status-Code", "cseqm": "sip.CSeq.method", "cseq": "sip.CSeq.seq",
    "callid": "sip.Call-ID", "ruri": "sip.r-uri", "route": "sip.Route", "pcpid": "sip.P-Called-Party-ID", "sdp": "sdp.media", "branch": "sip.Via.branch",
    "dcmd": "diameter.cmd.code", "dreq": "diameter.flags.request", "dres": "diameter.Result-Code",
    "dexp": "diameter.Experimental-Result-Code", "dsid": "diameter.Session-Id", "davp": "diameter.avp.code",
    "g2": "gtpv2.message_type", "g2seq": "gtpv2.seq", "g2cause": "gtpv2.cause",
    "fteid": "gtpv2.f_teid_gre_key", "ftype": "gtpv2.f_teid_interface_type", "fip": "gtpv2.f_teid_ipv4",
    "pf": "pfcp.msg_type", "pfseq": "pfcp.seqno", "pfcause": "pfcp.cause",
    "pfteid": "pfcp.f_teid.teid", "pfip": "pfcp.f_teid.ipv4_addr",
    "ohcteid": "pfcp.outer_hdr_creation.teid", "ohcip": "pfcp.outer_hdr_creation.ipv4",
    "pfurr": "pfcp.urr_id", "pfvol": "pfcp.volume_measurement.tovol",
    "pfvolul": "pfcp.volume_measurement.ulvol", "pfvoldl": "pfcp.volume_measurement.dlvol",
    "emm": "nas-eps.nas_msg_emm_type", "ssrc": "rtp.ssrc", "bad": "_ws.malformed",
}
REQ, RSP = "req", "rsp"


def num(v):
    """First integer of a tshark value ('0xff', '255', '1.0')."""
    v = v.strip()
    try:
        return int(v, 16) if v.lower().startswith("0x") else int(float(v))
    except ValueError:
        return None


class Frame:
    """One captured frame; every field is the list of its occurrences (outer header first)."""

    def __init__(self, **kw):
        for k in FIELDS:
            v = kw.get(k, [])
            setattr(self, k, v if isinstance(v, list) else [v])

    def ints(self, k):
        return [n for n in (num(str(x)) for x in getattr(self, k)) if n is not None]

    @property
    def tunnel(self):
        return 0xff in self.ints("gtpmsg") and len(self.src) >= 2

    @property
    def outer(self):
        return (self.src[0], self.dst[0]) if self.src and self.dst else (None, None)

    @property
    def inner(self):
        """Addresses of the user packet: inside the tunnel, or the plain packet."""
        if self.tunnel:
            return self.src[1], self.dst[1]
        return self.outer


def read_pcap(path):
    cmd = ["tshark", "-n", "-r", path, "-o", "nas-eps.null_decipher:TRUE", "--enable-heuristic", "rtp_udp",
           "-T", "fields", "-E", "separator=\x01", "-E", "occurrence=a", "-E", "aggregator=\x02"]
    for f in FIELDS.values():
        cmd += ["-e", f]
    p = subprocess.run(cmd, capture_output=True, text=True, errors="replace")
    if p.returncode != 0 and not p.stdout:
        raise SystemExit("tshark failed: " + p.stderr.strip())
    out = []
    for line in p.stdout.splitlines():
        cols = line.split("\x01")
        if len(cols) == len(FIELDS):
            out.append(Frame(**{k: (c.split("\x02") if c else []) for k, c in zip(FIELDS, cols)}))
    return out


class Checker:
    def __init__(self, frames, topo, ran=STAGES, pings=10):
        self.f, self.ip, self.ran, self.pings = frames, topo["roles"], set(ran), pings
        self.pool = ipaddress.ip_network(topo["ue_pool"])
        self.rows = []

    # -- helpers ---------------------------------------------------------------------------------
    def add(self, stage, hop, ok, evidence):
        verdict = "NOT TESTED" if stage not in self.ran else ("PASS" if ok else "FAIL")
        self.rows.append((verdict, hop, evidence))

    def ue(self, addr):
        try:
            return ipaddress.ip_address(addr) in self.pool
        except (ValueError, TypeError):
            return False

    def between(self, a, b):
        return [x for x in self.f if x.outer == (self.ip[a], self.ip[b]) and not x.tunnel]

    def tunnel(self, a, b):
        return [x for x in self.f if x.tunnel and x.outer == (self.ip[a], self.ip[b])]

    def diameter(self, a, b, cmd, kind):
        want = 1 if kind == REQ else 0
        out = []
        for x in self.between(a, b):
            flags = [1 if str(r).strip().lower() in ("1", "true") else 0 for r in x.dreq]
            if any(c == cmd and fl == want for c, fl in zip(x.ints("dcmd"), flags)):
                out.append(x)
        return out

    def diam_pair(self, stage, hop, a, b, cmd, good):
        req, ans = self.diameter(a, b, cmd, REQ), self.diameter(b, a, cmd, RSP)
        codes = sorted({c for x in ans for c in x.ints("dres") + x.ints("dexp")})
        ok = bool(req) and bool(ans) and bool(codes) and all(c in good for c in codes)
        self.add(stage, hop, ok, f"requests={len(req)} answers={len(ans)} result={codes}")

    def gtpc(self, a, b, mtype):
        return [x for x in self.between(a, b) if mtype in x.ints("g2")]

    def gtpc_pair(self, stage, hop, a, b, req_t, rsp_t):
        req, rsp = self.gtpc(a, b, req_t), self.gtpc(b, a, rsp_t)
        causes = sorted({c for x in rsp for c in x.ints("g2cause")})
        self.add(stage, hop, bool(req) and bool(rsp) and causes == [16],
                 f"requests={len(req)} responses={len(rsp)} cause={causes}")

    def pfcp_pair(self, stage, hop, a, b, req_t, rsp_t):
        req = [x for x in self.between(a, b) if req_t in x.ints("pf")]
        rsp = [x for x in self.between(b, a) if rsp_t in x.ints("pf")]
        causes = sorted({c for x in rsp for c in x.ints("pfcause")})
        self.add(stage, hop, bool(req) and bool(rsp) and causes == [1],
                 f"requests={len(req)} responses={len(rsp)} cause={causes}")

    def signalled(self, itype):
        """(TEID, address) pairs announced in GTP-C F-TEIDs of one interface type (TS 29.274 §8.22)."""
        out = set()
        for x in self.f:
            t, k, a = x.ints("ftype"), x.ints("fteid"), x.fip
            if len(t) == len(k) == len(a):
                out |= {(kk, aa) for tt, kk, aa in zip(t, k, a) if tt == itype}
        return out

    def pfcp_fteid(self):
        """(TEID, IPv4) pairs a user-plane function announced in a PFCP response.

        TS 29.244 §7.5.3.2 (Created PDR in the Session Establishment Response) and
        §7.5.5.1 (Created PDR in the Session Modification Response): the UP function
        reports each Created PDR with its F-TEID. Table 7.5.3.1-1 makes this
        conditional: "This IE shall be present if the cause is set to 'success' and
        the UP function was requested to allocate a local F-TEID or a UE IP
        address/prefix for the PDR." So an empty set is not a fault when the CP
        chose the F-TEIDs itself. Only messages sent by the UP (sgwu->sgwc,
        pgwu->pgwc) are read, so a value the CP merely proposed is not counted as
        the UP's own.
        """
        out = set()
        for a, b in (("sgwu", "sgwc"), ("pgwu", "pgwc")):
            for x in self.between(a, b):
                if not set(x.ints("pf")) & {51, 53}:
                    continue
                teids, addrs = x.ints("pfteid"), [v for v in x.pfip if v]
                # Paired occurrence lists: a mixed IPv4/IPv6 F-TEID would misalign them.
                if len(teids) == len(addrs):
                    out |= {(t, ip) for t, ip in zip(teids, addrs) if ip}
        return out

    def pfcp_negotiated(self):
        """(TEID, IPv4) pairs the CP and the UP exchanged over PFCP.

        Three sources, all on the wire: the local F-TEID of a PDR and the peer
        F-TEID of a FAR (Outer Header Creation, TS 29.244 §8.2.56) in CP->UP
        requests, plus the Created PDR of the UP->CP responses (§7.5.3.2). A
        TEID/address used in GTP-U or GTP-C that appears in none of them was
        invented by a node.
        """
        out = self.pfcp_fteid()
        for a, b in (("sgwc", "sgwu"), ("pgwc", "pgwu")):
            for x in self.between(a, b):
                if not set(x.ints("pf")) & {50, 52}:
                    continue
                for teids, addrs in ((x.ints("pfteid"), [v for v in x.pfip if v]),
                                     (x.ints("ohcteid"), [v for v in x.ohcip if v])):
                    if len(teids) == len(addrs):
                        out |= {(t, ip) for t, ip in zip(teids, addrs) if ip}
        return out

    # -- hops ------------------------------------------------------------------------------------
    def run(self):
        self.attach()
        self.data()
        self.ims()
        self.ab()
        self.detach()
        self.hygiene()
        return self.rows

    def attach(self):
        emm = collections.Counter(t for x in self.between("enb", "mme") + self.between("mme", "enb")
                                  for t in x.ints("emm"))
        self.add("attach", "S1AP/NAS attach, first attempt", emm[0x41] == 1 and emm[0x43] >= 1 and not emm[0x44],
                 f"attach-request={emm[0x41]} complete={emm[0x43]} reject={emm[0x44]}")
        self.diam_pair("attach", "S6a AIR/AIA  MME-HSS", "mme", "hss", 318, {2001})
        self.diam_pair("attach", "S6a ULR/ULA  MME-HSS", "mme", "hss", 316, {2001})
        self.gtpc_pair("attach", "S11 Create Session  MME-SGW-C", "mme", "sgwc", 32, 33)
        self.gtpc_pair("attach", "S5-C Create Session  SGW-C-PGW-C", "sgwc", "pgwc", 32, 33)
        self.diam_pair("attach", "Gx CCR/CCA  PGW-C-PCRF", "pgwc", "pcrf", 272, {2001})
        cca, est = self.diameter("pcrf", "pgwc", 272, RSP), [x for x in self.between("pgwc", "pgwu") if 50 in x.ints("pf")]
        self.add("attach", "Gx policy arrived before Sxb Establishment", bool(cca) and bool(est)
                 and cca[0].ints("num")[0] < est[0].ints("num")[0], "otherwise the PGW-C used a policy of its own")
        self.pfcp_pair("attach", "Sxb Establishment  PGW-C-PGW-U", "pgwc", "pgwu", 50, 51)
        self.pfcp_pair("attach", "Sxa Establishment  SGW-C-SGW-U", "sgwc", "sgwu", 50, 51)
        self.gtpc_pair("attach", "S11 Modify Bearer  MME-SGW-C", "mme", "sgwc", 34, 35)
        self.pfcp_pair("attach", "Sxa Modification  SGW-C-SGW-U", "sgwc", "sgwu", 52, 53)
        # P1-1: every user-plane F-TEID in GTP-C must have been negotiated over PFCP - the
        # CP's own PDR/FAR instruction or a Created PDR from the UP (TS 29.244 §7.5.3.1-1
        # requires Created PDR only when the UP was asked to allocate the F-TEID).
        # TS 29.274 §8.22: interface types 1/4/5 are user plane.
        up = self.pfcp_fteid()
        negotiated = self.pfcp_negotiated()
        gtpc_up = self.signalled(1) | self.signalled(4) | self.signalled(5)
        self.add("attach", "S11/S5-C user-plane F-TEIDs were negotiated over PFCP",
                 bool(gtpc_up) and gtpc_up <= negotiated,
                 f"gtpc={len(gtpc_up)} pfcp={len(negotiated)} created-pdr={len(up)} "
                 f"not-in-pfcp={len(gtpc_up - negotiated)}")

    def data(self):
        legs = (("S1-U uplink  eNB-SGW-U", "enb", "sgwu", 1), ("S1-U downlink  SGW-U-eNB", "sgwu", "enb", 0),
                ("S5-U uplink  SGW-U-PGW-U", "sgwu", "pgwu", 5), ("S5-U downlink  PGW-U-SGW-U", "pgwu", "sgwu", 4))
        for hop, a, b, itype in legs:
            pk = self.tunnel(a, b)
            used = {(t, x.dst[0]) for x in pk for t in x.ints("teid")[:1]}
            known = self.signalled(itype)
            self.add("data", f"GTP-U {hop}", bool(pk) and used <= known,
                     f"packets={len(pk)} teids={len(used)} not-signalled={len(used - known)}")
        s1 = {t for x in self.tunnel("enb", "sgwu") for t in x.ints("teid")[:1]}
        s5 = {t for x in self.tunnel("sgwu", "pgwu") for t in x.ints("teid")[:1]}
        self.add("data", "SGW-U relays into its own S5-U tunnel", bool(s1) and bool(s5) and not (s1 & s5),
                 f"s1u={len(s1)} s5u={len(s5)} shared={len(s1 & s5)}")

        def pings(frames, kind):
            return {(x.icmpid[0], x.ints("icmpseq")[0]) for x in frames
                    if kind in x.ints("icmp")[:1] and x.icmpid and x.ints("icmpseq")}
        sgi_up = [x for x in self.f if not x.tunnel and self.ue(x.outer[0]) and x.outer[1] == self.ip["sgi"]]
        sgi_dn = [x for x in self.f if not x.tunnel and self.ue(x.outer[1]) and x.outer[0] == self.ip["sgi"]]
        chain = [("S1-U", pings(self.tunnel("enb", "sgwu"), 8)), ("S5-U", pings(self.tunnel("sgwu", "pgwu"), 8)),
                 ("SGi", pings(sgi_up, 8)), ("SGi-back", pings(sgi_dn, 0)),
                 ("S5-U-back", pings(self.tunnel("pgwu", "sgwu"), 0)),
                 ("S1-U-back", pings(self.tunnel("sgwu", "enb"), 0))]
        first = chain[0][1]
        self.add("data", "same ping on S1-U, S5-U, SGi and back",
                 len(first) >= self.pings and all(s >= first for _, s in chain),
                 " ".join(f"{n}={len(s & first) if i else len(s)}" for i, (n, s) in enumerate(chain)))
        web = [x for x in self.f if x.tunnel and "80" in x.tport and self.ip["sgi"] in x.inner]
        up = sum(1 for x in web if self.ue(x.inner[0]))
        self.add("data", "TCP download through the tunnel", up > 0 and len(web) - up > 0,
                 f"up={up} down={len(web) - up}")

        # P1-1: the GTP-U TEID and address on each UP leg must be a F-TEID the CP and the
        # UP agreed over PFCP (PDR F-TEID, FAR Outer Header Creation §8.2.56, Created PDR
        # §7.5.3.2), not one a node invented.
        negotiated = self.pfcp_negotiated()
        for hop, a, b in (("S1-U uplink", "enb", "sgwu"), ("S5-U uplink", "sgwu", "pgwu"),
                         ("S5-U downlink", "pgwu", "sgwu")):
            pk = self.tunnel(a, b)
            used = {(t, x.dst[0]) for x in pk for t in x.ints("teid")[:1]}
            self.add("data", f"GTP-U {hop} uses a PFCP-negotiated F-TEID",
                     bool(pk) and used <= negotiated,
                     f"packets={len(pk)} used={len(used)} not-in-pfcp={len(used - negotiated)}")

        # P1-2 negative case: a downlink packet for an address in the UE pool that no UE
        # has used must be dropped by the PGW-U, never forwarded into S5-U/S1-U
        # (TS 29.244 §5.27: user plane packets not matching any PDR shall be dropped).
        ue_addrs = {x.inner[0] for x in self.tunnel("enb", "sgwu") if self.ue(x.inner[0])}
        probes = [x for x in self.f if not x.tunnel and x.outer[0] == self.ip["sgi"]
                  and self.ue(x.outer[1]) and x.outer[1] not in ue_addrs]
        targets = {x.outer[1] for x in probes}
        downlink = self.tunnel("pgwu", "sgwu") + self.tunnel("sgwu", "enb")
        leaked = [x for x in downlink if x.inner[1] in targets]
        self.add("data", "PGW-U drops downlink to an unallocated UE address",
                 bool(probes) and not leaked,
                 f"probes={len(probes)} targets={len(targets)} forwarded={len(leaked)}")

    def sip(self, where, method=None, status=None, cseqm=None):
        out = []
        for x in where:
            if x.ints("icmp"):
                continue  # an ICMP error quotes the offending packet: not sent by this hop
            if method and method in x.sip:
                out.append(x)
            elif status and str(status) in [str(s) for s in x.status] and (not cseqm or cseqm in x.cseqm):
                out.append(x)
        return out

    def ims(self):
        for hop, node, cmd in (("Cx UAR/UAA  I-CSCF-HSS", "icscf", 300), ("Cx MAR/MAA  S-CSCF-HSS", "scscf", 303),
                               ("Cx SAR/SAA  S-CSCF-HSS", "scscf", 301), ("Cx LIR/LIA  I-CSCF-HSS", "icscf", 302)):
            self.diam_pair("ims", hop, node, "hss", cmd, {2001, 2002, 2003, 2004})
        bad = []  # TS 29.229 §6.1: mandatory AVPs of every answer; a Public-Identity (601) exists in an MAA only
        cx = [(c, set(x.ints("davp"))) for n in ("icscf", "scscf") for c in (300, 301, 302, 303)
              for x in self.diameter("hss", n, c, RSP)]
        for c, avps in cx:
            if not {260, 264, 277, 296} <= avps or not avps & {268, 297} or (601 in avps and c != 303):
                bad.append(c)
        self.add("ims", "Cx answers as defined in TS 29.229", bool(cx) and not bad, f"answers={len(cx)} wrong={bad}")
        # This stage ends where the call between two users begins (stage ab).
        end = min((x.ints("num")[0] for x in self.f if "INVITE" in x.sip and any("bobsipp" in r for r in x.ruri)),
                  default=float("inf"))

        def mine(frames):
            return [x for x in frames if x.ints("num")[0] < end]
        up = mine(x for x in self.tunnel("enb", "sgwu") if x.inner[1] == self.ip["pcscf"] and self.ue(x.inner[0]))
        dn = mine(x for x in self.tunnel("sgwu", "enb") if x.inner[0] == self.ip["pcscf"] and self.ue(x.inner[1]))
        reg = self.sip(up, "REGISTER")
        r401, r200 = self.sip(dn, status=401, cseqm="REGISTER"), self.sip(dn, status=200, cseqm="REGISTER")
        order = bool(r401 and r200) and int(r401[0].num[0]) < int(r200[0].num[0])
        self.add("ims", "REGISTER 401 then 200 inside GTP-U", len(reg) >= 2 and order,
                 f"register={len(reg)} 401={len(r401)} 200={len(r200)}")
        legs = [("UE-P", up, dn)] + [(f"{a}-{b}", mine(self.between(a, b)), mine(self.between(b, a)))
                                     for a, b in (("pcscf", "icscf"), ("icscf", "scscf"), ("scscf", "fs"))]
        for title, method in (("INVITE", "INVITE"), ("BYE", "BYE")):
            req = [(n, len(self.sip(u, method))) for n, u, _ in legs]
            ok = [(n, len(self.sip(d, status=200, cseqm=method))) for n, _, d in legs]
            # INVITE must traverse the I-CSCF (LIR, TS 24.229 §5.3.2.1). BYE follows the
            # dialog route set instead: only the P-CSCF inserts a Record-Route value
            # (w35 design; the I-CSCF forwards with recordRoute=false, the S-CSCF is a
            # B2BUA), so the UE's route set is [P-CSCF] and RFC 3261 §16.12 sends the
            # BYE from the P-CSCF straight to the Request-URI (the S-CSCF contact),
            # not via the I-CSCF. Require the UE and FreeSWITCH ends; the middle hop
            # counts are still printed. Wire-proven turn 97 (BYE frames 9930-9932).
            ends = all(c for _, c in req[:1] + req[-1:]) and all(c for _, c in ok[:1] + ok[-1:])
            passed = ends if method == "BYE" else all(c for _, c in req) and all(c for _, c in ok)
            where = "on UE-P-I-S-FreeSWITCH" if method == "INVITE" else "(ends asserted; middle hops printed)"
            self.add("ims", f"{title} and its 200 {where}",
                     passed,
                     " ".join(f"{n}:{c}/{k}" for (n, c), (_, k) in zip(req, ok)))
        ack = [(n, len(self.sip(u, "ACK"))) for n, u, _ in legs]
        # ACK follows the same route set as BYE (above), so P-I/I-S may be zero.
        self.add("ims", "ACK (ends asserted; middle hops printed)", all(c for _, c in ack[:1] + ack[-1:]),
                 " ".join(f"{n}:{c}" for n, c in ack))
        rup = mine(x for x in self.tunnel("enb", "sgwu") if x.ssrc and x.inner[1] == self.ip["fs"])
        rdn = mine(x for x in self.tunnel("sgwu", "enb") if x.ssrc and x.inner[0] == self.ip["fs"])
        self.add("ims", "RTP both ways inside GTP-U, UE-FreeSWITCH", len(rup) >= 100 and len(rdn) >= 100,
                 f"up={len(rup)} down={len(rdn)}")

    def ab(self):
        """Call between two users: A-P-I-S-FreeSWITCH-S-P-B, media of both anchored in FreeSWITCH."""
        up = [x for x in self.tunnel("enb", "sgwu") if x.inner[1] == self.ip["pcscf"] and self.ue(x.inner[0])]
        dn = [x for x in self.tunnel("sgwu", "enb") if x.inner[0] == self.ip["pcscf"] and self.ue(x.inner[1])]
        back = self.between("fs", "scscf")
        b_ids = {c for x in self.sip(back, "INVITE") for c in x.callid}
        to_b = {c for x in self.sip(dn, "INVITE") for c in x.callid}
        a_ids = {c for x in self.sip(up, "INVITE") for c in x.callid
                 if any("bobsipp" in r for r in x.ruri)}
        hops = [("A-P", up, dn, a_ids), ("P-I", self.between("pcscf", "icscf"), self.between("icscf", "pcscf"), a_ids),
                ("I-S", self.between("icscf", "scscf"), self.between("scscf", "icscf"), a_ids),
                ("S-FS", self.between("scscf", "fs"), back, a_ids),
                ("FS-S", back, self.between("scscf", "fs"), b_ids),
                ("S-P", self.between("scscf", "pcscf"), self.between("pcscf", "scscf"), b_ids & to_b),
                ("P-B", dn, up, b_ids & to_b)]

        def count(where, ids, **kw):
            return len([x for x in self.sip(where, **kw) if set(x.callid) & ids])
        for title, req, rsp in (("INVITE and its 200", "INVITE", 200), ("BYE and its 200", "BYE", 200)):
            got = [(n, count(q, ids, method=req), count(r, ids, status=rsp, cseqm=req)) for n, q, r, ids in hops]
            # INVITE traverses every hop. BYE follows the dialog route sets (§16.12):
            # on each B2BUA leg pair the route set ends at that leg's P-CSCF, so the
            # BYE goes P->S directly and the I-CSCF hops may be zero — require the
            # UE-side and FreeSWITCH-side ends of both legs, print all hop counts.
            if req == "BYE":
                by_name = {n: (q, r) for n, q, r in got}
                passed = all(by_name[n][0] and by_name[n][1] for n in ("A-P", "S-FS", "FS-S", "P-B"))
            else:
                passed = all(q and r for _, q, r in got)
            where = "on A-P-I-S-FS-S-P-B" if req == "INVITE" else "(ends asserted; middle hops printed)"
            self.add("ab", f"A to B: {title} {where}", passed,
                     " ".join(f"{n}:{q}/{r}" for n, q, r in got))
        ack = [(n, count(q, ids, method="ACK")) for n, q, _, ids in hops]
        ack_by_name = {n: c for n, c in ack}
        self.add("ab", "A to B: ACK (ends asserted; middle hops printed)",
                 all(ack_by_name[n] for n in ("A-P", "S-FS", "FS-S", "P-B")),
                 " ".join(f"{n}:{c}" for n, c in ack))
        early = [(n, len([x for x in self.sip(r, status=183) if set(x.callid) & ids and x.sdp])) for n, _, r, ids in hops]
        self.add("ab", "A to B: 183 with SDP from B to A", all(c for _, c in early), " ".join(f"{n}:{c}" for n, c in early))
        # TS 24.229 §5.4.3.2 step 5a, §5.4.3.4: Route to the AS ends with the S-CSCF URI and a token; the AS returns it.
        sent = [r for x in self.sip(self.between("scscf", "fs"), "INVITE") if set(x.callid) & a_ids for r in x.route]
        ret = [r for x in self.sip(back, "INVITE") for r in x.route]
        mine = [r.strip() for v in sent for r in v.split(",") if "@" + self.ip["scscf"] in r]
        self.add("ab", "A to B: original dialog identifier returned by FS", bool(mine) and any(mine[-1] in r for r in ret),
                 f"sent={len(sent)} returned={len(ret)} (TS 24.229 5.4.3.4)")
        mt = [x for x in self.sip(self.between("scscf", "pcscf"), "INVITE") if set(x.callid) & b_ids]
        self.add("ab", "A to B: INVITE to B along its Path, P-Called-Party-ID",
                 bool(mt) and all(any(self.ip["pcscf"] in r for r in x.route) and x.pcpid for x in mt),
                 f"invites={len(mt)} (TS 24.229 5.4.3.3 step 10)")
        fs = self.ip["fs"]
        rtp = {"A-FS": [x for x in self.tunnel("enb", "sgwu") if x.ssrc and x.inner[1] == fs and 16200 in x.ints("sport")],
               "FS-A": [x for x in self.tunnel("sgwu", "enb") if x.ssrc and x.inner[0] == fs and 16200 in x.ints("dport")],
               "B-FS": [x for x in self.tunnel("enb", "sgwu") if x.ssrc and x.inner[1] == fs and 16300 in x.ints("sport")],
               "FS-B": [x for x in self.tunnel("sgwu", "enb") if x.ssrc and x.inner[0] == fs and 16300 in x.ints("dport")]}
        direct = [x for x in self.f if x.ssrc and len(x.src) > 1 and self.ue(x.src[-1]) and self.ue(x.dst[-1])]
        self.add("ab", "A to B: RTP of both users through FreeSWITCH", all(len(v) >= 100 for v in rtp.values()) and not direct,
                 " ".join(f"{k}:{len(v)}" for k, v in rtp.items()) + f" direct={len(direct)}")

    def detach(self):
        self.gtpc_pair("detach", "S11 Delete Session  MME-SGW-C", "mme", "sgwc", 36, 37)
        self.gtpc_pair("detach", "S5-C Delete Session  SGW-C-PGW-C", "sgwc", "pgwc", 36, 37)
        self.pfcp_pair("detach", "Sxa Deletion  SGW-C-SGW-U", "sgwc", "sgwu", 54, 55)
        self.pfcp_pair("detach", "Sxb Deletion  PGW-C-PGW-U", "pgwc", "pgwu", 54, 55)
        # P1-1: a URR usage report (Usage Report IE, TS 29.244 §7.5.5.2 / §7.5.7.2 / §7.5.8.3;
        # Volume Measurement §8.2.44) must reach the PGW-C from the PGW-U, otherwise the
        # programmed URR is never read back. Volume may be reported as total or per direction.
        reports = [x for x in self.between("pgwu", "pgwc")
                   if x.pfurr and (x.pfvol or x.pfvolul or x.pfvoldl)]
        self.add("detach", "PFCP usage report PGW-U-PGW-C (URR volume)", bool(reports),
                 f"reports={len(reports)} volume={sum(v for x in reports for k in ('pfvol', 'pfvolul', 'pfvoldl') for v in x.ints(k))}")

    def hygiene(self):
        cp = {self.ip[r] for r in ("sgwc", "pgwc", "hss", "pcrf", "mme")}
        stray = [x for x in self.f if x.ints("gtpmsg") and x.outer[1] in cp]
        self.add("attach", "no GTP-U sent to a control node", not stray, f"packets={len(stray)}")
        # An ICMP error quotes the datagram it rejected: tshark flags the truncated
        # quote as malformed, but no node of ours sent a malformed packet (same
        # rule as sip() below, REVIEW-20261219-1615 finding 5).
        bad = [x.num[0] if x.num else -1 for x in self.f if x.bad and not x.ints("icmp")]
        self.add("attach", "no malformed packet", not bad, f"packets={len(bad)} first={bad[:5]}")
        keys = collections.Counter()
        for x in self.f:
            for t, s in zip(x.ints("g2"), x.ints("g2seq")):
                if t not in (1, 2):
                    keys[("GTPv2", x.outer, t, s)] += 1
            for t, s in zip(x.ints("pf"), x.ints("pfseq")):
                if t not in (1, 2):
                    keys[("PFCP", x.outer, t, s)] += 1
            if (x.sip or x.status) and x.branch:
                keys[("SIP", tuple(x.src), tuple(x.dst), tuple(x.sip), tuple(x.status), tuple(x.callid),
                      tuple(x.cseq), tuple(x.cseqm), x.branch[0])] += 1
        dup = collections.Counter(k[0] for k, n in keys.items() if n > 1)
        self.add("attach", "no GTPv2 / PFCP / SIP retransmission", not dup, f"repeated={dict(dup)}")
        known = set(self.ip.values())
        odd = set()
        for x in self.f:
            for a in x.outer:
                if a and a not in known and not self.ue(a):
                    ip = ipaddress.ip_address(a)
                    if not (ip.is_multicast or ip.is_loopback or a.endswith(".255") or a == "0.0.0.0"):
                        odd.add(a)
        self.add("attach", "only nodes of the topology talk", not odd, f"unknown={sorted(odd)[:8]}")


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("pcap")
    ap.add_argument("--topology", required=True)
    ap.add_argument("--ran", default=",".join(STAGES), help="comma list of the stages that were executed")
    ap.add_argument("--pings", type=int, default=10)
    a = ap.parse_args(argv)
    ran = [s for s in a.ran.split(",") if s]
    if set(ran) - set(STAGES):
        ap.error("unknown stage")
    with open(a.topology, encoding="utf-8") as fh:
        topo = json.load(fh)
    frames = read_pcap(a.pcap)
    rows = Checker(frames, topo, ran, a.pings).run()
    for verdict, hop, evidence in rows:
        print(f"{verdict:10}  {hop:52}  {evidence}")
    n = collections.Counter(r[0] for r in rows)
    print(f"frames={len(frames)} PASS={n['PASS']} FAIL={n['FAIL']} NOT-TESTED={n['NOT TESTED']}")
    return 0 if n["PASS"] == len(rows) else 1


if __name__ == "__main__":
    sys.exit(main())
