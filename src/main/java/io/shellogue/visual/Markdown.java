package io.shellogue.visual;

import java.net.URI;
import java.util.List;
import java.util.Locale;

import org.commonmark.ext.gfm.strikethrough.Strikethrough;
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension;
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.ext.gfm.tables.TableHead;
import org.commonmark.ext.gfm.tables.TableRow;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.ext.task.list.items.TaskListItemMarker;
import org.commonmark.ext.task.list.items.TaskListItemsExtension;
import org.commonmark.node.BlockQuote;
import org.commonmark.node.BulletList;
import org.commonmark.node.Code;
import org.commonmark.node.Emphasis;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.HardLineBreak;
import org.commonmark.node.Heading;
import org.commonmark.node.HtmlBlock;
import org.commonmark.node.HtmlInline;
import org.commonmark.node.Image;
import org.commonmark.node.IndentedCodeBlock;
import org.commonmark.node.Link;
import org.commonmark.node.ListItem;
import org.commonmark.node.Node;
import org.commonmark.node.OrderedList;
import org.commonmark.node.Paragraph;
import org.commonmark.node.SoftLineBreak;
import org.commonmark.node.StrongEmphasis;
import org.commonmark.node.Text;
import org.commonmark.node.ThematicBreak;
import org.commonmark.parser.Parser;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Markdown from a file on a host, turned into plain data the page draws with fixed components. The text is untrusted, so
 * the result is a small tree of headings, paragraphs, lists, code, tables and inline text, never HTML:
 * <ul>
 *   <li>raw HTML is kept only as literal text, and HTML comments are dropped;</li>
 *   <li>a link keeps its address only if it is {@code http} or {@code https}; any other (a {@code javascript:} address, a
 *       relative path) becomes plain text. An image is never fetched: one embedded as a verified {@code data:} PNG, JPEG, GIF
 *       or WebP (see {@link DataImage}) is drawn, any other is only named and linked;</li>
 *   <li>size, depth and node count are limited, and exceeding a limit means no result, so the raw text is shown.</li>
 * </ul>
 * The parsing itself is commonmark-java (CommonMark with GitHub tables, strikethrough and task lists).
 */
final class Markdown {

    /** Larger documents are left as text: the page would be slow to draw them and nobody reads them in a panel. */
    static final int MAX_CHARS = 256 * 1024;
    static final int MAX_NODES = 30_000;
    static final int MAX_DEPTH = 20;
    static final int MAX_URL = 2000;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Parser PARSER = Parser.builder()
            .extensions(List.of(TablesExtension.create(), StrikethroughExtension.create(), TaskListItemsExtension.create()))
            .build();

    private final Guard guard;
    private int nodes;

    private Markdown(Guard guard) { this.guard = guard; }

    /** The blocks of the document, or a {@link RecipeFailure} if it is too large to show. */
    static ArrayNode convert(String text, Guard guard) {
        if (text.length() > MAX_CHARS) throw new RecipeFailure("the document is larger than " + MAX_CHARS / 1024 + " KiB");
        Markdown m = new Markdown(guard);
        return m.blocks(PARSER.parse(text), 0);
    }

    // ---------------------------------------------------------------- blocks

    private void count() {
        guard.check();
        if (++nodes > MAX_NODES) throw new RecipeFailure("the document is too large");
    }

