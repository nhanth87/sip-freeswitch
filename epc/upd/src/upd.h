/* epc-upd: GTP-U user plane daemon (TS 29.281) and its v1 control protocol. */
#ifndef UPD_H
#define UPD_H

#include <netinet/in.h>
#include <signal.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/epoll.h>
#include <sys/socket.h>
#include <sys/uio.h>
#include <time.h>

#define UPD_VERSION           1
#define UPD_GTPU_PORT         2152
#define UPD_MAX_LINE          8192
#define UPD_MAX_GTPU_ADDRS    4
#define UPD_MAX_PDR           16
#define UPD_MAX_FAR           16
#define UPD_MAX_URR           16
#define UPD_MAX_QER           16
#define UPD_BUFFER_LIMIT      64
#define UPD_BATCH             32
#define UPD_JUMBO             8192
#define UPD_TOK_SCALE         1000ULL
#define UPD_IFNAME_LEN        16
#define UPD_SOCK_PATH_MAX     100

typedef enum {
    UPD_OK = 0,
    UPD_ESYNTAX = 1,
    UPD_ENOTFOUND = 2,
    UPD_ECONFLICT = 3,
    UPD_ELIMIT = 4
} upd_status_t;

typedef enum {
    UPD_FORW = 0,
    UPD_BUFF,
    UPD_DROP
} upd_action_t;

typedef enum {
    UPD_ACCESS = 0, /* UL: inner source is the UE */
    UPD_CORE       /* DL: inner destination is the UE */
} upd_src_t;

typedef struct {
    uint32_t ip; /* network byte order */
    uint32_t net;
    uint32_t mask;
    bool any;
} upd_ipfilter_t;

typedef struct {
    int proto; /* -1 = any */
    upd_ipfilter_t remote;
    upd_ipfilter_t local;
    uint16_t rport_lo, rport_hi;
    bool rport_any;
    uint16_t uport_lo, uport_hi;
    bool uport_any;
} upd_flow_t;

/* TS 29.281 Table 6.1-1 */
#define UPD_MSG_ECHO_REQ   1u
#define UPD_MSG_ECHO_RSP   2u
#define UPD_MSG_ERROR_IND  26u
#define UPD_MSG_EXT_NOTIF  31u
#define UPD_MSG_END_MARKER 254u
#define UPD_MSG_GPDU       255u

typedef struct {
    uint8_t version;
    uint8_t pt;
    uint8_t flags;
    uint8_t type;
    uint16_t len;
    uint32_t teid;
    bool has_seq;
    uint16_t seq;
    uint8_t npdu;
    bool unsupported_ext; /* an extension header that must be understood and is not */
    const uint8_t *payload;
    size_t payload_len;
} upd_gtpu_t;

typedef struct {
    uint8_t proto;
    uint32_t src, dst;
    bool has_ports;
    uint16_t sport, dport;
    size_t len; /* IPv4 total length */
} upd_ipinfo_t;

typedef struct {
    uint32_t id;
    unsigned prec;
    upd_src_t src;
    uint32_t far_id;
    bool has_teid;
    uint32_t teid;
    uint32_t addr; /* local GTP-U address, network byte order */
    bool has_ue;
    uint32_t ue;
    bool has_flow;
    upd_flow_t flow;
    uint32_t urr_ids[UPD_MAX_URR];
    unsigned nurr;
    uint32_t qer_ids[UPD_MAX_QER];
    unsigned nqer;
} upd_pdr_t;

typedef struct {
    uint32_t id;
    upd_action_t action;
    bool has_teid;
    uint32_t teid;
    uint32_t addr;       /* peer GTP-U address */
    uint32_t egress_addr; /* local address to send from */
    bool sndem;          /* this PUT asks for End Markers to the previous target (TS 29.244 §5.3.2) */
} upd_far_t;

typedef struct {
    uint32_t id;
    uint64_t ul_bytes, dl_bytes, ul_pkts, dl_pkts;
} upd_urr_t;

