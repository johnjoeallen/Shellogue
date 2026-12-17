package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ScrollbackTests {

    private static byte[] b(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    private static String text(Scrollback s) { return new String(s.snapshot(), StandardCharsets.UTF_8); }

    @Test
    void keepsEverythingWhileItFitsAndInOrder() {
        Scrollback s = new Scrollback(64);
        s.append(b("one\n"));
        s.append(b("two\n"));
        assertThat(text(s)).isEqualTo("one\ntwo\n");
        assertThat(s.size()).isEqualTo(8);
        assertThat(new Scrollback(64).snapshot()).isEmpty();
    }

    @Test
    void dropsTheOldestWhenFullAndStartsAtALineBoundary() {
        Scrollback s = new Scrollback(32);
        for (int i = 0; i < 10; i++) s.append(b("line-" + i + "\n")); // 7 bytes each, 70 in all
        String t = text(s);
        assertThat(t).as("the newest lines, whole").endsWith("line-9\n").contains("line-8\n");
        assertThat(t).as("never a half line at the start").matches("(?s)line-\\d\n.*");
        assertThat(s.size()).isLessThanOrEqualTo(32);
    }

    @Test
    void aChunkBiggerThanTheBufferKeepsItsTail() {
        Scrollback s = new Scrollback(20);
        s.append(b("old\n"));
        s.append(b("0123456789\nabcdefghij\nXYZ\n")); // 26 bytes
        assertThat(text(s)).isEqualTo("abcdefghij\nXYZ\n");
    }

    @Test
    void wrapsAroundWithoutScramblingTheOrder() {
        Scrollback s = new Scrollback(24);
        s.append(b("aaaa\nbbbb\ncccc\n")); // 15
        s.append(b("dddd\neeee\n")); // wraps: 25 > 24
        s.append(b("ffff\n"));
        String t = text(s);
        assertThat(t).endsWith("eeee\nffff\n");
        assertThat(t.indexOf("dddd")).isLessThan(t.indexOf("eeee"));
        assertThat(t).doesNotContain("aaaa");
    }

    @Test
    void neverStartsInTheMiddleOfAMultiByteCharacter() {
        Scrollback s = new Scrollback(16);
        s.append(b("ééééééééé")); // 18 bytes, no newline: the front is dropped part way through a character
        String t = text(s);
        assertThat(t).isNotEmpty().doesNotContain("�").matches("é+");
    }

    @Test
    void aTinyBufferIsRefused() {
        assertThatThrownBy(() -> new Scrollback(4)).isInstanceOf(IllegalArgumentException.class);
    }
}
