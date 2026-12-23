/* Unit tests (ASan/UBSan): parsing, GTP-U decode, flow match, token bucket,
 * session index / conflict / buffering. No network traffic is generated:
 * a local UDP fd only receives queued (never flushed) GTP-U messages. */
#include "upd.h"
#include <arpa/inet.h>

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

static int failed;
static int checks;

#define CHECK(c) do {                                                       \
    checks++;                                                               \
    if (!(c)) {                                                             \
        fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #c);       \
        failed++;                                                           \
    }                                                                       \
} while (0)

static uint32_t ipv4(uint8_t a, uint8_t b, uint8_t c, uint8_t d)
{
    uint32_t v;
    uint8_t *p = (uint8_t *)&v;
    p[0] = a; p[1] = b; p[2] = c; p[3] = d;
    return v;
}

/* Inner IPv4/UDP packet, 28 bytes, ports 1234 -> 53, no payload. */
static size_t inner_packet(uint8_t *pkt, size_t cap)
{
    if (cap < 28)
        return 0;
    memset(pkt, 0, 28);
    pkt[0] = 0x45; pkt[2] = 0; pkt[3] = 28; pkt[8] = 64; pkt[9] = 17;
    memcpy(pkt + 12, (uint8_t[]){10, 9, 0, 2}, 4);
    memcpy(pkt + 16, (uint8_t[]){8, 8, 8, 8}, 4);
    pkt[20] = 0x04; pkt[21] = 0xd2; pkt[22] = 0; pkt[23] = 0x35;
    pkt[24] = 0; pkt[25] = 8;
    return 28;
}

static void test_parser(void)
{
    uint64_t u64;
    uint32_t u32, net, mask, ip;
    char line[128];
    char *f[8];
    upd_flow_t flow;

    CHECK(upd_parse_u64("18446744073709551615", &u64) == 0 && u64 == UINT64_MAX);
    CHECK(upd_parse_u64("18446744073709551616", &u64) == -1);
    CHECK(upd_parse_u64("-1", &u64) == -1);
    CHECK(upd_parse_u64("12x", &u64) == -1);
    CHECK(upd_parse_u64("", &u64) == -1);
    CHECK(upd_parse_u32("4294967295", &u32) == 0 && u32 == UINT32_MAX);
    CHECK(upd_parse_u32("4294967296", &u32) == -1);
    CHECK(upd_parse_ip4("127.0.0.1", &ip) == 0 && ip == ipv4(127, 0, 0, 1));
    CHECK(upd_parse_ip4("1.2.3", &ip) == -1);
    CHECK(upd_parse_ip4("256.1.1.1", &ip) == -1);
    CHECK(upd_parse_cidr("10.9.0.0/24", &net, &mask) == 0);
    CHECK(net == ipv4(10, 9, 0, 0) && mask == ipv4(255, 255, 255, 0));
    CHECK(upd_parse_cidr("10.9.0.0/33", &net, &mask) == -1);
    CHECK(upd_parse_cidr("10.9.0.0", &net, &mask) == -1);

    snprintf(line, sizeof(line), "PDR id=1 prec=2 src=access far=3");
    CHECK(upd_split(line, f, 8) == 5 && strcmp(f[0], "PDR") == 0 &&
          strcmp(f[2], "prec=2") == 0);

    CHECK(upd_flow_parse("17,8.8.8.0/24,50-60,1200-1300", &flow) == 0);
    CHECK(flow.proto == 17 && !flow.remote.any && !flow.rport_any);
    CHECK(upd_flow_parse("17,8.8.8.0/24,10.64.0.0/24,53-53,1234-1234", &flow) == 0 &&
          !flow.local.any);
    CHECK(upd_flow_parse("any,any,any,any", &flow) == 0 && flow.proto == -1);
    CHECK(upd_flow_parse("17,any,any", &flow) == -1);
    CHECK(upd_flow_parse("999,any,any,any", &flow) == -1);
    CHECK(upd_flow_parse("17,any,60-50,any", &flow) == -1);
    CHECK(upd_flow_parse("17,any,70000-70001,any", &flow) == -1);
    /* An over-long range must be rejected, not silently truncated. */
    CHECK(upd_flow_parse("17,any,1-2,"
                         "123456789012345678901234567890123456789", &flow) == -1);
}

