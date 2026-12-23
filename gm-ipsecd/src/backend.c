/* Backend registry and selection. Only the xfrm backend is built; the
 * xfrm-offload, qat and dpdk backends are named settings whose absence is
 * reported, never silently replaced by xfrm (TASK W40 item 3). */
#include "gmid.h"

#include <stdio.h>
#include <string.h>

/* xfrm.c */
int xfrm_init(char *err, size_t errcap);
void xfrm_close(void);
int xfrm_add_pair(const gm_pair_t *p, char *err, size_t errcap);
int xfrm_delete_pair(const gm_pair_t *p, char *err, size_t errcap);
int xfrm_flush(char *err, size_t errcap);
int xfrm_refresh_all(gm_pair_t *pairs, size_t pair_cap, char *err, size_t errcap);
void xfrm_dump(void (*emit)(void *ctx, const char *line), void *ctx);
int xfrm_mon_fd(void);
void xfrm_poll_events(void (*emit)(void *ctx, const char *line), void *ctx);

static gm_backend_t g_xfrm = {
    .name = "xfrm",
    .built = true,
    .offload = false,
    .init = xfrm_init,
    .close = xfrm_close,
    .add_pair = xfrm_add_pair,
    .delete_pair = xfrm_delete_pair,
    .flush = xfrm_flush,
    .refresh_all = xfrm_refresh_all,
    .dump = xfrm_dump,
    .mon_fd = xfrm_mon_fd,
    .poll_events = xfrm_poll_events,
};

/* Named settings that are not built. They carry no function pointers: selecting
 * one is refused at start and capabilities report built=0. */
static gm_backend_t g_xfrm_offload = {
    .name = "xfrm-offload", .built = false, .offload = true,
};
static gm_backend_t g_qat = {
    .name = "qat", .built = false, .offload = false,
};
static gm_backend_t g_dpdk = {
    .name = "dpdk", .built = false, .offload = false,
};

static gm_backend_t *g_registry[] = {
    &g_xfrm, &g_xfrm_offload, &g_qat, &g_dpdk,
};
#define GM_NBACKENDS (sizeof(g_registry) / sizeof(g_registry[0]))

gm_backend_t *gm_backend_select(const char *name)
{
    for (size_t i = 0; i < GM_NBACKENDS; i++)
        if (strcmp(g_registry[i]->name, name) == 0)
            return g_registry[i];
    return NULL;
}

void gm_backend_caps(void (*emit)(void *ctx, const char *line), void *ctx)
{
    char line[256];

    for (size_t i = 0; i < GM_NBACKENDS; i++) {
        snprintf(line, sizeof(line), "CAP backend=%s built=%d offload=%d",
                 g_registry[i]->name, g_registry[i]->built ? 1 : 0,
                 g_registry[i]->offload ? 1 : 0);
        emit(ctx, line);
    }
    /* Algorithms and key lengths, TS 33.203 Annex I / Annex H:
     * AES-CBC 128-bit key (RFC 3602); AES-GCM 128-bit key + 32-bit salt
     * (RFC 4106); AES-GMAC 128-bit key + 32-bit salt (RFC 4543);
     * HMAC-SHA-1-96 = 160-bit key, 96-bit ICV (RFC 2404). */
    emit(ctx, "CAP ealg=aes-cbc ck_len=16");
    emit(ctx, "CAP ealg=aes-gcm ck_len=20 icv=128");
    emit(ctx, "CAP ealg=null ck_len=0");
    emit(ctx, "CAP ialg=hmac-sha-1-96 ik_len=20 icv=96");
    emit(ctx, "CAP ialg=aes-gmac ik_len=20 icv=128");
    emit(ctx, "CAP ialg=null ik_len=0");
    /* TS 33.203 clause 7.1 line 1616: mode is transport mode. */
    emit(ctx, "CAP mode=transport");
}

const char *gm_status_text(gm_status_t st)
{
    switch (st) {
    case GM_OK:        return "OK";
    case GM_ESYNTAX:   return "SYNTAX";
    case GM_ENOTFOUND: return "NOTFOUND";
    case GM_ECONFLICT: return "CONFLICT";
    case GM_ELIMIT:    return "LIMIT";
    case GM_EBACKEND:  return "BACKEND";
    case GM_EVERSION:  return "VERSION";
    }
    return "SYNTAX";
}
