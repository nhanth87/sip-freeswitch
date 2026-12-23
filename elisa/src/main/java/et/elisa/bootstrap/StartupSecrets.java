package et.elisa.bootstrap;

import et.elisa.ims.config.ImsRoleFlags;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * W15 start gate: the repo is public, so no credential may have a default in the tree.
 * Every protected setting must arrive from the environment; a missing value stops the
 * node at start with a message that names the setting, and so does a supplied
 * known-public value — unless the one explicit lab switch {@code sf.lab}/{@code SF_LAB}
 * (off by default) is set, in which case the public value is accepted with a WARN.
 * The switch never invents values: labs generate them with
 * {@code tools/gen-lab-secrets.sh} into the git-ignored {@code .env}. The secret value
 * itself is never logged.
 */
@ApplicationScoped
public class StartupSecrets {

    private static final Logger LOG = LogManager.getLogger(StartupSecrets.class);

    /**
     * Public lab values — known-default comparators for the refusal messages; a value is
     * accepted only when the operator supplies it AND the lab switch is on (WARN).
     */
    public static final String LAB_DB_PASSWORD = "elisa";
    public static final String LAB_ADMIN_API_KEY = "sf-admin";
    public static final String LAB_HMAC_SECRET = "change-me-sf-lab";
    public static final String LAB_BOOTSTRAP_PASSWORD = "admin";
    public static final String LAB_KEK_HEX = "0f1e2d3c4b5a69788796a5b4c3d2e1f0";
    public static final String LAB_ESL_PASSWORD = "ClueCon";
    public static final String LAB_TURN_CREDENTIAL = "elisaturn";

    /** Older public default of the session HMAC secret (pre-W15 properties). */
    public static final String LEGACY_HMAC_SECRET = "change-me-sf";

    public static final String GEN_HINT = "generate one with tools/gen-lab-secrets.sh";

    @Inject ImsRoleFlags roles;

    @ConfigProperty(name = "sf.lab", defaultValue = "false")
    boolean lab;

    @ConfigProperty(name = "quarkus.datasource.password", defaultValue = "")
    String dbPassword;

    @ConfigProperty(name = "sf.admin.api-key", defaultValue = "")
    String apiKey;

    @ConfigProperty(name = "sf.admin.session-hmac-secret", defaultValue = "")
    String hmacSecret;

    @ConfigProperty(name = "sf.admin.bootstrap-password", defaultValue = "")
    String bootstrapPassword;

    @ConfigProperty(name = "sf.ims.secret.kek-hex", defaultValue = "")
    String kekHex;

    @ConfigProperty(name = "sf.esl.password", defaultValue = "")
    String eslPassword;

    @ConfigProperty(name = "sf.media.turn.credential", defaultValue = "")
    String turnCredential;

    /** Resolved protected settings — unit tests feed fakes, values never printed. */
    public record Values(String dbPassword, String apiKey, String hmacSecret,
                         String bootstrapPassword, String kekHex, String eslPassword,
                         String turnCredential) {}

    void onStart(@Observes StartupEvent ev) {
        requireSecrets(lab, roles.scscf(), new Values(dbPassword, apiKey, hmacSecret,
                bootstrapPassword, kekHex, eslPassword, turnCredential));
        if (lab) {
            LOG.warn("LAB MODE (sf.lab=true): public lab credentials are accepted on this node —"
                    + " never on a host with real subscribers or real subscriber data");
        }
    }

    /**
     * The gate itself. Throws {@link IllegalStateException} naming the setting (never the
     * value) when a protected setting is missing or a known-public one, unless {@code lab}.
     *
     * @param lab {@code sf.lab} — explicit lab switch, off by default
     * @param scscfRole the node runs an S-CSCF plane and therefore an ESL control link
     */
    /**
     * Sentinel for "unset": properties use ${VAR:none} because an empty ${VAR:} String
     * default does not load in Quarkus (turn-8 rx / turn-11 epc-nodes bug class).
     * Consumers normalise with this so the sentinel never acts as a real credential.
     */
    public static String clean(String value) {
        String s = value == null ? "" : value.trim();
        return "none".equalsIgnoreCase(s) ? "" : s;
    }

