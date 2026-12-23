package et.epc.host.admin;

import et.epc.api.Imsi;
import et.epc.hss.SubscriberRecord;

/**
 * Server-initiated Diameter pushes the admin API can trigger, expressed as an
 * outcome so the HTTP response can say exactly which message was sent and
 * which could not be (never hidden).
 *
 * <ul>
 *   <li>S6a CLR / IDR — TS 29.272 §7.2.7 / §7.2.9 (HSS → MME)</li>
 *   <li>Cx RTR / PPR  — TS 29.229 §6.1.9 / §6.1.11 (HSS → S-CSCF)</li>
 * </ul>
 */
interface DiameterPushPort {

    /** One message: its name, whether it went out, and why not when it did not. */
    record PushOutcome(String command, boolean sent, String reason) {
        static PushOutcome sent(String command) {
            return new PushOutcome(command, true, null);
        }

        static PushOutcome notSent(String command, String reason) {
            return new PushOutcome(command, false, reason);
        }
    }

    /** No Diameter peer wired: every push is reported as not sent. */
    DiameterPushPort NONE = new DiameterPushPort() {
        @Override
        public PushOutcome clr(Imsi imsi) {
            return PushOutcome.notSent("CLR", "Diameter not wired");
        }

        @Override
        public PushOutcome rtr(SubscriberRecord rec, int reasonCode) {
            return PushOutcome.notSent("RTR", "Diameter not wired");
        }

        @Override
        public PushOutcome idr(Imsi imsi) {
            return PushOutcome.notSent("IDR", "Diameter not wired");
        }

        @Override
        public PushOutcome ppr(SubscriberRecord rec) {
            return PushOutcome.notSent("PPR", "Diameter not wired");
        }

        @Override
        public boolean linkUp() {
            return false;
        }
    };

    /** Cancel-Location-Request to the serving MME (TS 29.272 §7.2.7). */
    PushOutcome clr(Imsi imsi);

    /** Registration-Termination-Request to the bound S-CSCF (TS 29.229 §6.1.9). */
    PushOutcome rtr(SubscriberRecord rec, int reasonCode);

    /** Insert-Subscriber-Data-Request to the serving MME (TS 29.272 §7.2.9). */
    PushOutcome idr(Imsi imsi);

    /** Push-Profile-Request to the bound S-CSCF (TS 29.229 §6.1.11). */
    PushOutcome ppr(SubscriberRecord rec);

    /** Peer link state: {@code isPeerReady()} (CEA + watchdog), never LISTEN. */
    boolean linkUp();
}
