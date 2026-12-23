/* Unix-stream control socket: versioned text protocol, one response per
 * request, asynchronous events to WATCH subscribers, and the periodic stats /
 * event monitor. */
#include "gmid.h"

#include <errno.h>
#include <inttypes.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/socket.h>
#include <sys/timerfd.h>
#include <sys/un.h>
#include <unistd.h>

static void out_append(gm_client_t *c, const char *fmt, ...)
{
    char buf[4096];
    va_list ap;
    int n;
    size_t need;

    va_start(ap, fmt);
    n = vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    if (n <= 0 || (size_t)n >= sizeof(buf))
        return;
    need = c->out_len + (size_t)n;
    if (need > c->out_cap) {
        size_t cap = c->out_cap == 0 ? 4096 : c->out_cap;
        char *fresh;
        while (cap < need)
            cap *= 2;
        fresh = realloc(c->out, cap);
        if (fresh == NULL)
            return;
        c->out = fresh;
        c->out_cap = cap;
    }
    memcpy(c->out + c->out_len, buf, (size_t)n);
    c->out_len = need;
}

static void out_want_write(gm_ctx_t *ctx, gm_client_t *c)
{
    struct epoll_event ev;

    if (c->out_len == 0)
        return;
    memset(&ev, 0, sizeof(ev));
    ev.events = EPOLLIN | EPOLLOUT;
    ev.data.fd = c->fd;
    epoll_ctl(ctx->epfd, EPOLL_CTL_MOD, c->fd, &ev);
}

static void out_flush(gm_ctx_t *ctx, gm_client_t *c)
{
    struct epoll_event ev;

    while (c->out_len != 0) {
        ssize_t n = send(c->fd, c->out, c->out_len, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)
                break;
            return;
        }
        c->out_len -= (size_t)n;
        memmove(c->out, c->out + n, c->out_len);
    }
    if (c->out_len == 0) {
        memset(&ev, 0, sizeof(ev));
        ev.events = EPOLLIN;
        ev.data.fd = c->fd;
        epoll_ctl(ctx->epfd, EPOLL_CTL_MOD, c->fd, &ev);
    }
}

static void err_reply(gm_client_t *c, gm_status_t st, const char *text)
{
    out_append(c, "ERR %s %s\n", gm_status_text(st), text);
}

static void batch_discard(gm_client_t *c)
{
    if (c->batch != NULL) {
        for (unsigned i = 0; i < c->nbatch; i++)
            gm_pair_wipe_keys(&c->batch[i]);
        free(c->batch);
        c->batch = NULL;
    }
    c->in_batch = false;
    c->nbatch = 0;
    c->batch_cap = 0;
}

static void client_close(gm_ctx_t *ctx, gm_client_t *c)
{
    gm_client_t **pp = &ctx->clients;

    while (*pp != NULL && *pp != c)
        pp = &(*pp)->next;
    if (*pp == c)
        *pp = c->next;
    epoll_ctl(ctx->epfd, EPOLL_CTL_DEL, c->fd, NULL);
    close(c->fd);
    batch_discard(c);
    free(c->out);
    free(c);
}

static void emit_to_watchers(gm_ctx_t *ctx, const char *line)
{
    for (gm_client_t *c = ctx->clients; c != NULL; c = c->next) {
        if (!c->watch)
            continue;
        out_append(c, "%s\n", line);
        out_want_write(ctx, c);
    }
}

/* Backend expire events arrive as "EVENT NAME spi=N"; enrich with the pair id. */
static void event_emit(void *vctx, const char *line)
{
    gm_ctx_t *ctx = vctx;
    char name[32];
    uint32_t spi = 0;
    gm_pair_t *p;
    bool outbound;

    if (sscanf(line, "EVENT %31s spi=%u", name, &spi) != 2)
        return;
    gm_pair_find_by_spi(ctx, spi, &p, &outbound);
    for (gm_client_t *c = ctx->clients; c != NULL; c = c->next) {
        if (!c->watch)
            continue;
        if (p != NULL)
            out_append(c, "EVENT %s pair=%" PRIu64 " spi=%u\n", name, p->id, spi);
        else
            out_append(c, "EVENT %s spi=%u\n", name, spi);
        out_want_write(ctx, c);
    }
}

