# 3GPP / ETSI specs cached for Elisa IMS lab

Local cache of Rel-16 (lab-relevant) IMS specs used by Elisa CSCF / Cx / charging design.
**Copyright:** ETSI / 3GPP — lab reference only; do not redistribute.

Upstream FTP (`www.3gpp.org/ftp/Specs/…`) returned **403** from this environment (Cloudflare).
PDFs were fetched from the public **ETSI deliver** mirror (`www.etsi.org/deliver/etsi_ts/…`).

| Spec | Title (short) | Cached ver | PDF | Markdown extract |
|------|---------------|------------|-----|------------------|
| **TS 23.228** | IMS architecture (Stage 2) | ETSI 123 228 V16.7.0 | [`pdf/TS_23.228.pdf`](pdf/TS_23.228.pdf) | [`md/TS_23.228.md`](md/TS_23.228.md) |
| **TS 24.229** | IMS SIP/SDP (Stage 3) | ETSI 124 229 V16.12.0 | [`pdf/TS_24.229.pdf`](pdf/TS_24.229.pdf) | [`md/TS_24.229.md`](md/TS_24.229.md) |
| **TS 29.228** | Cx/Dx signalling flows | ETSI 129 228 V16.1.0 | [`pdf/TS_29.228.pdf`](pdf/TS_29.228.pdf) | [`md/TS_29.228.md`](md/TS_29.228.md) |
| **TS 29.229** | Cx/Dx Diameter protocol | ETSI 129 229 V16.3.0 | [`pdf/TS_29.229.pdf`](pdf/TS_29.229.pdf) | [`md/TS_29.229.md`](md/TS_29.229.md) |
| **TS 32.260** | IMS charging | ETSI 132 260 V16.3.0 | [`pdf/TS_32.260.pdf`](pdf/TS_32.260.pdf) | [`md/TS_32.260.md`](md/TS_32.260.md) |
| **TS 32.299** | Diameter charging apps (Rf/Ro) | ETSI 132 299 V16.2.0 | [`pdf/TS_32.299.pdf`](pdf/TS_32.299.pdf) | [`md/TS_32.299.md`](md/TS_32.299.md) |
| **TS 33.203** | IMS access security (AKA) | ETSI 133 203 V16.0.0 | [`pdf/TS_33.203.pdf`](pdf/TS_33.203.pdf) | [`md/TS_33.203.md`](md/TS_33.203.md) |

## EPC and Diameter specs on this machine (not in the repo)

Copyright 3GPP / ETSI: use them in place, do not add more copies to this public repo.

| Spec | Title (short) | Version | Where |
|------|---------------|---------|-------|
| **TS 29.244** | PFCP (Sxa / Sxb) | V16.5.0 | vault `Projects/Ethiopia/SMF micro-jainslee/docs/3gpp/md/TS_29.244.md` |
| **TS 29.274** | GTPv2-C (S11 / S5) | V17.7.0 | `loadtest/ims-tools/open5gs/lib/gtp/v2/support/r17.7.0/29274-h70.docx` (the 3GPP document itself) |
| **TS 29.272** | S6a | Rel-19 | `worktrees/Nextgen-DRA/docs/specs/TS-29.272_Rel19_v5.0.0.md` |
| **TS 29.212** | Gx | Rel-19 | `worktrees/Nextgen-DRA/docs/specs/TS-29.212_Rel19_v1.0.0.md` |
| **TS 29.214** | Rx | Rel-19 | `worktrees/Nextgen-DRA/docs/specs/TS-29.214_Rel19_v3.0.0.md` |
| **TS 29.002** | MAP | V18.0.0 | vault `Projects/Ethiopia/GMLC/docs/3gpp/upstream/rel-18/ts_129002v180000p.pdf` |

Downloaded 2026-12-18 from etsi.org and rfc-editor.org into `~/Desktop/ethiopia-working-dir/specs-3gpp/` (PDF + text, `SHA256SUMS`):

| Spec | Title (short) | Version | File |
|------|---------------|---------|------|
| **TS 29.281** | GTP-U | V16.2.0 | `ts_129281v160200p` |
| **TS 23.401** | EPC procedures | V16.14.0 | `ts_123401v161400p` |
| **TS 23.214** | CUPS | V16.2.0 | `ts_123214v160200p` |
| **TS 33.401** | EPS security | V16.4.0 | `ts_133401v160400p` |
| **RFC 3261, 3262, 3311, 4028** | SIP, PRACK, UPDATE, session timers | - | `rfcNNNN.txt` |

## How extracts were produced

```bash
pdftotext -layout docs/3gpp/pdf/TS_XX.YYY.pdf /tmp/out.txt
# wrapped with metadata → docs/3gpp/md/TS_XX.YYY.md
```

Normative reference remains the **PDF**. Markdown is for grep / agent search.

## Related Elisa docs

- Protocol / Clearwater gap + phased plan: [`../agents/ims-protocol-roadmap.md`](../agents/ims-protocol-roadmap.md)
- Grill locks I1–I8 + charging Never: [`../agents/ims-core.md`](../agents/ims-core.md)
- Feature inventory: [`../agents/ims-feature-map.md`](../agents/ims-feature-map.md)
- SIP header preserve list: [`../agents/3gpp-sip-ims.md`](../agents/3gpp-sip-ims.md)

## Refresh

Re-download from ETSI when a newer Rel-16/17 patch is needed; keep version in the MD header table.
Do **not** commit secrets. Large PDFs (~14 MB) are intentional lab cache.

Added 2026-12-19, outside the repo in `ethiopia-working-dir/specs-3gpp/2026-12-19/` (PDF, text, `SHA256SUMS`): TS 24.607, TS 33.102,
TS 33.210, TS 32.260, TS 24.008 (all Release 16) and RFC 3310, 3327, 3680, 5002, 5502, 5626, 6665.