static void test_gtpu(void)
{
    uint8_t buf[128] = {0};
    upd_gtpu_t g;
    size_t n;

    buf[0] = 0x30; buf[1] = 255; buf[2] = 0; buf[3] = 20;
    buf[4] = 1; buf[5] = 2; buf[6] = 3; buf[7] = 4;
    CHECK(upd_gtpu_decode(buf, 28, &g) == 0);
    CHECK(g.type == 255 && g.teid == 0x01020304u && g.payload_len == 20 &&
          g.payload == buf + 8 && !g.has_seq);
    CHECK(upd_gtpu_decode(buf, 7, &g) == -1);
    CHECK(upd_gtpu_decode(buf, 27, &g) == -1);
    buf[0] = 0x70;
    CHECK(upd_gtpu_decode(buf, 28, &g) == -1);
    buf[0] = 0x20; /* version 1 but PT=0 */
    CHECK(upd_gtpu_decode(buf, 28, &g) == -1);

    /* Sequence number present (TS 29.281 §5.1). */
    memset(buf, 0, sizeof(buf));
    buf[0] = 0x32; buf[1] = 255; buf[3] = 24;
    buf[8] = 0x12; buf[9] = 0x34; buf[10] = 0; buf[11] = 0;
    CHECK(upd_gtpu_decode(buf, 32, &g) == 0 && g.has_seq &&
          g.seq == 0x1234 && g.payload_len == 20 && g.payload == buf + 12);
    CHECK(upd_gtpu_decode(buf, 31, &g) == -1);

    /* §5.1: without the E flag octet 12 is not evaluated, whatever it holds. */
    buf[11] = 0x85;
    CHECK(upd_gtpu_decode(buf, 32, &g) == 0 && g.payload == buf + 12 && !g.unsupported_ext);
    /* §5.1: without the S flag the sequence number is not evaluated. */
    buf[0] = 0x31; buf[11] = 0;
    CHECK(upd_gtpu_decode(buf, 32, &g) == 0 && !g.has_seq);

    /* Figure 5.2.1-1: length octet, content, and the NEXT type in the LAST octet (8-octet header here). */
    memset(buf, 0, sizeof(buf));
    buf[0] = 0x34; buf[1] = 255; buf[3] = 4 + 8 + 4 + 20; /* E flag only */
    buf[11] = 0x40;                     /* UDP Port: comprehension not required */
    buf[12] = 2; buf[13] = 0x77; buf[19] = 0x20;
    buf[20] = 1; buf[21] = 0x66; buf[22] = 0x66; buf[23] = 0;
    CHECK(upd_gtpu_decode(buf, 8 + 4 + 8 + 4 + 20, &g) == 0);
    CHECK(g.payload_len == 20 && g.payload == buf + 24 && !g.unsupported_ext);
    /* Figure 5.2.1-2: bit 8 of the type = comprehension required by the endpoint. */
    buf[19] = 0x85;
    CHECK(upd_gtpu_decode(buf, 8 + 4 + 8 + 4 + 20, &g) == 0 && g.unsupported_ext);
    buf[19] = 0x20;
    /* Longer than the datagram, zero length, truncated. */
    buf[20] = 15;
    CHECK(upd_gtpu_decode(buf, 8 + 4 + 8 + 4 + 20, &g) == -1);
    buf[20] = 0;
    CHECK(upd_gtpu_decode(buf, 8 + 4 + 8 + 4 + 20, &g) == -1);
    buf[20] = 1; buf[3] = 4 + 8 + 2;
    CHECK(upd_gtpu_decode(buf, 8 + 4 + 8 + 2, &g) == -1);

    /* Every prefix of a valid packet must be rejected, never read past. */
    memset(buf, 0, sizeof(buf));
    buf[0] = 0x32; buf[1] = 255; buf[3] = 12;
    buf[8] = 0; buf[9] = 7; buf[10] = 0; buf[11] = 0;
    for (size_t cut = 0; cut < 20; cut++)
        CHECK(upd_gtpu_decode(buf, cut, &g) == -1);

    {
        /* Golden octets from Figures 5.1-1, 8.2-1, 8.3-1, 8.4-1, 8.5-1 and Table 6.1-1. */
        static const uint8_t echo[] = {0x32, 2, 0, 6, 0, 0, 0, 0, 0x43, 0x21, 0, 0, 14, 0};
        static const uint8_t err[] = {0x32, 26, 0, 16, 0, 0, 0, 0, 0, 0, 0, 0,
                                      16, 0xde, 0xad, 0xbe, 0xef, 133, 0, 4, 127, 0, 0, 9};
        static const uint8_t ext[] = {0x32, 31, 0, 6, 0, 0, 0, 0, 0, 0, 0, 0, 141, 0};

        n = upd_gtpu_echo_response(buf, sizeof(buf), &(upd_gtpu_t){.teid = 1, .has_seq = true, .seq = 0x4321});
        CHECK(n == sizeof(echo) && memcmp(buf, echo, n) == 0);
        n = upd_gtpu_error_ind(buf, sizeof(buf), 0xdeadbeefu, inet_addr("127.0.0.9"));
        CHECK(n == sizeof(err) && memcmp(buf, err, n) == 0);
        n = upd_gtpu_ext_notification(buf, sizeof(buf));
        CHECK(n == sizeof(ext) && memcmp(buf, ext, n) == 0);

        {
            /* §7.3.1 / §8.3 / §8.4: the Error Indication's TEID Data I and GTP-U Peer Address. */
            upd_gtpu_t g;
            uint32_t teid = 0, peer = 0;

            CHECK(upd_gtpu_decode(err, sizeof(err), &g) == 0);
            CHECK(upd_gtpu_parse_error_ind(&g, &teid, &peer) == 0);
            CHECK(teid == 0xdeadbeefu && peer == inet_addr("127.0.0.9"));
            CHECK(upd_gtpu_parse_error_ind(&g, &teid, NULL) == -1);
            /* A G-PDU payload is not an Error Indication. */
            CHECK(upd_gtpu_decode(echo, sizeof(echo), &g) == 0);
            CHECK(upd_gtpu_parse_error_ind(&g, &teid, &peer) == -1);
            /* Truncated peer address: the TLV length says 4 but only two octets follow. */
            {
                uint8_t cut[sizeof(err) - 2];
                memcpy(cut, err, sizeof(cut));
                cut[3] = (uint8_t)(sizeof(cut) - 8);
                CHECK(upd_gtpu_decode(cut, sizeof(cut), &g) == 0);
                CHECK(upd_gtpu_parse_error_ind(&g, &teid, &peer) == -1);
            }
            /* Peer Address length other than 4 (IPv6 here) is not supported by this IPv4 UP. */
            {
                uint8_t v6[sizeof(err) + 12];
                memcpy(v6, err, sizeof(err));
                v6[19] = 16;
                v6[3] = (uint8_t)(sizeof(err) - 8 + 12);
                memset(v6 + sizeof(err), 0, 12);
                CHECK(upd_gtpu_decode(v6, sizeof(v6), &g) == 0);
                CHECK(upd_gtpu_parse_error_ind(&g, &teid, &peer) == -1);
            }
        }
    }
}

