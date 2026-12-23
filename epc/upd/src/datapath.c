/* epoll event loop, batched UDP 2152 I/O (TS 29.281 §4) and TUN SGi side. */
#include "upd.h"

#include <errno.h>
#include <fcntl.h>
#include <linux/if_tun.h>
#include <net/if.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>

static int sock_for_addr(const upd_ctx_t *ctx, uint32_t addr)
{
    for (unsigned i = 0; i < ctx->ngtpu; i++)
        if (ctx->gtpu_addr[i] == addr)
            return (int)i;
    return 0;
}

/* Batched sendmmsg. A short send leaves the tail queued; the iovecs are
 * rebuilt every time because they point into the shifted payloads. */
static void flush_udp(upd_ctx_t *ctx, int idx)
{
    upd_udp_out_t *out = &ctx->udp_out[idx];
    struct mmsghdr msgs[UPD_BATCH];
    ssize_t sent;
    unsigned left;

    if (out->n == 0)
        return;
    memset(msgs, 0, sizeof(msgs));
    for (unsigned i = 0; i < out->n; i++) {
        out->iov[i].iov_base = out->data[i];
        out->iov[i].iov_len = out->len[i];
        msgs[i].msg_hdr.msg_name = &out->addr[i];
        msgs[i].msg_hdr.msg_namelen = sizeof(out->addr[i]);
        msgs[i].msg_hdr.msg_iov = &out->iov[i];
        msgs[i].msg_hdr.msg_iovlen = 1;
        msgs[i].msg_len = out->len[i];
    }
    sent = sendmmsg(ctx->udp_fd[idx], msgs, out->n, MSG_DONTWAIT);
    if (sent <= 0)
        return;
    left = out->n - (unsigned)sent;
    for (unsigned i = 0; i < left; i++) {
        memmove(out->data[i], out->data[i + (unsigned)sent],
                out->len[i + (unsigned)sent]);
        out->addr[i] = out->addr[i + (unsigned)sent];
        out->len[i] = out->len[i + (unsigned)sent];
    }
    out->n = left;
}

/* The next free slot of the send batch, or NULL when the socket is blocked and the batch is full. */
static uint8_t *udp_slot(upd_ctx_t *ctx, int sock)
{
    upd_udp_out_t *out;

    if (sock < 0 || (unsigned)sock >= ctx->ngtpu || ctx->udp_fd[sock] < 0)
        return NULL;
    out = &ctx->udp_out[sock];
    if (out->n >= UPD_BATCH)
        flush_udp(ctx, sock);
    return out->n >= UPD_BATCH ? NULL : out->data[out->n];
}

/* Queue the message of n octets written to the slot. port is in network order. */
static int udp_commit(upd_ctx_t *ctx, int sock, uint32_t peer, uint16_t port, size_t n)
{
    upd_udp_out_t *out = &ctx->udp_out[sock];

    if (n == 0)
        return -1;
    memset(&out->addr[out->n], 0, sizeof(out->addr[out->n]));
    out->addr[out->n].sin_family = AF_INET;
    out->addr[out->n].sin_addr.s_addr = peer;
    out->addr[out->n].sin_port = port;
    out->len[out->n] = (uint16_t)n;
    out->n++;
    ctx->counters.tx_gtpu++;
    return 0;
}

/* G-PDU and End Marker: UDP destination port 2152 (TS 29.281 §4.4.2.3, §4.4.2.6), S flag 0 (§5.1). */
int upd_udp_send(upd_ctx_t *ctx, int sock, uint32_t peer, uint8_t type,
                 uint32_t teid, const uint8_t *payload, size_t len)
{
    uint8_t *slot = udp_slot(ctx, sock);

    if (slot == NULL)
        return -1;
    return udp_commit(ctx, sock, peer, htons(UPD_GTPU_PORT),
                      upd_gtpu_encode(slot, UPD_JUMBO, type, teid, payload, len, false, 0));
}

/* TS 29.281 §7.3.2: End Marker, no information element, on the old tunnel. */
void upd_end_marker(upd_ctx_t *ctx, uint32_t local, uint32_t peer,
                    uint32_t teid)
{
    upd_udp_send(ctx, sock_for_addr(ctx, local), peer, UPD_MSG_END_MARKER, teid, NULL, 0);
}

static bool write_tun(upd_ctx_t *ctx, const uint8_t *pkt, size_t len)
{
    ssize_t n;

    if (ctx->tun_fd < 0) {
        ctx->counters.drop_buffer++; /* no SGi side configured */
        return false;
    }
    if (len > ctx->mtu) {
        ctx->counters.drop_malformed++; /* cannot be carried on SGi */
        return false;
    }
    n = write(ctx->tun_fd, pkt, len);
    if (n < 0) {
        ctx->counters.drop_buffer++;
        if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)
            fprintf(stderr, "epc-upd: tun write: %s\n", strerror(errno));
        return false;
    }
    return (size_t)n == len;
}

