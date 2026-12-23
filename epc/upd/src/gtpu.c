/* GTP-U v1 header codec, TS 29.281 §5.1 (header), §5.2.1 (extension headers), §7 (messages), §8 (IEs).
 * Every length is checked before a read; no input byte can drive a loop
 * beyond the received datagram. */
#include "upd.h"

#include <string.h>

/* Figure 5.1-1, octet 1: bits 8-6 version, 5 PT, 4 spare, 3 E, 2 S, 1 PN. */
#define UPD_GTP_FLAG_E   0x04u
#define UPD_GTP_FLAG_S   0x02u
#define UPD_GTP_FLAG_PN  0x01u
/* Table 8.1-1: types below 128 are TV (no length octet), 128 and above TLV. */
#define UPD_IE_RECOVERY  14u  /* TV, §8.2 */
#define UPD_IE_TEID      16u  /* TV, §8.3 */
#define UPD_IE_PEER      133u /* TLV, two length octets, §8.4 */
#define UPD_IE_EXT_LIST  141u /* TLV, one length octet, §8.5 */

int upd_gtpu_decode(const uint8_t *buf, size_t len, upd_gtpu_t *out)
{
    uint8_t flags, next = 0;
    uint16_t plen;
    size_t off = 8, depth = 0;

    if (buf == NULL || out == NULL || len < 8)
        return -1;
    flags = buf[0];
    if (((flags >> 5) & 7u) != 1u || ((flags >> 4) & 1u) != 1u)
        return -1;
    plen = (uint16_t)(((uint16_t)buf[2] << 8) | buf[3]);
    if ((size_t)plen != len - 8)
        return -1;

    memset(out, 0, sizeof(*out));
    out->flags = flags;
    out->version = 1;
    out->pt = 1;
    out->type = buf[1];
    out->len = plen;
    /* TEID occupies octets 5..8 (indices 4..7). */
    out->teid = ((uint32_t)buf[4] << 24) | ((uint32_t)buf[5] << 16) |
                ((uint32_t)buf[6] << 8) | buf[7];

    if (flags & (UPD_GTP_FLAG_E | UPD_GTP_FLAG_S | UPD_GTP_FLAG_PN)) {
        if (len < 12)
            return -1;
        /* The four octets are there when any flag is set; each field only means something with its own flag. */
        if (flags & UPD_GTP_FLAG_S) {
            out->has_seq = true;
            out->seq = (uint16_t)(((uint16_t)buf[8] << 8) | buf[9]);
        }
        if (flags & UPD_GTP_FLAG_PN)
            out->npdu = buf[10];
        if (flags & UPD_GTP_FLAG_E)
            next = buf[11];
        off = 12;
    }
    /* §5.2.1: octet 1 = length of this header in units of 4 octets, its last octet = type of the next one.
     * Bit 8 of a type = comprehension required at the endpoint; this UP supports no extension header. */
    while (next != 0) {
        size_t total;

        if (next & 0x80u)
            out->unsupported_ext = true;
        if (off >= len || buf[off] == 0 || ++depth > 8)
            return -1;
        total = (size_t)buf[off] * 4u;
        if (total > len - off)
            return -1;
        next = buf[off + total - 1];
        off += total;
    }
    out->payload = buf + off;
    out->payload_len = len - off;
    return 0;
}

/* §7.3.1 / §8.3 / §8.4: TEID Data I (TV, 4 octets) names the TEID the sender received, i.e. the
 * remote TEID this node sent to; GTP-U Peer Address (TLV) is that peer's IPv4 address. Both are
 * mandatory, in ascending type order (§8.1). IPv6 peer addresses are not supported by this UP. */