static void test_flow(void)
{
    uint8_t pkt[32];
    upd_ipinfo_t ip, ip_frag;
    upd_flow_t f;

    CHECK(inner_packet(pkt, sizeof(pkt)) == 28);
    CHECK(upd_ip4_info(pkt, 28, &ip) == 0 && ip.proto == 17 &&
          ip.src == ipv4(10, 9, 0, 2) && ip.dst == ipv4(8, 8, 8, 8) &&
          ip.sport == 1234 && ip.dport == 53 && ip.has_ports && ip.len == 28);
    pkt[3] = 40;
    CHECK(upd_ip4_info(pkt, 28, &ip) == -1);
    pkt[3] = 28; pkt[0] = 0x65;
    CHECK(upd_ip4_info(pkt, 28, &ip) == -1);
    pkt[0] = 0x45; pkt[6] = 0x20; /* MF, offset 0: ports still present */
    CHECK(upd_ip4_info(pkt, 28, &ip) == 0 && ip.has_ports);
    pkt[6] = 0; pkt[7] = 1; /* offset 1: ports unavailable */
    CHECK(upd_ip4_info(pkt, 28, &ip) == 0 && !ip.has_ports);
    pkt[7] = 0;
    CHECK(upd_ip4_info(pkt, 28, &ip) == 0 && ip.has_ports);

    CHECK(upd_flow_parse("any,any,any,any", &f) == 0);
    CHECK(upd_flow_match(&f, &ip, true) && upd_flow_match(&f, &ip, false));
    CHECK(upd_flow_parse("17,8.8.8.0/24,50-60,1200-1300", &f) == 0);
    CHECK(upd_flow_match(&f, &ip, true));
    CHECK(!upd_flow_match(&f, &ip, false));
    CHECK(upd_flow_parse("17,10.9.0.0/24,1234-1234,53-53", &f) == 0);
    CHECK(upd_flow_match(&f, &ip, false) && !upd_flow_match(&f, &ip, true));
    CHECK(upd_flow_parse("17,any,54-60,any", &f) == 0);
    CHECK(!upd_flow_match(&f, &ip, true));
    CHECK(upd_flow_parse("6,any,any,any", &f) == 0);
    CHECK(!upd_flow_match(&f, &ip, true));
    CHECK(upd_flow_parse("17,any,50-60,any", &f) == 0 &&
          upd_flow_match(&f, &ip, true));
    {
        upd_ipinfo_t downlink = ip;
        upd_ipinfo_t uplink = ip;
        downlink.src = ipv4(8, 8, 8, 8);
        downlink.dst = ipv4(10, 64, 0, 2);
        downlink.sport = 53;
        downlink.dport = 1234;
        uplink.src = ipv4(10, 64, 0, 2);
        uplink.dst = ipv4(8, 8, 8, 8);
        uplink.sport = 1234;
        uplink.dport = 53;
        CHECK(upd_flow_parse("17,8.8.8.0/24,10.64.0.0/24,53-53,1234-1234", &f) == 0);
        CHECK(upd_flow_match(&f, &downlink, false));
        CHECK(upd_flow_match(&f, &uplink, true));
    }
    ip_frag = ip;
    ip_frag.has_ports = false;
    CHECK(!upd_flow_match(&f, &ip_frag, true)); /* no ports on a later fragment */
}

