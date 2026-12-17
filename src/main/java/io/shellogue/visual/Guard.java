package io.shellogue.visual;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps a recipe run bounded. Output is untrusted, so every regular expression is applied through a character
 * sequence that checks the clock, and the run stops when its time is up. Row and size limits are enforced by the steps.
 */
final class Guard {

    private final long deadline;
    private int ticks;

    Guard(long millis) { this.deadline = System.nanoTime() + millis * 1_000_000L; }

    void check() {
        if (System.nanoTime() > deadline) throw new RecipeFailure("took too long");
    }

    boolean find(Pattern p, String text) { return p.matcher(limit(text)).find(); }

    Matcher matcher(Pattern p, String text) { return p.matcher(limit(text)); }

    private CharSequence limit(CharSequence s) {
        return new CharSequence() {
            @Override public int length() { return s.length(); }
            @Override public char charAt(int i) {
                if ((++ticks & 0x3FF) == 0) check();
                return s.charAt(i);
            }
            @Override public CharSequence subSequence(int a, int b) { return limit(s.subSequence(a, b)); }
            @Override public String toString() { return s.toString(); }
        };
    }
}
