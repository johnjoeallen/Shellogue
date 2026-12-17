package io.shellogue.visual;

import java.util.regex.Pattern;

/** Remote output is untrusted: remove terminal escape sequences and control characters before it is parsed (the same rules the page applies). */
public final class OutputSanitizer {

    private static final Pattern OSC = Pattern.compile("\u001b\\][^\u0007\u001b]*(?:\u0007|\u001b\\\\)?");
    private static final Pattern CSI = Pattern.compile("\u001b\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern OTHER = Pattern.compile("\u001b[@-Z\\\\-_]");
    private static final Pattern CONTROL = Pattern.compile("[\u0000-\u0008\u000b-\u001f\u007f]");

    private OutputSanitizer() { }

    public static String clean(String text) {
        String t = OSC.matcher(text).replaceAll("");
        t = CSI.matcher(t).replaceAll("");
        t = OTHER.matcher(t).replaceAll("");
        t = t.replace("\r\n", "\n");
        return CONTROL.matcher(t).replaceAll("");
    }
}
