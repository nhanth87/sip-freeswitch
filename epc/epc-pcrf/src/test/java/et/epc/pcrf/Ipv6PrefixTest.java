package et.epc.pcrf;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** RFC 3162 §2.3 Prefix layout, Figure/text lines 189-234. */
class Ipv6PrefixTest {

    @Test
    void fullPrefixOctetsFollowRfc3162ReservedLengthPrefixLayout() {
        byte[] value = {0, (byte) 128, 0x20, 0x01, 0x0d, (byte) 0xb8,
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};
        assertEquals("2001:db8:0:0:0:0:0:1/128", Ipv6Prefix.parse(value));
        assertArrayEquals(value, Ipv6Prefix.encodeFullAddress("2001:db8::1"));
    }

    @Test
    void prefixMembershipUsesOnlyPrefixLengthBits() {
        byte[] value = {0, 64, 0x20, 0x01, 0x0d, (byte) 0xb8, 0, 0, 0, 1};
        String prefix = Ipv6Prefix.parse(value);
        assertTrue(Ipv6Prefix.contains(prefix, "2001:db8:0:1::42"));
        assertFalse(Ipv6Prefix.contains(prefix, "2001:db8:0:2::42"));
    }

    @Test
    void malformedPrefixFieldsFailClosed() {
        assertThrows(IllegalArgumentException.class,
                () -> Ipv6Prefix.parse(new byte[]{1, (byte) 128, 0}));
        assertThrows(IllegalArgumentException.class,
                () -> Ipv6Prefix.parse(new byte[]{0, (byte) 129}));
        assertThrows(IllegalArgumentException.class,
                () -> Ipv6Prefix.parse(new byte[]{0, 64, 0x20}));
        assertThrows(IllegalArgumentException.class,
                () -> Ipv6Prefix.parse(new byte[]{0, 1, 0x01}));
    }
}
