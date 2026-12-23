/* Shared parsing, hashing, clock and key-wipe helpers. */
#include "gmid.h"

#include <arpa/inet.h>
#include <errno.h>
#include <inttypes.h>
#include <limits.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

int gm_parse_u64(const char *s, uint64_t *out)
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

int gm_parse_u32(const char *s, uint32_t *out)
{
    uint64_t v;

    if (gm_parse_u64(s, &v) != 0 || v > UINT32_MAX)
        return -1;
    *out = (uint32_t)v;
    return 0;
}

int gm_parse_ip4(const char *s, uint32_t *out)
{
    if (s == NULL || inet_pton(AF_INET, s, out) != 1)
        return -1;
    return 0;
}

/* Hex key material: an even number of hex digits, decoded into out. */
int gm_parse_hex(const char *s, uint8_t *out, size_t cap, size_t *n)
{
    size_t len;

    if (s == NULL || out == NULL)
        return -1;
    len = strlen(s);
    if (len == 0 || (len & 1u) != 0)
        return -1;
    len /= 2;
    if (len > cap)
        return -1;
    for (size_t i = 0; i < len; i++) {
        unsigned hi, lo;
        char a = s[2 * i], b = s[2 * i + 1];
        if (a >= '0' && a <= '9') hi = (unsigned)(a - '0');
        else if (a >= 'a' && a <= 'f') hi = (unsigned)(a - 'a') + 10u;
        else if (a >= 'A' && a <= 'F') hi = (unsigned)(a - 'A') + 10u;
        else return -1;
        if (b >= '0' && b <= '9') lo = (unsigned)(b - '0');
        else if (b >= 'a' && b <= 'f') lo = (unsigned)(b - 'a') + 10u;
        else if (b >= 'A' && b <= 'F') lo = (unsigned)(b - 'A') + 10u;
        else return -1;
        out[i] = (uint8_t)((hi << 4) | lo);
    }
    if (n != NULL)
        *n = len;
    return 0;
}

void gm_ip4_str(uint32_t ip, char out[16])
{
    if (inet_ntop(AF_INET, &ip, out, 16) == NULL)
        snprintf(out, 16, "?");
}

uint64_t gm_hash64(uint64_t x)
{
    x += 0x9e3779b97f4a7c15ULL;
    x = (x ^ (x >> 30)) * 0xbf58476d1ce4e5b9ULL;
    x = (x ^ (x >> 27)) * 0x94d049bb133111ebULL;
    return x ^ (x >> 31);
}

uint64_t gm_now_ns(void)
{
    struct timespec ts;

    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0)
        return 0;
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

/* Protocol lines: whitespace-separated 'key=value' fields. */
int gm_split(char *line, char **fields, int max)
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

/* Wipe key material so the compiler cannot elide the store. */
void gm_wipe(void *p, size_t n)
{
    volatile unsigned char *v = p;

    while (n-- != 0)
        *v++ = 0;
}
