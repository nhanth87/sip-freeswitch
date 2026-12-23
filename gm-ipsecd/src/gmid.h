/* gm-ipsecd: the Gm IPsec SA daemon (slice A). It programs the kernel xfrm
 * SAD/SPD for the two pairs of unidirectional ESP SAs that TS 33.203 clause 6
 * establishes between a UE and the P-CSCF, driven by the JVM over a versioned
 * text protocol on a unix socket. No SIP packet passes through this process.
 *
 * Specs (opened text, line-quoted):
 *   TS 33.203 (docs/3gpp/md/TS_33.203.md) clauses 6.2, 6.3, 7.1, Annex H, Annex I
 *   RFC 4301 (.agent/specs/rfc4301.txt) 4.1, 4.4.1, 4.4.2.1
 *   RFC 4303 (.agent/specs/rfc4303.txt) 2.1, 2.2, 2.3, 3.1.1
 *   RFC 3329 (.agent/specs/rfc3329.txt) — only as far as the SA parameters/ports
 *     of the security-mode set-up derive from it (the SIP side is slice B).
 */
#ifndef GMID_H
#define GMID_H

#include <netinet/in.h>
#include <signal.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/epoll.h>
#include <sys/socket.h>

#define GM_VERSION           1
#define GM_MAX_LINE          8192
#define GM_MAX_FIELDS        32
/* Largest key material this slice ever programs: AES-GCM/AES-GMAC carry a
 * 128-bit key plus a 32-bit salt (TS 33.203 Annex I), HMAC-SHA-1-96 a 160-bit
 * key — all 20 octets. */
#define GM_KEYLEN_MAX        32
#define GM_SOCK_PATH_MAX     108
#define GM_MAX_PAIRS_DEFAULT 65536
/* Anti-replay window. TS 33.203 clause 6.3 (line 1506): "The anti-replay
 * service shall be enabled in the UE and the P-CSCF on all established SAs." */
#define GM_REPLAY_WINDOW     32
/* RFC 4303 clause 2.1: SPI values 0 and 1..255 are reserved (IANA). */
#define GM_SPI_MIN           0x100u
/* TS 33.203 clause 7.1 (line 1604): "the SA duration has a fixed length of
 * 232-1" seconds. Life type is always seconds (line 1602). */
#define GM_SA_LIFETIME_SEC   0xFFFFFFFFULL
/* RFC 4303 clause 2.2: the sender's counter must be reset before the 2^32nd
 * packet. Emit SEQ_NEAR_END when the outbound SA is within this many packets. */
#define GM_SEQ_NEAR_END_GAP  (1u << 20)

typedef enum {
    GM_OK = 0,
    GM_ESYNTAX,
    GM_ENOTFOUND,
    GM_ECONFLICT,
    GM_ELIMIT,
    GM_EBACKEND,
    GM_EVERSION,
} gm_status_t;

typedef enum {
    GM_EALG_NULL = 0,
    GM_EALG_AES_CBC,
    GM_EALG_AES_GCM,
} gm_ealg_t;

typedef enum {
    GM_IALG_NULL = 0,
    GM_IALG_HMAC_SHA1_96,
    GM_IALG_AES_GMAC,
} gm_ialg_t;

/* One SA pair: two unidirectional ESP SAs that together protect traffic
 * between one P-CSCF protected port and one UE protected port (TS 33.203
 * clause 6.2 lines 1463-1466). The inbound SA carries spi_in (allocated by the
 * P-CSCF) and the outbound SA carries spi_out (allocated by the UE). */
typedef struct {
    uint64_t id;
    bool used;
    uint32_t local_ip;    /* network byte order (P-CSCF / local host) */
    uint32_t remote_ip;   /* network byte order (UE / remote peer) */
    uint16_t local_port;  /* host byte order (P-CSCF protected port) */
    uint16_t remote_port; /* host byte order (UE protected port) */
    uint32_t spi_in;
    uint32_t spi_out;
    gm_ealg_t ealg;
    gm_ialg_t ialg;
    uint8_t ck[GM_KEYLEN_MAX]; /* encryption key material (transient, wiped) */
    uint8_t ck_len;
    uint8_t ik[GM_KEYLEN_MAX]; /* integrity key material (transient, wiped) */
    uint8_t ik_len;
    /* Kernel stats snapshot (no secrets). */
    uint64_t in_pkts, in_bytes, out_pkts, out_bytes;
    uint32_t in_ifail, out_ifail;
    uint32_t in_replay, out_replay;
    uint32_t reported_in_ifail, reported_out_ifail;
    bool seq_near_end_reported;
} gm_pair_t;

