package et.epc.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class SessionKeysTest {

    @Test
    void idIsImsiAndDefaultBearerEbi() {
        SessionKeys k = new SessionKeys(new Imsi("001010000000001"), new BearerId(5));
        assertEquals("001010000000001/5", k.id());
    }

    @Test
    void nullImsiRejected() {
        assertThrows(NullPointerException.class, () -> new SessionKeys(null, new BearerId(5)));
    }

    @Test
    void nullBearerRejected() {
        assertThrows(NullPointerException.class, () -> new SessionKeys(new Imsi("123456"), null));
    }
}
