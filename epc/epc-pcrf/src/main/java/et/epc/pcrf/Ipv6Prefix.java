package et.epc.pcrf;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
/** RFC 3162 §2.3 Framed-IPv6-Prefix value (RFC text lines 189-234). */
public final class Ipv6Prefix {

    private Ipv6Prefix() {}

    /** Parse Diameter AVP value octets: Reserved, Prefix-Length, then Prefix (RFC 3162 §2.3). */
    public static String parse(byte[] value) {
        if (value == null || value.length < 2 || value.length > 18 || value[0] != 0) {
            throw new IllegalArgumentException("malformed Framed-IPv6-Prefix value");
        }
        int prefixLength = value[1] & 0xff;
        int requiredOctets = (prefixLength + 7) / 8;
        int suppliedOctets = value.length - 2;
        if (prefixLength > 128 || suppliedOctets < requiredOctets) {
            throw new IllegalArgumentException("truncated or invalid Framed-IPv6-Prefix");
        }
        byte[] address = new byte[16];
        System.arraycopy(value, 2, address, 0, suppliedOctets);
        int fullBytes = prefixLength / 8;
        int remainder = prefixLength % 8;
        if (remainder != 0) {
            int unusedMask = (1 << (8 - remainder)) - 1;
            if (((address[fullBytes] & 0xff) & unusedMask) != 0) {
                throw new IllegalArgumentException("non-zero bits beyond IPv6 prefix length");
            }
            address[fullBytes] &= (byte) (0xff << (8 - remainder));
            fullBytes++;
        }
        for (int i = fullBytes; i < 16; i++) {
            if (address[i] != 0) {
                throw new IllegalArgumentException("non-zero bits beyond IPv6 prefix length");
            }
        }
        return format(address, prefixLength);
    }

    /** Convert a full literal IPv6 address to the canonical /128 session key. */
    public static String fullAddress(String literal) {
        if (literal == null || !literal.matches("[0-9A-Fa-f:]+") || !literal.contains(":")) {
            throw new IllegalArgumentException("not an IPv6 literal");
        }
        try {
            InetAddress parsed = InetAddress.getByName(literal);
            if (!(parsed instanceof Inet6Address)) {
                throw new IllegalArgumentException("not an IPv6 literal");
            }
            return format(parsed.getAddress(), 128);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("malformed IPv6 literal", e);
        }
    }

    /** RFC 3162 §2.3 value octets for a full /128 address (no RADIUS Type/Length bytes). */
    public static byte[] encodeFullAddress(String literal) {
        String full = fullAddress(literal);
        byte[] address = addressBytes(full);
        byte[] value = new byte[18];
        value[0] = 0;
        value[1] = (byte) 128;
        System.arraycopy(address, 0, value, 2, 16);
        return value;
    }

    /** Whether an IPv6 address belongs to the stored prefix. */
    public static boolean contains(String prefix, String address) {
        Parsed parsedPrefix = split(prefix);
        byte[] candidate = addressBytes(fullAddress(address));
        int fullBytes = parsedPrefix.length / 8;
        int remainder = parsedPrefix.length % 8;
        for (int i = 0; i < fullBytes; i++) {
            if (parsedPrefix.address[i] != candidate[i]) {
                return false;
            }
        }
        if (remainder != 0) {
            int mask = 0xff << (8 - remainder);
            return (parsedPrefix.address[fullBytes] & mask) == (candidate[fullBytes] & mask);
        }
        return true;
    }

    private static String format(byte[] bytes, int prefixLength) {
        try {
            return InetAddress.getByAddress(bytes).getHostAddress().toLowerCase(java.util.Locale.ROOT)
                    + "/" + prefixLength;
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("invalid IPv6 prefix octets", e);
        }
    }

    private static byte[] addressBytes(String cidr) {
        return split(cidr).address;
    }

    private static Parsed split(String cidr) {
        if (cidr == null) {
            throw new IllegalArgumentException("IPv6 prefix is missing");
        }
        int slash = cidr.lastIndexOf('/');
        if (slash < 0) {
            throw new IllegalArgumentException("IPv6 prefix length is missing");
        }
        String literal = cidr.substring(0, slash);
        int length;
        try {
            length = Integer.parseInt(cidr.substring(slash + 1));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid IPv6 prefix length", e);
        }
        if (length < 0 || length > 128) {
            throw new IllegalArgumentException("IPv6 prefix length out of range");
        }
        byte[] address = new byte[16];
        try {
            InetAddress parsed = InetAddress.getByName(literal);
            if (!(parsed instanceof Inet6Address)) {
                throw new IllegalArgumentException("not an IPv6 prefix");
            }
            address = parsed.getAddress();
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("malformed IPv6 prefix", e);
        }
        return new Parsed(address, length);
    }

    private record Parsed(byte[] address, int length) {}
}
