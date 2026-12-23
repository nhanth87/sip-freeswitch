/* xfrm backend: programs the kernel SAD/SPD over NETLINK_XFRM with libmnl.
 *
 * Kernel netlink structure (system headers linux/xfrm.h, not a 3GPP text) —
 * noted in REPORT. The request payload for each message type is the matching
 * "xfrm_user*" struct laid directly after the nlmsghdr, with the algorithm /
 * template attributes following (verified against `ip xfrm` on the wire):
 *
 *   XFRM_MSG_NEWSA      struct xfrm_usersa_info      + XFRMA_ALG_*
 *   XFRM_MSG_DELSA      struct xfrm_usersa_id
 *   XFRM_MSG_NEWPOLICY  struct xfrm_userpolicy_info  + XFRMA_TMPL
 *   XFRM_MSG_DELPOLICY  struct xfrm_userpolicy_id
 *   XFRM_MSG_FLUSHSA    struct xfrm_usersa_flush
 *   XFRM_MSG_FLUSHPOLICY (no payload)
 *   XFRM_MSG_GETSA      struct xfrm_usersa_id  (filter)  -> NEWSA dump replies
 *   XFRM_MSG_GETPOLICY  (no payload)                     -> NEWPOLICY dump replies
 *   XFRM_MSG_EXPIRE     struct xfrm_user_expire (notification, multicast)
 */
#include "gmid.h"

#include <errno.h>
#include <stdio.h>
#include <string.h>

#include <libmnl/libmnl.h>
#include <linux/netlink.h>
#include <linux/xfrm.h>

#define GM_NLBUF 8192

static struct mnl_socket *g_sock; /* request/response */
static struct mnl_socket *g_mon;  /* multicast (expire), or NULL */
static unsigned g_seq;

static void err_set(char *err, size_t cap, const char *text)
{
    if (err != NULL && cap != 0)
        snprintf(err, cap, "%s", text);
}

static gm_status_t xfrm_result(int rc, char *err, size_t errcap, const char *what)
{
    if (rc == 0)
        return GM_OK;
    if (err != NULL && errcap != 0)
        snprintf(err, errcap, "%s: %s", what, strerror(errno));
    if (errno == EEXIST)
        return GM_ECONFLICT;
    return GM_EBACKEND;
}

static void put_crypt(struct nlmsghdr *nlh, const uint8_t *key, size_t klen)
{
    uint8_t b[sizeof(struct xfrm_algo) + GM_KEYLEN_MAX];
    struct xfrm_algo *a = (struct xfrm_algo *)b;

    memset(b, 0, sizeof(b));
    snprintf(a->alg_name, sizeof(a->alg_name), "cbc(aes)");
    a->alg_key_len = (unsigned)(klen * 8);
    memcpy(a->alg_key, key, klen);
    mnl_attr_put(nlh, XFRMA_ALG_CRYPT, sizeof(struct xfrm_algo) + klen, b);
}

static void put_auth(struct nlmsghdr *nlh, const uint8_t *key, size_t klen)
{
    uint8_t b[sizeof(struct xfrm_algo_auth) + GM_KEYLEN_MAX];
    struct xfrm_algo_auth *a = (struct xfrm_algo_auth *)b;

    memset(b, 0, sizeof(b));
    snprintf(a->alg_name, sizeof(a->alg_name), "hmac(sha1)");
    a->alg_key_len = (unsigned)(klen * 8);
    a->alg_trunc_len = 96; /* RFC 2404: HMAC-SHA-1-96 */
    memcpy(a->alg_key, key, klen);
    mnl_attr_put(nlh, XFRMA_ALG_AUTH_TRUNC, sizeof(struct xfrm_algo_auth) + klen, b);
}

static void put_aead(struct nlmsghdr *nlh, const char *name, const uint8_t *key,
                     size_t klen)
{
    uint8_t b[sizeof(struct xfrm_algo_aead) + GM_KEYLEN_MAX];
    struct xfrm_algo_aead *a = (struct xfrm_algo_aead *)b;

    memset(b, 0, sizeof(b));
    snprintf(a->alg_name, sizeof(a->alg_name), "%s", name);
    a->alg_key_len = (unsigned)(klen * 8);
    a->alg_icv_len = 128; /* RFC 4106 / RFC 4543: 16-octet ICV */
    memcpy(a->alg_key, key, klen);
    mnl_attr_put(nlh, XFRMA_ALG_AEAD, sizeof(struct xfrm_algo_aead) + klen, b);
}

