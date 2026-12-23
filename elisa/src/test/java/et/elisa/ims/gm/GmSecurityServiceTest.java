package et.elisa.ims.gm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongSupplier;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * TS 24.229 §5.2.2.2 / RFC 3329 / TS 33.203 clause 7 policy and SA bookkeeping of
 * {@link GmSecurityService}. The gm-ipsecd protocol is served by a real socket
 * ({@link FakeGmIpsecd}); CKIM/IKIM are injected through {@link GmKeySource} because the
 * installed SIP RA never delivers them (the production value).
 */
class GmSecurityServiceTest {

    private static final String CK_HEX = "000102030405060708090a0b0c0d0e0f";
    private static final String IK_HEX = "101112131415161718191a1b1c1d1e1f";
    private static final byte[] CK = HexFormat.of().parseHex(CK_HEX);
    private static final byte[] IK = HexFormat.of().parseHex(IK_HEX);
    /** From the Annex H BNF with valid SPI/port values (RFC 4303 §2.1). */
    private static final String CLIENT = "ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;prot=esp;mod=trans"
            + ";spi-c=287454020;spi-s=382349941;port-c=37624;port-s=37625";
    private static final String CONTACT = "sip:ue@192.0.2.80:5060";
    private static final String IMPI = "sip:impi@ims.lab";

    @TempDir
    Path dir;

    private final long[] now = {1_000_000L};
    private final LongSupplier clock = () -> now[0];

    private GmSecurityService service(GmSecurityMode mode, GmKeySource keys, GmIpsecClient client) {
        return new GmSecurityService(mode, client, keys, new SecureRandom(), clock);
    }

    private GmSecurityService service(GmSecurityMode mode) {
        return service(mode, GmKeySource.UNAVAILABLE_FROM_RA, null);
    }

    private static GmKeySource keys() {
        return callId -> new GmKeyMaterial(CK.clone(), IK.clone());
    }

    private static List<String> tags(String... tags) {
        return List.of(tags);
    }

    // ── off / optional / required policy ──────────────────────────────────────

    @Test
    void offForwardsEverythingAndAddsNothing() {
        GmSecurityService svc = service(GmSecurityMode.OFF);
        GmSecurityService.Decision d = svc.onRegister("c", IMPI, CONTACT, "192.0.2.80", 3600,
                List.of(CLIENT), List.of("bogus"), tags("sec-agree"), List.of());
        assertFalse(d.refused());
        assertFalse(d.secAgreeActive(), "off handles no sec-agree");
        assertTrue(svc.responseHeaders("c", 401).isEmpty());
        assertEquals(0, svc.pendingCount());
    }

    @Test
    void optionalWithoutSecurityClientForwards() {
        GmSecurityService svc = service(GmSecurityMode.OPTIONAL);
        GmSecurityService.Decision d = svc.onRegister("c", IMPI, CONTACT, "192.0.2.80", 3600,
                List.of(), List.of(), List.of(), List.of());
        assertFalse(d.refused());
    }

    @Test
    void requiredWithoutSecurityClientIs421WithOurList() {
        GmSecurityService.Decision d = service(GmSecurityMode.REQUIRED)
                .onRegister("c", IMPI, CONTACT, "192.0.2.80", 3600,
                        List.of(), List.of(), List.of(), List.of());
        assertTrue(d.refused());
        assertEquals(421, d.status(), "RFC 3329 §2.3.2");
        assertTrue(d.headers().get("Security-Server").contains("ipsec-3gpp;alg="));
        assertEquals("sec-agree", d.headers().get("Require"));
    }

    @Test
    void secAgreeWithoutSecurityClientIs494InEveryMode() {
        for (GmSecurityMode mode : List.of(GmSecurityMode.REQUIRED, GmSecurityMode.OPTIONAL)) {
            GmSecurityService.Decision d = service(mode).onRegister("c", IMPI, CONTACT,
                    "192.0.2.80", 3600, List.of(), List.of(), tags("sec-agree"), List.of());
            assertTrue(d.refused(), mode.toString());
            assertEquals(494, d.status(), "RFC 3329 §2.3.1: " + mode);
            assertNotNull(d.headers().get("Security-Server"));
        }
    }