static void test_qer(void)
{
    upd_qer_t q;

    memset(&q, 0, sizeof(q));
    upd_qer_init(&q, 8000, 4000, true, true, true, true, 0);
    CHECK(upd_qer_allow(&q, true, 1000, 0));
    CHECK(!upd_qer_allow(&q, true, 1, 0));
    CHECK(upd_qer_allow(&q, true, 1, 1000000000ULL));
    CHECK(upd_qer_allow(&q, false, 500, 0));
    CHECK(!upd_qer_allow(&q, false, 1, 0));
    CHECK(upd_qer_allow(&q, false, 1, 1000000000ULL));

    /* Each direction has its own clock: a downlink call must not steal
     * uplink refill time. */
    memset(&q, 0, sizeof(q));
    upd_qer_init(&q, 8000, 8000, true, true, true, true, 0);
    CHECK(upd_qer_allow(&q, true, 1000, 0));
    CHECK(upd_qer_allow(&q, false, 1000, 500000000ULL));
    CHECK(upd_qer_allow(&q, true, 1000, 1000000000ULL));

    memset(&q, 0, sizeof(q));
    upd_qer_init(&q, 8000, 8000, true, true, true, false, 0);
    CHECK(upd_qer_allow(&q, true, 1, 0) && !upd_qer_allow(&q, false, 1, 0));

    memset(&q, 0, sizeof(q));
    upd_qer_init(&q, 0, 0, false, false, true, true, 0);
    CHECK(upd_qer_allow(&q, true, 100000, 0));

    memset(&q, 0, sizeof(q));
    upd_qer_init(&q, 1000000000000ULL, 0, true, false, true, true, 0);
    CHECK(upd_qer_allow(&q, true, 1000, 1000000000ULL));
    upd_qer_init(&q, 0, 0, true, false, true, true, 0);
    CHECK(!upd_qer_allow(&q, true, 1, 0)); /* present MBR=0 differs from absent MBR */
}