    public static void requireSecrets(boolean lab, boolean scscfRole, Values v) {
        v = new Values(clean(v.dbPassword()), clean(v.apiKey()), clean(v.hmacSecret()),
                clean(v.bootstrapPassword()), clean(v.kekHex()), clean(v.eslPassword()),
                clean(v.turnCredential()));
        require(lab, "quarkus.datasource.password (SF_DB_PASSWORD)",
                v.dbPassword(), LAB_DB_PASSWORD, "the database password");
        require(lab, "sf.admin.api-key (SF_ADMIN_API_KEY)",
                v.apiKey(), LAB_ADMIN_API_KEY, "the admin console API key");
        require(lab, "sf.admin.session-hmac-secret (SF_ADMIN_SESSION_HMAC_SECRET)",
                v.hmacSecret(), LAB_HMAC_SECRET, "the session cookie HMAC secret",
                LEGACY_HMAC_SECRET);
        require(lab, "sf.admin.bootstrap-password (SF_ADMIN_BOOTSTRAP_PASSWORD)",
                v.bootstrapPassword(), LAB_BOOTSTRAP_PASSWORD, "the first admin login");
        require(lab, "sf.ims.secret.kek-hex (SF_IMS_SECRET_KEK_HEX)",
                v.kekHex(), LAB_KEK_HEX, "the KEK that wraps Ki/OPc at rest");
        if (scscfRole) {
            require(lab, "sf.esl.password (SF_ESL_PASSWORD)",
                    v.eslPassword(), LAB_ESL_PASSWORD, "the FreeSWITCH ESL control password");
        }
        // coturn relay credential: functional, not an access credential of this node — a
        // missing value only means UAs get no TURN relay, so it warns, it does not stop.
        refuseKnownDefault(lab, "sf.media.turn.credential (SF_MEDIA_TURN_CREDENTIAL)",
                v.turnCredential(), LAB_TURN_CREDENTIAL);
    }

    /**
     * Required secret: missing stops the node even under the lab switch (the switch
     * allows values, it never invents them); a supplied known-public value stops it
     * unless the lab switch is on — then it is accepted with a WARN.
     */
    private static void require(boolean lab, String setting, String value,
                                 String labValue, String what, String... moreKnown) {
        String v = value == null ? "" : value.trim();
        if (!v.isBlank() && !isKnown(v, labValue, moreKnown)) {
            return;
        }
        if (v.isBlank() || !lab) {
            throw new IllegalStateException("refusing to start: " + setting + " is "
                    + (v.isBlank() ? "unset" : "a public default value") + " — " + what
                    + " would be open to everyone who can read this public repo. Set it from the"
                    + " environment (" + GEN_HINT + "); SF_LAB=true accepts a supplied public lab"
                    + " value with a WARN.");
        }
        LOG.warn("LAB MODE (sf.lab=true): {} is a public default value — accepted only because"
                + " the lab switch is on", setting);
    }

    /** Optional credential: only a known-public value is refused (lab: WARN, still accepted). */
    private static void refuseKnownDefault(boolean lab, String setting, String value, String labValue) {
        String v = value == null ? "" : value.trim();
        if (v.isBlank()) {
            LOG.warn("{} is unset — UAs get no TURN relay until it is set", setting);
            return;
        }
        if (!isKnown(v, labValue)) {
            return;
        }
        if (!lab) {
            throw new IllegalStateException("refusing to start: " + setting + " is a public default"
                    + " value — the TURN relay would accept everyone who can read this public repo."
                    + " Set it from the environment (" + GEN_HINT + "), or set SF_LAB=true (WARN).");
        }
        LOG.warn("LAB MODE (sf.lab=true): {} is a public default value", setting);
    }
    private static boolean isKnown(String value, String labValue, String... more) {
        if (value.equalsIgnoreCase(labValue)) {
            return true;
        }
        for (String k : more) {
            if (value.equalsIgnoreCase(k)) {
                return true;
            }
        }
        return false;
    }
}