static void emit_pair_event(gm_ctx_t *ctx, const char *name, const gm_pair_t *p,
                            uint32_t spi, uint64_t extra)
{
    char line[128];

    snprintf(line, sizeof(line), "EVENT %s pair=%" PRIu64 " spi=%u count=%" PRIu64,
             name, p->id, spi, extra);
    emit_to_watchers(ctx, line);
}

/* ---- commands ---------------------------------------------------------- */

static void caps_emit(void *ctx, const char *line)
{
    gm_client_t *c = ctx;
    out_append(c, "%s\n", line);
}

static void cmd_caps(gm_ctx_t *ctx, gm_client_t *c)
{
    char line[256];

    snprintf(line, sizeof(line), "CAP version=%d backend=%s", GM_VERSION,
             ctx->backend->name);
    out_append(c, "%s\n", line);
    gm_backend_caps(caps_emit, c);
    out_append(c, "CAP max_pairs=%u\n", ctx->max_pairs);
    out_append(c, "END\n");
}

static void cmd_stats(gm_ctx_t *ctx, gm_client_t *c, uint64_t id, bool all)
{
    char err[128];

    if (ctx->backend->refresh_all(ctx->pairs, ctx->pair_cap, err, sizeof(err)) != 0) {
        err_reply(c, GM_EBACKEND, err[0] ? err : "stats refresh");
        return;
    }
    for (size_t i = 0; i < ctx->pair_cap; i++) {
        gm_pair_t *p = &ctx->pairs[i];
        if (!p->used || (!all && p->id != id))
            continue;
        out_append(c, "STATS pair=%" PRIu64
                      " spi_in=%u in_pkts=%" PRIu64 " in_bytes=%" PRIu64
                      " in_ifail=%u in_replay=%u"
                      " spi_out=%u out_pkts=%" PRIu64 " out_bytes=%" PRIu64
                      " out_ifail=%u out_replay=%u\n",
                   p->id, p->spi_in, p->in_pkts, p->in_bytes, p->in_ifail,
                   p->in_replay, p->spi_out, p->out_pkts, p->out_bytes,
                   p->out_ifail, p->out_replay);
    }
    out_append(c, "END\n");
}

static void dump_emit(void *ctx, const char *line)
{
    gm_client_t *c = ctx;
    out_append(c, "%s\n", line);
}

static void cmd_dump(gm_ctx_t *ctx, gm_client_t *c)
{
    ctx->backend->dump(dump_emit, c);
    out_append(c, "END\n");
}

static void cmd_add_or_upd(gm_ctx_t *ctx, gm_client_t *c, char **f, int n, bool update)
{
    gm_pair_t p;
    char err[128] = {0};
    gm_status_t st = gm_pair_parse(f + 1, n - 1, &p, err, sizeof(err));

    if (st != GM_OK) {
        err_reply(c, st, err);
        return;
    }
    st = update ? gm_pair_update(ctx, &p, err, sizeof(err))
                : gm_pair_add(ctx, &p, err, sizeof(err));
    if (st == GM_OK)
        out_append(c, "OK pair=%" PRIu64 "\n", p.id);
    else
        err_reply(c, st, err);
    gm_pair_wipe_keys(&p); /* the transient parse copy */
}

static void cmd_del(gm_ctx_t *ctx, gm_client_t *c, const char *arg)
{
    uint64_t id;
    char err[128] = {0};
    gm_status_t st;

    if (strncmp(arg, "pair=", 5) != 0 || gm_parse_u64(arg + 5, &id) != 0) {
        err_reply(c, GM_ESYNTAX, "bad pair");
        return;
    }
    st = gm_pair_delete(ctx, id, err, sizeof(err));
    if (st == GM_OK)
        out_append(c, "OK\n");
    else
        err_reply(c, st, err);
}