    private ArrayNode blocks(Node parent, int depth) {
        if (depth > MAX_DEPTH) throw new RecipeFailure("the document is nested too deeply");
        ArrayNode out = MAPPER.createArrayNode();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNext()) block(n, depth, out);
        return out;
    }

    private void block(Node n, int depth, ArrayNode out) {
        count();
        switch (n) {
            case Heading h -> {
                ObjectNode o = out.addObject();
                o.put("t", "h");
                o.put("level", Math.max(1, Math.min(6, h.getLevel())));
                o.set("c", inlines(h, depth + 1));
            }
            case Paragraph p -> {
                ObjectNode o = out.addObject();
                o.put("t", "p");
                o.set("c", inlines(p, depth + 1));
            }
            case FencedCodeBlock c -> code(out, c.getLiteral(), c.getInfo());
            case IndentedCodeBlock c -> code(out, c.getLiteral(), null);
            case BlockQuote q -> {
                ObjectNode o = out.addObject();
                o.put("t", "quote");
                o.set("c", blocks(q, depth + 1));
            }
            case BulletList l -> list(out, l, false, 0, depth);
            case OrderedList l -> list(out, l, true, l.getMarkerStartNumber() == null ? 1 : l.getMarkerStartNumber(), depth);
            case ThematicBreak t -> out.addObject().put("t", "hr");
            case HtmlBlock html -> {
                String literal = html.getLiteral() == null ? "" : html.getLiteral().strip();
                if (literal.isEmpty() || (literal.startsWith("<!--") && literal.endsWith("-->"))) return; // comments are not shown
                ObjectNode o = out.addObject();
                o.put("t", "html"); // shown as literal text, never as markup
                o.put("text", literal);
            }
            case TableBlock t -> table(out, t, depth);
            default -> { /* link reference definitions and anything else with no content of its own */ }
        }
    }

    private static void code(ArrayNode out, String literal, String info) {
        ObjectNode o = out.addObject();
        o.put("t", "code");
        String lang = info == null ? "" : info.strip().split("\\s+", 2)[0];
        if (!lang.isEmpty() && lang.length() <= 30 && lang.matches("[A-Za-z0-9_+#.-]+")) o.put("lang", lang);
        String text = literal == null ? "" : literal;
        o.put("text", text.endsWith("\n") ? text.substring(0, text.length() - 1) : text);
    }

    private void list(ArrayNode out, Node list, boolean ordered, int start, int depth) {
        if (depth > MAX_DEPTH) throw new RecipeFailure("the document is nested too deeply");
        ObjectNode o = out.addObject();
        o.put("t", ordered ? "ol" : "ul");
        if (ordered) o.put("start", start);
        ArrayNode items = o.putArray("items");
        for (Node item = list.getFirstChild(); item != null; item = item.getNext()) {
            if (!(item instanceof ListItem li)) continue;
            count();
            ObjectNode io = items.addObject();
            Boolean task = taskState(li);
            if (task != null) io.put("task", task);
            io.set("c", blocks(li, depth + 1));
        }
    }

    /** True or false for a "- [x]" / "- [ ]" item, null for an ordinary one. The marker itself is removed from the text. */
    private static Boolean taskState(ListItem li) {
        Node first = li.getFirstChild();
        // Depending on the version the marker is the item's first child or the first thing in its first paragraph.
        TaskListItemMarker marker = first instanceof TaskListItemMarker m ? m
                : first instanceof Paragraph p && p.getFirstChild() instanceof TaskListItemMarker m2 ? m2 : null;
        if (marker == null) return null;
        boolean done = marker.isChecked();
        marker.unlink();
        if (li.getFirstChild() instanceof Paragraph p && p.getFirstChild() instanceof Text t && t.getLiteral() != null) {
            t.setLiteral(t.getLiteral().stripLeading());
        }
        return done;
    }

    private void table(ArrayNode out, TableBlock t, int depth) {
        ObjectNode o = out.addObject();
        o.put("t", "table");
        ArrayNode head = o.putArray("head");
        ArrayNode align = o.putArray("align");
        ArrayNode rows = o.putArray("rows");
        for (Node part = t.getFirstChild(); part != null; part = part.getNext()) {
            for (Node row = part.getFirstChild(); row instanceof TableRow; row = row.getNext()) {
                count();
                ArrayNode cells = part instanceof TableHead ? head : rows.addArray();
                for (Node cell = row.getFirstChild(); cell instanceof TableCell c; cell = cell.getNext()) {
                    count();
                    cells.add(inlines(c, depth + 1));
                    if (part instanceof TableHead) align.add(c.getAlignment() == null ? "" : c.getAlignment().name().toLowerCase(Locale.ROOT));
                }
            }
        }
    }

    // ---------------------------------------------------------------- inline

    private ArrayNode inlines(Node parent, int depth) {
        if (depth > MAX_DEPTH + 12) throw new RecipeFailure("the document is nested too deeply");
        ArrayNode out = MAPPER.createArrayNode();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNext()) inline(n, depth, out);
        return out;
    }

    private void inline(Node n, int depth, ArrayNode out) {
        count();
        switch (n) {
            case Text t -> text(out, t.getLiteral());
            case SoftLineBreak s -> text(out, " ");
            case HardLineBreak b -> out.addObject().put("t", "br");
            case Code c -> out.addObject().put("t", "code").put("s", c.getLiteral());
            case Emphasis e -> wrap(out, "em", e, depth);
            case StrongEmphasis e -> wrap(out, "strong", e, depth);
            case Strikethrough s -> wrap(out, "del", s, depth);
            case Link l -> {
                String url = topicLink(l.getDestination()); // help:topic opens a page of Shellogue's own help
                if (url == null) url = safeUrl(l.getDestination());
                if (url == null) { // not something we will open: keep the words
                    for (Node c = l.getFirstChild(); c != null; c = c.getNext()) inline(c, depth + 1, out);
                } else {
                    ObjectNode o = out.addObject();
                    o.put("t", "link");
                    o.put("url", url);
                    o.set("c", inlines(l, depth + 1));
                }
            }
            case Image i -> {
                ObjectNode o = out.addObject();
                o.put("t", "img"); // only an embedded, verified image is drawn; any other is named, and linked if the address is safe
                o.put("alt", plain(i));
                String data = DataImage.accept(i.getDestination());
                if (data != null) {
                    o.put("data", data);
                } else {
                    String url = safeUrl(i.getDestination());
                    if (url != null) o.put("url", url);
                }
            }
            case HtmlInline h -> {
                String literal = h.getLiteral() == null ? "" : h.getLiteral();
                if (!(literal.startsWith("<!--") && literal.endsWith("-->"))) text(out, literal);
            }
            case TaskListItemMarker m -> { /* handled with the list item */ }
            default -> { for (Node c = n.getFirstChild(); c != null; c = c.getNext()) inline(c, depth + 1, out); }
        }
    }

    private void wrap(ArrayNode out, String type, Node n, int depth) {
        ObjectNode o = out.addObject();
        o.put("t", type);
        o.set("c", inlines(n, depth + 1));
    }

    /** Adjacent text is joined so a paragraph is a few nodes, not one per word. */
    private static void text(ArrayNode out, String s) {
        if (s == null || s.isEmpty()) return;
        if (out.size() > 0 && out.get(out.size() - 1) instanceof ObjectNode last && "text".equals(last.get("t").asString())) {
            last.put("s", last.get("s").asString() + s);
        } else {
            out.addObject().put("t", "text").put("s", s);
        }
    }

    /** The words inside a node, with no formatting: what an image's alt text is. */
    private static String plain(Node n) {
        StringBuilder sb = new StringBuilder();
        for (Node c = n.getFirstChild(); c != null; c = c.getNext()) {
            if (c instanceof Text t) sb.append(t.getLiteral());
            else if (c instanceof Code code) sb.append(code.getLiteral());
            else if (c instanceof SoftLineBreak || c instanceof HardLineBreak) sb.append(' ');
            else sb.append(plain(c));
            if (sb.length() > 300) break;
        }
        return sb.length() > 300 ? sb.substring(0, 300) : sb.toString();
    }

    private static final java.util.regex.Pattern HELP_TOPIC = java.util.regex.Pattern.compile("^help:[a-z0-9][a-z0-9-]{0,39}$");

    /** {@code help:topic}: a link to one of Shellogue's own help pages. It names a topic and nothing else, so any document may use it. */
    static String topicLink(String url) {
        if (url == null) return null;
        String u = url.strip();
        return HELP_TOPIC.matcher(u).matches() ? u : null;
    }

    /** The address if it is an absolute http or https one, otherwise null. */
    static String safeUrl(String url) {
        if (url == null) return null;
        String u = url.strip();
        if (u.isEmpty() || u.length() > MAX_URL) return null;
        for (int i = 0; i < u.length(); i++) {
            char c = u.charAt(i);
            if (c <= ' ' || c == 0x7f || c == '\\' || c == '<' || c == '>' || c == '"') return null;
        }
        try {
            URI uri = new URI(u);
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) return null;
            if (uri.getHost() == null || uri.getHost().isEmpty()) return null;
            return u;
        } catch (java.net.URISyntaxException e) {
            return null;
        }
    }
}