static void build_newsa(struct nlmsghdr *nlh, const gm_pair_t *p, uint32_t spi)
{
    struct xfrm_usersa_info x;

    nlh->nlmsg_type = XFRM_MSG_NEWSA;
    nlh->nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK;

    memset(&x, 0, sizeof(x));
    x.family = AF_INET;
    x.id.daddr.a4 = p->remote_ip;
    x.id.spi = htonl(spi);
    x.id.proto = IPPROTO_ESP;
    x.saddr.a4 = p->local_ip;
    /* TS 33.203 clause 7.1: life type seconds, SA duration 2^32-1. */
    x.lft.hard_add_expires_seconds = GM_SA_LIFETIME_SEC;
    x.lft.hard_use_expires_seconds = GM_SA_LIFETIME_SEC;
    x.mode = XFRM_MODE_TRANSPORT;
    x.replay_window = GM_REPLAY_WINDOW; /* TS 33.203 clause 6.3: anti-replay on */
    memcpy(mnl_nlmsg_put_extra_header(nlh, sizeof(x)), &x, sizeof(x));

    switch (p->ealg) {
    case GM_EALG_AES_CBC:
        put_crypt(nlh, p->ck, p->ck_len);
        break;
    case GM_EALG_AES_GCM:
        put_aead(nlh, "rfc4106(gcm(aes))", p->ck, p->ck_len);
        break;
    default:
        break;
    }
    switch (p->ialg) {
    case GM_IALG_HMAC_SHA1_96:
        put_auth(nlh, p->ik, p->ik_len);
        break;
    case GM_IALG_AES_GMAC:
        put_aead(nlh, "rfc4543(gmac(aes))", p->ik, p->ik_len);
        break;
    default:
        break;
    }
}

static void build_delsa(struct nlmsghdr *nlh, const gm_pair_t *p, uint32_t spi)
{
    struct xfrm_usersa_id id;

    nlh->nlmsg_type = XFRM_MSG_DELSA;
    nlh->nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK;
    memset(&id, 0, sizeof(id));
    id.daddr.a4 = p->remote_ip;
    id.spi = htonl(spi);
    id.family = AF_INET;
    id.proto = IPPROTO_ESP;
    memcpy(mnl_nlmsg_put_extra_header(nlh, sizeof(id)), &id, sizeof(id));
}

static void sel_fill(struct xfrm_selector *sel, const gm_pair_t *p, uint8_t dir)
{
    memset(sel, 0, sizeof(*sel));
    sel->family = AF_INET;
    sel->prefixlen_s = 32;
    sel->prefixlen_d = 32;
    sel->sport_mask = htons(0xffff);
    sel->dport_mask = htons(0xffff);
    if (dir == XFRM_POLICY_IN) {
        sel->saddr.a4 = p->remote_ip;
        sel->daddr.a4 = p->local_ip;
        sel->sport = htons(p->remote_port);
        sel->dport = htons(p->local_port);
    } else {
        sel->saddr.a4 = p->local_ip;
        sel->daddr.a4 = p->remote_ip;
        sel->sport = htons(p->local_port);
        sel->dport = htons(p->remote_port);
    }
}

static void build_newpolicy(struct nlmsghdr *nlh, const gm_pair_t *p,
                            uint8_t proto, uint8_t dir, uint32_t spi)
{
    struct xfrm_userpolicy_info xp;
    struct xfrm_user_tmpl tmpl;

    nlh->nlmsg_type = XFRM_MSG_NEWPOLICY;
    nlh->nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK;

    memset(&xp, 0, sizeof(xp));
    sel_fill(&xp.sel, p, dir);
    xp.sel.proto = proto;
    xp.priority = 0;
    xp.dir = dir;
    xp.action = XFRM_POLICY_ALLOW;
    memcpy(mnl_nlmsg_put_extra_header(nlh, sizeof(xp)), &xp, sizeof(xp));

    memset(&tmpl, 0, sizeof(tmpl));
    tmpl.id.daddr.a4 = p->remote_ip;
    tmpl.id.spi = htonl(spi);
    tmpl.id.proto = IPPROTO_ESP;
    tmpl.family = AF_INET;
    tmpl.saddr.a4 = p->local_ip;
    tmpl.mode = XFRM_MODE_TRANSPORT;
    mnl_attr_put(nlh, XFRMA_TMPL, sizeof(tmpl), &tmpl);
}

