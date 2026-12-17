package io.shellogue.ssh;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * Reads a manual page (man) or an Info node (info) from a host and turns it into something the page can show: clean text
 * and the cross-references in it. What is run is fixed here: {@code man} or {@code info} with plain words that have been
 * checked, and nothing the user typed is ever handed to a shell.
 */
@Component
public class HelpService {

    static final int MAX_BYTES = 2 * 1024 * 1024;
    static final Duration TIMEOUT = Duration.ofSeconds(15);
    static final int MIN_COLS = 40;
    static final int MAX_COLS = 160;

    /** A request. {@code kind} is "man" or "info". For man: topic and an optional section. For info: a topic, or a manual and a node. */
    public record Request(String kind, String topic, String section, String manual, String node, Integer cols) { }

    /** Thrown for a request that is not a plain name. Shown to the user. */
    public static final class Invalid extends RuntimeException {
        Invalid(String message) { super(message); }
    }

    /** What the audit log records for a request: the command, in words. */
    public String describe(Request r) {
        return r.kind().equals("man")
                ? "man " + (r.section() == null || r.section().isEmpty() ? "" : r.section() + " ") + r.topic()
                : "info " + (r.manual() != null && !r.manual().isEmpty() ? r.manual() + (r.node() == null ? "" : " '" + r.node() + "'") : r.topic());
    }

    /** Checks the request and builds the command line. Throws {@link Invalid} if anything is not a plain name. */
    String command(Request r) {
        int cols = r.cols() == null ? 80 : Math.max(MIN_COLS, Math.min(MAX_COLS, r.cols()));
        switch (r.kind() == null ? "" : r.kind()) {
            case "man" -> {
                if (!HelpText.validTopic(r.topic())) throw new Invalid("A manual page name is letters, digits and . _ + - only, for example: /man ls");
                boolean section = r.section() != null && !r.section().isEmpty();
                if (section && !HelpText.validSection(r.section())) throw new Invalid("A section is a number such as 1, 5 or 8, for example: /man 5 passwd");
                // env, not VAR=value: it means the same in every login shell. MANOPT turns off hyphenation and justification (man-db; other
                // implementations ignore it) so a web address is not broken across lines. The only quotes are in this fixed text.
                return "env MANWIDTH=" + cols + " MANOPT='--nh --nj' PAGER=cat MANPAGER=cat man " + (section ? r.section() + " " : "") + r.topic();
            }
            case "info" -> {
                boolean node = r.node() != null && !r.node().isEmpty();
                if (node) {
                    if (!HelpText.validManual(r.manual())) throw new Invalid("An Info manual name is letters, digits and . _ + - only, for example: /info coreutils");
                    if (!HelpText.validNode(r.node())) throw new Invalid("That is not a plain Info node name.");
                    return "info --output=- --file=" + r.manual() + " --node='" + r.node() + "'";
                }
                String name = r.manual() != null && !r.manual().isEmpty() ? r.manual() : r.topic();
                if (!HelpText.validTopic(name)) throw new Invalid("An Info topic is letters, digits and . _ + - only, for example: /info ls");
                return "info --output=- " + name;
            }
            default -> throw new Invalid("Unknown kind of help.");
        }
    }