    @Test
    void securityClientWithoutSecAgreeIs421UnderRequiredAndNegotiatesNothing() {
        GmSecurityService svc = service(GmSecurityMode.REQUIRED);
        GmSecurityService.Decision d = svc.onRegister("c", IMPI, CONTACT, "192.0.2.80", 3600,
                List.of(CLIENT), List.of(), List.of(), List.of());
        assertTrue(d.refused());
        assertEquals(421, d.status());
        assertEquals(0, svc.pendingCount(), "no SA parameters are allocated without sec-agree");
    }

    @Test
    void noCommonMechanismIs494WhenSecAgreeWasAsked() {
        GmSecurityService.Decision d = service(GmSecurityMode.OPTIONAL).onRegister("c", IMPI,
                CONTACT, "192.0.2.80", 3600, List.of("tls"), List.of(), tags("sec-agree"), List.of());
        assertTrue(d.refused());
        assertEquals(494, d.status());
    }

    @Test
    void noCommonMechanismIs421UnderRequiredWithoutSecAgree() {
        GmSecurityService.Decision d = service(GmSecurityMode.REQUIRED).onRegister("c", IMPI,
                CONTACT, "192.0.2.80", 3600, List.of("tls"), List.of(), List.of(), List.of());
        assertTrue(d.refused());
        assertEquals(421, d.status());
    }

    @Test
    void noCommonMechanismForwardsUnderOptional() {
        GmSecurityService.Decision d = service(GmSecurityMode.OPTIONAL).onRegister("c", IMPI,
                CONTACT, "192.0.2.80", 3600, List.of("tls"), List.of(), List.of(), List.of());
        assertFalse(d.refused());
        assertFalse(d.secAgreeActive());
    }

    // ── Security-Server / Security-Verify ─────────────────────────────────────

    @Test
    void selectedMechanismIsAnsweredInThe401Only() {
        GmSecurityService svc = service(GmSecurityMode.REQUIRED);
        GmSecurityService.Decision d = svc.onRegister("c", IMPI, CONTACT, "192.0.2.80", 3600,
                List.of(CLIENT), List.of(), tags("sec-agree"), List.of());
        assertFalse(d.refused());
        assertTrue(d.secAgreeActive());
        assertEquals(1, svc.pendingCount());

        Map<String, String> h = svc.responseHeaders("c", 401);
        String server = h.get("Security-Server");
        assertTrue(server.startsWith("ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc"), server);
        assertTrue(server.contains("spi-c=") && server.contains("port-s="), server);
        assertTrue(svc.responseHeaders("c", 200).isEmpty(),
                "Security-Verify is a request header only (RFC 3329 Table 1)");
        assertTrue(svc.responseHeaders("unknown", 401).isEmpty(), "no stored client, no answer");
    }

    @Test
    void verifyMismatchIs494WithTheStoredServerList() {
        GmSecurityService svc = service(GmSecurityMode.REQUIRED);
        svc.onRegister("c", IMPI, CONTACT, "192.0.2.80", 3600, List.of(CLIENT), List.of(),
                tags("sec-agree"), List.of());
        String server = svc.responseHeaders("c", 401).get("Security-Server");
        GmSecurityService.Decision d = svc.onRegister("c", IMPI, CONTACT, "192.0.2.80", 3600,
                List.of(CLIENT), List.of("ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;spi-c=1;spi-s=2;port-c=3;port-s=4"),
                tags("sec-agree"), List.of());
        assertTrue(d.refused());
        assertEquals(494, d.status());
        assertEquals(server, d.headers().get("Security-Server"),
                "RFC 3329 §2.3.1: the unmodified server list of the 401");
    }