static void build_delpolicy(struct nlmsghdr *nlh, const gm_pair_t *p,
                            uint8_t proto, uint8_t dir)
{
    struct xfrm_userpolicy_id xpid;

    nlh->nlmsg_type = XFRM_MSG_DELPOLICY;
    nlh->nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK;
    memset(&xpid, 0, sizeof(xpid));
    sel_fill(&xpid.sel, p, dir);
    xpid.sel.proto = proto;
    xpid.dir = dir;
    memcpy(mnl_nlmsg_put_extra_header(nlh, sizeof(xpid)), &xpid, sizeof(xpid));
}

/* Send a request and wait for its ACK. */
static int xfrm_talk(struct nlmsghdr *nlh)
{
    char rbuf[GM_NLBUF];
    int rem;
    ssize_t n;

    nlh->nlmsg_seq = ++g_seq;
    if (mnl_socket_sendto(g_sock, nlh, nlh->nlmsg_len) < 0)
        return -1;
    for (;;) {
        n = mnl_socket_recvfrom(g_sock, rbuf, sizeof(rbuf));
        if (n < 0)
            return -1;
        rem = (int)n;
        for (struct nlmsghdr *r = (struct nlmsghdr *)rbuf; mnl_nlmsg_ok(r, rem);
             r = mnl_nlmsg_next(r, &rem)) {
            if (r->nlmsg_seq != nlh->nlmsg_seq)
                continue;
            if (r->nlmsg_type == NLMSG_ERROR) {
                struct nlmsgerr *e = mnl_nlmsg_get_payload(r);
                if (e->error == 0)
                    return 0;
                errno = -e->error;
                return -1;
            }
        }
    }
}

static int xfrm_del_state(const gm_pair_t *p, uint32_t spi)
{
    char buf[GM_NLBUF];
    struct nlmsghdr *nlh = mnl_nlmsg_put_header(buf);

    build_delsa(nlh, p, spi);
    return xfrm_talk(nlh);
}

static int xfrm_del_policy(const gm_pair_t *p, uint8_t proto, uint8_t dir)
{
    char buf[GM_NLBUF];
    struct nlmsghdr *nlh = mnl_nlmsg_put_header(buf);

    build_delpolicy(nlh, p, proto, dir);
    return xfrm_talk(nlh);
}

static int xfrm_del_pair_all(const gm_pair_t *p)
{
    int rc = 0;

    /* Best-effort removal of every object the pair may have left. */
    if (xfrm_del_policy(p, IPPROTO_UDP, XFRM_POLICY_IN) != 0) rc = -1;
    if (xfrm_del_policy(p, IPPROTO_TCP, XFRM_POLICY_IN) != 0) rc = -1;
    if (xfrm_del_policy(p, IPPROTO_UDP, XFRM_POLICY_OUT) != 0) rc = -1;
    if (xfrm_del_policy(p, IPPROTO_TCP, XFRM_POLICY_OUT) != 0) rc = -1;
    if (xfrm_del_state(p, p->spi_in) != 0) rc = -1;
    if (xfrm_del_state(p, p->spi_out) != 0) rc = -1;
    return rc;
}