    /** Runs the request on the session and returns what the page needs. */
    public Map<String, Object> fetch(ShellSession session, Request r) {
        String command = command(r);
        ShellSession.ExecResult res = session.exec(command, TIMEOUT, MAX_BYTES);
        String text = HelpText.clean(res.output());
        boolean man = r.kind().equals("man");
        String tool = man ? "man" : "info";

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", r.kind());
        out.put("host", session.host().name());
        if (res.timedOut()) return failed(out, tool + " did not answer in " + TIMEOUT.toSeconds() + " seconds.");
        if (res.exit() != 0 || text.isEmpty()) {
            String first = HelpText.firstLine(text);
            String why;
            if (res.exit() == 127 || first.contains("not found") || first.contains("No such file or directory") && !first.contains("manual")) {
                why = tool + " is not installed on " + session.host().name() + ".";
            } else if (!first.isEmpty()) {
                why = first;
            } else {
                why = "Nothing was found" + (res.exit() != 0 ? " (" + tool + " exited with status " + res.exit() + ")." : ".");
            }
            return failed(out, why);
        }

        List<HelpText.Link> links;
        String title;
        Map<String, Object> nav = new LinkedHashMap<>();
        if (man) {
            // The page's own name in its header and footer (LS(1) ... LS(1)) would link to itself: leave those as text.
            links = HelpText.manLinks(text).stream()
                    .filter(l -> !linksToItself(l.to(), r))
                    .toList();
            title = manTitle(text, r);
            out.put("topic", r.topic());
        } else {
            var header = HelpText.infoHeader(text);
            String manual = header.map(h -> HelpText.manualOf(h.file())).orElse(r.manual() != null ? r.manual() : null);
            links = HelpText.infoLinks(text, manual);
            title = header.map(h -> h.node() + (manual == null ? "" : " (" + manual + ")")).orElse(r.topic() != null ? r.topic() : r.manual());
            out.put("manual", manual);
            out.put("node", header.map(HelpText.InfoHeader::node).orElse(null));
            header.ifPresent(h -> {
                put(nav, "next", HelpText.infoTarget(h.next() == null ? "" : h.next(), manual).orElse(null));
                put(nav, "prev", HelpText.infoTarget(h.prev() == null ? "" : h.prev(), manual).orElse(null));
                put(nav, "up", HelpText.infoTarget(h.up() == null ? "" : h.up(), manual).orElse(null));
            });
        }
        out.put("found", true);
        out.put("title", title);
        out.put("text", text);
        out.put("links", links.stream().map(HelpService::json).toList());
        out.put("nav", nav);
        out.put("truncated", res.truncated());
        return out;
    }

    private static Map<String, Object> failed(Map<String, Object> out, String why) {
        out.put("found", false);
        out.put("note", why);
        out.put("text", "");
        out.put("links", List.of());
        out.put("nav", Map.of());
        out.put("truncated", false);
        return out;
    }

    private static void put(Map<String, Object> nav, String key, HelpText.To to) {
        if (to != null) nav.put(key, toJson(to));
    }

    private static boolean linksToItself(HelpText.To to, Request r) {
        if (!to.kind().equals("man") || to.topic() == null || !to.topic().equalsIgnoreCase(r.topic())) return false;
        boolean anySection = r.section() == null || r.section().isEmpty();
        return anySection || r.section().equals(to.section());
    }

    /** "ls(1)" from the page's own first line (LS(1)  User Commands  LS(1)), or the request. */
    private static String manTitle(String text, Request r) {
        var m = java.util.regex.Pattern.compile("^([A-Za-z0-9_.+-]+)\\(([0-9][a-z]*)\\)").matcher(HelpText.firstLine(text));
        if (m.find()) return m.group(1).toLowerCase(java.util.Locale.ROOT).equals(r.topic().toLowerCase(java.util.Locale.ROOT)) ? r.topic() + "(" + m.group(2) + ")" : m.group(1).toLowerCase(java.util.Locale.ROOT) + "(" + m.group(2) + ")";
        return r.topic() + (r.section() == null || r.section().isEmpty() ? "" : "(" + r.section() + ")");
    }

    private static Map<String, Object> json(HelpText.Link l) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("s", l.start());
        m.put("e", l.end());
        m.put("to", toJson(l.to()));
        return m;
    }

    private static Map<String, Object> toJson(HelpText.To to) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", to.kind());
        if (to.topic() != null) m.put("topic", to.topic());
        if (to.section() != null) m.put("section", to.section());
        if (to.manual() != null) m.put("manual", to.manual());
        if (to.node() != null) m.put("node", to.node());
        if (to.url() != null) m.put("url", to.url());
        return m;
    }
}
