/* Unix-stream control socket: ASCII lines, ordered replies, WATCH pushes. */
#include "upd.h"

#include <errno.h>
#include <inttypes.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

static const char *status_text(upd_status_t st)
{
    switch (st) {
    case UPD_ESYNTAX:  return "SYNTAX";
    case UPD_ENOTFOUND: return "NOTFOUND";
    case UPD_ECONFLICT: return "CONFLICT";
    case UPD_ELIMIT:   return "LIMIT";
    default:           return "SYNTAX";
    }
}

static void out_append(upd_client_t *c, const char *fmt, ...)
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

static void out_want_write(upd_ctx_t *ctx, upd_client_t *c)
{
    struct epoll_event ev;

    if (c->out_len == 0)
        return;
    memset(&ev, 0, sizeof(ev));
    ev.events = EPOLLIN | EPOLLOUT;
    ev.data.fd = c->fd;
    epoll_ctl(ctx->epfd, EPOLL_CTL_MOD, c->fd, &ev);
}

static void out_flush(upd_ctx_t *ctx, upd_client_t *c)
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

static void err_reply(upd_client_t *c, upd_status_t st, const char *text)
{
    out_append(c, "ERR %s %s\n", status_text(st), text);
}

static void client_close(upd_ctx_t *ctx, upd_client_t *c)
{
    upd_client_t **pp = &ctx->clients;

    while (*pp != NULL && *pp != c)
        pp = &(*pp)->next;
    if (*pp == c)
        *pp = c->next;
    epoll_ctl(ctx->epfd, EPOLL_CTL_DEL, c->fd, NULL);
    close(c->fd);
    if (c->put != NULL)
        upd_session_free(c->put);
    free(c->out);
    free(c);
}

static void finish_put(upd_ctx_t *ctx, upd_client_t *c)
{
    char err[128] = {0};
    upd_status_t st = upd_session_commit(ctx, c->put, err, sizeof(err));

    if (st == UPD_OK) {
        out_append(c, "OK\n"); /* the session table owns the session now */
    } else {
        err_reply(c, st, err);
        upd_session_free(c->put);
    }
    c->put = NULL;
    c->in_put = false;
    c->put_seid = 0;
}

static void cmd_stats(upd_ctx_t *ctx, upd_client_t *c)
{
    for (size_t i = 0; i < ctx->session_cap; i++) {
        upd_session_t *s = ctx->sessions[i];
        if (s == NULL || s == (upd_session_t *)(uintptr_t)1)
            continue;
        for (unsigned j = 0; j < s->nurr; j++) {
            upd_urr_t *u = &s->urrs[j];
            out_append(c, "URR seid=%" PRIu64 " id=%" PRIu32
                          " ul_bytes=%" PRIu64 " dl_bytes=%" PRIu64
                          " ul_pkts=%" PRIu64 " dl_pkts=%" PRIu64 "\n",
                       s->seid, u->id, u->ul_bytes, u->dl_bytes,
                       u->ul_pkts, u->dl_pkts);
        }
    }
    out_append(c, "END\n");
}