int xfrm_add_pair(const gm_pair_t *p, char *err, size_t errcap)
{
    char buf[GM_NLBUF];
    struct nlmsghdr *nlh;
    bool in = false, out = false;
    bool pin_u = false, pin_t = false, pout_u = false, pout_t = false;

    nlh = mnl_nlmsg_put_header(buf);
    build_newsa(nlh, p, p->spi_in);
    if (xfrm_talk(nlh) != 0) {
        err_set(err, errcap, "state in");
        return xfrm_result(-1, err, errcap, "state in");
    }
    in = true;

    nlh = mnl_nlmsg_put_header(buf);
    build_newsa(nlh, p, p->spi_out);
    if (xfrm_talk(nlh) != 0) {
        xfrm_del_state(p, p->spi_in);
        err_set(err, errcap, "state out");
        return xfrm_result(-1, err, errcap, "state out");
    }
    out = true;

    nlh = mnl_nlmsg_put_header(buf);
    build_newpolicy(nlh, p, IPPROTO_UDP, XFRM_POLICY_IN, p->spi_in);
    if (xfrm_talk(nlh) != 0) goto rollback;
    pin_u = true;

    nlh = mnl_nlmsg_put_header(buf);
    build_newpolicy(nlh, p, IPPROTO_TCP, XFRM_POLICY_IN, p->spi_in);
    if (xfrm_talk(nlh) != 0) goto rollback;
    pin_t = true;

    nlh = mnl_nlmsg_put_header(buf);
    build_newpolicy(nlh, p, IPPROTO_UDP, XFRM_POLICY_OUT, p->spi_out);
    if (xfrm_talk(nlh) != 0) goto rollback;
    pout_u = true;

    nlh = mnl_nlmsg_put_header(buf);
    build_newpolicy(nlh, p, IPPROTO_TCP, XFRM_POLICY_OUT, p->spi_out);
    if (xfrm_talk(nlh) != 0) goto rollback;
    pout_t = true;
    return GM_OK;

rollback:
    if (pout_t) xfrm_del_policy(p, IPPROTO_TCP, XFRM_POLICY_OUT);
    if (pout_u) xfrm_del_policy(p, IPPROTO_UDP, XFRM_POLICY_OUT);
    if (pin_t) xfrm_del_policy(p, IPPROTO_TCP, XFRM_POLICY_IN);
    if (pin_u) xfrm_del_policy(p, IPPROTO_UDP, XFRM_POLICY_IN);
    if (out) xfrm_del_state(p, p->spi_out);
    if (in) xfrm_del_state(p, p->spi_in);
    err_set(err, errcap, "policy");
    return xfrm_result(-1, err, errcap, "policy");
}

int xfrm_delete_pair(const gm_pair_t *p, char *err, size_t errcap)
{
    int rc = xfrm_del_pair_all(p);

    if (rc != 0) {
        err_set(err, errcap, "delete");
        return xfrm_result(rc, err, errcap, "delete");
    }
    return GM_OK;
}

int xfrm_flush(char *err, size_t errcap)
{
    char buf[GM_NLBUF];
    struct nlmsghdr *nlh;
    uint8_t proto = IPPROTO_ESP;

    nlh = mnl_nlmsg_put_header(buf);
    nlh->nlmsg_type = XFRM_MSG_FLUSHSA;
    nlh->nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK;
    memcpy((char *)nlh + nlh->nlmsg_len, &proto, sizeof(proto));
    nlh->nlmsg_len += sizeof(proto);
    if (xfrm_talk(nlh) != 0) {
        err_set(err, errcap, "flush states");
        return xfrm_result(-1, err, errcap, "flush states");
    }

    nlh = mnl_nlmsg_put_header(buf);
    nlh->nlmsg_type = XFRM_MSG_FLUSHPOLICY;
    nlh->nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK;
    if (xfrm_talk(nlh) != 0) {
        err_set(err, errcap, "flush policies");
        return xfrm_result(-1, err, errcap, "flush policies");
    }
    return GM_OK;
}

/* ---- dumps ------------------------------------------------------------ */

static void dump_alg_attrs(struct nlmsghdr *r, const char **ealg, const char **ialg,
                           int *ck_len, int *ik_len)
{
    struct nlattr *attr;

    *ealg = "null";
    *ialg = "null";
    *ck_len = 0;
    *ik_len = 0;
    mnl_attr_for_each(attr, r, sizeof(struct xfrm_usersa_info)) {
        int type = mnl_attr_get_type(attr);
        if (type == XFRMA_ALG_CRYPT) {
            struct xfrm_algo *a = mnl_attr_get_payload(attr);
            *ealg = "aes-cbc";
            *ck_len = (int)(a->alg_key_len / 8);
        } else if (type == XFRMA_ALG_AUTH_TRUNC) {
            struct xfrm_algo_auth *a = mnl_attr_get_payload(attr);
            *ialg = "hmac-sha-1-96";
            *ik_len = (int)(a->alg_key_len / 8);
        } else if (type == XFRMA_ALG_AEAD) {
            struct xfrm_algo_aead *a = mnl_attr_get_payload(attr);
            if (strncmp(a->alg_name, "rfc4106", 7) == 0) {
                *ealg = "aes-gcm";
                *ck_len = (int)(a->alg_key_len / 8);
            } else {
                *ialg = "aes-gmac";
                *ik_len = (int)(a->alg_key_len / 8);
            }
        }
    }
}

struct dump_ctx {
    void (*emit)(void *ctx, const char *line);
    void *ctx;
};