/* FAR egress: encapsulate, hand to SGi, or buffer. No QER check here: a
 * buffered packet was already gated when it was buffered. */
void upd_egress_inner(upd_ctx_t *ctx, upd_session_t *s, const upd_pdr_t *p,
                      const uint8_t *inner, size_t len)
{
    const upd_far_t *far = upd_pdr_far(s, p);
    bool uplink = p->src == UPD_ACCESS;

    if (far == NULL || far->action == UPD_DROP)
        return;
    if (far->action == UPD_BUFF) {
        upd_packet_t *pkt;

        if (s->buf_count >= UPD_BUFFER_LIMIT) {
            ctx->counters.drop_buffer++;
            return;
        }
        pkt = malloc(sizeof(*pkt) + len);
        if (pkt == NULL) {
            ctx->counters.drop_buffer++;
            return;
        }
        pkt->next = NULL;
        pkt->pdr_id = p->id;
        pkt->src = p->src;
        pkt->len = (uint16_t)len;
        memcpy(pkt->data, inner, len);
        if (s->buf_tail != NULL)
            s->buf_tail->next = pkt;
        else
            s->buf_head = pkt;
        s->buf_tail = pkt;
        s->buf_count++;
        if (!uplink && !s->ddn_sent) {
            s->ddn_sent = true;
            upd_control_ddn(ctx, s->seid, p->id);
        }
        return;
    }
    if (far->has_teid) {
        int sock = sock_for_addr(ctx, far->egress_addr);

        if (upd_udp_send(ctx, sock, far->addr, UPD_MSG_GPDU, far->teid, inner, len) != 0) {
            ctx->counters.drop_buffer++; /* GTP-U queue full */
            return;
        }
    } else if (write_tun(ctx, inner, len)) {
        ctx->counters.tx_sgi++;
    }
    upd_accumulate(s, p, len, uplink);
}

void upd_forward_inner(upd_ctx_t *ctx, upd_session_t *s, const upd_pdr_t *p,
                       const uint8_t *inner, size_t len)
{
    uint64_t now = upd_now_ns();

    for (unsigned i = 0; i < p->nqer; i++) {
        upd_qer_t *q = NULL;

        for (unsigned j = 0; j < s->nqer; j++)
            if (s->qers[j].id == p->qer_ids[i])
                q = &s->qers[j];
        if (q == NULL)
            continue;
        if (!(p->src == UPD_ACCESS ? q->gate_ul_open : q->gate_dl_open)) {
            ctx->counters.drop_gate++;
            return;
        }
        if (!upd_qer_allow(q, p->src == UPD_ACCESS, len, now)) {
            ctx->counters.drop_mbr++;
            return;
        }
    }
    upd_egress_inner(ctx, s, p, inner, len);
}

static void process_gtpu(upd_ctx_t *ctx, int idx, const uint8_t *buf,
                         size_t len, const struct sockaddr_in *from)
{
    upd_gtpu_t g;
    upd_ipinfo_t ip;
    upd_session_t *s = NULL;
    const upd_pdr_t *p;
    uint8_t *slot;

    ctx->counters.rx_gtpu++;
    if (upd_gtpu_decode(buf, len, &g) != 0) {
        ctx->counters.drop_malformed++;
        return;
    }
    if (g.type == UPD_MSG_ECHO_REQ) {
        /* §4.4.2.2: back to the source port of the request. */
        if ((slot = udp_slot(ctx, idx)) != NULL)
            udp_commit(ctx, idx, from->sin_addr.s_addr, from->sin_port, upd_gtpu_echo_response(slot, UPD_JUMBO, &g));
        return;
    }
    if (g.type == UPD_MSG_ERROR_IND) {
        /* TS 29.244 §5.10: report the remote F-TEID to the CP that owns the session. */
        uint32_t teid, peer;

        if (upd_gtpu_parse_error_ind(&g, &teid, &peer) == 0) {
            upd_session_t *owner = upd_session_find_by_remote(ctx, teid, peer);

            if (owner != NULL)
                upd_control_ei(ctx, owner->seid, teid, peer);
        }
        return;
    }
    if (g.type != UPD_MSG_GPDU)
        return; /* End Marker for an unknown TEID is ignored (§7.3.2.1); the UP sends no Echo Request itself */
    if (g.unsupported_ext) {
        /* §5.2.1: comprehension required and not given: notify the sender, discard. */
        fprintf(stderr, "epc-upd: G-PDU with an unsupported mandatory extension header dropped\n");
        ctx->counters.drop_malformed++;
        if ((slot = udp_slot(ctx, idx)) != NULL)
            udp_commit(ctx, idx, from->sin_addr.s_addr, htons(UPD_GTPU_PORT), upd_gtpu_ext_notification(slot, UPD_JUMBO));
        return;
    }
    if (!upd_teid_known(ctx, ctx->gtpu_addr[idx], g.teid)) {
        /* §7.3.1: discard, and an Error Indication to port 2152 (§4.4.2.4) unless the TEID is all zeros. */
        ctx->counters.drop_unknown_teid++;
        if (g.teid != 0 && (slot = udp_slot(ctx, idx)) != NULL)
            udp_commit(ctx, idx, from->sin_addr.s_addr, htons(UPD_GTPU_PORT),
                       upd_gtpu_error_ind(slot, UPD_JUMBO, g.teid, ctx->gtpu_addr[idx]));
        return;
    }
    if (upd_ip4_info(g.payload, g.payload_len, &ip) != 0) {
        ctx->counters.drop_malformed++;
        return;
    }
    p = upd_select_pdr_teid(ctx, ctx->gtpu_addr[idx], g.teid, &ip, &s);
    if (p == NULL || s == NULL) {
        ctx->counters.drop_no_pdr++; /* the tunnel exists, no PDR matches the packet: dropped */
        return;
    }
    if (p->has_ue) {
        uint32_t check = p->src == UPD_ACCESS ? ip.src : ip.dst;
        if (check != p->ue) {
            ctx->counters.drop_spoof++;
            return;
        }
    }
    upd_forward_inner(ctx, s, p, g.payload, ip.len);
}

