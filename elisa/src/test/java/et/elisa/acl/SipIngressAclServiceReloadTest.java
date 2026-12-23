package et.elisa.acl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.elisa.persist.SfAclEntry;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * S12: the ACL snapshot refreshes on a TTL, so a node that never received the admin
 * POST still enforces a new rule within a few seconds (two service instances here).
 */
class SipIngressAclServiceReloadTest {

    /** A service instance whose rule source is in memory. */
    private static final class TestAcl extends SipIngressAclService {
        List<SfAclEntry> rows = new ArrayList<>();
        int loads;

        @Override
        List<SfAclEntry> loadRows() {
            loads++;
            return List.copyOf(rows);
        }

        void configure() {
            enabled = true;
            defaultAction = "deny";
            reloadSeconds = 2;
        }
    }

    private static SfAclEntry entry(String cidr, String action) {
        SfAclEntry e = new SfAclEntry();
        e.listName = SipIngressAclService.LIST_SIP_INGRESS;
        e.cidr = cidr;
        e.action = action;
        e.enabled = true;
        return e;
    }

    @Test
    void theTtlDecisionIsPure() {
        assertTrue(SipIngressAclService.isStale(0, 1000, 2000), "never loaded is stale");
        assertFalse(SipIngressAclService.isStale(1000, 1000, 2000));
        assertFalse(SipIngressAclService.isStale(1000, 2999, 2000));
        assertTrue(SipIngressAclService.isStale(1000, 3000, 2000));
    }

    @Test
    void reloadHappensOnlyAfterTheTtl() {
        TestAcl acl = new TestAcl();
        acl.configure();
        assertTrue(acl.reloadIfStale(1_000));
        assertEquals(1, acl.loads);
        assertFalse(acl.reloadIfStale(2_500));
        assertFalse(acl.reloadIfStale(2_999));
        assertEquals(1, acl.loads);
        assertTrue(acl.reloadIfStale(3_000));
        assertEquals(2, acl.loads);
    }

    @Test
    void aSecondNodeEnforcesANewDenyRuleAfterItsTtl() {
        TestAcl node1 = new TestAcl();
        TestAcl node2 = new TestAcl();
        node1.configure();
        node2.configure();
        // Both nodes read the same Postgres table.
        List<SfAclEntry> table = new ArrayList<>();
        table.add(entry("10.0.0.0/8", "allow"));
        node1.rows = table;
        node2.rows = table;
        node1.reloadIfStale(1_000);
        node2.reloadIfStale(1_000);
        assertTrue(node2.isAllowed("10.1.2.3"));

        // The rule is added through node 1 (which reloads immediately, as the POST does)…
        table.add(entry("10.1.2.3/32", "deny"));
        node1.reload();
        assertFalse(node1.isAllowed("10.1.2.3"));
        // …node 2 still has the old snapshot…
        assertTrue(node2.isAllowed("10.1.2.3"));

        // …and picks it up on its next TTL tick without a restart.
        assertTrue(node2.reloadIfStale(3_000));
        assertFalse(node2.isAllowed("10.1.2.3"));
    }
}