static void dump_state(struct nlmsghdr *r, void *arg)
{
    struct dump_ctx *d = arg;
    struct xfrm_usersa_info *x = mnl_nlmsg_get_payload(r);
    const char *ealg, *ialg;
    int ck_len, ik_len;
    char src[16], dst[16], line[256];

    dump_alg_attrs(r, &ealg, &ialg, &ck_len, &ik_len);
    gm_ip4_str(x->saddr.a4, src);
    gm_ip4_str(x->id.daddr.a4, dst);
    snprintf(line, sizeof(line),
             "D state spi=%u src=%s dst=%s proto=esp mode=transport"
             " ealg=%s ck_len=%d ialg=%s ik_len=%d",
             ntohl(x->id.spi), src, dst, ealg, ck_len, ialg, ik_len);
    d->emit(d->ctx, line);
}

static void dump_policy(struct nlmsghdr *r, void *arg)
{
    struct dump_ctx *d = arg;
    struct xfrm_userpolicy_info *xp = mnl_nlmsg_get_payload(r);
    struct nlattr *attr;
    uint32_t spi = 0;
    char src[16], dst[16], line[256];

    mnl_attr_for_each(attr, r, sizeof(struct xfrm_userpolicy_info)) {
        if (mnl_attr_get_type(attr) == XFRMA_TMPL) {
            struct xfrm_user_tmpl *t = mnl_attr_get_payload(attr);
            spi = ntohl(t->id.spi);
        }
    }
    gm_ip4_str(xp->sel.saddr.a4, src);
    gm_ip4_str(xp->sel.daddr.a4, dst);
    snprintf(line, sizeof(line),
             "D policy src=%s dst=%s proto=%s sport=%u dport=%u dir=%s spi=%u",
             src, dst, xp->sel.proto == IPPROTO_TCP ? "tcp" : "udp",
             ntohs(xp->sel.sport), ntohs(xp->sel.dport),
             xp->dir == XFRM_POLICY_IN ? "in" : "out", spi);
    d->emit(d->ctx, line);
}

static int xfrm_dump_states(struct dump_ctx *d)
{
    char buf[GM_NLBUF];
    struct nlmsghdr *nlh = mnl_nlmsg_put_header(buf);
    struct xfrm_usersa_id filter;
    char rbuf[GM_NLBUF];
    int rem;
    ssize_t n;

    nlh->nlmsg_type = XFRM_MSG_GETSA;
    nlh->nlmsg_flags = NLM_F_REQUEST | NLM_F_DUMP;
    memset(&filter, 0, sizeof(filter));
    filter.family = AF_INET;
    filter.proto = IPPROTO_ESP;
    memcpy(mnl_nlmsg_put_extra_header(nlh, sizeof(filter)), &filter, sizeof(filter));
    nlh->nlmsg_seq = ++g_seq;
    if (mnl_socket_sendto(g_sock, nlh, nlh->nlmsg_len) < 0)
        return -1;
    for (;;) {
        n = mnl_socket_recvfrom(g_sock, rbuf, sizeof(rbuf));
        if (n < 0)
            return -1;
        rem = (int)n;
        for (struct nlmsghdr *r = (struct nlmsghdr *)rbuf; mnl_nlmsg_ok(r, rem);
             r = mnl_nlmsg_next(r, &rem)) {
            if (r->nlmsg_seq != nlh->nlmsg_seq)
                continue;
            if (r->nlmsg_type == NLMSG_DONE)
                return 0;
            if (r->nlmsg_type == NLMSG_ERROR) {
                struct nlmsgerr *e = mnl_nlmsg_get_payload(r);
                if (e->error != 0) {
                    errno = -e->error;
                    return -1;
                }
                continue;
            }
            dump_state(r, d);
        }
    }
}

