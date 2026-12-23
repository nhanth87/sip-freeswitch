/* Unit tests (ASan/UBSan): protocol parsing, pair validation, backend
 * selection/refusal, key wipe, sequence-number threshold, expire decode. No
 * kernel or netlink traffic is generated. */
#include "gmid.h"

#include <arpa/inet.h>
#include <linux/xfrm.h>

#include <stdio.h>
#include <string.h>

static int failed;
static int checks;

#define CHECK(c) do {                                                       \
    checks++;                                                               \
    if (!(c)) {                                                             \
        fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #c);       \
        failed++;                                                           \
    }                                                                       \
} while (0)

static gm_status_t parse_pair(const char *line, gm_pair_t *p, char *err, size_t e)
{
    char buf[512];
    char *f[GM_MAX_FIELDS];
    int n;

    snprintf(buf, sizeof(buf), "%s", line);
    n = gm_split(buf, f, GM_MAX_FIELDS);
    if (n < 1)
        return GM_ESYNTAX;
    return gm_pair_parse(f, n, p, err, e);
}

static void test_parsers(void)
{
    uint64_t u64;
    uint32_t u32, ip;
    uint8_t key[32];
    size_t n;

    CHECK(gm_parse_u64("18446744073709551615", &u64) == 0 && u64 == UINT64_MAX);
    CHECK(gm_parse_u64("18446744073709551616", &u64) == -1);
    CHECK(gm_parse_u64("-1", &u64) == -1);
    CHECK(gm_parse_u64("", &u64) == -1);
    CHECK(gm_parse_u32("4294967295", &u32) == 0 && u32 == UINT32_MAX);
    CHECK(gm_parse_u32("4294967296", &u32) == -1);
    CHECK(gm_parse_ip4("10.0.0.1", &ip) == 0 && ip == inet_addr("10.0.0.1"));
    CHECK(gm_parse_ip4("1.2.3", &ip) == -1);

    CHECK(gm_parse_hex("00112233445566778899aabbccddeeff", key, 32, &n) == 0 && n == 16);
    CHECK(key[0] == 0x00 && key[15] == 0xff);
    CHECK(gm_parse_hex("00112233445566778899aabbccddeeff00010203", key, 32, &n) == 0 && n == 20);
    CHECK(gm_parse_hex("0", key, 32, &n) == -1);       /* odd length */
    CHECK(gm_parse_hex("gg", key, 32, &n) == -1);      /* not hex */
    CHECK(gm_parse_hex("00112233445566778899aabbccddeeff000102030405060708090a0b0c0d0e0f10",
                       key, 32, &n) == -1);            /* 33 bytes > cap */
}

static void test_wipe(void)
{
    uint8_t buf[32];

    memset(buf, 0x5a, sizeof(buf));
    gm_wipe(buf, sizeof(buf));
    for (size_t i = 0; i < sizeof(buf); i++)
        CHECK(buf[i] == 0);
}

static void test_split(void)
{
    char line[128];
    char *f[8];

    snprintf(line, sizeof(line), "pair=1 src=10.0.0.1 dst=10.0.0.2");
    CHECK(gm_split(line, f, 8) == 3 && strcmp(f[0], "pair=1") == 0 &&
          strcmp(f[2], "dst=10.0.0.2") == 0);
}