static void rule(upd_session_t *s, const char *text)
{
    char buf[256];
    char err[64];

    snprintf(buf, sizeof(buf), "%s", text);
    CHECK(upd_parse_rule(s, buf, err, sizeof(err)) == UPD_OK);
}

static void test_rules(void)
{
    upd_session_t *s = upd_session_new(9);
    char line[256], err[64];

    CHECK(s != NULL);
    snprintf(line, sizeof(line), "PDR id=1 prec=1 src=access far=1");
    CHECK(upd_parse_rule(s, line, err, sizeof(err)) == UPD_OK);
    snprintf(line, sizeof(line), "PDR id=2 prec=1 src=sideways far=1");
    CHECK(upd_parse_rule(s, line, err, sizeof(err)) == UPD_ESYNTAX);
    snprintf(line, sizeof(line),
             "PDR id=2 prec=1 src=core far=1 addr=1.2.3.4");
    CHECK(upd_parse_rule(s, line, err, sizeof(err)) == UPD_ESYNTAX);
    snprintf(line, sizeof(line), "PDR id=2 prec=1 src=core far=1 bogus=2");
    CHECK(upd_parse_rule(s, line, err, sizeof(err)) == UPD_ESYNTAX);
    snprintf(line, sizeof(line), "FAR id=1 action=sideways");
    CHECK(upd_parse_rule(s, line, err, sizeof(err)) == UPD_ESYNTAX);
    snprintf(line, sizeof(line), "FAR id=1 action=forw teid=1");
    CHECK(upd_parse_rule(s, line, err, sizeof(err)) == UPD_ESYNTAX);
    snprintf(line, sizeof(line), "QER id=1 gate=maybe");
    CHECK(upd_parse_rule(s, line, err, sizeof(err)) == UPD_ESYNTAX);
    snprintf(line, sizeof(line),
             "QER id=3 gate_ul=closed gate_dl=open mbr_ul=0 mbr_dl=500000");
    CHECK(upd_parse_rule(s, line, err, sizeof(err)) == UPD_OK);
    CHECK(!s->qers[0].gate_ul_open && s->qers[0].gate_dl_open &&
          s->qers[0].has_mbr_ul && s->qers[0].mbr_ul == 0 &&
          s->qers[0].has_mbr_dl && s->qers[0].mbr_dl == 500000);
    snprintf(line, sizeof(line),
             "QER id=4 mbr_ul=1000 mbr_dl=2000 gbr_ul=500 gbr_dl=1000");
    CHECK(upd_parse_rule(s, line, err, sizeof(err)) == UPD_OK);
    CHECK(s->qers[1].has_gbr_ul && s->qers[1].gbr_ul == 500 &&
          s->qers[1].has_gbr_dl && s->qers[1].gbr_dl == 1000);
    snprintf(line, sizeof(line), "PDR id=3 prec=1 src=access far=1 urr=1,1");
    CHECK(upd_parse_rule(s, line, err, sizeof(err)) == UPD_ESYNTAX);
    snprintf(line, sizeof(line), "PDR id=3 prec=1 src=access far=1 urr=1,");
    CHECK(upd_parse_rule(s, line, err, sizeof(err)) == UPD_ESYNTAX);
    snprintf(line, sizeof(line), "PDR id=3 prec=1 src=access far=1 urr=");
    CHECK(upd_parse_rule(s, line, err, sizeof(err)) == UPD_ESYNTAX);
    for (unsigned i = 0; i < UPD_MAX_URR; i++) {
        snprintf(line, sizeof(line), "URR id=%u", i);
        CHECK(upd_parse_rule(s, line, err, sizeof(err)) == UPD_OK);
    }
    snprintf(line, sizeof(line), "URR id=99");
    CHECK(upd_parse_rule(s, line, err, sizeof(err)) == UPD_ELIMIT);
    upd_session_free(s);
}

