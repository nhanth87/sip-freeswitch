/* epc-upd entry point: argument validation, signal-driven clean shutdown. */
#include "upd.h"

#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static upd_ctx_t *g_ctx;

static void on_signal(int sig)
{
    (void)sig;
    if (g_ctx != NULL)
        g_ctx->stop = 1;
}

static void usage(FILE *out)
{
    fprintf(out,
            "usage: epc-upd --gtpu-addr A [--gtpu-addr B] [--sock PATH]\n"
            "              [--tun NAME --ue-pool CIDR] [--mtu N] "
            "[--max-sessions N]\n");
}

static int next_arg(int argc, char **argv, int *i, const char **out)
{
    if (*i + 1 >= argc) {
        fprintf(stderr, "epc-upd: %s needs a value\n", argv[*i]);
        return -1;
    }
    *out = argv[++(*i)];
    return 0;
}

static int parse_args(upd_ctx_t *ctx, int argc, char **argv)
{
    bool have_pool = false;

    memset(ctx, 0, sizeof(*ctx));
    ctx->ctl_fd = -1;
    ctx->tun_fd = -1;
    ctx->epfd = -1;
    for (unsigned i = 0; i < UPD_MAX_GTPU_ADDRS; i++)
        ctx->udp_fd[i] = -1;
    ctx->mtu = 1400;
    ctx->max_sessions = 20000;
    snprintf(ctx->sock_path, sizeof(ctx->sock_path), "/run/epc-upd.sock");

    for (int i = 1; i < argc; i++) {
        const char *v;
        if (strcmp(argv[i], "--help") == 0) {
            usage(stdout);
            return 1;
        } else if (strcmp(argv[i], "--gtpu-addr") == 0) {
            if (next_arg(argc, argv, &i, &v) != 0 ||
                ctx->ngtpu >= UPD_MAX_GTPU_ADDRS ||
                upd_parse_ip4(v, &ctx->gtpu_addr[ctx->ngtpu]) != 0) {
                fprintf(stderr, "epc-upd: bad --gtpu-addr\n");
                return -1;
            }
            for (unsigned j = 0; j < ctx->ngtpu; j++) {
                if (ctx->gtpu_addr[j] == ctx->gtpu_addr[ctx->ngtpu]) {
                    fprintf(stderr, "epc-upd: duplicate --gtpu-addr\n");
                    return -1;
                }
            }
            ctx->ngtpu++;
        } else if (strcmp(argv[i], "--sock") == 0) {
            if (next_arg(argc, argv, &i, &v) != 0 || *v == '\0' ||
                strlen(v) >= UPD_SOCK_PATH_MAX) {
                fprintf(stderr, "epc-upd: bad --sock\n");
                return -1;
            }
            snprintf(ctx->sock_path, sizeof(ctx->sock_path), "%s", v);
        } else if (strcmp(argv[i], "--tun") == 0) {
            if (next_arg(argc, argv, &i, &v) != 0 || *v == '\0' ||
                strlen(v) >= sizeof(ctx->tun_name)) {
                fprintf(stderr, "epc-upd: bad --tun\n");
                return -1;
            }
            snprintf(ctx->tun_name, sizeof(ctx->tun_name), "%s", v);
        } else if (strcmp(argv[i], "--ue-pool") == 0) {
            if (next_arg(argc, argv, &i, &v) != 0 ||
                upd_parse_cidr(v, &ctx->ue_pool, &ctx->ue_mask) != 0) {
                fprintf(stderr, "epc-upd: bad --ue-pool\n");
                return -1;
            }
            have_pool = true;
        } else if (strcmp(argv[i], "--mtu") == 0) {
            uint64_t n;
            if (next_arg(argc, argv, &i, &v) != 0 ||
                upd_parse_u64(v, &n) != 0 || n < 576 || n > 9000) {
                fprintf(stderr, "epc-upd: bad --mtu\n");
                return -1;
            }
            ctx->mtu = (unsigned)n;
        } else if (strcmp(argv[i], "--max-sessions") == 0) {
            uint64_t n;
            if (next_arg(argc, argv, &i, &v) != 0 ||
                upd_parse_u64(v, &n) != 0 || n == 0 || n > 1000000) {
                fprintf(stderr, "epc-upd: bad --max-sessions\n");
                return -1;
            }
            ctx->max_sessions = (uint32_t)n;
        } else {
            fprintf(stderr, "epc-upd: unknown option %s\n", argv[i]);
            usage(stderr);
            return -1;
        }
    }
    if (ctx->ngtpu == 0) {
        fprintf(stderr, "epc-upd: --gtpu-addr is required\n");
        return -1;
    }
    if (ctx->tun_name[0] != '\0' && !have_pool) {
        fprintf(stderr, "epc-upd: --tun needs --ue-pool\n");
        return -1;
    }
    if (have_pool && ctx->tun_name[0] == '\0') {
        fprintf(stderr, "epc-upd: --ue-pool needs --tun\n");
        return -1;
    }
    return 0;
}

int main(int argc, char **argv)
{
    upd_ctx_t ctx;
    struct sigaction sa;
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

    upd_tables_init(&ctx);
    if (ctx.sessions == NULL || ctx.index == NULL) {
        fprintf(stderr, "epc-upd: cannot allocate session tables\n");
        goto out;
    }
    if (upd_datapath_init(&ctx) != 0) {
        fprintf(stderr, "epc-upd: datapath init failed: %s\n", strerror(errno));
        goto out;
    }
    if (upd_control_init(&ctx) != 0) {
        fprintf(stderr, "epc-upd: control init failed: %s\n", strerror(errno));
        goto out;
    }
    rc = upd_datapath_run(&ctx) == 0 ? 0 : 1;

out:
    upd_control_close(&ctx);
    upd_datapath_close(&ctx);
    upd_tables_free(&ctx);
    g_ctx = NULL;
    return rc;
}