static void test_pair(void)
{
    gm_pair_t p;
    char err[128] = {0};
    char line[512];

    /* Valid: AES-CBC + HMAC-SHA-1-96. */
    snprintf(line, sizeof(line),
             "pair=1 src=10.0.0.1 dst=10.0.0.2 lport=5062 rport=5063 "
             "spi_in=257 spi_out=258 ealg=aes-cbc ialg=hmac-sha-1-96 "
             "ck=00112233445566778899aabbccddeeff "
             "ik=000102030405060708090a0b0c0d0e0f10111213");
    CHECK(parse_pair(line, &p, err, sizeof(err)) == GM_OK);
    CHECK(gm_pair_validate(&p, err, sizeof(err)) == GM_OK);
    CHECK(p.ck_len == 16 && p.ik_len == 20);

    /* Valid: AES-GCM combined mode (ialg=null). */
    snprintf(line, sizeof(line),
             "pair=2 src=10.0.0.1 dst=10.0.0.3 lport=5064 rport=5065 "
             "spi_in=300 spi_out=301 ealg=aes-gcm ialg=null "
             "ck=00112233445566778899aabbccddeeff00010203");
    CHECK(parse_pair(line, &p, err, sizeof(err)) == GM_OK);
    CHECK(gm_pair_validate(&p, err, sizeof(err)) == GM_OK);
    CHECK(p.ck_len == 20 && p.ik_len == 0);

    /* Valid: integrity-only (null encryption + HMAC-SHA-1-96). */
    snprintf(line, sizeof(line),
             "pair=3 src=10.0.0.1 dst=10.0.0.4 lport=5066 rport=5067 "
             "spi_in=400 spi_out=401 ealg=null ialg=hmac-sha-1-96 "
             "ik=000102030405060708090a0b0c0d0e0f10111213");
    CHECK(parse_pair(line, &p, err, sizeof(err)) == GM_OK);
    CHECK(gm_pair_validate(&p, err, sizeof(err)) == GM_OK);

    /* Valid: integrity-only GMAC. */
    snprintf(line, sizeof(line),
             "pair=4 src=10.0.0.1 dst=10.0.0.5 lport=5068 rport=5069 "
             "spi_in=500 spi_out=501 ealg=null ialg=aes-gmac "
             "ik=00112233445566778899aabbccddeeff00010203");
    CHECK(parse_pair(line, &p, err, sizeof(err)) == GM_OK);
    CHECK(gm_pair_validate(&p, err, sizeof(err)) == GM_OK);

    /* SPI 0..255 reserved (RFC 4303 clause 2.1). */
    snprintf(line, sizeof(line),
             "pair=5 src=10.0.0.1 dst=10.0.0.6 lport=5070 rport=5071 "
             "spi_in=100 spi_out=600 ealg=aes-cbc ialg=hmac-sha-1-96 "
             "ck=00112233445566778899aabbccddeeff "
             "ik=000102030405060708090a0b0c0d0e0f10111213");
    CHECK(parse_pair(line, &p, err, sizeof(err)) == GM_OK);
    CHECK(gm_pair_validate(&p, err, sizeof(err)) == GM_ESYNTAX);

    /* spi_in == spi_out thwarts nothing: rejected (TS 33.203 7.1 note 3). */
    snprintf(line, sizeof(line),
             "pair=6 src=10.0.0.1 dst=10.0.0.7 lport=5072 rport=5073 "
             "spi_in=700 spi_out=700 ealg=aes-cbc ialg=hmac-sha-1-96 "
             "ck=00112233445566778899aabbccddeeff "
             "ik=000102030405060708090a0b0c0d0e0f10111213");
    CHECK(parse_pair(line, &p, err, sizeof(err)) == GM_OK);
    CHECK(gm_pair_validate(&p, err, sizeof(err)) == GM_ESYNTAX);

    /* aes-gcm with a separate integrity algorithm is rejected (Annex H). */
    snprintf(line, sizeof(line),
             "pair=7 src=10.0.0.1 dst=10.0.0.8 lport=5074 rport=5075 "
             "spi_in=800 spi_out=801 ealg=aes-gcm ialg=hmac-sha-1-96 "
             "ck=00112233445566778899aabbccddeeff00010203 "
             "ik=000102030405060708090a0b0c0d0e0f10111213");
    CHECK(parse_pair(line, &p, err, sizeof(err)) == GM_OK);
    CHECK(gm_pair_validate(&p, err, sizeof(err)) == GM_ESYNTAX);

    /* aes-cbc with the wrong key length is rejected. */
    snprintf(line, sizeof(line),
             "pair=8 src=10.0.0.1 dst=10.0.0.9 lport=5076 rport=5077 "
             "spi_in=900 spi_out=901 ealg=aes-cbc ialg=hmac-sha-1-96 "
             "ck=00112233445566778899aabbccddeeff00010203 "
             "ik=000102030405060708090a0b0c0d0e0f10111213");
    CHECK(parse_pair(line, &p, err, sizeof(err)) == GM_OK);
    CHECK(gm_pair_validate(&p, err, sizeof(err)) == GM_ESYNTAX);

    /* Missing required field (no dst). */
    snprintf(line, sizeof(line), "pair=9 src=10.0.0.1 lport=1 rport=2");
    CHECK(parse_pair(line, &p, err, sizeof(err)) == GM_ESYNTAX);

    /* Unknown key. */
    snprintf(line, sizeof(line), "pair=10 src=10.0.0.1 dst=10.0.0.2 bogus=1");
    CHECK(parse_pair(line, &p, err, sizeof(err)) == GM_ESYNTAX);

    /* ealg=null with a stray ck is rejected, not silently dropped. */
    snprintf(line, sizeof(line),
             "pair=11 src=10.0.0.1 dst=10.0.0.11 lport=5078 rport=5079 "
             "spi_in=1000 spi_out=1001 ealg=null ialg=hmac-sha-1-96 "
             "ck=00112233445566778899aabbccddeeff "
             "ik=000102030405060708090a0b0c0d0e0f10111213");
    CHECK(parse_pair(line, &p, err, sizeof(err)) == GM_OK);
    CHECK(gm_pair_validate(&p, err, sizeof(err)) == GM_ESYNTAX);

    /* ialg=null (aes-gcm) with a stray ik is rejected. */
    snprintf(line, sizeof(line),
             "pair=12 src=10.0.0.1 dst=10.0.0.12 lport=5080 rport=5081 "
             "spi_in=1002 spi_out=1003 ealg=aes-gcm ialg=null "
             "ck=00112233445566778899aabbccddeeff00010203 "
             "ik=000102030405060708090a0b0c0d0e0f10111213");
    CHECK(parse_pair(line, &p, err, sizeof(err)) == GM_OK);
    CHECK(gm_pair_validate(&p, err, sizeof(err)) == GM_ESYNTAX);
}

