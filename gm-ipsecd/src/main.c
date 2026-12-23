/* gm-ipsecd entry point: argument validation, backend selection, epoll loop. */
#include "gmid.h"

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static gm_ctx_t *g_ctx;

static void on_signal(int sig)
{
    (void)sig;
    if (g_ctx != NULL)
        g_ctx->stop = 1;
}

static void usage(FILE *out)
{
    fprintf(out,
            "usage: gm-ipsecd [--sock PATH] [--backend NAME] [--max-pairs N]\n"
            "  --backend: xfrm (built) | xfrm-offload | qat | dpdk (not built)\n");
}

static int next_arg(int argc, char **argv, int *i, const char **out)
{
    if (*i + 1 >= argc) {
        fprintf(stderr, "gm-ipsecd: %s needs a value\n", argv[*i]);
        return -1;
    }
    *out = argv[++(*i)];
    return 0;
}

static int parse_args(gm_ctx_t *ctx, int argc, char **argv)
{
    const char *backend_name = "xfrm";

    memset(ctx, 0, sizeof(*ctx));
    ctx->ctl_fd = -1;
    ctx->epfd = -1;
    ctx->timer_fd = -1;
    ctx->max_pairs = GM_MAX_PAIRS_DEFAULT;
    snprintf(ctx->sock_path, sizeof(ctx->sock_path), "/run/gm-ipsecd.sock");

    for (int i = 1; i < argc; i++) {
        const char *v;
        if (strcmp(argv[i], "--help") == 0) {
            usage(stdout);
            return 1;
        } else if (strcmp(argv[i], "--sock") == 0) {
            if (next_arg(argc, argv, &i, &v) != 0 || *v == '\0' ||
                strlen(v) >= GM_SOCK_PATH_MAX) {
                fprintf(stderr, "gm-ipsecd: bad --sock\n");
                return -1;
            }
            snprintf(ctx->sock_path, sizeof(ctx->sock_path), "%s", v);
        } else if (strcmp(argv[i], "--backend") == 0) {
            if (next_arg(argc, argv, &i, &v) != 0) {
                fprintf(stderr, "gm-ipsecd: bad --backend\n");
                return -1;
            }
            backend_name = v;
        } else if (strcmp(argv[i], "--max-pairs") == 0) {
            uint64_t n;
            if (next_arg(argc, argv, &i, &v) != 0 ||
                gm_parse_u64(v, &n) != 0 || n == 0 || n > 1000000) {
                fprintf(stderr, "gm-ipsecd: bad --max-pairs\n");
                return -1;
            }
            ctx->max_pairs = (uint32_t)n;
        } else {
            fprintf(stderr, "gm-ipsecd: unknown option %s\n", argv[i]);
            usage(stderr);
            return -1;
        }
    }

    ctx->backend = gm_backend_select(backend_name);
    if (ctx->backend == NULL) {
        fprintf(stderr, "gm-ipsecd: unknown backend '%s'\n", backend_name);
        return -1;
    }
    if (!ctx->backend->built) {
        /* Selecting a backend that is not built is refused, never silently
         * replaced by xfrm (TASK W40 item 3). */
        fprintf(stderr,
                "gm-ipsecd: backend '%s' is not built; refusing to start "
                "(built backends: xfrm)\n",
                backend_name);
        return -1;
    }
    return 0;
}

int main(int argc, char **argv)
{
    gm_ctx_t ctx;
    struct sigaction sa;
    char err[256];
    int rc = 1;
    int parsed = parse_args(&ctx, argc, argv);

    if (parsed == 1)
        return 0;
    if (parsed != 0)
        return 2;
    g_ctx = &ctx;

    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_signal;
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);

    if (ctx.backend->init(err, sizeof(err)) != 0) {
        fprintf(stderr, "gm-ipsecd: backend init failed: %s\n", err);
        goto out;
    }

    ctx.epfd = epoll_create1(EPOLL_CLOEXEC);
    if (ctx.epfd < 0) {
        fprintf(stderr, "gm-ipsecd: epoll_create1: %s\n", strerror(errno));
        goto out;
    }

    gm_tables_init(&ctx);
    if (ctx.pairs == NULL) {
        fprintf(stderr, "gm-ipsecd: cannot allocate pair table\n");
        goto out;
    }
    if (gm_control_init(&ctx) != 0) {
        fprintf(stderr, "gm-ipsecd: control init failed: %s\n", strerror(errno));
        goto out;
    }
    if (gm_monitor_init(&ctx) != 0) {
        fprintf(stderr, "gm-ipsecd: monitor init failed: %s\n", strerror(errno));
        goto out;
    }

    for (;;) {
        struct epoll_event ev[64];
        int n = epoll_wait(ctx.epfd, ev, 64, -1);

        if (n < 0) {
            if (errno == EINTR)
                continue;
            break;
        }
        for (int i = 0; i < n; i++) {
            int fd = ev[i].data.fd;
            int monfd = ctx.backend->mon_fd();
            if (fd == ctx.timer_fd) {
                gm_monitor_tick(&ctx);
            } else if (monfd >= 0 && fd == monfd) {
                gm_control_expire(&ctx);
            } else {
                gm_control_event(&ctx, &ev[i]);
            }
        }
        if (ctx.stop)
            break;
    }
    rc = 0;

out:
    gm_monitor_close(&ctx);
    gm_control_close(&ctx);
    gm_tables_free(&ctx);
    ctx.backend->close();
    g_ctx = NULL;
    return rc;
}