    @Test
    void changedSecurityClientIs494() {
        GmSecurityService svc = service(GmSecurityMode.REQUIRED);
        svc.onRegister("c", IMPI, CONTACT, "192.0.2.80", 3600, List.of(CLIENT), List.of(),
                tags("sec-agree"), List.of());
        String server = svc.responseHeaders("c", 401).get("Security-Server");
        GmSecurityService.Decision d = svc.onRegister("c", IMPI, CONTACT, "192.0.2.80", 3600,
                List.of(CLIENT.replace("37624", "37626")), List.of(server), tags("sec-agree"), List.of());
        assertTrue(d.refused());
        assertEquals(494, d.status());
    }

    @Test
    void verifyWithoutStoredNegotiationIs494() {
        GmSecurityService.Decision d = service(GmSecurityMode.REQUIRED).onRegister("c", IMPI,
                CONTACT, "192.0.2.80", 3600, List.of(CLIENT), List.of(CLIENT), tags("sec-agree"), List.of());
        assertTrue(d.refused());
        assertEquals(494, d.status());
    }

    @Test
    void protectedRegisterWithAnotherImpiIs403() {
        GmSecurityService svc = service(GmSecurityMode.REQUIRED);
        String server = challenge(svc, "c");
        GmSecurityService.Decision d = svc.onRegister("c", "sip:other@ims.lab", CONTACT,
                "192.0.2.80", 3600, List.of(CLIENT), List.of(server), tags("sec-agree"), List.of());
        assertTrue(d.refused());
        assertEquals(403, d.status(), "TS 24.229 §5.2.2.2 step 3c");
    }

    // ── install / replace / delete ────────────────────────────────────────────

    @Test
    void validVerifyWithoutKeysIs500CountedAndNeverInstalls() throws IOException {
        try (FakeGmIpsecd daemon = new FakeGmIpsecd(dir.resolve("d.sock"), FakeGmIpsecd.healthy())) {
            GmSecurityService svc = service(GmSecurityMode.REQUIRED,
                    GmKeySource.UNAVAILABLE_FROM_RA, new GmIpsecClient(dir.resolve("d.sock").toString()));
            String server = challenge(svc, "c");
            GmSecurityService.Decision d = svc.onRegister("c", IMPI, CONTACT, "192.0.2.80", 3600,
                    List.of(CLIENT), List.of(server), tags("sec-agree"), List.of());
            assertTrue(d.refused(), "no keys -> no SA -> never proceed");
            assertEquals(500, d.status());
            assertEquals(1, svc.installFailedCount());
            assertEquals(0, svc.installedTotal());
            assertTrue(daemon.received().isEmpty(), "the daemon is never asked to fake an SA");
        }
    }

    @Test
    void validVerifyWithKeysButNoLocalAddressStillFailsClosed() throws IOException {
        try (FakeGmIpsecd daemon = new FakeGmIpsecd(dir.resolve("d.sock"), FakeGmIpsecd.healthy())) {
            GmSecurityService svc = service(GmSecurityMode.REQUIRED, keys(),
                    new GmIpsecClient(dir.resolve("d.sock").toString()));
            String server = challenge(svc, "c");
            GmSecurityService.Decision d = svc.onRegister("c", IMPI, CONTACT, "192.0.2.80", 3600,
                    List.of(CLIENT), List.of(server), tags("sec-agree"), List.of());
            assertTrue(d.refused());
            assertEquals(500, d.status());
            assertEquals(0, svc.installedTotal());
            assertEquals(1, svc.installFailedCount());
            assertTrue(daemon.received().isEmpty(), "never program an SA with a guessed selector");
        }
    }