typedef struct {
    uint32_t id;
    bool gate_ul_open, gate_dl_open;
    bool has_mbr_ul, has_mbr_dl;
    uint64_t mbr_ul, mbr_dl; /* bit/s */
    /* GBR is a reservation, not a policing limit (TS 29.244 §8.2.9, TS 23.401 §4.7.3):
     * it is validated against the MBR and kept for the session, but the only rate this
     * daemon polices is the MBR. */
    bool has_gbr_ul, has_gbr_dl;
    uint64_t gbr_ul, gbr_dl;
    uint64_t tok_ul, tok_dl; /* bits * UPD_TOK_SCALE */
    uint64_t last_ul_ns;    /* one clock per direction: a shared clock would
                            * lose credit whenever the directions alternate */
    uint64_t last_dl_ns;
} upd_qer_t;

typedef struct upd_packet {
    struct upd_packet *next;
    uint32_t pdr_id;
    upd_src_t src;
    uint16_t len;
    uint8_t data[];
} upd_packet_t;

typedef struct upd_index {
    struct upd_index *next;
    size_t bucket; /* index_cap can exceed 65536, so not uint16_t */
    uint64_t seid;
    uint32_t pdr_id;
    bool ue_key;
    uint32_t addr; /* 0 = any local address */
    uint32_t key;  /* TEID or UE address */
} upd_index_t;

typedef struct {
    uint64_t seid;
    bool used;
    upd_pdr_t pdrs[UPD_MAX_PDR];
    unsigned npdr;
    upd_far_t fars[UPD_MAX_FAR];
    unsigned nfar;
    upd_urr_t urrs[UPD_MAX_URR];
    unsigned nurr;
    upd_qer_t qers[UPD_MAX_QER];
    unsigned nqer;
    upd_index_t idx[UPD_MAX_PDR * 2];
    unsigned nidx;
    upd_packet_t *buf_head, *buf_tail;
    unsigned buf_count;
    bool ddn_sent;
} upd_session_t;

typedef struct {
    uint64_t rx_gtpu, tx_gtpu, rx_sgi, tx_sgi;
    uint64_t drop_unknown_teid, drop_no_pdr, drop_spoof, drop_gate, drop_mbr,
            drop_buffer, drop_malformed;
} upd_counters_t;

typedef struct upd_client {
    int fd;
    char in[UPD_MAX_LINE];
    size_t in_len;
    char *out;
    size_t out_len, out_cap;
    bool in_put;
    uint64_t put_seid;
    upd_session_t *put;
    bool watch;
    struct upd_client *next;
} upd_client_t;

typedef struct {
    struct mmsghdr msg[UPD_BATCH];
    struct iovec iov[UPD_BATCH];
    struct sockaddr_in addr[UPD_BATCH];
    uint8_t data[UPD_BATCH][UPD_JUMBO];
    uint16_t len[UPD_BATCH];
    unsigned n;
} upd_udp_out_t;

typedef struct {
    uint32_t gtpu_addr[UPD_MAX_GTPU_ADDRS];
    unsigned ngtpu;
    int udp_fd[UPD_MAX_GTPU_ADDRS];
    char sock_path[256];
    int ctl_fd;
    int epfd;
    int tun_fd;
    char tun_name[UPD_IFNAME_LEN];
    uint32_t ue_pool, ue_mask;
    unsigned mtu;
    uint32_t max_sessions;
    upd_session_t **sessions;
    size_t session_cap;
    unsigned session_count, tombstones;
    upd_index_t **index;
    size_t index_cap;
    upd_client_t *clients;
    upd_counters_t counters;
    upd_udp_out_t udp_out[UPD_MAX_GTPU_ADDRS];
    struct iovec tun_out[UPD_BATCH];
    uint8_t tun_data[UPD_BATCH][UPD_JUMBO];
    unsigned tun_n;
    uint64_t boot_ns;
    volatile sig_atomic_t stop;
} upd_ctx_t;

/* util.c */
int upd_parse_u64(const char *s, uint64_t *out);
int upd_parse_u32(const char *s, uint32_t *out);
int upd_parse_ip4(const char *s, uint32_t *out);
int upd_parse_cidr(const char *s, uint32_t *net, uint32_t *mask);
void upd_ip4_str(uint32_t ip, char out[16]);
uint64_t upd_hash64(uint64_t v);
uint32_t upd_hash_bytes(const void *p, size_t n);
uint64_t upd_now_ns(void);
int upd_split(char *line, char **fields, int max);