static void test_seq_near_end(void)
{
    CHECK(!gm_seq_near_end(0));
    CHECK(!gm_seq_near_end((1ULL << 32) - GM_SEQ_NEAR_END_GAP - 1));
    CHECK(gm_seq_near_end((1ULL << 32) - GM_SEQ_NEAR_END_GAP));
    CHECK(gm_seq_near_end((1ULL << 32) - 1));
}

static void test_backend(void)
{
    gm_backend_t *b;

    b = gm_backend_select("xfrm");
    CHECK(b != NULL && b->built);
    b = gm_backend_select("qat");
    CHECK(b != NULL && !b->built);
    b = gm_backend_select("dpdk");
    CHECK(b != NULL && !b->built);
    b = gm_backend_select("xfrm-offload");
    CHECK(b != NULL && !b->built && b->offload);
    b = gm_backend_select("bogus");
    CHECK(b == NULL);
}

static void test_expire_decode(void)
{
    struct xfrm_user_expire ue;
    uint32_t spi = 0;
    uint8_t hard = 0;

    memset(&ue, 0, sizeof(ue));
    ue.state.id.spi = htonl(0x1234);
    ue.hard = 1;
    xfrm_decode_expire(&ue, &spi, &hard);
    CHECK(spi == 0x1234 && hard == 1);

    memset(&ue, 0, sizeof(ue));
    ue.state.id.spi = htonl(0xabcd);
    ue.hard = 0;
    xfrm_decode_expire(&ue, &spi, &hard);
    CHECK(spi == 0xabcd && hard == 0);
}

int main(void)
{
    test_parsers();
    test_wipe();
    test_split();
    test_pair();
    test_seq_near_end();
    test_backend();
    test_expire_decode();
    if (failed != 0) {
        fprintf(stderr, "%d of %d check(s) failed\n", failed, checks);
        return 1;
    }
    printf("unit: %d checks passed\n", checks);
    return 0;
}