    @Test
    void installProgramsTheTwoPairsAndDeleteRemovesThem() throws IOException {
        try (FakeGmIpsecd daemon = new FakeGmIpsecd(dir.resolve("d.sock"), FakeGmIpsecd.healthy())) {
            GmSecurityService svc = service(GmSecurityMode.REQUIRED, keys(),
                    new GmIpsecClient(dir.resolve("d.sock").toString()));
            String server = challenge(svc, "c");
            assertTrue(svc.install("c", "192.0.2.10", CK.clone(), IK.clone()));
            assertEquals(1, svc.installedTotal());
            assertEquals(1, svc.liveInstalledCount());

            List<String> cmds = daemon.received();
            assertEquals("ADD", firstWord(cmds.get(1)));
            assertEquals("ADD", firstWord(cmds.get(2)));
            assertEquals("1", FakeGmIpsecd.field(cmds.get(1), "pair"));
            assertEquals("2", FakeGmIpsecd.field(cmds.get(2), "pair"));
            assertEquals("192.0.2.10", FakeGmIpsecd.field(cmds.get(1), "src"));
            assertEquals("192.0.2.80", FakeGmIpsecd.field(cmds.get(1), "dst"));
            // Annex I by hand: AES-CBC CKESP = CKIM, HMAC-SHA-1-96 IKESP = IKIM ‖ 32 zero bits.
            assertEquals(CK_HEX, FakeGmIpsecd.field(cmds.get(1), "ck"));
            assertEquals(IK_HEX + "00000000", FakeGmIpsecd.field(cmds.get(1), "ik"));
            // The ports/SPIs of the pair are the ones announced in the 401.
            assertEquals(serverSpi(server, "spi-s"), FakeGmIpsecd.field(cmds.get(1), "spi_in"));
            assertEquals(serverPort(server, "port-s"), FakeGmIpsecd.field(cmds.get(1), "lport"));
            assertEquals(serverSpi(server, "spi-c"), FakeGmIpsecd.field(cmds.get(2), "spi_in"));
            assertEquals(serverPort(server, "port-c"), FakeGmIpsecd.field(cmds.get(2), "lport"));
            // TS 33.203 §7.2: the P-CSCF's SPIs differ from the UE's.
            assertFalse(serverSpi(server, "spi-c").equals("287454020"));
            assertFalse(serverSpi(server, "spi-s").equals("382349941"));
            assertFalse(serverSpi(server, "spi-c").equals(serverSpi(server, "spi-s")));
            assertFalse(serverPort(server, "port-c").equals("5060"));
            assertFalse(serverPort(server, "port-s").equals("5061"));

            svc.delete("c");
            assertEquals(0, svc.liveInstalledCount());
            assertEquals(1, svc.deletedCount());
            assertTrue(daemon.received().contains("DEL pair=1"));
            assertTrue(daemon.received().contains("DEL pair=2"));
        }
    }

    @Test
    void reRegistrationReusesThePairAndProtectedServerPort() throws IOException {
        try (FakeGmIpsecd daemon = new FakeGmIpsecd(dir.resolve("d.sock"), FakeGmIpsecd.healthy())) {
            GmSecurityService svc = service(GmSecurityMode.REQUIRED, keys(),
                    new GmIpsecClient(dir.resolve("d.sock").toString()));
            String server1 = challenge(svc, "c1");
            assertTrue(svc.install("c1", "192.0.2.10", CK.clone(), IK.clone()));
            long portPs = Long.parseLong(serverPort(server1, "port-s"));

            String client2 = CLIENT.replace("spi-c=287454020", "spi-c=287454021")
                    .replace("port-c=37624", "port-c=37626");
            String server2 = challenge(svc, "c2", client2);
            assertEquals(portPs, Long.parseLong(serverPort(server2, "port-s")),
                    "TS 33.203 §7.4: the protected server port stays on re-registration");
            assertTrue(svc.install("c2", "192.0.2.10", CK.clone(), IK.clone()));

            assertEquals("UPD", firstWord(daemon.received().get(3)));
            assertEquals("1", FakeGmIpsecd.field(daemon.received().get(3), "pair"));
            assertEquals("UPD", firstWord(daemon.received().get(4)));
            assertEquals("2", FakeGmIpsecd.field(daemon.received().get(4), "pair"));
        }
    }