typedef struct gm_backend gm_backend_t;

struct gm_backend {
    const char *name;
    bool built;
    bool offload;
    int (*init)(char *err, size_t errcap);
    void (*close)(void);
    int (*add_pair)(const gm_pair_t *p, char *err, size_t errcap);
    int (*delete_pair)(const gm_pair_t *p, char *err, size_t errcap);
    int (*flush)(char *err, size_t errcap);
    /* Refresh every pair's kernel stats in one GETSA dump. */
    int (*refresh_all)(gm_pair_t *pairs, size_t pair_cap, char *err, size_t errcap);
    /* Re-read the kernel SAD/SPD (survives a daemon restart). */
    void (*dump)(void (*emit)(void *ctx, const char *line), void *ctx);
    /* fd of the netlink monitor socket (expire group), or -1. */
    int (*mon_fd)(void);
    /* Drain pending netlink events (XFRM_MSG_EXPIRE). */
    void (*poll_events)(void (*emit)(void *ctx, const char *line), void *ctx);
};

typedef struct gm_client {
    int fd;
    char in[GM_MAX_LINE];
    size_t in_len;
    char *out;
    size_t out_len, out_cap;
    bool hello_done;
    bool watch;
    bool in_batch;
    gm_pair_t *batch;
    unsigned nbatch, batch_cap;
    struct gm_client *next;
} gm_client_t;

typedef struct {
    gm_backend_t *backend;
    char sock_path[GM_SOCK_PATH_MAX];
    int ctl_fd;
    int epfd;
    int timer_fd;
    uint32_t max_pairs;
    gm_pair_t *pairs;
    size_t pair_cap;
    unsigned pair_count;
    gm_client_t *clients;
    volatile sig_atomic_t stop;
} gm_ctx_t;

/* util.c */
int gm_parse_u64(const char *s, uint64_t *out);
int gm_parse_u32(const char *s, uint32_t *out);
int gm_parse_ip4(const char *s, uint32_t *out);
int gm_parse_hex(const char *s, uint8_t *out, size_t cap, size_t *n);
void gm_ip4_str(uint32_t ip, char out[16]);
uint64_t gm_hash64(uint64_t v);
uint64_t gm_now_ns(void);
int gm_split(char *line, char **fields, int max);
void gm_wipe(void *p, size_t n);

/* backend.c */
gm_backend_t *gm_backend_select(const char *name);
void gm_backend_caps(void (*emit)(void *ctx, const char *line), void *ctx);
const char *gm_status_text(gm_status_t st);

/* sa.c */
void gm_tables_init(gm_ctx_t *ctx);
void gm_tables_free(gm_ctx_t *ctx);
gm_pair_t *gm_pair_find(gm_ctx_t *ctx, uint64_t id);
void gm_pair_wipe_keys(gm_pair_t *p);
gm_status_t gm_pair_parse(char **f, int n, gm_pair_t *p, char *err, size_t errcap);
gm_status_t gm_pair_validate(const gm_pair_t *p, char *err, size_t errcap);
/* Store p (keys wiped) or return an error without touching the kernel. */
gm_status_t gm_pair_add(gm_ctx_t *ctx, gm_pair_t *p, char *err, size_t errcap);
gm_status_t gm_pair_update(gm_ctx_t *ctx, gm_pair_t *p, char *err, size_t errcap);
gm_status_t gm_pair_delete(gm_ctx_t *ctx, uint64_t id, char *err, size_t errcap);
gm_status_t gm_pair_flush(gm_ctx_t *ctx, char *err, size_t errcap);
void gm_pair_find_by_spi(gm_ctx_t *ctx, uint32_t spi, gm_pair_t **pair, bool *outbound);
bool gm_seq_near_end(uint64_t pkts);

/* xfrm.c — exposed for unit test: decode an XFRM_MSG_EXPIRE payload. */
void xfrm_decode_expire(const void *payload, uint32_t *spi, uint8_t *hard);

/* control.c */
int gm_control_init(gm_ctx_t *ctx);
void gm_control_close(gm_ctx_t *ctx);
void gm_control_event(gm_ctx_t *ctx, struct epoll_event *ev);
int gm_monitor_init(gm_ctx_t *ctx);
void gm_monitor_close(gm_ctx_t *ctx);
void gm_monitor_tick(gm_ctx_t *ctx);
void gm_control_expire(gm_ctx_t *ctx);

#endif