static void batch_commit(gm_ctx_t *ctx, gm_client_t *c)
{
    char err[128] = {0};
    unsigned added = 0;
    unsigned nbatch = c->nbatch;

    /* Validate every pair before touching the kernel. */
    for (unsigned i = 0; i < nbatch; i++) {
        if (gm_pair_validate(&c->batch[i], err, sizeof(err)) != GM_OK)
            goto fail;
        if (gm_pair_find(ctx, c->batch[i].id) != NULL) {
            snprintf(err, sizeof(err), "pair exists");
            goto fail;
        }
    }
    if (ctx->pair_count + nbatch > ctx->max_pairs) {
        snprintf(err, sizeof(err), "pair limit");
        goto fail;
    }
    for (unsigned i = 0; i < nbatch; i++) {
        if (ctx->backend->add_pair(&c->batch[i], err, sizeof(err)) != GM_OK)
            goto fail;
        added++;
    }
    for (unsigned i = 0; i < nbatch; i++) {
        size_t slot = gm_hash64(c->batch[i].id) & (ctx->pair_cap - 1);
        while (ctx->pairs[slot].used)
            slot = (slot + 1) & (ctx->pair_cap - 1);
        ctx->pairs[slot] = c->batch[i];
        ctx->pairs[slot].used = true;
        gm_pair_wipe_keys(&ctx->pairs[slot]);
        ctx->pair_count++;
        gm_pair_wipe_keys(&c->batch[i]);
    }
    out_append(c, "OK added=%u\n", nbatch);
    batch_discard(c);
    return;
fail:
    for (unsigned i = 0; i < added; i++)
        ctx->backend->delete_pair(&c->batch[i], NULL, 0);
    err_reply(c, GM_EBACKEND, err[0] ? err : "batch");
    batch_discard(c);
}

static int batch_add_line(gm_client_t *c, char **f, int n)
{
    gm_pair_t tmp;
    char err[128] = {0};

    if (strcmp(f[0], "PAIR") != 0)
        return -1;
    if (gm_pair_parse(f + 1, n - 1, &tmp, err, sizeof(err)) != GM_OK) {
        gm_pair_wipe_keys(&tmp);
        return -1;
    }
    if (c->nbatch >= c->batch_cap) {
        unsigned cap = c->batch_cap == 0 ? 64 : c->batch_cap * 2;
        gm_pair_t *fresh = realloc(c->batch, cap * sizeof(*fresh));
        if (fresh == NULL) {
            gm_pair_wipe_keys(&tmp);
            return -1;
        }
        c->batch = fresh;
        c->batch_cap = cap;
    }
    c->batch[c->nbatch++] = tmp;
    return 0;
}