static void process_sgi(upd_ctx_t *ctx, const uint8_t *buf, size_t len)
{
    upd_ipinfo_t ip;
    upd_session_t *s = NULL;
    const upd_pdr_t *p;

    ctx->counters.rx_sgi++;
    if (upd_ip4_info(buf, len, &ip) != 0) {
        ctx->counters.drop_malformed++;
        return;
    }
    p = upd_select_pdr_ue(ctx, ip.dst, &ip, &s);
    if (p == NULL || s == NULL) {
        ctx->counters.drop_unknown_teid++;
        return;
    }
    if (p->has_ue && ip.dst != p->ue) {
        ctx->counters.drop_spoof++;
        return;
    }
    upd_forward_inner(ctx, s, p, buf, ip.len);
}

/* Give the TUN the first host address of the UE pool, its netmask, the
 * configured MTU and bring it up (CAP_NET_ADMIN is needed for the TUN
 * anyway). The connected route makes the pool reachable over SGi. */
static int tun_configure(upd_ctx_t *ctx)
{
    struct ifreq ifr;
    struct sockaddr_in *sin;
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    int rc = -1;

    if (fd < 0)
        return -1;
    memset(&ifr, 0, sizeof(ifr));
    snprintf(ifr.ifr_name, sizeof(ifr.ifr_name), "%s", ctx->tun_name);
    sin = (struct sockaddr_in *)&ifr.ifr_addr;
    sin->sin_family = AF_INET;
    sin->sin_addr.s_addr = htonl(ntohl(ctx->ue_pool) | 1u);
    if (ioctl(fd, SIOCSIFADDR, &ifr) != 0)
        goto out;
    memset(&ifr.ifr_addr, 0, sizeof(ifr.ifr_addr));
    sin = (struct sockaddr_in *)&ifr.ifr_addr;
    sin->sin_family = AF_INET;
    sin->sin_addr.s_addr = ctx->ue_mask;
    if (ioctl(fd, SIOCSIFNETMASK, &ifr) != 0)
        goto out;
    ifr.ifr_mtu = (int)ctx->mtu;
    if (ioctl(fd, SIOCSIFMTU, &ifr) != 0)
        goto out;
    ifr.ifr_flags = IFF_UP;
    if (ioctl(fd, SIOCSIFFLAGS, &ifr) != 0)
        goto out;
    rc = 0;
out:
    close(fd);
    return rc;
}

static int tun_open(upd_ctx_t *ctx)
{
    struct ifreq ifr;
    struct epoll_event ev;
    int fd = open("/dev/net/tun", O_RDWR | O_NONBLOCK | O_CLOEXEC);

    if (fd < 0)
        return -1;
    memset(&ifr, 0, sizeof(ifr));
    snprintf(ifr.ifr_name, sizeof(ifr.ifr_name), "%s", ctx->tun_name);
    ifr.ifr_flags = IFF_TUN | IFF_NO_PI;
    if (ioctl(fd, TUNSETIFF, &ifr) != 0 ||
        tun_configure(ctx) != 0) {
        close(fd);
        return -1;
    }
    snprintf(ctx->tun_name, sizeof(ctx->tun_name), "%s", ifr.ifr_name);
    memset(&ev, 0, sizeof(ev));
    ev.events = EPOLLIN;
    ev.data.fd = fd;
    if (epoll_ctl(ctx->epfd, EPOLL_CTL_ADD, fd, &ev) != 0) {
        close(fd);
        return -1;
    }
    ctx->tun_fd = fd;
    return 0;
}

