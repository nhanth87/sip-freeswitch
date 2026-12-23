/* Session table, indexed PDR lookup and atomic PUT of PFCP-style rules. */
#include "upd.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define UPD_TOMB ((upd_session_t *)(uintptr_t)1)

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

void upd_tables_init(upd_ctx_t *ctx)
{
    ctx->session_cap = pow2((size_t)ctx->max_sessions * 2u + 8u);
    ctx->sessions = calloc(ctx->session_cap, sizeof(*ctx->sessions));
    ctx->index_cap = pow2((size_t)ctx->max_sessions * 4u + 128u);
    ctx->index = calloc(ctx->index_cap, sizeof(*ctx->index));
    if (ctx->sessions == NULL || ctx->index == NULL) {
        free(ctx->sessions);
        free(ctx->index);
        ctx->sessions = NULL;
        ctx->index = NULL;
    }
}

void upd_tables_free(upd_ctx_t *ctx)
{
    upd_session_flush(ctx);
    free(ctx->sessions);
    free(ctx->index);
    ctx->sessions = NULL;
    ctx->index = NULL;
}

upd_session_t *upd_session_new(uint64_t seid)
{
    upd_session_t *s = calloc(1, sizeof(*s));
    if (s != NULL)
        s->seid = seid;
    return s;
}

void upd_session_free(upd_session_t *s)
{
    upd_packet_t *p;

    if (s == NULL)
        return;
    p = s->buf_head;
    while (p != NULL) {
        upd_packet_t *next = p->next;
        free(p);
        p = next;
    }
    free(s);
}

upd_session_t *upd_session_find(upd_ctx_t *ctx, uint64_t seid)
{
    size_t i;

    if (ctx->sessions == NULL)
        return NULL;
    i = upd_hash64(seid) & (ctx->session_cap - 1);
    while (ctx->sessions[i] != NULL) {
        upd_session_t *s = ctx->sessions[i];
        if (s != UPD_TOMB && s->seid == seid)
            return s;
        i = (i + 1) & (ctx->session_cap - 1);
    }
    return NULL;
}

static void session_rehash(upd_ctx_t *ctx)
{
    upd_session_t **old = ctx->sessions;
    size_t oldcap = ctx->session_cap;
    size_t newcap = oldcap * 2;
    upd_session_t **fresh = calloc(newcap, sizeof(*fresh));

    if (fresh == NULL)
        return;
    for (size_t i = 0; i < oldcap; i++) {
        upd_session_t *s = old[i];
        size_t j;
        if (s == NULL || s == UPD_TOMB)
            continue;
        j = upd_hash64(s->seid) & (newcap - 1);
        while (fresh[j] != NULL)
            j = (j + 1) & (newcap - 1);
        fresh[j] = s;
    }
    ctx->sessions = fresh;
    ctx->session_cap = newcap;
    ctx->tombstones = 0;
    free(old);
}

static void session_unlink_slot(upd_ctx_t *ctx, uint64_t seid)
{
    size_t i = upd_hash64(seid) & (ctx->session_cap - 1);

    while (ctx->sessions[i] != NULL) {
        upd_session_t *s = ctx->sessions[i];
        if (s != UPD_TOMB && s->seid == seid) {
            ctx->sessions[i] = UPD_TOMB;
            ctx->session_count--;
            ctx->tombstones++;
            return;
        }
        i = (i + 1) & (ctx->session_cap - 1);
    }
}

/* TEID/UE index: one hash chain per key. The local address stays in the
 * entry so a wildcard (addr=0) and a specific address can be compared for
 * overlap without ever scanning the session table. */
static size_t idx_bucket(const upd_ctx_t *ctx, bool ue, uint32_t key)
{
    uint8_t b[5];

    b[0] = ue ? 1u : 0u;
    memcpy(b + 1, &key, 4);
    return upd_hash_bytes(b, sizeof(b)) & (ctx->index_cap - 1);
}

static bool addr_overlap(uint32_t a, uint32_t b)
{
    return a == b || a == 0 || b == 0;
}

static void idx_insert(upd_ctx_t *ctx, upd_session_t *s, bool ue,
                       uint32_t addr, uint32_t key, uint32_t pdr_id)
{
    upd_index_t *e = &s->idx[s->nidx++];
    size_t b = idx_bucket(ctx, ue, key);

    memset(e, 0, sizeof(*e));
    e->seid = s->seid;
    e->pdr_id = pdr_id;
    e->ue_key = ue;
    e->addr = addr;
    e->key = key;
    e->bucket = b;
    e->next = ctx->index[b];
    ctx->index[b] = e;
}