static bool handle_line(gm_ctx_t *ctx, gm_client_t *c, char *line)
{
    char *f[GM_MAX_FIELDS];
    int n = gm_split(line, f, GM_MAX_FIELDS);

    if (n < 1) {
        err_reply(c, GM_ESYNTAX, "empty");
        return false;
    }
    if (!c->hello_done) {
        char msg[64];
        if (strncmp(f[0], "HELLO", 5) == 0 && n >= 2) {
            uint64_t v;
            if (gm_parse_u64(f[1], &v) == 0 && v == GM_VERSION) {
                c->hello_done = true;
                out_append(c, "OK version=%d\n", GM_VERSION);
                return false;
            }
            snprintf(msg, sizeof(msg), "ERR VERSION want=%d got=%s\n",
                     GM_VERSION, f[1]);
        } else {
            snprintf(msg, sizeof(msg), "ERR VERSION want=%d\n", GM_VERSION);
        }
        (void)send(c->fd, msg, strlen(msg), MSG_NOSIGNAL);
        client_close(ctx, c);
        return true; /* the client is gone */
    }

    if (c->in_batch) {
        if (strcmp(f[0], "END") == 0) {
            batch_commit(ctx, c);
        } else if (batch_add_line(c, f, n) != 0) {
            err_reply(c, GM_ESYNTAX, "bad batch line");
            batch_discard(c);
        }
        return false;
    }

    if (strcmp(f[0], "PING") == 0 && n == 1) {
        out_append(c, "OK version=%d pairs=%u\n", GM_VERSION, ctx->pair_count);
    } else if (strcmp(f[0], "CAPS") == 0 && n == 1) {
        cmd_caps(ctx, c);
    } else if ((strcmp(f[0], "ADD") == 0 || strcmp(f[0], "UPD") == 0) && n >= 2) {
        cmd_add_or_upd(ctx, c, f, n, strcmp(f[0], "UPD") == 0);
    } else if (strcmp(f[0], "DEL") == 0 && n == 2) {
        cmd_del(ctx, c, f[1]);
    } else if (strcmp(f[0], "STATS") == 0 && (n == 1 || n == 2)) {
        uint64_t id = 0;
        if (n == 2) {
            if (strncmp(f[1], "pair=", 5) != 0 || gm_parse_u64(f[1] + 5, &id) != 0) {
                err_reply(c, GM_ESYNTAX, "bad pair");
                return false;
            }
        }
        cmd_stats(ctx, c, id, n == 1);
    } else if (strcmp(f[0], "FLUSH") == 0 && n == 1) {
        char err[128] = {0};
        if (gm_pair_flush(ctx, err, sizeof(err)) == GM_OK)
            out_append(c, "OK\n");
        else
            err_reply(c, GM_EBACKEND, err[0] ? err : "flush");
    } else if (strcmp(f[0], "DUMP") == 0 && n == 1) {
        cmd_dump(ctx, c);
    } else if (strcmp(f[0], "WATCH") == 0 && n == 1) {
        c->watch = true;
        out_append(c, "OK\n");
    } else if (strcmp(f[0], "BATCH") == 0 && n == 1) {
        c->in_batch = true;
    } else {
        err_reply(c, GM_ESYNTAX, "unknown command");
    }
    return false;
}

int gm_control_init(gm_ctx_t *ctx)
{
    struct sockaddr_un addr;
    struct epoll_event ev;

    ctx->ctl_fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (ctx->ctl_fd < 0)
        return -1;
    unlink(ctx->sock_path);
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path, ctx->sock_path, strlen(ctx->sock_path) + 1);
    if (bind(ctx->ctl_fd, (struct sockaddr *)&addr, sizeof(addr)) != 0 ||
        listen(ctx->ctl_fd, 64) != 0)
        return -1;
    memset(&ev, 0, sizeof(ev));
    ev.events = EPOLLIN;
    ev.data.fd = ctx->ctl_fd;
    if (epoll_ctl(ctx->epfd, EPOLL_CTL_ADD, ctx->ctl_fd, &ev) != 0)
        return -1;
    return 0;
}

void gm_control_close(gm_ctx_t *ctx)
{
    while (ctx->clients != NULL)
        client_close(ctx, ctx->clients);
    if (ctx->ctl_fd >= 0) {
        close(ctx->ctl_fd);
        ctx->ctl_fd = -1;
    }
    unlink(ctx->sock_path);
}

