/* Shared parsing, hashing and clock helpers. */
#include "upd.h"

#include <arpa/inet.h>
#include <errno.h>
#include <inttypes.h>
#include <limits.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

int upd_parse_u64(const char *s, uint64_t *out)
{
    uint64_t v = 0;

    if (s == NULL || *s == '\0')
        return -1;
    for (; *s != '\0'; s++) {
        unsigned d;
        if (*s < '0' || *s > '9')
            return -1;
        d = (unsigned)(*s - '0');
        if (v > (UINT64_MAX - d) / 10)
            return -1;
        v = v * 10 + d;
    }
    *out = v;
    return 0;
}

int upd_parse_u32(const char *s, uint32_t *out)
{
    uint64_t v;

    if (upd_parse_u64(s, &v) != 0 || v > UINT32_MAX)
        return -1;
    *out = (uint32_t)v;
    return 0;
}

int upd_parse_ip4(const char *s, uint32_t *out)
{
    if (s == NULL || inet_pton(AF_INET, s, out) != 1)
        return -1;
    return 0;
}

/* TS 29.281 §4: IPv4 outer addresses; CIDR used by flow descriptions. */
int upd_parse_cidr(const char *s, uint32_t *net, uint32_t *mask)
{
    char buf[64];
    size_t n = 0;
    uint32_t ip, m;
    uint64_t prefix;

    if (s == NULL)
        return -1;
    for (; *s != '\0' && n < sizeof(buf) - 1; s++) {
        if (*s == '/')
            break;
        buf[n++] = *s;
    }
    buf[n] = '\0';
    if (*s != '/' || upd_parse_ip4(buf, &ip) != 0)
        return -1;
    if (upd_parse_u64(s + 1, &prefix) != 0 || prefix > 32)
        return -1;
    m = prefix == 0 ? 0 : htonl(UINT32_MAX << (32 - (unsigned)prefix));
    *mask = m;
    *net = ip & m;
    return 0;
}

void upd_ip4_str(uint32_t ip, char out[16])
{
    if (inet_ntop(AF_INET, &ip, out, 16) == NULL)
        snprintf(out, 16, "?");
}

uint64_t upd_hash64(uint64_t x)
{
    x += 0x9e3779b97f4a7c15ULL;
    x = (x ^ (x >> 30)) * 0xbf58476d1ce4e5b9ULL;
    x = (x ^ (x >> 27)) * 0x94d049bb133111ebULL;
    return x ^ (x >> 31);
}

uint32_t upd_hash_bytes(const void *p, size_t n)
{
    const unsigned char *b = p;
    uint32_t h = 2166136261u;

    for (size_t i = 0; i < n; i++) {
        h ^= b[i];
        h *= 16777619u;
    }
    return h;
}

uint64_t upd_now_ns(void)
{
    struct timespec ts;

    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0)
        return 0;
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

/* Control lines: 'key=value' pairs separated by spaces. */
int upd_split(char *line, char **fields, int max)
{
    int n = 0;

    while (*line != '\0') {
        while (*line == ' ')
            line++;
        if (*line == '\0')
            break;
        if (n == max)
            return -1;
        fields[n++] = line;
        while (*line != '\0' && *line != ' ')
            line++;
        if (*line == ' ')
            *line++ = '\0';
    }
    return n;
}