static void test_session(void)
{
    upd_ctx_t ctx;
    upd_session_t *s, *c, *owner;
    upd_ipinfo_t ip;
    const upd_pdr_t *p;
    uint8_t inner[28];
    char err[64];
    int fd;

    memset(&ctx, 0, sizeof(ctx));
    for (unsigned i = 0; i < UPD_MAX_GTPU_ADDRS; i++)
        ctx.udp_fd[i] = -1;
    ctx.epfd = -1;
    ctx.ctl_fd = -1;
    ctx.tun_fd = -1;
    ctx.max_sessions = 8;
    ctx.ngtpu = 1;
    ctx.gtpu_addr[0] = ipv4(127, 0, 0, 1);
    upd_tables_init(&ctx);
    CHECK(ctx.sessions != NULL && ctx.index != NULL);

    inner_packet(inner, sizeof(inner));
    memset(&ip, 0, sizeof(ip));
    ip.proto = 17;
    ip.src = ipv4(10, 9, 0, 2);
    ip.dst = ipv4(8, 8, 8, 8);
    ip.has_ports = true;
    ip.sport = 1234;
    ip.dport = 53;
    ip.len = 28;

    s = upd_session_new(1);
    rule(s, "PDR id=1 prec=10 src=access far=1 teid=100 addr=127.0.0.1 "
            "ue=10.0.0.2 urr=1 qer=1");
    rule(s, "PDR id=2 prec=20 src=core far=1 ue=10.0.0.2");
    rule(s, "FAR id=1 action=buff");
    rule(s, "URR id=1");
    rule(s, "QER id=1 gate=open");
    CHECK(upd_session_commit(&ctx, s, err, sizeof(err)) == UPD_OK);
    CHECK(upd_session_find(&ctx, 1) == s);
    CHECK(ctx.session_count == 1);

    owner = NULL;
    p = upd_select_pdr_teid(&ctx, ctx.gtpu_addr[0], 100, &ip, &owner);
    CHECK(p == &s->pdrs[0] && owner == s);
    p = upd_select_pdr_teid(&ctx, ipv4(127, 0, 0, 9), 100, &ip, &owner);
    CHECK(p == NULL); /* the PDR is bound to 127.0.0.1 */
    p = upd_select_pdr_ue(&ctx, ipv4(10, 0, 0, 2), &ip, &owner);
    CHECK(p == &s->pdrs[1] && owner == s); /* core-side PDR wins from SGi */
    p = upd_select_pdr_teid(&ctx, ctx.gtpu_addr[0], 999, &ip, &owner);
    CHECK(p == NULL);

    /* Same TEID and address in another session: CONFLICT. */
    c = upd_session_new(2);
    rule(c, "PDR id=1 prec=1 src=access far=1 teid=100 addr=127.0.0.1");
    rule(c, "FAR id=1 action=drop");
    CHECK(upd_session_commit(&ctx, c, err, sizeof(err)) == UPD_ECONFLICT);
    upd_session_free(c);

    /* A wildcard TEID overlaps every local address: CONFLICT too. */
    c = upd_session_new(2);
    rule(c, "PDR id=1 prec=1 src=access far=1 teid=100");
    rule(c, "FAR id=1 action=drop");
    CHECK(upd_session_commit(&ctx, c, err, sizeof(err)) == UPD_ECONFLICT);
    upd_session_free(c);

    /* A different TEID and UE is accepted. */
    c = upd_session_new(2);
    rule(c, "PDR id=1 prec=1 src=core far=1 teid=200 addr=127.0.0.1 "
            "ue=10.0.0.3");
    rule(c, "FAR id=1 action=drop");
    CHECK(upd_session_commit(&ctx, c, err, sizeof(err)) == UPD_OK);

    /* The same UE address in another session: CONFLICT. */
    c = upd_session_new(3);
    rule(c, "PDR id=1 prec=1 src=core far=1 ue=10.0.0.3");
    rule(c, "FAR id=1 action=drop");
    CHECK(upd_session_commit(&ctx, c, err, sizeof(err)) == UPD_ECONFLICT);
    upd_session_free(c);

    /* Duplicate ids inside one session: SYNTAX. */
    c = upd_session_new(3);
    rule(c, "PDR id=1 prec=1 src=access far=1 teid=400");
    rule(c, "PDR id=1 prec=2 src=access far=1 teid=401");
    rule(c, "FAR id=1 action=drop");
    CHECK(upd_session_commit(&ctx, c, err, sizeof(err)) == UPD_ESYNTAX);
    upd_session_free(c);

    /* Uplink buffering: no DDN; downlink buffering: DDN once. */
    upd_forward_inner(&ctx, s, &s->pdrs[0], inner, sizeof(inner));
    CHECK(s->buf_count == 1 && !s->ddn_sent);
    upd_forward_inner(&ctx, s, &s->pdrs[1], inner, sizeof(inner));
    upd_forward_inner(&ctx, s, &s->pdrs[1], inner, sizeof(inner));
    CHECK(s->buf_count == 3 && s->ddn_sent);

    /* URR counters survive a PUT that keeps the URR id. */
    upd_accumulate(s, &s->pdrs[0], 28, true);
    CHECK(s->urrs[0].ul_bytes == 28 && s->urrs[0].ul_pkts == 1);

    fd = socket(AF_INET, SOCK_DGRAM, 0);
    CHECK(fd >= 0);
    ctx.udp_fd[0] = fd;

    /* PUT: FAR becomes forw with a TEID: buffered packets flush in order. */
    c = upd_session_new(1);
    rule(c, "PDR id=1 prec=10 src=access far=1 teid=100 addr=127.0.0.1 "
            "ue=10.0.0.2 urr=1 qer=1");
    rule(c, "PDR id=2 prec=20 src=core far=1 ue=10.0.0.2");
    rule(c, "FAR id=1 action=forw teid=300 addr=127.0.0.5");
    rule(c, "URR id=1");
    rule(c, "QER id=1 gate=open");
    CHECK(upd_session_commit(&ctx, c, err, sizeof(err)) == UPD_OK);
    CHECK(ctx.udp_out[0].n == 3); /* three buffered packets, in order */
    CHECK(ctx.udp_out[0].data[0][1] == 255 && ctx.udp_out[0].data[0][7] == 44);
    CHECK(ctx.udp_out[0].data[1][7] == 44 && ctx.udp_out[0].data[2][7] == 44);
    CHECK(memcmp(ctx.udp_out[0].data[1] + 8, inner, sizeof(inner)) == 0);
    /* Counters survive the PUT and the flushed packet is counted too. */
    CHECK(upd_session_find(&ctx, 1)->urrs[0].ul_bytes == 56);
    CHECK(upd_session_find(&ctx, 1)->urrs[0].dl_bytes == 0);

    /* TS 29.244 §5.3.2: End Marker (type 254, TS 29.281 Table 6.1-1) to the old F-TEID, only with SNDEM. */
    c = upd_session_new(1);
    rule(c, "PDR id=1 prec=10 src=access far=1 teid=100 addr=127.0.0.1 "
            "ue=10.0.0.2 urr=1 qer=1");
    rule(c, "PDR id=2 prec=20 src=core far=1 ue=10.0.0.2");
    rule(c, "FAR id=1 action=forw teid=301 addr=127.0.0.5 sndem=1");
    rule(c, "URR id=1");
    rule(c, "QER id=1 gate=open");
    CHECK(upd_session_commit(&ctx, c, err, sizeof(err)) == UPD_OK);
    CHECK(ctx.udp_out[0].n == 4);
    CHECK(ctx.udp_out[0].data[3][1] == 254 && ctx.udp_out[0].data[3][7] == 44);

    /* QER gate closed drops and counts; MBR is a token bucket. */
    c = upd_session_new(1);
    rule(c, "PDR id=1 prec=10 src=access far=1 teid=100 addr=127.0.0.1 "
            "ue=10.0.0.2 qer=1");
    rule(c, "FAR id=1 action=forw teid=301 addr=127.0.0.5");
    rule(c, "QER id=1 gate=closed");
    CHECK(upd_session_commit(&ctx, c, err, sizeof(err)) == UPD_OK);
    upd_forward_inner(&ctx, upd_session_find(&ctx, 1),
                      &upd_session_find(&ctx, 1)->pdrs[0], inner,
                      sizeof(inner));
    CHECK(ctx.counters.drop_gate == 1);

    c = upd_session_new(1);
    rule(c, "PDR id=1 prec=10 src=access far=1 teid=100 addr=127.0.0.1 "
            "ue=10.0.0.2 qer=1");
    rule(c, "FAR id=1 action=forw teid=301 addr=127.0.0.5");
    rule(c, "QER id=1 mbr_ul=8");
    CHECK(upd_session_commit(&ctx, c, err, sizeof(err)) == UPD_OK);
    s = upd_session_find(&ctx, 1);
    upd_forward_inner(&ctx, s, &s->pdrs[0], inner, 1);
    upd_forward_inner(&ctx, s, &s->pdrs[0], inner, 1);
    CHECK(ctx.counters.drop_mbr == 1);

    /* GBR is kept for the session and validated against the MBR, but only MBR is policed. */
    c = upd_session_new(1);
    rule(c, "PDR id=1 prec=10 src=access far=1 teid=100 addr=127.0.0.1 "
            "ue=10.0.0.2 qer=1");
    rule(c, "FAR id=1 action=forw teid=301 addr=127.0.0.5");
    rule(c, "QER id=1 mbr_ul=1000 gbr_ul=500");
    CHECK(upd_session_commit(&ctx, c, err, sizeof(err)) == UPD_OK);
    CHECK(upd_session_find(&ctx, 1)->qers[0].gbr_ul == 500);

    c = upd_session_new(1);
    rule(c, "PDR id=1 prec=10 src=access far=1 teid=100 addr=127.0.0.1 "
            "ue=10.0.0.2 qer=1");
    rule(c, "FAR id=1 action=forw teid=301 addr=127.0.0.5");
    rule(c, "QER id=1 mbr_ul=1000 gbr_ul=2000");
    CHECK(upd_session_commit(&ctx, c, err, sizeof(err)) == UPD_ESYNTAX);
    CHECK(strstr(err, "gbr exceeds mbr") != NULL);
    upd_session_free(c);
    c = NULL;

    /* The session limit is enforced on new SEIDs, not on replace. */
    for (unsigned i = 3; i <= 8; i++) {
        c = upd_session_new(i);
        char text[128];
        snprintf(text, sizeof(text), "PDR id=1 prec=1 src=access far=1 "
                 "teid=%u", 1000 + i);
        rule(c, text);
        rule(c, "FAR id=1 action=drop");
        CHECK(upd_session_commit(&ctx, c, err, sizeof(err)) == UPD_OK);
    }
    c = upd_session_new(9);
    rule(c, "PDR id=1 prec=1 src=access far=1 teid=2000");
    rule(c, "FAR id=1 action=drop");
    CHECK(upd_session_commit(&ctx, c, err, sizeof(err)) == UPD_ELIMIT);
    upd_session_free(c);

    close(fd);
    ctx.udp_fd[0] = -1;
    upd_tables_free(&ctx);
    CHECK(ctx.sessions == NULL && ctx.index == NULL);
}