void gm_control_event(gm_ctx_t *ctx, struct epoll_event *ev)
{
    if (ev->data.fd == ctx->ctl_fd) {
        for (;;) {
            int fd = accept4(ctx->ctl_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
            gm_client_t *c;
            struct epoll_event cev;
            if (fd < 0)
                break;
            c = calloc(1, sizeof(*c));
            if (c == NULL) {
                close(fd);
                continue;
            }
            c->fd = fd;
            c->next = ctx->clients;
            ctx->clients = c;
            memset(&cev, 0, sizeof(cev));
            cev.events = EPOLLIN;
            cev.data.fd = fd;
            if (epoll_ctl(ctx->epfd, EPOLL_CTL_ADD, fd, &cev) != 0)
                client_close(ctx, c);
        }
        return;
    }

    gm_client_t *c = ctx->clients;
    while (c != NULL && c->fd != ev->data.fd)
        c = c->next;
    if (c == NULL)
        return;
    if (ev->events & EPOLLOUT)
        out_flush(ctx, c);
    if (ev->events & (EPOLLIN | EPOLLHUP | EPOLLERR)) {
        for (;;) {
            ssize_t n = read(c->fd, c->in + c->in_len, sizeof(c->in) - c->in_len - 1);
            if (n < 0) {
                if (errno == EINTR)
                    continue;
                break;
            }
            if (n == 0) {
                client_close(ctx, c);
                return;
            }
            c->in_len += (size_t)n;
            for (;;) {
                char *nl = memchr(c->in, '\n', c->in_len);
                size_t used;
                if (nl == NULL)
                    break;
                *nl = '\0';
                if (handle_line(ctx, c, c->in))
                    return; /* handle_line closed the client */
                used = (size_t)(nl + 1 - c->in);
                c->in_len -= used;
                memmove(c->in, nl + 1, c->in_len);
            }
            if (c->in_len + 1 >= sizeof(c->in)) {
                err_reply(c, GM_ESYNTAX, "line too long");
                c->in_len = 0;
            }
        }
    }
    if (c != NULL)
        out_want_write(ctx, c);
}

/* ---- monitor ----------------------------------------------------------- */

int gm_monitor_init(gm_ctx_t *ctx)
{
    struct itimerspec its = {0};
    struct epoll_event ev;
    int monfd;

    ctx->timer_fd = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
    if (ctx->timer_fd < 0)
        return -1;
    its.it_interval.tv_sec = 1;
    its.it_value.tv_sec = 1;
    timerfd_settime(ctx->timer_fd, 0, &its, NULL);
    memset(&ev, 0, sizeof(ev));
    ev.events = EPOLLIN;
    ev.data.fd = ctx->timer_fd;
    if (epoll_ctl(ctx->epfd, EPOLL_CTL_ADD, ctx->timer_fd, &ev) != 0)
        return -1;
    monfd = ctx->backend->mon_fd();
    if (monfd >= 0) {
        ev.data.fd = monfd;
        if (epoll_ctl(ctx->epfd, EPOLL_CTL_ADD, monfd, &ev) != 0)
            return -1;
    }
    return 0;
}

void gm_monitor_close(gm_ctx_t *ctx)
{
    if (ctx->timer_fd >= 0) {
        close(ctx->timer_fd);
        ctx->timer_fd = -1;
    }
}

/* Called on the timerfd: refresh kernel stats, then raise threshold events. */
void gm_monitor_tick(gm_ctx_t *ctx)
{
    uint64_t expiry;

    (void)read(ctx->timer_fd, &expiry, sizeof(expiry));
    if (ctx->backend->refresh_all(ctx->pairs, ctx->pair_cap, NULL, 0) != 0)
        return;
    for (size_t i = 0; i < ctx->pair_cap; i++) {
        gm_pair_t *p = &ctx->pairs[i];
        if (!p->used)
            continue;
        /* RFC 4303 clause 2.2: reset before the 2^32nd packet. */
        if (!p->seq_near_end_reported && gm_seq_near_end(p->out_pkts)) {
            p->seq_near_end_reported = true;
            emit_pair_event(ctx, "SEQ_NEAR_END", p, p->spi_out, p->out_pkts);
        }
        if (p->in_ifail > p->reported_in_ifail) {
            emit_pair_event(ctx, "INTEGRITY_FAILURE", p, p->spi_in, p->in_ifail);
            p->reported_in_ifail = p->in_ifail;
        }
        if (p->out_ifail > p->reported_out_ifail) {
            emit_pair_event(ctx, "INTEGRITY_FAILURE", p, p->spi_out, p->out_ifail);
            p->reported_out_ifail = p->out_ifail;
        }
    }
}

void gm_control_expire(gm_ctx_t *ctx)
{
    ctx->backend->poll_events(event_emit, ctx);
}
