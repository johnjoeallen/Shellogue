package io.shellogue.visual;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;

/**
 * Which addresses an image may be fetched from: public ones only. Everything a server could reach but a visitor's own
 * browser could not (loopback, private networks, link-local and cloud metadata, carrier-grade NAT, multicast and
 * reserved ranges) is refused, whichever way it is written, including an IPv4 address inside an IPv6 one.
 */
final class PublicAddress {

    private PublicAddress() { }

    /** Why the address may not be used, or null when it is an ordinary public one. */
    static String refusal(InetAddress a) {
        if (a instanceof Inet6Address v6) {
            byte[] b = v6.getAddress();
            if (isV4Mapped(b)) return refusal4(new int[] {b[12] & 0xff, b[13] & 0xff, b[14] & 0xff, b[15] & 0xff});
            if (isV4Compatible(b)) return "an IPv4-compatible IPv6 address";
            if (b[0] == 0 && (b[1] & 0xff) == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b && isZero(b, 4, 12)) { // 64:ff9b::/96 translates to IPv4
                return refusal4(new int[] {b[12] & 0xff, b[13] & 0xff, b[14] & 0xff, b[15] & 0xff});
            }
            if (a.isAnyLocalAddress()) return "the unspecified address";
            if (a.isLoopbackAddress()) return "a loopback address";
            if (a.isLinkLocalAddress()) return "a link-local address";
            if (a.isSiteLocalAddress()) return "a private address";
            if (a.isMulticastAddress()) return "a multicast address";
            if ((b[0] & 0xfe) == 0xfc) return "a private address (unique local)";
            if ((b[0] & 0xff) == 0x20 && (b[1] & 0xff) == 0x01 && b[2] == 0x0d && (b[3] & 0xff) == 0xb8) return "a documentation address";
            if ((b[0] & 0xff) == 0x20 && (b[1] & 0xff) == 0x02) return "a 6to4 address"; // wraps an IPv4 address
            return null;
        }
        if (a instanceof Inet4Address) {
            byte[] b = a.getAddress();
            return refusal4(new int[] {b[0] & 0xff, b[1] & 0xff, b[2] & 0xff, b[3] & 0xff});
        }
        return "an unknown kind of address";
    }

    private static boolean isZero(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) if (b[i] != 0) return false;
        return true;
    }

    private static boolean isV4Mapped(byte[] b) {
        for (int i = 0; i < 10; i++) if (b[i] != 0) return false;
        return (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
    }

    private static boolean isV4Compatible(byte[] b) {
        for (int i = 0; i < 12; i++) if (b[i] != 0) return false;
        return !(b[12] == 0 && b[13] == 0 && b[14] == 0 && (b[15] == 0 || b[15] == 1)); // :: and ::1 are caught by their own checks
    }

    private static String refusal4(int[] o) {
        int a = o[0], b = o[1], c = o[2];
        if (a == 0) return "the unspecified or 'this network' range";
        if (a == 10) return "a private address";
        if (a == 127) return "a loopback address";
        if (a == 100 && b >= 64 && b <= 127) return "a carrier-grade NAT address";
        if (a == 169 && b == 254) return "a link-local address (this includes cloud metadata services)";
        if (a == 172 && b >= 16 && b <= 31) return "a private address";
        if (a == 192 && b == 0 && c == 0) return "a reserved address";
        if (a == 192 && b == 0 && c == 2) return "a documentation address";
        if (a == 192 && b == 88 && c == 99) return "a 6to4 relay address";
        if (a == 192 && b == 168) return "a private address";
        if (a == 198 && (b == 18 || b == 19)) return "a benchmarking address";
        if (a == 198 && b == 51 && c == 100) return "a documentation address";
        if (a == 203 && b == 0 && c == 113) return "a documentation address";
        if (a >= 224 && a <= 239) return "a multicast address";
        if (a >= 240) return "a reserved address";
        return null;
    }
}