static void idx_unlink_all(upd_ctx_t *ctx, upd_session_t *s)
{
    for (unsigned i = 0; i < s->nidx; i++) {
        upd_index_t *e = &s->idx[i];
        upd_index_t **pp = &ctx->index[e->bucket];

        while (*pp != NULL && *pp != e)
            pp = &(*pp)->next;
        if (*pp == e)
            *pp = e->next;
    }
    s->nidx = 0;
}

/* A TEID may only exist once per local address, and a wildcard TEID covers
 * every local address; the same holds for a UE address across sessions and
 * inside one session. */
static bool idx_conflict(const upd_ctx_t *ctx, const upd_session_t *s,
                         uint64_t skip)
{
    for (unsigned i = 0; i < s->npdr; i++) {
        const upd_pdr_t *p = &s->pdrs[i];

        if (p->has_teid) {
            for (const upd_index_t *e = ctx->index[idx_bucket(ctx, false,
                                                              p->teid)];
                 e != NULL; e = e->next) {
                if (!e->ue_key && e->key == p->teid && e->seid != skip &&
                    addr_overlap(e->addr, p->addr))
                    return true;
            }
            for (unsigned j = 0; j < i; j++) {
                const upd_pdr_t *q = &s->pdrs[j];
                if (q->has_teid && q->teid == p->teid &&
                    addr_overlap(q->addr, p->addr))
                    return true;
            }
        }
        if (p->has_ue) {
            for (const upd_index_t *e = ctx->index[idx_bucket(ctx, true,
                                                              p->ue)];
                 e != NULL; e = e->next) {
                if (e->ue_key && e->key == p->ue && e->seid != skip)
                    return true;
            }
            /* Several PDRs of one session may share a UE address: that is
             * how dedicated bearers look (lowest prec + flow picks one). */
        }
    }
    return false;
}

static void idx_add_all(upd_ctx_t *ctx, upd_session_t *s)
{
    for (unsigned i = 0; i < s->npdr; i++) {
        const upd_pdr_t *p = &s->pdrs[i];
        if (p->has_teid)
            idx_insert(ctx, s, false, p->addr, p->teid, p->id);
        if (p->has_ue)
            idx_insert(ctx, s, true, 0, p->ue, p->id);
    }
}

static int find_kv(char **f, int n, const char *key, const char **out)
{
    for (int i = 1; i < n; i++) {
        char *eq = strchr(f[i], '=');
        if (eq == NULL)
            continue;
        if ((size_t)(eq - f[i]) == strlen(key) &&
            strncmp(f[i], key, strlen(key)) == 0) {
            *out = eq + 1;
            return 0;
        }
    }
    return -1;
}

