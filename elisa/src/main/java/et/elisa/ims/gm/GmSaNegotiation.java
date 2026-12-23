package et.elisa.ims.gm;

/**
 * The SA parameters a P-CSCF agreed with one UE during security-mode set-up (TS 33.203
 * clause 7.1/7.2): the UE's protected ports/SPIs (from its {@code Security-Client}), the
 * P-CSCF's own protected ports/SPIs (allocated by the P-CSCF), and the selected algorithm
 * combination.
 *
 * <p>Ports follow TS 33.203 §7.1 (TS_33.203.md:1644-1656): {@code portPs} is the
 * P-CSCF's protected server port (it receives protected requests there), {@code portPc}
 * its protected client port (it sends protected requests from there);
 * {@code portUs}/{@code portUc} are the UE's server/client ports. SPIs follow Annex H
 * (TS_33.203.md:2491-2497): {@code spiC}/{@code spiS} are the inbound-SPI at the
 * protected client/server port, so the P-CSCF's SPIs differ from the UE's
 * (TS_33.203.md:1588-1593).
 *
 * <p>No key material is ever part of this record.
 */
public record GmSaNegotiation(
        long basePairId,
        String impi,
        String contact,
        String ueIp,
        long portUc,
        long portUs,
        long spiUc,
        long spiUs,
        long portPc,
        long portPs,
        long spiPc,
        long spiPs,
        String ealg,
        String alg) {
}