static int xfrm_dump_policies(struct dump_ctx *d)
{
    char buf[GM_NLBUF];
    struct nlmsghdr *nlh = mnl_nlmsg_put_header(buf);
    char rbuf[GM_NLBUF];
    int rem;
    ssize_t n;

    nlh->nlmsg_type = XFRM_MSG_GETPOLICY;
    nlh->nlmsg_flags = NLM_F_REQUEST | NLM_F_DUMP;
    nlh->nlmsg_seq = ++g_seq;
    if (mnl_socket_sendto(g_sock, nlh, nlh->nlmsg_len) < 0)
        return -1;
    for (;;) {
        n = mnl_socket_recvfrom(g_sock, rbuf, sizeof(rbuf));
        if (n < 0)
            return -1;
        rem = (int)n;
        for (struct nlmsghdr *r = (struct nlmsghdr *)rbuf; mnl_nlmsg_ok(r, rem);
             r = mnl_nlmsg_next(r, &rem)) {
            if (r->nlmsg_seq != nlh->nlmsg_seq)
                continue;
            if (r->nlmsg_type == NLMSG_DONE)
                return 0;
            if (r->nlmsg_type == NLMSG_ERROR) {
                struct nlmsgerr *e = mnl_nlmsg_get_payload(r);
                if (e->error != 0) {
                    errno = -e->error;
                    return -1;
                }
                continue;
            }
            dump_policy(r, d);
        }
    }
}

void xfrm_dump(void (*emit)(void *ctx, const char *line), void *ctx)
{
    struct dump_ctx d = { emit, ctx };

    if (xfrm_dump_states(&d) != 0)
        emit(ctx, "D error=states");
    if (xfrm_dump_policies(&d) != 0)
        emit(ctx, "D error=policies");
}

/* ---- per-SA stats (GETSA dump) --------------------------------------- */

struct refresh_ctx {
    gm_pair_t *pairs;
    size_t pair_cap;
};

static void refresh_state(struct nlmsghdr *r, void *arg)
{
    struct refresh_ctx *c = arg;
    struct xfrm_usersa_info *x = mnl_nlmsg_get_payload(r);
    uint32_t spi = ntohl(x->id.spi);
    uint32_t daddr = x->id.daddr.a4;

    for (size_t i = 0; i < c->pair_cap; i++) {
        gm_pair_t *p = &c->pairs[i];
        if (!p->used || p->remote_ip != daddr)
            continue;
        if (spi == p->spi_in) {
            p->in_pkts = x->curlft.packets;
            p->in_bytes = x->curlft.bytes;
            p->in_ifail = x->stats.integrity_failed;
            p->in_replay = x->stats.replay;
        } else if (spi == p->spi_out) {
            p->out_pkts = x->curlft.packets;
            p->out_bytes = x->curlft.bytes;
            p->out_ifail = x->stats.integrity_failed;
            p->out_replay = x->stats.replay;
        }
    }
}

int xfrm_refresh_all(gm_pair_t *pairs, size_t pair_cap, char *err, size_t errcap)
{
    char buf[GM_NLBUF];
    struct nlmsghdr *nlh = mnl_nlmsg_put_header(buf);
    struct xfrm_usersa_id filter;
    struct refresh_ctx c = { pairs, pair_cap };
    char rbuf[GM_NLBUF];
    int rem;
    ssize_t n;

    nlh->nlmsg_type = XFRM_MSG_GETSA;
    nlh->nlmsg_flags = NLM_F_REQUEST | NLM_F_DUMP;
    memset(&filter, 0, sizeof(filter));
    filter.family = AF_INET;
    filter.proto = IPPROTO_ESP;
    memcpy(mnl_nlmsg_put_extra_header(nlh, sizeof(filter)), &filter, sizeof(filter));
    nlh->nlmsg_seq = ++g_seq;
    if (mnl_socket_sendto(g_sock, nlh, nlh->nlmsg_len) < 0) {
        err_set(err, errcap, "stats send");
        return -1;
    }
    for (;;) {
        n = mnl_socket_recvfrom(g_sock, rbuf, sizeof(rbuf));
        if (n < 0)
            return -1;
        rem = (int)n;
        for (struct nlmsghdr *r = (struct nlmsghdr *)rbuf; mnl_nlmsg_ok(r, rem);
             r = mnl_nlmsg_next(r, &rem)) {
            if (r->nlmsg_seq != nlh->nlmsg_seq)
                continue;
            if (r->nlmsg_type == NLMSG_DONE)
                return 0;
            if (r->nlmsg_type == NLMSG_ERROR) {
                struct nlmsgerr *e = mnl_nlmsg_get_payload(r);
                if (e->error != 0) {
                    errno = -e->error;
                    return -1;
                }
                continue;
            }
            refresh_state(r, &c);
        }
    }
}

/* ---- events ----------------------------------------------------------- */

void xfrm_decode_expire(const void *payload, uint32_t *spi, uint8_t *hard)
{
    const struct xfrm_user_expire *ue = payload;

    *spi = ntohl(ue->state.id.spi);
    *hard = ue->hard;
}

