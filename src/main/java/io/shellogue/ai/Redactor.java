package io.shellogue.ai;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Takes the obvious secrets out of text before it is sent to an AI provider. It is a safety net, not a guarantee: it
 * catches the shapes secrets usually have (private key blocks, password and token assignments, well-known key formats,
 * credentials inside URLs, authorization headers), and cannot know that an ordinary-looking line is sensitive.
 */
public final class Redactor {

    static final String MARK = "[redacted]";

    private record Rule(Pattern pattern, String replacement) { }

    private static final List<Rule> RULES = List.of(
            // A whole PEM block: private keys, certificates' keys, PGP.
            new Rule(Pattern.compile("-----BEGIN [A-Z0-9 ]*PRIVATE KEY( BLOCK)?-----.*?-----END [A-Z0-9 ]*PRIVATE KEY( BLOCK)?-----", Pattern.DOTALL), MARK),
            // An unterminated block (the output was cut off): everything from the header on.
            new Rule(Pattern.compile("-----BEGIN [A-Z0-9 ]*PRIVATE KEY( BLOCK)?-----.*", Pattern.DOTALL), MARK),
            // Authorization headers and bearer tokens.
            new Rule(Pattern.compile("(?i)(authorization\\s*[:=]\\s*)(basic|bearer|token)?\\s*[A-Za-z0-9._~+/=-]{8,}"), "$1" + MARK),
            new Rule(Pattern.compile("(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]{12,}"), "Bearer " + MARK),
            // user:password@ inside a URL.
            new Rule(Pattern.compile("(?i)\\b([a-z][a-z0-9+.-]*://)([^/\\s:@]+):([^/\\s@]+)@"), "$1$2:" + MARK + "@"),
            // name=value or name: value, where the name says the value is a secret.
            new Rule(Pattern.compile("(?i)\\b([A-Za-z0-9_.-]*(?:pass(?:word|wd|phrase)?|pwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key|credential)[A-Za-z0-9_.-]*)(\\s*[=:]\\s*)(\"[^\"\\n]*\"|'[^'\\n]*'|[^\\s\"']+)"), "$1$2" + MARK),
            // Well-known key formats.
            new Rule(Pattern.compile("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"), MARK),
            new Rule(Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{30,}\\b"), MARK),
            new Rule(Pattern.compile("\\bglpat-[A-Za-z0-9_-]{16,}\\b"), MARK),
            new Rule(Pattern.compile("\\bxox[abprs]-[A-Za-z0-9-]{10,}\\b"), MARK),
            new Rule(Pattern.compile("\\bsk-[A-Za-z0-9_-]{20,}\\b"), MARK),
            new Rule(Pattern.compile("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\b"), MARK),
            // A password hash from /etc/shadow, and SSH's own key lines (the private half is a PEM block, handled above).
            new Rule(Pattern.compile("(?m)^([A-Za-z0-9._-]+):\\$[0-9a-z]+\\$[^:\\n]+:"), "$1:" + MARK + ":"));

    private Redactor() { }

    public static String clean(String text) {
        if (text == null || text.isEmpty()) return "";
        String out = text;
        for (Rule r : RULES) out = r.pattern().matcher(out).replaceAll(r.replacement());
        return out;
    }
}