static void test_fuzz(void)
{
    /* Deterministic pseudo-random input: ASan/UBSan prove no read goes past
     * the datagram for any length or content. */
    uint8_t buf[80];
    uint32_t seed = 0x12345678u;
    uint32_t net, mask;
    upd_gtpu_t g;
    upd_ipinfo_t ip;
    upd_flow_t f;
    char text[40];

    for (unsigned n = 0; n < 20000; n++) {
        size_t len;
        seed = seed * 1103515245u + 12345u;
        len = (seed >> 16) % sizeof(buf);
        for (size_t i = 0; i < len; i++) {
            seed = seed * 1103515245u + 12345u;
            buf[i] = (uint8_t)(seed >> 16);
        }
        (void)upd_gtpu_decode(buf, len, &g);
        (void)upd_ip4_info(buf, len, &ip);
        if (len < sizeof(text)) {
            memcpy(text, buf, len);
            text[len] = '\0';
            (void)upd_flow_parse(text, &f);
            (void)upd_parse_cidr(text, &net, &mask);
        }
    }
}

int main(void)
{
    test_parser();
    test_gtpu();
    test_flow();
    test_qer();
    test_rules();
    test_session();
    test_fuzz();
    if (failed != 0) {
        fprintf(stderr, "%d of %d check(s) failed\n", failed, checks);
        return 1;
    }
    printf("unit: %d checks passed\n", checks);
    return 0;
}
