package et.epc.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SessionKeysBulkTest {

    private static final Imsi IMSI = new Imsi("001010000000001");

    @ParameterizedTest
    @ValueSource(ints = {5, 9, 15})
    void idFormatsImsiAndEbi(int ebi) {
        SessionKeys k = new SessionKeys(IMSI, new BearerId(ebi));
        assertEquals("001010000000001/" + ebi, k.id());
    }

    @Test
    void rejectsNullImsi() {
        assertThrows(NullPointerException.class,
                () -> new SessionKeys(null, new BearerId(5)));
    }

    @Test
    void rejectsNullBearer() {
        assertThrows(NullPointerException.class,
                () -> new SessionKeys(IMSI, null));
    }

    @Test
    void equalKeysShareId() {
        SessionKeys a = new SessionKeys(IMSI, new BearerId(5));
        SessionKeys b = new SessionKeys(new Imsi("001010000000001"), new BearerId(5));
        assertEquals(a.id(), b.id());
        assertEquals(a, b);
    }

    @Test
    void differentEbiIsADifferentPdnConnection() {
        SessionKeys a = new SessionKeys(IMSI, new BearerId(5));
        SessionKeys b = new SessionKeys(IMSI, new BearerId(6));
        org.junit.jupiter.api.Assertions.assertNotEquals(a.id(), b.id());
    }
}