    @Test
    void daemonRefusalFailsClosed() throws IOException {
        try (FakeGmIpsecd daemon = new FakeGmIpsecd(dir.resolve("d.sock"), command ->
                command.startsWith("HELLO") ? "OK version=1" : "ERR CONFLICT spi in use")) {
            GmSecurityService svc = service(GmSecurityMode.REQUIRED, keys(),
                    new GmIpsecClient(dir.resolve("d.sock").toString()));
            String server = challenge(svc, "c");
            GmSecurityService.Decision d = svc.onRegister("c", IMPI, CONTACT, "192.0.2.80", 3600,
                    List.of(CLIENT), List.of(server), tags("sec-agree"), List.of());
            assertTrue(d.refused());
            assertEquals(500, d.status());
            assertEquals(0, svc.installedTotal());
            assertEquals(1, svc.installFailedCount());
        }
    }

    @Test
    void deregistrationDeletesThePairs() throws IOException {
        try (FakeGmIpsecd daemon = new FakeGmIpsecd(dir.resolve("d.sock"), FakeGmIpsecd.healthy())) {
            GmSecurityService svc = service(GmSecurityMode.REQUIRED, keys(),
                    new GmIpsecClient(dir.resolve("d.sock").toString()));
            challenge(svc, "c1");
            assertTrue(svc.install("c1", "192.0.2.10", CK.clone(), IK.clone()));
            assertEquals(1, svc.liveInstalledCount());

            // A de-registration REGISTER (expires=0) for the same contact.
            svc.onRegister("c2", IMPI, CONTACT, "192.0.2.80", 0, List.of(CLIENT), List.of(),
                    tags("sec-agree"), List.of());
            svc.onRegistrationSuccess("c2");

            assertEquals(0, svc.liveInstalledCount());
            assertEquals(1, svc.deletedCount());
            assertTrue(daemon.received().contains("DEL pair=1"));
            assertTrue(daemon.received().contains("DEL pair=2"));
        }
    }

    @Test
    void expiredSaIsDeletedOnTheNextRegistration() throws IOException {
        try (FakeGmIpsecd daemon = new FakeGmIpsecd(dir.resolve("d.sock"), FakeGmIpsecd.healthy())) {
            GmSecurityService svc = service(GmSecurityMode.REQUIRED, keys(),
                    new GmIpsecClient(dir.resolve("d.sock").toString()));
            challenge(svc, "c1");
            assertTrue(svc.install("c1", "192.0.2.10", CK.clone(), IK.clone()));
            svc.onRegistrationSuccess("c1");
            assertEquals(1, svc.liveInstalledCount());

            // Registration lifetime 3600 s (the challenge helper) + 30 s margin
            // (TS 24.229 §5.2.2.2 200 path).
            now[0] += 3_600_000L + 30_000L + 1;
            svc.onRegister("c3", IMPI, CONTACT, "192.0.2.80", 3600, List.of(), List.of(), List.of(), List.of());
            assertEquals(0, svc.liveInstalledCount());
            assertTrue(daemon.received().contains("DEL pair=1"));
        }
    }

    @Test
    void failedFollowUpDeletesTheNewSas() throws IOException {
        try (FakeGmIpsecd daemon = new FakeGmIpsecd(dir.resolve("d.sock"), FakeGmIpsecd.healthy())) {
            GmSecurityService svc = service(GmSecurityMode.REQUIRED, keys(),
                    new GmIpsecClient(dir.resolve("d.sock").toString()));
            challenge(svc, "c1");
            assertTrue(svc.install("c1", "192.0.2.10", CK.clone(), IK.clone()));
            svc.onRegistrationFailure("c1");
            assertEquals(0, svc.liveInstalledCount());
            assertEquals(0, svc.pendingCount());
        }
    }