int xfrm_mon_fd(void)
{
    return g_mon == NULL ? -1 : mnl_socket_get_fd(g_mon);
}

void xfrm_poll_events(void (*emit)(void *ctx, const char *line), void *ctx)
{
    char rbuf[GM_NLBUF];
    int rem;
    ssize_t n;

    if (g_mon == NULL)
        return;
    for (;;) {
        n = mnl_socket_recvfrom(g_mon, rbuf, sizeof(rbuf));
        if (n < 0)
            break; /* EAGAIN or error: nothing more now */
        rem = (int)n;
        for (struct nlmsghdr *r = (struct nlmsghdr *)rbuf; mnl_nlmsg_ok(r, rem);
             r = mnl_nlmsg_next(r, &rem)) {
            if (r->nlmsg_type != XFRM_MSG_EXPIRE)
                continue;
            {
                uint32_t spi;
                uint8_t hard;
                char line[128];
                xfrm_decode_expire(mnl_nlmsg_get_payload(r), &spi, &hard);
                snprintf(line, sizeof(line), "EVENT %s spi=%u",
                         hard ? "HARD_EXPIRE" : "SOFT_EXPIRE", spi);
                emit(ctx, line);
            }
        }
    }
}

/* ---- init / close ----------------------------------------------------- */

static int xfrm_probe(void)
{
    char buf[GM_NLBUF];
    struct nlmsghdr *nlh = mnl_nlmsg_put_header(buf);
    struct xfrm_usersa_id filter;
    char rbuf[GM_NLBUF];
    int rem;
    ssize_t n;

    nlh->nlmsg_type = XFRM_MSG_GETSA;
    nlh->nlmsg_flags = NLM_F_REQUEST | NLM_F_DUMP;
    memset(&filter, 0, sizeof(filter));
    filter.family = AF_INET;
    filter.proto = IPPROTO_ESP;
    memcpy(mnl_nlmsg_put_extra_header(nlh, sizeof(filter)), &filter, sizeof(filter));
    nlh->nlmsg_seq = ++g_seq;
    if (mnl_socket_sendto(g_sock, nlh, nlh->nlmsg_len) < 0)
        return -1;
    for (;;) {
        n = mnl_socket_recvfrom(g_sock, rbuf, sizeof(rbuf));
        if (n < 0)
            return -1;
        rem = (int)n;
        for (struct nlmsghdr *r = (struct nlmsghdr *)rbuf; mnl_nlmsg_ok(r, rem);
             r = mnl_nlmsg_next(r, &rem)) {
            if (r->nlmsg_seq != nlh->nlmsg_seq)
                continue;
            if (r->nlmsg_type == NLMSG_DONE)
                return 0;
            if (r->nlmsg_type == NLMSG_ERROR) {
                struct nlmsgerr *e = mnl_nlmsg_get_payload(r);
                if (e->error != 0) {
                    errno = -e->error;
                    return -1;
                }
                continue;
            }
        }
    }
}

int xfrm_init(char *err, size_t errcap)
{
    g_seq = 0;
    g_sock = mnl_socket_open(NETLINK_XFRM);
    if (g_sock == NULL) {
        err_set(err, errcap, "cannot open NETLINK_XFRM");
        return -1;
    }
    if (mnl_socket_bind(g_sock, 0, MNL_SOCKET_AUTOPID) < 0) {
        err_set(err, errcap, "cannot bind NETLINK_XFRM");
        return -1;
    }
    g_mon = mnl_socket_open2(NETLINK_XFRM, SOCK_NONBLOCK);
    if (g_mon != NULL) {
        if (mnl_socket_bind(g_mon, 1u << (XFRMNLGRP_EXPIRE - 1), MNL_SOCKET_AUTOPID) < 0) {
            mnl_socket_close(g_mon);
            g_mon = NULL;
        }
    }
    /* Fail fast if we cannot program xfrm (needs CAP_NET_ADMIN). */
    if (xfrm_probe() != 0) {
        snprintf(err, errcap, "xfrm not usable: %s (need CAP_NET_ADMIN)",
                 strerror(errno));
        return -1;
    }
    return 0;
}

void xfrm_close(void)
{
    if (g_mon != NULL) {
        mnl_socket_close(g_mon);
        g_mon = NULL;
    }
    if (g_sock != NULL) {
        mnl_socket_close(g_sock);
        g_sock = NULL;
    }
}