static bool keys_allowed(char **f, int n, const char *const *allowed, size_t na)
{
    for (int i = 1; i < n; i++) {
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

static upd_status_t parse_ids(const char *s, uint32_t *out, unsigned max,
                              unsigned *count)
{
    char buf[256];
    char *p;

    if (s == NULL || strlen(s) >= sizeof(buf))
        return UPD_ESYNTAX;
    memcpy(buf, s, strlen(s) + 1);
    p = buf;
    for (;;) {
        char *comma = strchr(p, ',');
        uint32_t id;

        if (comma != NULL)
            *comma = '\0';
        if (*p == '\0' || upd_parse_u32(p, &id) != 0 || *count >= max)
            return UPD_ESYNTAX;
        for (unsigned i = 0; i < *count; i++)
            if (out[i] == id)
                return UPD_ESYNTAX;
        out[(*count)++] = id;
        if (comma == NULL)
            return UPD_OK;
        p = comma + 1;
    }
}

upd_status_t upd_parse_rule(upd_session_t *s, char *line, char *err,
                            size_t errcap)
{
    static const char *const pdr_keys[] = {"id", "prec", "src", "far", "teid",
                                           "addr", "ue", "flow", "urr", "qer"};
    static const char *const far_keys[] = {"id", "action", "teid", "addr", "sndem"};
    static const char *const urr_keys[] = {"id"};
    static const char *const qer_keys[] = {"id", "mbr_ul", "mbr_dl", "gbr_ul", "gbr_dl", "gate",
                                           "gate_ul", "gate_dl"};
    char *f[32];
    const char *v;
    int n = upd_split(line, f, 32);
    upd_status_t st = UPD_ESYNTAX;

    if (n < 1)
        goto bad;
    if (strcmp(f[0], "PDR") == 0) {
        upd_pdr_t p;
        uint64_t prec;
        if (s->npdr >= UPD_MAX_PDR) {
            err_set(err, errcap, "too many PDRs");
            return UPD_ELIMIT;
        }
        memset(&p, 0, sizeof(p));
        if (!keys_allowed(f, n, pdr_keys, sizeof(pdr_keys) / sizeof(pdr_keys[0])) ||
            find_kv(f, n, "id", &v) != 0 ||
            upd_parse_u32(v, &p.id) != 0 || find_kv(f, n, "prec", &v) != 0 ||
            upd_parse_u64(v, &prec) != 0 || prec > 1000000u ||
            find_kv(f, n, "src", &v) != 0)
            goto bad;
        p.prec = (unsigned)prec;
        if (strcmp(v, "access") == 0)
            p.src = UPD_ACCESS;
        else if (strcmp(v, "core") == 0)
            p.src = UPD_CORE;
        else
            goto bad;
        if (find_kv(f, n, "far", &v) != 0 || upd_parse_u32(v, &p.far_id) != 0)
            goto bad;
        if (find_kv(f, n, "teid", &v) == 0) {
            if (upd_parse_u32(v, &p.teid) != 0)
                goto bad;
            p.has_teid = true;
        }
        if (find_kv(f, n, "addr", &v) == 0) {
            if (!p.has_teid || upd_parse_ip4(v, &p.addr) != 0)
                goto bad; /* an address alone cannot identify a tunnel */
        }
        if (find_kv(f, n, "ue", &v) == 0) {
            if (upd_parse_ip4(v, &p.ue) != 0)
                goto bad;
            p.has_ue = true;
        }
        if (find_kv(f, n, "flow", &v) == 0) {
            if (upd_flow_parse(v, &p.flow) != 0)
                goto bad;
            p.has_flow = true;
        }
        if (find_kv(f, n, "urr", &v) == 0 &&
            parse_ids(v, p.urr_ids, UPD_MAX_URR, &p.nurr) != UPD_OK)
            goto bad;
        if (find_kv(f, n, "qer", &v) == 0 &&
            parse_ids(v, p.qer_ids, UPD_MAX_QER, &p.nqer) != UPD_OK)
            goto bad;
        s->pdrs[s->npdr++] = p;
        return UPD_OK;
    }
    if (strcmp(f[0], "FAR") == 0) {
        upd_far_t far;
        const char *act;
        bool has_teid, has_addr;

        if (s->nfar >= UPD_MAX_FAR) {
            err_set(err, errcap, "too many FARs");
            return UPD_ELIMIT;
        }
        memset(&far, 0, sizeof(far));
        if (!keys_allowed(f, n, far_keys, sizeof(far_keys) / sizeof(far_keys[0])) ||
            find_kv(f, n, "id", &v) != 0 || upd_parse_u32(v, &far.id) != 0 ||
            find_kv(f, n, "action", &v) != 0)
            goto bad;
        act = v;
        if (strcmp(act, "forw") == 0)
            far.action = UPD_FORW;
        else if (strcmp(act, "buff") == 0)
            far.action = UPD_BUFF;
        else if (strcmp(act, "drop") == 0)
            far.action = UPD_DROP;
        else
            goto bad;
        has_teid = find_kv(f, n, "teid", &v) == 0;
        if (has_teid && upd_parse_u32(v, &far.teid) != 0)
            goto bad;
        has_addr = find_kv(f, n, "addr", &v) == 0;
        if (has_addr && upd_parse_ip4(v, &far.addr) != 0)
            goto bad;
        if (has_teid != has_addr)
            goto bad;
        far.has_teid = has_teid;
        if (find_kv(f, n, "sndem", &v) == 0) {
            if (strcmp(v, "1") != 0 || !has_teid)
                goto bad;
            far.sndem = true;
        }
        s->fars[s->nfar++] = far;
        return UPD_OK;
    }
    if (strcmp(f[0], "URR") == 0) {
        upd_urr_t u;

        if (s->nurr >= UPD_MAX_URR) {
            err_set(err, errcap, "too many URRs");
            return UPD_ELIMIT;
        }
        memset(&u, 0, sizeof(u));
        if (!keys_allowed(f, n, urr_keys, sizeof(urr_keys) / sizeof(urr_keys[0])) ||
            find_kv(f, n, "id", &v) != 0 || upd_parse_u32(v, &u.id) != 0)
            goto bad;
        s->urrs[s->nurr++] = u;
        return UPD_OK;
    }
    if (strcmp(f[0], "QER") == 0) {
        upd_qer_t q;
        uint64_t mbr;

        if (s->nqer >= UPD_MAX_QER) {
            err_set(err, errcap, "too many QERs");
            return UPD_ELIMIT;
        }
        memset(&q, 0, sizeof(q));
        if (!keys_allowed(f, n, qer_keys, sizeof(qer_keys) / sizeof(qer_keys[0])) ||
            find_kv(f, n, "id", &v) != 0 || upd_parse_u32(v, &q.id) != 0)
            goto bad;
        q.gate_ul_open = true;
        q.gate_dl_open = true;
        if (find_kv(f, n, "mbr_ul", &v) == 0) {
            if (upd_parse_u64(v, &mbr) != 0 || mbr > 1000000000000ULL)
                goto bad;
            q.mbr_ul = mbr;
            q.has_mbr_ul = true;
        }
        if (find_kv(f, n, "mbr_dl", &v) == 0) {
            if (upd_parse_u64(v, &mbr) != 0 || mbr > 1000000000000ULL)
                goto bad;
            q.mbr_dl = mbr;
            q.has_mbr_dl = true;
        }
        if (find_kv(f, n, "gbr_ul", &v) == 0) {
            if (upd_parse_u64(v, &mbr) != 0 || mbr > 1000000000000ULL)
                goto bad;
            q.gbr_ul = mbr;
            q.has_gbr_ul = true;
        }
        if (find_kv(f, n, "gbr_dl", &v) == 0) {
            if (upd_parse_u64(v, &mbr) != 0 || mbr > 1000000000000ULL)
                goto bad;
            q.gbr_dl = mbr;
            q.has_gbr_dl = true;
        }
        if (find_kv(f, n, "gate", &v) == 0) {
            if (strcmp(v, "open") == 0)
                q.gate_ul_open = q.gate_dl_open = true;
            else if (strcmp(v, "closed") == 0)
                q.gate_ul_open = q.gate_dl_open = false;
            else
                goto bad;
        }
        if (find_kv(f, n, "gate_ul", &v) == 0) {
            if (strcmp(v, "open") == 0)
                q.gate_ul_open = true;
            else if (strcmp(v, "closed") == 0)
                q.gate_ul_open = false;
            else
                goto bad;
        }
        if (find_kv(f, n, "gate_dl", &v) == 0) {
            if (strcmp(v, "open") == 0)
                q.gate_dl_open = true;
            else if (strcmp(v, "closed") == 0)
                q.gate_dl_open = false;
            else
                goto bad;
        }
        s->qers[s->nqer++] = q;
        return UPD_OK;
    }
bad:
    st = UPD_ESYNTAX;
    err_set(err, errcap, "bad rule");
    return st;
}

static upd_pdr_t *find_pdr(upd_session_t *s, uint32_t id)
{
    for (unsigned i = 0; i < s->npdr; i++)
        if (s->pdrs[i].id == id)
            return &s->pdrs[i];
    return NULL;
}

static upd_far_t *find_far(upd_session_t *s, uint32_t id)
{
    for (unsigned i = 0; i < s->nfar; i++)
        if (s->fars[i].id == id)
            return &s->fars[i];
    return NULL;
}

const upd_far_t *upd_pdr_far(const upd_session_t *s, const upd_pdr_t *p)
{
    if (s == NULL || p == NULL)
        return NULL;
    for (unsigned i = 0; i < s->nfar; i++)
        if (s->fars[i].id == p->far_id)
            return &s->fars[i];
    return NULL;
}

void upd_accumulate(upd_session_t *s, const upd_pdr_t *p, size_t bytes,
                    bool uplink)
{
    for (unsigned i = 0; i < p->nurr; i++) {
        for (unsigned j = 0; j < s->nurr; j++) {
            upd_urr_t *u = &s->urrs[j];
            if (u->id != p->urr_ids[i])
                continue;
            if (uplink) {
                u->ul_bytes += bytes;
                u->ul_pkts++;
            } else {
                u->dl_bytes += bytes;
                u->dl_pkts++;
            }
        }
    }
}

void upd_session_delete(upd_ctx_t *ctx, uint64_t seid)
{
    upd_session_t *s = upd_session_find(ctx, seid);
    if (s == NULL)
        return;
    idx_unlink_all(ctx, s);
    session_unlink_slot(ctx, seid);
    upd_session_free(s);
    if (ctx->tombstones > ctx->session_cap / 4)
        session_rehash(ctx);
}

void upd_session_flush(upd_ctx_t *ctx)
{
    if (ctx->sessions == NULL)
        return;
    for (size_t i = 0; i < ctx->session_cap; i++) {
        upd_session_t *s = ctx->sessions[i];
        if (s == NULL || s == UPD_TOMB)
            continue;
        for (unsigned j = 0; j < s->nidx; j++)
            s->idx[j].next = NULL;
        upd_session_free(s);
        ctx->sessions[i] = NULL;
    }
    if (ctx->index != NULL)
        memset(ctx->index, 0, ctx->index_cap * sizeof(*ctx->index));
    ctx->session_count = 0;
    ctx->tombstones = 0;
}

static bool duplicate_ids(upd_session_t *s, char *err, size_t errcap)
{
    for (unsigned i = 0; i < s->npdr; i++)
        for (unsigned j = i + 1; j < s->npdr; j++)
            if (s->pdrs[i].id == s->pdrs[j].id)
                goto dup;
    for (unsigned i = 0; i < s->nfar; i++)
        for (unsigned j = i + 1; j < s->nfar; j++)
            if (s->fars[i].id == s->fars[j].id)
                goto dup;
    for (unsigned i = 0; i < s->nurr; i++)
        for (unsigned j = i + 1; j < s->nurr; j++)
            if (s->urrs[i].id == s->urrs[j].id)
                goto dup;
    for (unsigned i = 0; i < s->nqer; i++)
        for (unsigned j = i + 1; j < s->nqer; j++)
            if (s->qers[i].id == s->qers[j].id)
                goto dup;
    return false;
dup:
    err_set(err, errcap, "duplicate id");
    return true;
}

upd_status_t upd_session_commit(upd_ctx_t *ctx, upd_session_t *s, char *err,
                                size_t errcap)
{
    upd_session_t *old = upd_session_find(ctx, s->seid);
    struct {
        uint32_t teid, peer, local;
    } markers[UPD_MAX_FAR];
    unsigned nmarkers = 0;
    upd_packet_t *pending = NULL;
    bool requeued = false;
    uint64_t now = upd_now_ns();

    if (old == NULL && ctx->session_count >= ctx->max_sessions) {
        err_set(err, errcap, "session limit");
        return UPD_ELIMIT;
    }
    if (duplicate_ids(s, err, errcap))
        return UPD_ESYNTAX;
    for (unsigned i = 0; i < s->npdr; i++) {
        upd_pdr_t *p = &s->pdrs[i];
        upd_far_t *far = find_far(s, p->far_id);
        if (far == NULL) {
            err_set(err, errcap, "unknown far");
            return UPD_ESYNTAX;
        }
        for (unsigned j = 0; j < p->nurr; j++) {
            bool found = false;
            for (unsigned k = 0; k < s->nurr; k++)
                found |= s->urrs[k].id == p->urr_ids[j];
            if (!found) {
                err_set(err, errcap, "unknown urr");
                return UPD_ESYNTAX;
            }
        }
        for (unsigned j = 0; j < p->nqer; j++) {
            bool found = false;
            for (unsigned k = 0; k < s->nqer; k++)
                found |= s->qers[k].id == p->qer_ids[j];
            if (!found) {
                err_set(err, errcap, "unknown qer");
                return UPD_ESYNTAX;
            }
        }
        if (far->egress_addr == 0)
            far->egress_addr = p->addr != 0 ? p->addr : ctx->gtpu_addr[0];
    }
    if (idx_conflict(ctx, s, old == NULL ? UINT64_MAX : old->seid)) {
        err_set(err, errcap, "teid or ue in use");
        return UPD_ECONFLICT;
    }
    for (unsigned i = 0; i < s->nqer; i++) {
        /* A guaranteed rate above the maximum the bearer may send is an invalid QoS
         * (TS 23.401 §4.7.3: the MBR limits what can be expected of a GBR bearer). */
        if ((s->qers[i].has_gbr_ul && s->qers[i].has_mbr_ul &&
             s->qers[i].gbr_ul > s->qers[i].mbr_ul) ||
            (s->qers[i].has_gbr_dl && s->qers[i].has_mbr_dl &&
             s->qers[i].gbr_dl > s->qers[i].mbr_dl)) {
            err_set(err, errcap, "gbr exceeds mbr");
            return UPD_ESYNTAX;
        }
        upd_qer_init(&s->qers[i], s->qers[i].mbr_ul, s->qers[i].mbr_dl,
                     s->qers[i].has_mbr_ul, s->qers[i].has_mbr_dl,
                     s->qers[i].gate_ul_open, s->qers[i].gate_dl_open, now);
        if (old == NULL)
            continue;
        for (unsigned j = 0; j < old->nqer; j++) {
            if (old->qers[j].id != s->qers[i].id)
                continue;
            /* Bucket state is only meaningful for the same rate. */
            if (old->qers[j].has_mbr_ul == s->qers[i].has_mbr_ul &&
                old->qers[j].mbr_ul == s->qers[i].mbr_ul) {
                s->qers[i].tok_ul = old->qers[j].tok_ul;
                s->qers[i].last_ul_ns = old->qers[j].last_ul_ns;
            }
            if (old->qers[j].has_mbr_dl == s->qers[i].has_mbr_dl &&
                old->qers[j].mbr_dl == s->qers[i].mbr_dl) {
                s->qers[i].tok_dl = old->qers[j].tok_dl;
                s->qers[i].last_dl_ns = old->qers[j].last_dl_ns;
            }
        }
    }

    if (old != NULL) {
        /* TS 29.244 §5.3.2: End Markers only when the CP asks for them (SNDEM) together with the new F-TEID;
         * they go to the previous F-TEID of the same FAR. */
        for (unsigned i = 0; i < s->nfar; i++) {
            const upd_far_t *nf = &s->fars[i];

            for (unsigned j = 0; nf->sndem && j < old->nfar; j++) {
                const upd_far_t *prev = &old->fars[j];

                if (prev->id != nf->id || !prev->has_teid || (prev->teid == nf->teid && prev->addr == nf->addr))
                    continue;
                markers[nmarkers].teid = prev->teid;
                markers[nmarkers].peer = prev->addr;
                markers[nmarkers].local = prev->egress_addr;
                nmarkers++;
            }
            s->fars[i].sndem = false; /* a request of this PUT, not state */
        }
        pending = old->buf_head;
        old->buf_head = NULL;
        old->buf_tail = NULL;
        old->buf_count = 0;
        for (unsigned i = 0; i < s->nurr; i++) {
            for (unsigned j = 0; j < old->nurr; j++) {
                if (old->urrs[j].id == s->urrs[i].id) {
                    s->urrs[i].ul_bytes = old->urrs[j].ul_bytes;
                    s->urrs[i].dl_bytes = old->urrs[j].dl_bytes;
                    s->urrs[i].ul_pkts = old->urrs[j].ul_pkts;
                    s->urrs[i].dl_pkts = old->urrs[j].dl_pkts;
                }
            }
        }
        idx_unlink_all(ctx, old);
        session_unlink_slot(ctx, old->seid);
        upd_session_free(old);
    }

    size_t slot = upd_hash64(s->seid) & (ctx->session_cap - 1);
    while (ctx->sessions[slot] != NULL && ctx->sessions[slot] != UPD_TOMB)
        slot = (slot + 1) & (ctx->session_cap - 1);
    if (ctx->sessions[slot] == UPD_TOMB)
        ctx->tombstones--;
    ctx->session_count++;
    ctx->sessions[slot] = s;
    idx_add_all(ctx, s);

    for (unsigned m = 0; m < nmarkers; m++)
        upd_end_marker(ctx, markers[m].local, markers[m].peer,
                       markers[m].teid);

    while (pending != NULL) {
        upd_packet_t *next = pending->next;
        const upd_pdr_t *p = find_pdr(s, pending->pdr_id);
        const upd_far_t *far = p == NULL ? NULL : upd_pdr_far(s, p);

        if (far != NULL && far->action == UPD_FORW) {
            upd_egress_inner(ctx, s, p, pending->data, pending->len);
            free(pending);
        } else if (far != NULL && far->action == UPD_BUFF &&
                   s->buf_count < UPD_BUFFER_LIMIT) {
            pending->next = NULL;
            if (s->buf_tail != NULL)
                s->buf_tail->next = pending;
            else
                s->buf_head = pending;
            s->buf_tail = pending;
            s->buf_count++;
            requeued = true;
        } else {
            ctx->counters.drop_buffer++;
            free(pending);
        }
        pending = next;
    }
    /* A DDN already went out for this buffering period. */
    if (requeued)
        s->ddn_sent = true;
    return UPD_OK;
}

const upd_pdr_t *upd_select_pdr_teid(upd_ctx_t *ctx, uint32_t local,
                                     uint32_t teid, const upd_ipinfo_t *ip,
                                     upd_session_t **owner)
{
    const upd_pdr_t *best = NULL;
    size_t b = idx_bucket(ctx, false, teid);

    for (upd_index_t *e = ctx->index[b]; e != NULL; e = e->next) {
        const upd_pdr_t *p;
        upd_session_t *s;

        if (e->ue_key || e->key != teid)
            continue;
        if (e->addr != local && e->addr != 0)
            continue;
        s = upd_session_find(ctx, e->seid);
        if (s == NULL)
            continue;
        p = find_pdr(s, e->pdr_id);
        if (p == NULL || (p->has_flow && !upd_flow_match(&p->flow, ip,
                                                        p->src == UPD_ACCESS)))
            continue;
        if (best == NULL || p->prec < best->prec ||
            (p->prec == best->prec && p->id < best->id)) {
            best = p;
            if (owner != NULL)
                *owner = s;
        }
    }
    return best;
}

/* Is there any context for this tunnel endpoint (TS 29.281 §7.3.1)? */
bool upd_teid_known(upd_ctx_t *ctx, uint32_t local, uint32_t teid)
{
    for (upd_index_t *e = ctx->index[idx_bucket(ctx, false, teid)]; e != NULL; e = e->next)
        if (!e->ue_key && e->key == teid && (e->addr == local || e->addr == 0))
            return true;
    return false;
}

/* The session that sent a G-PDU to this remote F-TEID: a GTP-U Error Indication names the
 * TEID and peer address of a FAR's remote end (TS 29.281 §7.3.1), not a local PDR. */
upd_session_t *upd_session_find_by_remote(upd_ctx_t *ctx, uint32_t teid, uint32_t addr)
{
    if (ctx->sessions == NULL)
        return NULL;
    for (size_t i = 0; i < ctx->session_cap; i++) {
        upd_session_t *s = ctx->sessions[i];

        if (s == NULL || s == UPD_TOMB)
            continue;
        for (unsigned j = 0; j < s->nfar; j++)
            if (s->fars[j].has_teid && s->fars[j].teid == teid && s->fars[j].addr == addr)
                return s;
    }
    return NULL;
}

const upd_pdr_t *upd_select_pdr_ue(upd_ctx_t *ctx, uint32_t ue,
                                   const upd_ipinfo_t *ip,
                                   upd_session_t **owner)
{
    const upd_pdr_t *best = NULL;
    size_t b = idx_bucket(ctx, true, ue);

    for (upd_index_t *e = ctx->index[b]; e != NULL; e = e->next) {
        const upd_pdr_t *p;
        upd_session_t *s;

        if (!e->ue_key || e->key != ue)
            continue;
        s = upd_session_find(ctx, e->seid);
        if (s == NULL)
            continue;
        p = find_pdr(s, e->pdr_id);
        /* A packet read from SGi can only be handled by a core-side PDR. */
        if (p == NULL || p->src != UPD_CORE)
            continue;
        if (p->has_flow && !upd_flow_match(&p->flow, ip, false))
            continue;
        if (best == NULL || p->prec < best->prec ||
            (p->prec == best->prec && p->id < best->id)) {
            best = p;
            if (owner != NULL)
                *owner = s;
        }
    }
    return best;
}
