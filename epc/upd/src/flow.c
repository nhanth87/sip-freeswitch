/* Flow descriptions from the v1 control protocol (PFCP-style PDI match),
 * applied to inner IPv4 packets. */
#include "upd.h"

#include <string.h>

static int split_commas(char *s, char **f, int max)
{
    int n = 0;

    f[n++] = s;
    for (; *s != '\0'; s++) {
        if (*s != ',')
            continue;
        if (n == max)
            return -1;
        *s = '\0';
        f[n++] = s + 1;
    }
    return n;
}

static int parse_range(const char *s, uint16_t *lo, uint16_t *hi)
{
    char buf[32];
    size_t n = 0;
    uint64_t a, b;

    if (strlen(s) >= sizeof(buf))
        return -1;
    for (; *s != '\0'; s++)
        buf[n++] = *s;
    buf[n] = '\0';
    for (n = 0; n < sizeof(buf) && buf[n] != '\0'; n++) {
        if (buf[n] == '-')
            break;
    }
    if (n == 0 || n == strlen(buf) || buf[n] != '-')
        return -1;
    buf[n] = '\0';
    if (upd_parse_u64(buf, &a) != 0 || upd_parse_u64(buf + n + 1, &b) != 0 ||
        a > UINT16_MAX || b > UINT16_MAX || a > b)
        return -1;
    *lo = (uint16_t)a;
    *hi = (uint16_t)b;
    return 0;
}

int upd_flow_parse(const char *s, upd_flow_t *out)
{
    char buf[256];
    char *f[5];
    int n;
    int remote_port, local_port;
    uint64_t proto;

    if (s == NULL || strlen(s) >= sizeof(buf))
        return -1;
    memcpy(buf, s, strlen(s) + 1);
    n = split_commas(buf, f, 5);
    if (n != 4 && n != 5)
        return -1;

    memset(out, 0, sizeof(*out));
    out->proto = -1;
    out->remote.any = true;
    out->local.any = true;
    out->rport_any = true;
    out->uport_any = true;
    if (strcmp(f[0], "any") != 0) {
        if (upd_parse_u64(f[0], &proto) != 0 || proto > 255)
            return -1;
        out->proto = (int)proto;
    }
    if (strcmp(f[1], "any") != 0) {
        if (upd_parse_cidr(f[1], &out->remote.net, &out->remote.mask) != 0)
            return -1;
        out->remote.any = false;
    }
    remote_port = n == 5 ? 3 : 2;
    local_port = n == 5 ? 4 : 3;
    if (n == 5 && strcmp(f[2], "any") != 0) {
        if (upd_parse_cidr(f[2], &out->local.net, &out->local.mask) != 0)
            return -1;
        out->local.any = false;
    }
    if (strcmp(f[remote_port], "any") != 0) {
        if (parse_range(f[remote_port], &out->rport_lo, &out->rport_hi) != 0)
            return -1;
        out->rport_any = false;
    }
    if (strcmp(f[local_port], "any") != 0) {
        if (parse_range(f[local_port], &out->uport_lo, &out->uport_hi) != 0)
            return -1;
        out->uport_any = false;
    }
    return 0;
}

/* RFC 791 §3.1 fixed header; ports only exist on an unfragmented first
 * fragment of UDP/TCP/SCTP (RFC 768 / RFC 793 / RFC 4960). */
int upd_ip4_info(const uint8_t *buf, size_t len, upd_ipinfo_t *out)
{
    unsigned ihl, tot, frag;

    if (buf == NULL || out == NULL || len < 20 || (buf[0] >> 4) != 4)
        return -1;
    ihl = (unsigned)(buf[0] & 0x0fu) * 4u;
    if (ihl < 20 || ihl > len)
        return -1;
    tot = (unsigned)buf[2] << 8 | buf[3];
    if (tot < ihl || tot > len)
        return -1;
    memset(out, 0, sizeof(*out));
    memcpy(&out->src, buf + 12, 4);
    memcpy(&out->dst, buf + 16, 4);
    out->proto = buf[9];
    out->len = tot;
    frag = (unsigned)buf[6] << 8 | buf[7];
    if ((frag & 0x1fffu) == 0 &&
        (out->proto == 6 || out->proto == 17 || out->proto == 132) &&
        ihl + 4u <= tot) {
        out->has_ports = true;
        out->sport = (uint16_t)((uint16_t)buf[ihl] << 8 | buf[ihl + 1]);
        out->dport = (uint16_t)((uint16_t)buf[ihl + 2] << 8 | buf[ihl + 3]);
    }
    return 0;
}

bool upd_flow_match(const upd_flow_t *f, const upd_ipinfo_t *ip, bool uplink)
{
    uint32_t remote, local;

    if (f == NULL || ip == NULL)
        return false;
    if (f->proto >= 0 && f->proto != ip->proto)
        return false;
    remote = uplink ? ip->dst : ip->src;
    local = uplink ? ip->src : ip->dst;
    if (!f->remote.any && (remote & f->remote.mask) != f->remote.net)
        return false;
    if (!f->local.any && (local & f->local.mask) != f->local.net)
        return false;
    if (f->rport_any && f->uport_any)
        return true;
    if (!ip->has_ports)
        return false;
    if (!f->rport_any) {
        uint16_t p = uplink ? ip->dport : ip->sport;
        if (p < f->rport_lo || p > f->rport_hi)
            return false;
    }
    if (!f->uport_any) {
        uint16_t p = uplink ? ip->sport : ip->dport;
        if (p < f->uport_lo || p > f->uport_hi)
            return false;
    }
    return true;
}
