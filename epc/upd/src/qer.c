/* QER gates and MBR token buckets (TS 29.244 §7.5.2.6, MBR §8.2.2.2).
 * Tokens are bits * UPD_TOK_SCALE, so a bucket holds one second of
 * rate-limit credit and each direction keeps its own clock. */
#include "upd.h"

void upd_qer_init(upd_qer_t *q, uint64_t mbr_ul, uint64_t mbr_dl,
                  bool has_mbr_ul, bool has_mbr_dl,
                  bool gate_ul_open, bool gate_dl_open, uint64_t now_ns)
{
    q->gate_ul_open = gate_ul_open;
    q->gate_dl_open = gate_dl_open;
    q->has_mbr_ul = has_mbr_ul;
    q->has_mbr_dl = has_mbr_dl;
    q->mbr_ul = mbr_ul;
    q->mbr_dl = mbr_dl;
    q->tok_ul = mbr_ul * UPD_TOK_SCALE;
    q->tok_dl = mbr_dl * UPD_TOK_SCALE;
    q->last_ul_ns = now_ns;
    q->last_dl_ns = now_ns;
}

bool upd_qer_allow(upd_qer_t *q, bool uplink, size_t bytes, uint64_t now_ns)
{
    uint64_t rate = uplink ? q->mbr_ul : q->mbr_dl;
    bool has_rate = uplink ? q->has_mbr_ul : q->has_mbr_dl;
    uint64_t *tok = uplink ? &q->tok_ul : &q->tok_dl;
    uint64_t *last = uplink ? &q->last_ul_ns : &q->last_dl_ns;
    uint64_t cap = rate * UPD_TOK_SCALE;
    uint64_t elapsed, add;
    uint64_t cost = (uint64_t)bytes * 8u * UPD_TOK_SCALE;
    __uint128_t wide;

    if (!(uplink ? q->gate_ul_open : q->gate_dl_open))
        return false;
    if (!has_rate)
        return true;
    if (rate == 0)
        return false;
    elapsed = now_ns > *last ? now_ns - *last : 0;
    *last = now_ns;
    if (elapsed > 1000000000ULL)
        elapsed = 1000000000ULL;
    wide = (__uint128_t)rate * elapsed / 1000000ULL;
    add = wide > cap ? cap : (uint64_t)wide;
    if (*tok < cap) {
        if (cap - *tok < add)
            *tok = cap;
        else
            *tok += add;
    }
    if (*tok < cost)
        return false;
    *tok -= cost;
    return true;
}
