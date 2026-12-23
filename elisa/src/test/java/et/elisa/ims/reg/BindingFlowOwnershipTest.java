package et.elisa.ims.reg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * P1-37: the UE flow is the edge proxy's state, kept under its own key so another
 * CSCF writing the shared binding row cannot replace it (RFC 5626; TS 24.229
 * §5.4.3.3 step 10 d).
 */
class BindingFlowOwnershipTest {

    private static BindingStore memoryStore() {
        return new BindingStore() {
            @Override
            protected void applyFlowToBindings(String contact, ReceivedFlow flow) {
                // no Postgres in this unit test
            }
        };
    }

    @Test
    void ownFlowIsKeptUnderTheEdgeProxysKey() {
        BindingStore store = memoryStore();
        String contact = "sip:alice@172.21.0.1:5060";

        store.rememberFlow(contact, "192.0.2.80", 5060, "UDP");

        assertEquals("sip:alice@192.0.2.80:5060;transport=udp",
                store.ownFlowNextHop(contact, "sip:alice@ims.lab"));
        assertNull(store.ownFlowNextHop("sip:bob@172.21.0.1:5060", "sip:bob@ims.lab"),
                "a flow belongs to one Contact only");
    }

    @Test
    void blankReceivedFlowStoresNothing() {
        BindingStore store = memoryStore();
        store.rememberFlow("sip:alice@172.21.0.1:5060", " ", 5060, "UDP");
        assertNull(store.ownFlowNextHop("sip:alice@172.21.0.1:5060", "sip:alice@ims.lab"));
    }

    /** RFC 5626 §3.4: two flows get two different identifiers, each resolving to its own flow. */
    @Test
    void twoFlowsGetDistinctIdentifiersAndResolveToTheirOwnFlow() {
        BindingStore store = memoryStore();
        String alice = "sip:alice@172.21.0.1:5060";
        String bob = "sip:bob@172.21.0.2:5060";

        String tokenAlice = store.rememberFlow(alice, "192.0.2.80", 5060, "UDP");
        String tokenBob = store.rememberFlow(bob, "192.0.2.81", 5070, "UDP");

        assertNotNull(tokenAlice);
        assertNotNull(tokenBob);
        assertNotEquals(tokenAlice, tokenBob, "two flows must get two different identifiers");
        assertEquals("sip:alice@192.0.2.80:5060;transport=udp", store.flowByIdentifier(tokenAlice));
        assertEquals("sip:bob@192.0.2.81:5070;transport=udp", store.flowByIdentifier(tokenBob));
        assertNull(store.flowByIdentifier("not-a-flow"), "an unknown identifier maps to nothing");
    }

    /** RFC 5626 §3.4: a refresh of the same live flow reuses its identifier. */
    @Test
    void aRefreshOfTheSameLiveFlowReusesItsIdentifier() {
        BindingStore store = memoryStore();
        String alice = "sip:alice@172.21.0.1:5060";

        String first = store.rememberFlow(alice, "192.0.2.80", 5060, "UDP");
        String refresh = store.rememberFlow(alice, "192.0.2.80", 5060, "UDP");

        assertEquals(first, refresh, "a refresh of the same live flow reuses its identifier");
    }

    @Test
    void knownFlowIsOnlyTheOneStoredEarlier() {
        BindingStore store = memoryStore();
        String alice = "sip:alice@172.21.0.1:5060";
        org.junit.jupiter.api.Assertions.assertFalse(store.knownFlow(alice));
        store.rememberFlow(alice, "192.0.2.80", 5060, "UDP");
        org.junit.jupiter.api.Assertions.assertTrue(store.knownFlow(alice));
    }

    /**
     * TS 24.229 §5.2.2.1 step 4: the registered public identities of a contact are the
     * P-Associated-URI values of the 200 (OK); nothing is stored before that answer and a
     * deregistration removes them.
     */
    @Test
    void registeredIdentitiesAreBoundToTheContactOnlyAfterTheAnswer() {
        BindingStore store = memoryStore();
        String contact = "sip:alice@172.21.0.1:5060";
        store.rememberRegister("call-1", contact, "sip:alice@ims.lab", 3600);
        assertEquals(List.of(), store.registeredIdentities(contact),
                "an unanswered REGISTER asserts nothing");

        BindingStore.PendingRegister pending = store.takeRegister("call-1");
        assertEquals(contact, pending.contact());
        store.rememberRegisteredIdentities(pending.contact(),
                List.of("<sip:alice@ims.lab>", "<sip:alias@ims.lab>"));
        assertEquals(List.of("sip:alice@ims.lab", "sip:alias@ims.lab"),
                store.registeredIdentities(contact));
        assertEquals(2, store.registeredIdentities("<" + contact + ">").size(),
                "the same contact in another formatting still resolves");

        store.forgetRegisteredIdentities(contact);
        assertEquals(List.of(), store.registeredIdentities(contact), "deregistered");
    }
}
