package io.shellogue.visual;

import java.util.Base64;
import java.util.Locale;

/**
 * An image written into a markdown file as a {@code data:} address, checked before the page is told to draw it. Only PNG,
 * JPEG, GIF and WebP are accepted (never SVG), the bytes must really be that format, and the size and the pixel
 * dimensions are limited so a small file cannot make the browser allocate a huge picture. Anything else is refused and the
 * image is shown by name only. Remote and relative addresses are never loaded; this is the one kind that can be, because
 * it carries its own bytes and makes no request.
 */
final class DataImage {

    /** Decoded size of one image. */
    static final int MAX_BYTES = 128 * 1024;
    static final int MAX_SIDE = 4096;
    static final long MAX_PIXELS = 8_000_000L;

    private static final String PREFIX = "data:image/";

    private DataImage() { }

    /** The address to draw, rebuilt from what was verified, or null if it is not an image we will show. */
    static String accept(String destination) {
        if (destination == null) return null;
        String d = destination.strip();
        if (d.length() > MAX_BYTES * 4 / 3 + 64 || !d.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) return null;
        int semi = d.indexOf(';', PREFIX.length());
        int comma = d.indexOf(',', PREFIX.length());
        if (semi < 0 || comma < semi || !d.substring(semi, comma + 1).equalsIgnoreCase(";base64,")) return null;
        String declared = d.substring(PREFIX.length(), semi).toLowerCase(Locale.ROOT);
        if (!(declared.equals("png") || declared.equals("jpeg") || declared.equals("gif") || declared.equals("webp"))) return null;
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(d.substring(comma + 1));
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (bytes.length > MAX_BYTES) return null;
        Detected image = sniff(bytes);
        if (image == null || !image.type().equals(declared) || !within(image, MAX_SIDE, MAX_PIXELS)) return null;
        return PREFIX + declared + ";base64," + Base64.getEncoder().encodeToString(bytes);
    }

    /** What the bytes really are, whatever anyone claimed: the format and the size in pixels. */
    record Detected(String type, int width, int height) { }

    /** Looks at the bytes themselves. Null unless they are a PNG, JPEG, GIF or WebP with a readable header. */
    static Detected sniff(byte[] b) {
        if (b == null || b.length < 24) return null;
        String type;
        int[] size;
        if (u8(b, 0) == 0x89) { type = "png"; size = png(b); }
        else if (at(b, 0, "GIF8")) { type = "gif"; size = gif(b); }
        else if (u8(b, 0) == 0xff) { type = "jpeg"; size = jpeg(b); }
        else if (at(b, 0, "RIFF")) { type = "webp"; size = webp(b); }
        else return null;
        return size == null ? null : new Detected(type, size[0], size[1]);
    }

    static boolean within(Detected d, int maxSide, long maxPixels) {
        return d.width() > 0 && d.height() > 0 && d.width() <= maxSide && d.height() <= maxSide && (long) d.width() * d.height() <= maxPixels;
    }

    private static int u8(byte[] b, int i) { return b[i] & 0xff; }
    private static int be16(byte[] b, int i) { return u8(b, i) << 8 | u8(b, i + 1); }
    private static int le16(byte[] b, int i) { return u8(b, i) | u8(b, i + 1) << 8; }
    private static int le24(byte[] b, int i) { return u8(b, i) | u8(b, i + 1) << 8 | u8(b, i + 2) << 16; }
    private static long be32(byte[] b, int i) { return (long) be16(b, i) << 16 | be16(b, i + 2); }
    private static boolean at(byte[] b, int i, String s) {
        if (i + s.length() > b.length) return false;
        for (int k = 0; k < s.length(); k++) if (b[i + k] != (byte) s.charAt(k)) return false;
        return true;
    }

    /** The width and height from the header, or null if the bytes are not that format. */
    private static int[] png(byte[] b) {
        boolean sig = u8(b, 0) == 0x89 && at(b, 1, "PNG\r\n") && u8(b, 6) == 0x1a && u8(b, 7) == 0x0a;
        if (!sig || !at(b, 12, "IHDR")) return null;
        long w = be32(b, 16), h = be32(b, 20);
        return new int[] {(int) Math.min(w, Integer.MAX_VALUE), (int) Math.min(h, Integer.MAX_VALUE)};
    }

    private static int[] gif(byte[] b) {
        if (!(at(b, 0, "GIF87a") || at(b, 0, "GIF89a"))) return null;
        return new int[] {le16(b, 6), le16(b, 8)};
    }

    private static int[] jpeg(byte[] b) {
        if (u8(b, 0) != 0xff || u8(b, 1) != 0xd8) return null;
        int i = 2;
        while (i + 9 < b.length) {
            if (u8(b, i) != 0xff) return null;
            int marker = u8(b, i + 1);
            if (marker == 0xff) { i++; continue; }
            boolean frame = marker >= 0xc0 && marker <= 0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc;
            if (frame) return new int[] {be16(b, i + 7), be16(b, i + 5)};
            if (marker == 0xd8 || marker == 0x01 || (marker >= 0xd0 && marker <= 0xd7)) { i += 2; continue; }
            int length = be16(b, i + 2);
            if (length < 2) return null;
            i += 2 + length;
        }
        return null;
    }

    private static int[] webp(byte[] b) {
        if (!at(b, 0, "RIFF") || !at(b, 8, "WEBP") || b.length < 30) return null;
        if (at(b, 12, "VP8X")) return new int[] {le24(b, 24) + 1, le24(b, 27) + 1};
        if (at(b, 12, "VP8 ")) return new int[] {le16(b, 26) & 0x3fff, le16(b, 28) & 0x3fff};
        if (at(b, 12, "VP8L") && u8(b, 20) == 0x2f) {
            long bits = u8(b, 21) | u8(b, 22) << 8 | u8(b, 23) << 16 | (long) u8(b, 24) << 24;
            return new int[] {(int) (bits & 0x3fff) + 1, (int) (bits >> 14 & 0x3fff) + 1};
        }
        return null;
    }
}