int upd_datapath_init(upd_ctx_t *ctx)
{
    struct epoll_event ev;

    ctx->epfd = epoll_create1(EPOLL_CLOEXEC);
    if (ctx->epfd < 0)
        return -1;
    for (unsigned i = 0; i < ctx->ngtpu; i++) {
        struct sockaddr_in addr;
        int fd = socket(AF_INET, SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
        if (fd < 0)
            return -1;
        /* No SO_REUSEADDR: a second daemon on the same address must fail
         * loudly instead of silently splitting the GTP-U traffic. */
        memset(&addr, 0, sizeof(addr));
        addr.sin_family = AF_INET;
        addr.sin_addr.s_addr = ctx->gtpu_addr[i];
        addr.sin_port = htons(UPD_GTPU_PORT);
        if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
            close(fd);
            return -1;
        }
        setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &(int){4 * 1024 * 1024},
                   sizeof(int));
        memset(&ev, 0, sizeof(ev));
        ev.events = EPOLLIN;
        ev.data.fd = fd;
        if (epoll_ctl(ctx->epfd, EPOLL_CTL_ADD, fd, &ev) != 0) {
            close(fd);
            return -1;
        }
        ctx->udp_fd[i] = fd;
    }
    if (ctx->tun_name[0] != '\0' && tun_open(ctx) != 0)
        return -1;
    ctx->boot_ns = upd_now_ns();
    return 0;
}

void upd_datapath_close(upd_ctx_t *ctx)
{
    if (ctx->tun_fd >= 0)
        close(ctx->tun_fd);
    ctx->tun_fd = -1;
    for (unsigned i = 0; i < UPD_MAX_GTPU_ADDRS; i++) {
        if (ctx->udp_fd[i] >= 0)
            close(ctx->udp_fd[i]);
        ctx->udp_fd[i] = -1;
    }
    if (ctx->epfd >= 0)
        close(ctx->epfd);
    ctx->epfd = -1;
}

static int udp_index(const upd_ctx_t *ctx, int fd)
{
    for (unsigned i = 0; i < ctx->ngtpu; i++)
        if (ctx->udp_fd[i] == fd)
            return (int)i;
    return -1;
}

int upd_datapath_run(upd_ctx_t *ctx)
{
    struct epoll_event ev[64];

    while (!ctx->stop) {
        int n = epoll_wait(ctx->epfd, ev, 64, -1);
        if (n < 0) {
            if (errno == EINTR)
                continue;
            return -1;
        }
        for (int i = 0; i < n; i++) {
            int fd = ev[i].data.fd;
            if (ctx->tun_fd >= 0 && fd == ctx->tun_fd) {
                /* A TUN fd is a character device: recvmmsg needs a socket. */
                uint8_t buf[UPD_JUMBO];
                for (unsigned k = 0; k < UPD_BATCH; k++) {
                    ssize_t got = read(ctx->tun_fd, buf, sizeof(buf));
                    if (got <= 0) {
                        if (got < 0 && errno == EINTR)
                            continue;
                        break;
                    }
                    process_sgi(ctx, buf, (size_t)got);
                }
            } else {
                int idx = udp_index(ctx, fd);
                if (idx >= 0) {
                    struct mmsghdr mm[UPD_BATCH];
                    struct iovec iov[UPD_BATCH];
                    uint8_t buf[UPD_BATCH][UPD_JUMBO];
                    struct sockaddr_in from[UPD_BATCH];
                    int got;

                    memset(mm, 0, sizeof(mm));
                    for (unsigned k = 0; k < UPD_BATCH; k++) {
                        iov[k].iov_base = buf[k];
                        iov[k].iov_len = sizeof(buf[k]);
                        mm[k].msg_hdr.msg_iov = &iov[k];
                        mm[k].msg_hdr.msg_iovlen = 1;
                        mm[k].msg_hdr.msg_name = &from[k];
                        mm[k].msg_hdr.msg_namelen = sizeof(from[k]);
                    }
                    got = recvmmsg(fd, mm, UPD_BATCH, MSG_DONTWAIT, NULL);
                    for (int k = 0; k < got; k++)
                        process_gtpu(ctx, idx, buf[k], mm[k].msg_len,
                                     &from[k]);
                } else {
                    upd_control_event(ctx, &ev[i]);
                }
            }
        }
        for (unsigned k = 0; k < ctx->ngtpu; k++)
            flush_udp(ctx, (int)k);
    }
    return 0;
}