    // ── key hygiene ──────────────────────────────────────────────────────────

    @Test
    void keysNeverReachTheLog() throws IOException {
        CapturingAppender logs = CapturingAppender.attach(GmSecurityService.class);
        try (FakeGmIpsecd daemon = new FakeGmIpsecd(dir.resolve("d.sock"), command ->
                command.startsWith("HELLO") ? "OK version=1" : "ERR CONFLICT spi in use")) {
            GmSecurityService svc = service(GmSecurityMode.REQUIRED, keys(),
                    new GmIpsecClient(dir.resolve("d.sock").toString()));
            String server = challenge(svc, "c");
            svc.onRegister("c", IMPI, CONTACT, "192.0.2.80", 3600, List.of(CLIENT),
                    List.of(server), tags("sec-agree"), List.of());
            assertFalse(logs.messages.isEmpty(), "the failure is logged");
            for (String line : logs.messages) {
                assertFalse(line.contains(CK_HEX), line);
                assertFalse(line.contains(IK_HEX), line);
                assertFalse(line.contains("00000000"), line);
            }
        } finally {
            logs.detach();
        }
    }

    @Test
    void keyMaterialToStringIsRedacted() {
        String s = new GmKeyMaterial(CK, IK).toString();
        assertFalse(s.contains(CK_HEX));
        assertFalse(s.contains(IK_HEX));
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** The 401 for a first REGISTER with CLIENT; returns the Security-Server value. */
    private String challenge(GmSecurityService svc, String callId) {
        return challenge(svc, callId, CLIENT);
    }

    private String challenge(GmSecurityService svc, String callId, String client) {
        GmSecurityService.Decision d = svc.onRegister(callId, IMPI, CONTACT, "192.0.2.80", 3600,
                List.of(client), List.of(), tags("sec-agree"), List.of());
        assertFalse(d.refused());
        String server = svc.responseHeaders(callId, 401).get("Security-Server");
        assertNotNull(server);
        return server;
    }

    private static String firstWord(String command) {
        int sp = command.indexOf(' ');
        return sp < 0 ? command : command.substring(0, sp);
    }

    private static String serverSpi(String server, String name) {
        return param(server, name);
    }

    private static String serverPort(String server, String name) {
        return param(server, name);
    }

    private static String param(String header, String name) {
        for (String part : header.split(";")) {
            if (part.startsWith(name + "=")) {
                return part.substring(name.length() + 1).trim();
            }
        }
        throw new AssertionError(name + " not in " + header);
    }

    /** Collects Log4j2 messages of one logger for the duration of a test. */
    static final class CapturingAppender extends AbstractAppender {
        final List<String> messages = new CopyOnWriteArrayList<>();
        private final LoggerConfig loggerConfig;
        private final Configuration configuration;

        private CapturingAppender(Configuration configuration, LoggerConfig loggerConfig) {
            super("gm-capture", null, PatternLayout.createDefaultLayout(), false,
                    org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY);
            this.configuration = configuration;
            this.loggerConfig = loggerConfig;
        }

        static CapturingAppender attach(Class<?> loggerClass) {
            LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
            Configuration cfg = ctx.getConfiguration();
            LoggerConfig lc = cfg.getLoggerConfig(loggerClass.getName());
            CapturingAppender app = new CapturingAppender(cfg, lc);
            app.start();
            cfg.addAppender(app);
            lc.addAppender(app, Level.ALL, null);
            ctx.updateLoggers();
            return app;
        }

        void detach() {
            loggerConfig.removeAppender(getName());
            configuration.getAppenders().remove(getName());
            stop();
        }

        @Override
        public void append(LogEvent event) {
            StringBuilder sb = new StringBuilder(event.getMessage().getFormattedMessage());
            if (event.getThrown() != null) {
                sb.append(' ').append(event.getThrown());
            }
            messages.add(sb.toString());
        }
    }
}