int upd_gtpu_parse_error_ind(const upd_gtpu_t *g, uint32_t *teid, uint32_t *peer)
{
    const uint8_t *p;
    size_t left;
    bool have_teid = false;

    if (g == NULL || teid == NULL || peer == NULL)
        return -1;
    p = g->payload;
    left = g->payload_len;
    while (left > 0) {
        uint8_t type = p[0];

        if (type == UPD_IE_TEID) {
            if (left < 5 || have_teid)
                return -1;
            *teid = ((uint32_t)p[1] << 24) | ((uint32_t)p[2] << 16) |
                    ((uint32_t)p[3] << 8) | p[4];
            have_teid = true;
            p += 5;
            left -= 5;
        } else if (type == UPD_IE_PEER) {
            uint16_t n;

            if (!have_teid || left < 3)
                return -1;
            n = (uint16_t)(((uint16_t)p[1] << 8) | p[2]);
            if (n != 4 || left < 3u + n)
                return -1;
            memcpy(peer, p + 3, 4);
            return 0;
        } else {
            return -1; /* only the two IEs above belong to an Error Indication */
        }
    }
    return -1;
}

size_t upd_gtpu_encode(uint8_t *out, size_t cap, uint8_t type, uint32_t teid,
                       const uint8_t *payload, size_t plen, bool with_seq,
                       uint16_t seq)
{
    size_t need = 8u + (with_seq ? 4u : 0u) + plen;
    uint16_t glen;

    if (out == NULL || need > cap || plen > UINT16_MAX || need > UINT16_MAX + 8u)
        return 0;
    glen = (uint16_t)(need - 8u);
    out[0] = 0x30u | (with_seq ? UPD_GTP_FLAG_S : 0u); /* version 1, PT=1 */
    out[1] = type;
    out[2] = (uint8_t)(glen >> 8);
    out[3] = (uint8_t)glen;
    out[4] = (uint8_t)(teid >> 24);
    out[5] = (uint8_t)(teid >> 16);
    out[6] = (uint8_t)(teid >> 8);
    out[7] = (uint8_t)teid;
    if (with_seq) {
        out[8] = (uint8_t)(seq >> 8);
        out[9] = (uint8_t)seq;
        out[10] = 0;
        out[11] = 0; /* no extension header */
    }
    if (plen != 0)
        memcpy(out + 8u + (with_seq ? 4u : 0u), payload, plen);
    return need;
}

/* §7.2.2: Recovery is mandatory and its restart counter is 0. §5.1: TEID 0, S flag 1. */
size_t upd_gtpu_echo_response(uint8_t *out, size_t cap, const upd_gtpu_t *req)
{
    const uint8_t ie[2] = {UPD_IE_RECOVERY, 0};

    return upd_gtpu_encode(out, cap, UPD_MSG_ECHO_RSP, 0, ie, sizeof(ie), true, req->seq);
}

/* §7.3.1: TEID Data I = TEID of the G-PDU that triggered this, GTP-U Peer Address = its destination address
 * (both mandatory, ascending type order §8.1). §5.1: TEID 0, S flag 1, the receiver ignores the number. */
size_t upd_gtpu_error_ind(uint8_t *out, size_t cap, uint32_t teid, uint32_t dst)
{
    uint8_t ie[12] = {UPD_IE_TEID, (uint8_t)(teid >> 24), (uint8_t)(teid >> 16), (uint8_t)(teid >> 8), (uint8_t)teid,
                      UPD_IE_PEER, 0, 4};

    memcpy(ie + 8, &dst, 4); /* network order already */
    return upd_gtpu_encode(out, cap, UPD_MSG_ERROR_IND, 0, ie, sizeof(ie), true, 0);
}

/* §7.2.3 / §8.5: the list of supported extension headers, which is empty. */
size_t upd_gtpu_ext_notification(uint8_t *out, size_t cap)
{
    const uint8_t ie[2] = {UPD_IE_EXT_LIST, 0};

    return upd_gtpu_encode(out, cap, UPD_MSG_EXT_NOTIF, 0, ie, sizeof(ie), true, 0);
}
