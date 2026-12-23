package et.elisa.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * W15: the ESL fallback target carries no invented password — a blank one fails ESL
 * auth visibly; the public FreeSWITCH default must never come from this code again.
 */
class FsPairRegistryNoDefaultPasswordTest {

    @Test
    void memoryOnlyNeverInventsThePublicEslPassword() {
        FsPairRegistry registry = new FsPairRegistry();
        // raw construction: @ConfigProperty fields are unset — memoryOnly fixes
        // host/port but must not conjure a password.
        registry.memoryOnly("elisa-1", List.of());
        FsPairRegistry.EslTarget fallback = registry.targetsForThisNode().getFirst();
        assertEquals("fallback", fallback.fsNodeId());
        assertEquals("localhost", fallback.host());
        assertEquals(8021, fallback.port());
        assertTrue(fallback.password() == null || fallback.password().isBlank(),
                "no default ESL password may be invented; SF_ESL_PASSWORD must be supplied");
        assertNotEquals("ClueCon", fallback.password());
    }

    @Test
    void suppliedTargetsKeepTheirOwnPassword() {
        FsPairRegistry registry = new FsPairRegistry().memoryOnly("elisa-1", List.of(
                new FsPairRegistry.EslTarget("fs-1", "127.0.0.1", 8021, "test-esl-pass", 0)));
        assertEquals("test-esl-pass", registry.primary().orElseThrow().password());
    }
}
