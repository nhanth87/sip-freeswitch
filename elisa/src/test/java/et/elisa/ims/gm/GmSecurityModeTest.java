package et.elisa.ims.gm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class GmSecurityModeTest {

    @Test
    void parsesTheThreeValuesCaseInsensitively() {
        assertEquals(GmSecurityMode.REQUIRED, GmSecurityMode.parse("required"));
        assertEquals(GmSecurityMode.REQUIRED, GmSecurityMode.parse("REQUIRED"));
        assertEquals(GmSecurityMode.OPTIONAL, GmSecurityMode.parse("optional"));
        assertEquals(GmSecurityMode.OFF, GmSecurityMode.parse("off"));
    }

    @Test
    void invalidValueIsRefusedNeverDefaulted() {
        assertThrows(IllegalArgumentException.class, () -> GmSecurityMode.parse("bogus"));
        assertThrows(IllegalArgumentException.class, () -> GmSecurityMode.parse(""));
        assertThrows(IllegalArgumentException.class, () -> GmSecurityMode.parse("  "));
        assertThrows(IllegalArgumentException.class, () -> GmSecurityMode.parse(null));
    }
}
