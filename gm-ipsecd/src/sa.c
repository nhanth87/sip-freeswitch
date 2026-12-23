/* SA pair table and the protocol-side parse/validate logic. Validation is
 * all-or-nothing: a pair whose second SA fails validation is rejected before
 * the kernel is touched, so neither SA is installed. */
#include "gmid.h"

#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static void err_set(char *err, size_t cap, const char *text)
{
    if (err != NULL && cap != 0)
        snprintf(err, cap, "%s", text);
}

static size_t pow2(size_t v)
{
    size_t p = 1;
    while (p < v)
        p <<= 1;
    return p;
}

void gm_tables_init(gm_ctx_t *ctx)
{
    ctx->pair_cap = pow2((size_t)ctx->max_pairs * 2u + 8u);
    ctx->pairs = calloc(ctx->pair_cap, sizeof(*ctx->pairs));
}

void gm_tables_free(gm_ctx_t *ctx)
{
    gm_pair_flush(ctx, NULL, 0);
    free(ctx->pairs);
    ctx->pairs = NULL;
}

void gm_pair_wipe_keys(gm_pair_t *p)
{
    gm_wipe(p->ck, sizeof(p->ck));
    gm_wipe(p->ik, sizeof(p->ik));
    p->ck_len = 0;
    p->ik_len = 0;
}

gm_pair_t *gm_pair_find(gm_ctx_t *ctx, uint64_t id)
{
    size_t i = gm_hash64(id) & (ctx->pair_cap - 1);

    if (ctx->pairs == NULL)
        return NULL;
    while (ctx->pairs[i].used) {
        if (ctx->pairs[i].id == id)
            return &ctx->pairs[i];
        i = (i + 1) & (ctx->pair_cap - 1);
    }
    return NULL;
}

static int find_kv(char **f, int n, const char *key, const char **out)
{
    size_t klen = strlen(key);

    for (int i = 0; i < n; i++) {
        char *eq = strchr(f[i], '=');
        if (eq == NULL)
            continue;
        if ((size_t)(eq - f[i]) == klen && strncmp(f[i], key, klen) == 0) {
            *out = eq + 1;
            return 0;
        }
    }
    return -1;
}

static bool keys_allowed(char **f, int n, const char *const *allowed, size_t na)
{
    for (int i = 0; i < n; i++) {
        char *eq = strchr(f[i], '=');
        bool ok = false;
        if (eq == NULL)
            return false;
        for (size_t j = 0; j < na; j++) {
            if ((size_t)(eq - f[i]) == strlen(allowed[j]) &&
                strncmp(f[i], allowed[j], strlen(allowed[j])) == 0) {
                ok = true;
                break;
            }
        }
        if (!ok)
            return false;
    }
    return true;
}

static bool parse_ealg(const char *v, gm_ealg_t *out)
{
    if (strcmp(v, "aes-cbc") == 0)
        *out = GM_EALG_AES_CBC;
    else if (strcmp(v, "aes-gcm") == 0)
        *out = GM_EALG_AES_GCM;
    else if (strcmp(v, "null") == 0)
        *out = GM_EALG_NULL;
    else
        return false;
    return true;
}

static bool parse_ialg(const char *v, gm_ialg_t *out)
{
    if (strcmp(v, "hmac-sha-1-96") == 0)
        *out = GM_IALG_HMAC_SHA1_96;
    else if (strcmp(v, "aes-gmac") == 0)
        *out = GM_IALG_AES_GMAC;
    else if (strcmp(v, "null") == 0)
        *out = GM_IALG_NULL;
    else
        return false;
    return true;
}

/* Parse the 'key=value' fields of an ADD/UPD/BATCH line into p. The id is
 * taken from 'pair='. */
