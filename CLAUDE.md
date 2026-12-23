# Elisa (sip-freeswitch) — Claude notes

## Tests run on our own core (NON-NEGOTIABLE, owner 2026-12-18)

- Every test runs on the Elisa MVNO core in this repo. Never swap in another project's component, report PASS and stay silent about the bug.
- External parts only as clients connecting into our core (srsUE/srsENB, open5gs/free5gc MME/AMF, SIPp; owner confirmed), and named in the report.
- A placeholder, stub or silent fallback on the tested path = FAIL. PASS needs a pcap of every hop claimed.
- Report every bug, retry, workaround and untested hop together with the result.

- Every fix follows the 3GPP spec: strictly, nothing invented: open the clause in the document first, cite TS + § in code, test and report. No text at hand = not verified, ask for it. State any deviation openly.

Full rules: `AGENTS.md` § Tests run on our own core, § Every fix follows the 3GPP spec.

<!-- knowledge-vault:start -->
## Knowledge vault

Vault rules (search first, update after) are in `AGENTS.md`, imported below.
<!-- knowledge-vault:end -->

@AGENTS.md
