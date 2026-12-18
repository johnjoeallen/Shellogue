package io.shellogue.visual;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

/** Images embedded in markdown: only real, small PNG, JPEG, GIF and WebP pictures are drawn, and nothing is ever fetched. */
class DataImageTests {

    final Visualiser visual = new Visualiser(new RecipeRegistry(""));

    static byte[] image(String format, int w, int h) {
        try {
            BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!ImageIO.write(img, format, out)) throw new IllegalStateException(format);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static String uri(String type, byte[] bytes) { return "data:image/" + type + ";base64," + Base64.getEncoder().encodeToString(bytes); }

    /** A WebP header with the given canvas size (a "VP8X" chunk), enough for the checks that matter. */
    static byte[] webp(int w, int h) {
        byte[] b = new byte[40];
        System.arraycopy("RIFF".getBytes(), 0, b, 0, 4);
        System.arraycopy("WEBP".getBytes(), 0, b, 8, 4);
        System.arraycopy("VP8X".getBytes(), 0, b, 12, 4);
        b[16] = 10;
        int cw = w - 1, ch = h - 1;
        b[24] = (byte) cw; b[25] = (byte) (cw >> 8); b[26] = (byte) (cw >> 16);
        b[27] = (byte) ch; b[28] = (byte) (ch >> 8); b[29] = (byte) (ch >> 16);
        return b;
    }

    @Test
    void realPngJpegGifAndWebpImagesAreAccepted() {
        for (String f : new String[] {"png", "jpeg", "gif"}) {
            String u = uri(f, image(f, 40, 30));
            assertThat(DataImage.accept(u)).as(f).isEqualTo(u);
        }
        String w = uri("webp", webp(64, 48));
        assertThat(DataImage.accept(w)).isEqualTo(w);
    }

    @Test
    void theDeclaredTypeMustBeWhatTheBytesAre() {
        assertThat(DataImage.accept(uri("png", image("gif", 20, 20)))).isNull();
        assertThat(DataImage.accept(uri("jpeg", image("png", 20, 20)))).isNull();
        assertThat(DataImage.accept(uri("gif", "just some text, not a picture at all".getBytes()))).isNull();
    }

    @Test
    void svgAndAnyOtherFormatOrEncodingIsRefused() {
        byte[] svg = "<svg xmlns='http://www.w3.org/2000/svg' onload='alert(1)'></svg>".getBytes();
        assertThat(DataImage.accept(uri("svg+xml", svg))).isNull();
        assertThat(DataImage.accept("data:text/html;base64,PHNjcmlwdD5hbGVydCgxKTwvc2NyaXB0Pg==")).isNull();
        assertThat(DataImage.accept("data:image/png,%89PNG")).isNull(); // not base64
        assertThat(DataImage.accept("data:image/png;base64,@@@@")).isNull();
        assertThat(DataImage.accept("https://example.org/a.png")).isNull();
        assertThat(DataImage.accept("javascript:alert(1)")).isNull();
        assertThat(DataImage.accept(null)).isNull();
    }

    @Test
    void hugeDimensionsAndHugeFilesAreRefused() {
        assertThat(DataImage.accept(uri("png", image("png", 4096, 100)))).isNotNull();
        assertThat(DataImage.accept(uri("png", image("png", 5000, 10)))).isNull();
        assertThat(DataImage.accept(uri("webp", webp(30000, 30000)))).isNull();
        assertThat(DataImage.accept(uri("gif", image("gif", 4096, 4096)))).isNull(); // under the side limit, over the pixel limit
        byte[] big = new byte[DataImage.MAX_BYTES + 1];
        System.arraycopy(image("png", 8, 8), 0, big, 0, 40);
        assertThat(DataImage.accept(uri("png", big))).isNull();
    }

    @Test
    void anEmbeddedImageIsDrawnAndAnythingElseIsOnlyNamed() {
        String good = uri("png", image("png", 20, 10));
        JsonNode doc = visual.visualise("cat README.md", "![a chart](" + good + ") ![evil](data:image/svg+xml;base64,PHN2Zz48L3N2Zz4=) ![far](https://example.org/x.png)");
        JsonNode inline = doc.get("blocks").get(0).get("c");
        assertThat(inline.get(0).get("data").asString()).isEqualTo(good);
        assertThat(inline.get(0).has("url")).isFalse();
        JsonNode evil = null;
        for (JsonNode n : inline) if (n.has("alt") && n.get("alt").asString().equals("evil")) evil = n;
        assertThat(evil).isNotNull();
        assertThat(evil.has("data")).isFalse();
        assertThat(evil.has("url")).isFalse();
        JsonNode far = null;
        for (JsonNode n : inline) if (n.has("alt") && n.get("alt").asString().equals("far")) far = n;
        assertThat(far.has("data")).isFalse();
        assertThat(far.get("url").asString()).isEqualTo("https://example.org/x.png");
    }
}