gm_status_t gm_pair_parse(char **f, int n, gm_pair_t *p, char *err, size_t errcap)
{
    static const char *const keys[] = {"pair", "src", "dst", "lport", "rport",
                                       "spi_in", "spi_out", "ealg", "ialg",
                                       "ck", "ik"};
    const char *v;
    uint64_t u64;
    uint32_t u32;

    if (n < 1)
        goto bad;
    if (!keys_allowed(f, n, keys, sizeof(keys) / sizeof(keys[0])))
        goto bad;
    memset(p, 0, sizeof(*p));
    if (find_kv(f, n, "pair", &v) != 0 || gm_parse_u64(v, &p->id) != 0)
        goto bad;
    if (find_kv(f, n, "src", &v) != 0 || gm_parse_ip4(v, &p->local_ip) != 0)
        goto bad;
    if (find_kv(f, n, "dst", &v) != 0 || gm_parse_ip4(v, &p->remote_ip) != 0)
        goto bad;
    if (find_kv(f, n, "lport", &v) != 0 || gm_parse_u64(v, &u64) != 0 ||
        u64 == 0 || u64 > 65535)
        goto bad;
    p->local_port = (uint16_t)u64;
    if (find_kv(f, n, "rport", &v) != 0 || gm_parse_u64(v, &u64) != 0 ||
        u64 == 0 || u64 > 65535)
        goto bad;
    p->remote_port = (uint16_t)u64;
    if (find_kv(f, n, "spi_in", &v) != 0 || gm_parse_u32(v, &u32) != 0)
        goto bad;
    p->spi_in = u32;
    if (find_kv(f, n, "spi_out", &v) != 0 || gm_parse_u32(v, &u32) != 0)
        goto bad;
    p->spi_out = u32;
    if (find_kv(f, n, "ealg", &v) != 0 || !parse_ealg(v, &p->ealg))
        goto bad;
    if (find_kv(f, n, "ialg", &v) != 0 || !parse_ialg(v, &p->ialg))
        goto bad;
    if (find_kv(f, n, "ck", &v) == 0) {
        size_t nkey = 0;
        if (gm_parse_hex(v, p->ck, sizeof(p->ck), &nkey) != 0)
            goto bad;
        p->ck_len = (uint8_t)nkey;
    }
    if (find_kv(f, n, "ik", &v) == 0) {
        size_t nkey = 0;
        if (gm_parse_hex(v, p->ik, sizeof(p->ik), &nkey) != 0)
            goto bad;
        p->ik_len = (uint8_t)nkey;
    }
    return GM_OK;
bad:
    err_set(err, errcap, "bad pair");
    return GM_ESYNTAX;
}

/* TS 33.203 clause 7.1 + Annex H: validate SPI range, port, algorithm
 * combination and key lengths. */
gm_status_t gm_pair_validate(const gm_pair_t *p, char *err, size_t errcap)
{
    if (p->spi_in < GM_SPI_MIN || p->spi_out < GM_SPI_MIN) {
        err_set(err, errcap, "spi 0..255 reserved (RFC 4303 2.1)");
        return GM_ESYNTAX;
    }
    /* Clause 7.1 note 3: uplink and downlink differ at least in the SPI
     * field, which thwarts reflection attacks. */
    if (p->spi_in == p->spi_out) {
        err_set(err, errcap, "spi_in equals spi_out");
        return GM_ESYNTAX;
    }
    if (p->local_ip == p->remote_ip) {
        err_set(err, errcap, "src equals dst");
        return GM_ESYNTAX;
    }

    /* Annex H constraints and key lengths (Annex I). */
    switch (p->ealg) {
    case GM_EALG_AES_CBC:
        if (p->ialg != GM_IALG_HMAC_SHA1_96) {
            err_set(err, errcap, "aes-cbc needs hmac-sha-1-96");
            return GM_ESYNTAX;
        }
        if (p->ck_len != 16) {
            err_set(err, errcap, "aes-cbc key must be 16 bytes");
            return GM_ESYNTAX;
        }
        break;
    case GM_EALG_AES_GCM:
        if (p->ialg != GM_IALG_NULL) {
            err_set(err, errcap, "aes-gcm uses alg=null (Annex H)");
            return GM_ESYNTAX;
        }
        if (p->ck_len != 20) {
            err_set(err, errcap, "aes-gcm key+salt must be 20 bytes");
            return GM_ESYNTAX;
        }
        break;
    case GM_EALG_NULL:
        if (p->ialg != GM_IALG_HMAC_SHA1_96 && p->ialg != GM_IALG_AES_GMAC) {
            err_set(err, errcap, "no encryption and no integrity");
            return GM_ESYNTAX;
        }
        break;
    }
    if (p->ialg == GM_IALG_HMAC_SHA1_96 || p->ialg == GM_IALG_AES_GMAC) {
        if (p->ik_len != 20) {
            err_set(err, errcap, "integrity key must be 20 bytes");
            return GM_ESYNTAX;
        }
    }
    /* A "null" algorithm takes no key material; a stray key is rejected, not
     * silently dropped. */
    if (p->ealg == GM_EALG_NULL && p->ck_len != 0) {
        err_set(err, errcap, "ealg=null takes no ck");
        return GM_ESYNTAX;
    }
    if (p->ialg == GM_IALG_NULL && p->ik_len != 0) {
        err_set(err, errcap, "ialg=null takes no ik");
        return GM_ESYNTAX;
    }
    return GM_OK;
}