/* gtpu.c */
int upd_gtpu_decode(const uint8_t *buf, size_t len, upd_gtpu_t *out);
/* §7.3.1: TEID Data I (§8.3, TV) and GTP-U Peer Address (§8.4, TLV) of a received Error Indication. */
int upd_gtpu_parse_error_ind(const upd_gtpu_t *g, uint32_t *teid, uint32_t *peer);
size_t upd_gtpu_encode(uint8_t *out, size_t cap, uint8_t type, uint32_t teid,
                       const uint8_t *payload, size_t plen, bool with_seq,
                       uint16_t seq);
size_t upd_gtpu_echo_response(uint8_t *out, size_t cap, const upd_gtpu_t *req);
size_t upd_gtpu_error_ind(uint8_t *out, size_t cap, uint32_t teid, uint32_t dst);
size_t upd_gtpu_ext_notification(uint8_t *out, size_t cap);

/* flow.c */
int upd_flow_parse(const char *s, upd_flow_t *out);
bool upd_flow_match(const upd_flow_t *f, const upd_ipinfo_t *ip, bool uplink);
int upd_ip4_info(const uint8_t *buf, size_t len, upd_ipinfo_t *out);

/* qer.c */
void upd_qer_init(upd_qer_t *q, uint64_t mbr_ul, uint64_t mbr_dl,
                  bool has_mbr_ul, bool has_mbr_dl,
                  bool gate_ul_open, bool gate_dl_open, uint64_t now_ns);
bool upd_qer_allow(upd_qer_t *q, bool uplink, size_t bytes, uint64_t now_ns);

/* session.c */
void upd_tables_init(upd_ctx_t *ctx);
void upd_tables_free(upd_ctx_t *ctx);
upd_session_t *upd_session_new(uint64_t seid);
void upd_session_free(upd_session_t *s);
upd_status_t upd_parse_rule(upd_session_t *s, char *line, char *err, size_t errcap);
upd_status_t upd_session_commit(upd_ctx_t *ctx, upd_session_t *s, char *err,
                                size_t errcap);
void upd_session_delete(upd_ctx_t *ctx, uint64_t seid);
void upd_session_flush(upd_ctx_t *ctx);
upd_session_t *upd_session_find(upd_ctx_t *ctx, uint64_t seid);
upd_session_t *upd_session_find_by_remote(upd_ctx_t *ctx, uint32_t teid, uint32_t addr);
const upd_pdr_t *upd_select_pdr_teid(upd_ctx_t *ctx, uint32_t local,
                                     uint32_t teid, const upd_ipinfo_t *ip,
                                     upd_session_t **owner);
const upd_pdr_t *upd_select_pdr_ue(upd_ctx_t *ctx, uint32_t ue,
                                   const upd_ipinfo_t *ip,
                                   upd_session_t **owner);
const upd_far_t *upd_pdr_far(const upd_session_t *s, const upd_pdr_t *p);
void upd_accumulate(upd_session_t *s, const upd_pdr_t *p, size_t bytes,
                    bool uplink);

/* control.c */
int upd_control_init(upd_ctx_t *ctx);
void upd_control_close(upd_ctx_t *ctx);
void upd_control_event(upd_ctx_t *ctx, struct epoll_event *ev);
void upd_control_ddn(upd_ctx_t *ctx, uint64_t seid, uint32_t pdr_id);
void upd_control_ei(upd_ctx_t *ctx, uint64_t seid, uint32_t teid, uint32_t addr);

/* datapath.c */
int upd_datapath_init(upd_ctx_t *ctx);
void upd_datapath_close(upd_ctx_t *ctx);
int upd_datapath_run(upd_ctx_t *ctx);
int upd_udp_send(upd_ctx_t *ctx, int sock, uint32_t peer, uint8_t type,
                 uint32_t teid, const uint8_t *payload, size_t len);
bool upd_teid_known(upd_ctx_t *ctx, uint32_t local, uint32_t teid);
void upd_forward_inner(upd_ctx_t *ctx, upd_session_t *s, const upd_pdr_t *p,
                       const uint8_t *inner, size_t len);
/* Egress without the QER check, for packets already gated when buffered. */
void upd_egress_inner(upd_ctx_t *ctx, upd_session_t *s, const upd_pdr_t *p,
                      const uint8_t *inner, size_t len);
void upd_end_marker(upd_ctx_t *ctx, uint32_t local, uint32_t peer,
                    uint32_t teid);

#endif