static void handle_line(upd_ctx_t *ctx, upd_client_t *c, char *line)
{
    char *f[32];
    const char *v;
    uint64_t n;
    int nf;

    if (c->in_put) {
        if (strcmp(line, "END") == 0) {
            finish_put(ctx, c);
            return;
        }
        char copy[UPD_MAX_LINE];
        snprintf(copy, sizeof(copy), "%s", line);
        char err[128] = {0};
        upd_status_t st = upd_parse_rule(c->put, copy, err, sizeof(err));
        if (st != UPD_OK) {
            err_reply(c, st, err);
            upd_session_free(c->put);
            c->put = NULL;
            c->in_put = false;
        }
        return;
    }

    nf = upd_split(line, f, 32);
    if (nf < 1) {
        err_reply(c, UPD_ESYNTAX, "empty");
        return;
    }
    v = f[0];
    if (strcmp(v, "PING") == 0 && nf == 1) {
        out_append(c, "OK version=%d sessions=%u\n", UPD_VERSION,
                   ctx->session_count);
    } else if (strcmp(v, "FLUSH") == 0 && nf == 1) {
        upd_session_flush(ctx);
        out_append(c, "OK\n");
    } else if (strcmp(v, "STATS") == 0 && nf == 1) {
        cmd_stats(ctx, c);
    } else if (strcmp(v, "WATCH") == 0 && nf == 1) {
        c->watch = true;
        out_append(c, "OK\n");
    } else if (strcmp(v, "COUNTERS") == 0 && nf == 1) {
        const upd_counters_t *k = &ctx->counters;
        out_append(c, "OK rx_gtpu=%" PRIu64 " tx_gtpu=%" PRIu64
                      " rx_sgi=%" PRIu64 " tx_sgi=%" PRIu64
                      " drop_unknown_teid=%" PRIu64 " drop_no_pdr=%" PRIu64 " drop_spoof=%" PRIu64
                      " drop_gate=%" PRIu64 " drop_mbr=%" PRIu64
                      " drop_buffer=%" PRIu64 " drop_malformed=%" PRIu64 "\n",
                   k->rx_gtpu, k->tx_gtpu, k->rx_sgi, k->tx_sgi,
                   k->drop_unknown_teid, k->drop_no_pdr, k->drop_spoof, k->drop_gate,
                   k->drop_mbr, k->drop_buffer, k->drop_malformed);
    } else if ((strcmp(v, "PUT") == 0 || strcmp(v, "DEL") == 0) && nf == 2 &&
               strncmp(f[1], "seid=", 5) == 0 &&
               upd_parse_u64(f[1] + 5, &n) == 0) {
        if (strcmp(v, "PUT") == 0) {
            if (upd_session_find(ctx, n) == NULL &&
                ctx->session_count >= ctx->max_sessions) {
                err_reply(c, UPD_ELIMIT, "session limit");
                return;
            }
            c->put = upd_session_new(n);
            if (c->put == NULL) {
                err_reply(c, UPD_ELIMIT, "out of memory");
                return;
            }
            c->in_put = true;
            c->put_seid = n;
        } else {
            if (upd_session_find(ctx, n) == NULL) {
                err_reply(c, UPD_ENOTFOUND, "no session");
                return;
            }
            upd_session_delete(ctx, n);
            out_append(c, "OK\n");
        }
    } else {
        err_reply(c, UPD_ESYNTAX, "unknown command");
    }
}

int upd_control_init(upd_ctx_t *ctx)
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

void upd_control_close(upd_ctx_t *ctx)
{
    while (ctx->clients != NULL)
        client_close(ctx, ctx->clients);
    if (ctx->ctl_fd >= 0) {
        close(ctx->ctl_fd);
        ctx->ctl_fd = -1;
    }
    unlink(ctx->sock_path);
}

void upd_control_ddn(upd_ctx_t *ctx, uint64_t seid, uint32_t pdr_id)
{
    for (upd_client_t *c = ctx->clients; c != NULL; c = c->next) {
        if (!c->watch)
            continue;
        out_append(c, "DDN seid=%" PRIu64 " pdr=%" PRIu32 "\n", seid, pdr_id);
        out_want_write(ctx, c);
    }
}

/* TS 29.244 §5.10: a GTP-U Error Indication becomes an Error Indication Report to the CP.
 * The remote F-TEID is the one the error names (TS 29.281 §7.3.1). */
void upd_control_ei(upd_ctx_t *ctx, uint64_t seid, uint32_t teid, uint32_t addr)
{
    char ip[16];

    upd_ip4_str(addr, ip);
    for (upd_client_t *c = ctx->clients; c != NULL; c = c->next) {
        if (!c->watch)
            continue;
        out_append(c, "EI seid=%" PRIu64 " teid=%" PRIu32 " addr=%s\n", seid, teid, ip);
        out_want_write(ctx, c);
    }
}

void upd_control_event(upd_ctx_t *ctx, struct epoll_event *ev)
{
    if (ev->data.fd == ctx->ctl_fd) {
        for (;;) {
            int fd = accept4(ctx->ctl_fd, NULL, NULL,
                             SOCK_NONBLOCK | SOCK_CLOEXEC);
            upd_client_t *c;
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

    upd_client_t *c = ctx->clients;
    while (c != NULL && c->fd != ev->data.fd)
        c = c->next;
    if (c == NULL)
        return;
    if (ev->events & EPOLLOUT)
        out_flush(ctx, c);
    if (ev->events & (EPOLLIN | EPOLLHUP | EPOLLERR)) {
        for (;;) {
            ssize_t n = read(c->fd, c->in + c->in_len,
                             sizeof(c->in) - c->in_len - 1);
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
                handle_line(ctx, c, c->in);
                used = (size_t)(nl + 1 - c->in);
                c->in_len -= used;
                memmove(c->in, nl + 1, c->in_len);
            }
            if (c->in_len + 1 >= sizeof(c->in)) {
                err_reply(c, UPD_ESYNTAX, "line too long");
                c->in_len = 0;
            }
        }
    }
    if (c != NULL)
        out_want_write(ctx, c);
}