gm_status_t gm_pair_add(gm_ctx_t *ctx, gm_pair_t *p, char *err, size_t errcap)
{
    gm_status_t st;

    st = gm_pair_validate(p, err, errcap);
    if (st != GM_OK)
        return st;
    if (gm_pair_find(ctx, p->id) != NULL) {
        err_set(err, errcap, "pair exists");
        return GM_ECONFLICT;
    }
    if (ctx->pair_count >= ctx->max_pairs) {
        err_set(err, errcap, "pair limit");
        return GM_ELIMIT;
    }
    st = ctx->backend->add_pair(p, err, errcap);
    if (st != GM_OK)
        return st;

    size_t i = gm_hash64(p->id) & (ctx->pair_cap - 1);
    while (ctx->pairs[i].used)
        i = (i + 1) & (ctx->pair_cap - 1);
    ctx->pairs[i] = *p;
    ctx->pairs[i].used = true;
    ctx->pair_count++;
    gm_pair_wipe_keys(&ctx->pairs[i]); /* keys live only in the kernel now */
    return GM_OK;
}

gm_status_t gm_pair_update(gm_ctx_t *ctx, gm_pair_t *p, char *err, size_t errcap)
{
    gm_pair_t *old = gm_pair_find(ctx, p->id);
    gm_status_t st;

    st = gm_pair_validate(p, err, errcap);
    if (st != GM_OK)
        return st;
    if (old == NULL) {
        err_set(err, errcap, "no such pair");
        return GM_ENOTFOUND;
    }
    /* Replace: remove the old kernel objects, then add the new ones. The new
     * spec is fully validated above, so the add cannot fail on its inputs. */
    if (ctx->backend->delete_pair(old, err, errcap) != GM_OK) {
        err_set(err, errcap, "replace delete");
        return GM_EBACKEND;
    }
    st = ctx->backend->add_pair(p, err, errcap);
    if (st != GM_OK)
        return st;
    *old = *p;
    old->used = true;
    gm_pair_wipe_keys(old);
    return GM_OK;
}

gm_status_t gm_pair_delete(gm_ctx_t *ctx, uint64_t id, char *err, size_t errcap)
{
    gm_pair_t *p = gm_pair_find(ctx, id);

    if (p == NULL) {
        err_set(err, errcap, "no such pair");
        return GM_ENOTFOUND;
    }
    if (ctx->backend->delete_pair(p, err, errcap) != GM_OK) {
        err_set(err, errcap, "delete");
        return GM_EBACKEND;
    }
    gm_pair_wipe_keys(p);
    p->used = false;
    ctx->pair_count--;
    return GM_OK;
}

gm_status_t gm_pair_flush(gm_ctx_t *ctx, char *err, size_t errcap)
{
    if (ctx->backend != NULL && ctx->backend->flush(err, errcap) != GM_OK)
        return GM_EBACKEND;
    if (ctx->pairs != NULL) {
        for (size_t i = 0; i < ctx->pair_cap; i++) {
            if (ctx->pairs[i].used) {
                gm_pair_wipe_keys(&ctx->pairs[i]);
                ctx->pairs[i].used = false;
            }
        }
        ctx->pair_count = 0;
    }
    return GM_OK;
}

void gm_pair_find_by_spi(gm_ctx_t *ctx, uint32_t spi, gm_pair_t **pair, bool *outbound)
{
    *pair = NULL;
    *outbound = false;
    if (ctx->pairs == NULL)
        return;
    for (size_t i = 0; i < ctx->pair_cap; i++) {
        gm_pair_t *p = &ctx->pairs[i];
        if (!p->used)
            continue;
        if (spi == p->spi_in) {
            *pair = p;
            *outbound = false;
            return;
        }
        if (spi == p->spi_out) {
            *pair = p;
            *outbound = true;
            return;
        }
    }
}

/* RFC 4303 clause 2.2: the sender's counter must be reset before the 2^32nd
 * packet. */
bool gm_seq_near_end(uint64_t pkts)
{
    return pkts >= (1ULL << 32) - GM_SEQ_NEAR_END_GAP;
}
