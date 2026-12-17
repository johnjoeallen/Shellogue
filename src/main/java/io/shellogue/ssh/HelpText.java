package io.shellogue.ssh;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.shellogue.visual.OutputSanitizer;

/**
 * The text of a manual page or an Info node, made safe to show, and the cross-references in it that can be followed.
 *
 * <p>What a host prints is untrusted text. It is cleaned (terminal escapes, control characters and the backspace
 * overstrikes that man uses for bold and underline are removed), and links are found by fixed patterns and handed to the
 * page as character ranges with a target, never as markup. A target that names a manual page or an Info node is
 * validated again before anything is run for it, so a crafted page cannot make Shellogue run anything but {@code man} or
 * {@code info} with a plain word.
 */
final class HelpText {

    private HelpText() { }

    // ---- what may be asked for ----

    private static final Pattern WORD = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.+-]{0,63}");
    private static final Pattern SECTION = Pattern.compile("[1-9][a-z]{0,3}|[nl]");
    /** Letters, digits, space and a few marks. No quote, backslash, dollar, backtick, semicolon, pipe or other shell syntax. */
    private static final Pattern NODE = Pattern.compile("[\\p{L}\\p{N}(‘“][\\p{L}\\p{N} _.,()+&/‘’“”-]{0,99}");

    static boolean validTopic(String s) { return s != null && WORD.matcher(s).matches(); }
    static boolean validSection(String s) { return s != null && SECTION.matcher(s).matches(); }
    static boolean validManual(String s) { return validTopic(s); }
    static boolean validNode(String s) { return s != null && NODE.matcher(s).matches(); }

    /** A reference to follow: a manual page, an Info node or a web address. Fields that do not apply are null. */
    record To(String kind, String topic, String section, String manual, String node, String url) {
        static To man(String topic, String section) { return new To("man", topic, section, null, null, null); }
        static To info(String manual, String node) { return new To("info", null, null, manual, node, null); }
        static To url(String url) { return new To("url", null, null, null, null, url); }
    }

    /** Characters start..end of the text, to be shown as a link to {@code to}. */
    record Link(int start, int end, To to) { }

    static final int MAX_LINKS = 5000;

    // ---- cleaning ----

    /** man draws bold and underline as "x\bx" and "_\bx": drop each character that is struck over. */
    private static final Pattern OVERSTRIKE = Pattern.compile("[^\\n\\u0008]\\u0008");
    private static final Pattern LOCALE_WARNING = Pattern.compile("(?m)^(man|info|groff): (can't set the locale|warning: can't find)[^\\n]*\\n");
    private static final Pattern BLANKS = Pattern.compile("\\n{4,}");

    static String clean(String raw) {
        if (raw == null) return "";
        String t = OVERSTRIKE.matcher(raw).replaceAll("");
        t = OutputSanitizer.clean(t);
        t = LOCALE_WARNING.matcher(t).replaceAll("");
        t = t.replaceAll("[ \\t]+(?=\\n)", ""); // no trailing spaces
        t = BLANKS.matcher(t).replaceAll("\n\n\n");
        return t.strip();
    }

    /** The first non-blank line, cut to something that fits in a message. */
    static String firstLine(String text) {
        for (String line : text.split("\\R")) {
            String l = line.strip();
            if (!l.isEmpty()) return l.length() > 200 ? l.substring(0, 200) + "…" : l;
        }
        return "";
    }

    // ---- links ----

    private static final Pattern URL = Pattern.compile("https?://[^\\s<>\"'`\\u2018\\u2019\\u201c\\u201d]+");
    private static final Pattern MAN_REF = Pattern.compile("(?<![A-Za-z0-9_.+-])([A-Za-z0-9_][A-Za-z0-9_.+-]{0,63})\\(([1-9][a-z]{0,3}|[nl])\\)");

    private static List<Link> urls(String text) {
        List<Link> out = new ArrayList<>();
        Matcher m = URL.matcher(text);
        while (m.find() && out.size() < MAX_LINKS) {
            int end = m.end();
            // Punctuation that ends the sentence is not part of the address. A closing bracket is, but only one that matches
            // an opening bracket inside the address: in "(see http://x/y(z))." the last bracket belongs to the sentence.
            while (end > m.start() && ".,;:!?)]}".indexOf(text.charAt(end - 1)) >= 0) {
                char c = text.charAt(end - 1);
                if (c == ')' || c == ']' || c == '}') {
                    char open = c == ')' ? '(' : c == ']' ? '[' : '{';
                    String body = text.substring(m.start(), end);
                    if (body.chars().filter(x -> x == open).count() >= body.chars().filter(x -> x == c).count()) break;
                }
                end--;
            }
            String url = text.substring(m.start(), end);
            if (url.length() > "https://".length() + 1 && url.length() <= 2000) out.add(new Link(m.start(), end, To.url(url)));
        }
        return out;
    }

    private static boolean overlaps(List<Link> links, int s, int e) {
        for (Link l : links) if (s < l.end() && e > l.start()) return true;
        return false;
    }

    /** A man page pointing at its Info manual: info '(coreutils) ls invocation' */
    private static final Pattern INFO_REF = Pattern.compile("info\\s+['\u2018\"]?\\(([A-Za-z0-9_][A-Za-z0-9_.+-]{0,63})\\)\\s*([^'\u2019\"\\n]{1,100}?)['\u2019\"]");

    /** Web addresses and references such as ls(1) or sd_bus_error(3), and pointers to Info manuals. */
    static List<Link> manLinks(String text) {
        List<Link> out = new ArrayList<>(urls(text));
        Matcher im = INFO_REF.matcher(text);
        while (im.find() && out.size() < MAX_LINKS) {
            String manual = im.group(1), node = im.group(2).strip();
            if (!node.isEmpty() && validManual(manual) && validNode(node) && !overlaps(out, im.start(), im.end())) {
                out.add(new Link(im.start(), im.end(), To.info(manual, node)));
            }
        }
        Matcher m = MAN_REF.matcher(text);
        List<Link> refs = new ArrayList<>();
        while (m.find() && out.size() + refs.size() < MAX_LINKS) {
            if (!overlaps(out, m.start(), m.end())) refs.add(new Link(m.start(), m.end(), To.man(m.group(1), m.group(2))));
        }
        out.addAll(refs);
        out.sort(Comparator.comparingInt(Link::start));
        return out;
    }

    /** The header line of an Info node: which file and node it is, and where Next, Prev and Up lead. Any may be null. */
    record InfoHeader(String file, String node, String next, String prev, String up) { }

    private static final Pattern HEADER_FIELD = Pattern.compile("\\b(File|Node|Next|Prev|Previous|Up): ([^,\\n]+)");

    static Optional<InfoHeader> infoHeader(String text) {
        int nl = text.indexOf('\n');
        String first = nl < 0 ? text : text.substring(0, nl);
        if (!first.startsWith("File: ")) return Optional.empty();
        String file = null, node = null, next = null, prev = null, up = null;
        Matcher m = HEADER_FIELD.matcher(first);
        while (m.find()) {
            String v = m.group(2).strip();
            switch (m.group(1)) {
                case "File" -> file = v;
                case "Node" -> node = v;
                case "Next" -> next = v;
                case "Prev", "Previous" -> prev = v;
                case "Up" -> up = v;
                default -> { }
            }
        }
        return node == null ? Optional.empty() : Optional.of(new InfoHeader(file, node, next, prev, up));
    }

    /** "coreutils.info" -> "coreutils". */
    static String manualOf(String file) {
        if (file == null) return null;
        String f = file.replaceAll("\\.(gz|bz2|xz|lzma|Z)$", "").replaceAll("\\.info(-\\d+)?$", "");
        return validManual(f) ? f : null;
    }

    /**
     * An Info node name as written in a menu or note: "ls invocation" or "(coreutils)ls invocation". Returns a link
     * target in the current manual unless the name says otherwise, or empty if it is not something Shellogue will ask for.
     */
    static Optional<To> infoTarget(String written, String currentManual) {
        String n = written.replaceAll("\\s+", " ").strip();
        String manual = currentManual;
        Matcher ext = Pattern.compile("\\(([^)]+)\\)(.*)").matcher(n);
        if (ext.matches()) {
            manual = ext.group(1).strip().replaceAll("\\.info$", "");
            n = ext.group(2).strip();
            if (n.isEmpty()) n = "Top";
        }
        if (manual == null || !validManual(manual) || !validNode(n)) return Optional.empty();
        return Optional.of(To.info(manual, n));
    }

    private static final Pattern MENU_PLAIN = Pattern.compile("(?m)^\\* ([^:\\n]+)::");
    private static final Pattern MENU_LABELLED = Pattern.compile("(?m)^\\* ([^:\\n]+): +([^.\\n]+)\\.");
    private static final Pattern NOTE_PLAIN = Pattern.compile("\\*[Nn]ote ([^:\\n]+)::");
    private static final Pattern NOTE_LABELLED = Pattern.compile("\\*[Nn]ote ([^:\\n]+): +([^.,\\n]+)[.,]");

    /** Web addresses, menu entries and notes in an Info node. Names with no manual say "this one". */
    static List<Link> infoLinks(String text, String currentManual) {
        List<Link> out = new ArrayList<>(urls(text));
        //          pattern          link starts at group, ends at group, names the node in group   (group 0 is the whole match)
        collect(out, text, currentManual, MENU_PLAIN,     1, 1, 1);
        collect(out, text, currentManual, MENU_LABELLED,  1, 1, 2);
        collect(out, text, currentManual, NOTE_PLAIN,     0, 0, 1);
        collect(out, text, currentManual, NOTE_LABELLED,  0, 1, 2);
        out.sort(Comparator.comparingInt(Link::start));
        return out;
    }

    private static void collect(List<Link> out, String text, String manual, Pattern p, int startGroup, int endGroup, int nodeGroup) {
        Matcher m = p.matcher(text);
        while (m.find() && out.size() < MAX_LINKS) {
            int from = m.start(startGroup);
            int to = m.end(endGroup);
            Optional<To> target = infoTarget(m.group(nodeGroup), manual);
            if (target.isPresent() && !overlaps(out, from, to)) out.add(new Link(from, to, target.get()));
        }
    }
}
