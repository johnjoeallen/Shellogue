package io.shellogue.visual;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The steps a recipe can use. Each is a small, total function from data to data: there are no loops, no variables
 * other than the ones a recipe declares, and nothing is evaluated as code, so a recipe always ends and output
 * cannot make it do anything but fail. Unknown steps and options are rejected when the recipe is loaded.
 */
final class Steps {

    static final int MAX_ROWS = 5000;
    /** What a recipe may raise a table's row limit to: a megabyte of output cannot hold many more lines than this. */
    static final int HARD_MAX_ROWS = 100_000;
    static final int MAX_NODES = 5000;
    static final int MAX_DEPTH = 16;
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private Steps() { }

    /** What a step can see while it runs. */
    record Run(Map<String, Object> vars, Guard guard) { }

    interface Step { Data apply(Data in, Run run); }

    // ---------------------------------------------------------------- parsing

    static final Set<String> OPERATIONS = Set.of("json", "path", "table", "rows", "filter", "unpivot", "convert", "tree", "pathtree", "document", "csv", "outline");

    /** Reads one step. {@code vars} are the variable names the recipe declares. */
    static Step parse(JsonNode def, Set<String> vars) {
        if (!def.isObject()) throw new IllegalArgumentException("a step must be an object");
        String op = null;
        JsonNode when = null;
        for (var e : def.properties()) {
            if (e.getKey().equals("when")) { when = e.getValue(); continue; }
            if (!OPERATIONS.contains(e.getKey())) throw new IllegalArgumentException("unknown step \"" + e.getKey() + "\" (known: " + new java.util.TreeSet<>(OPERATIONS) + ")");
            if (op != null) throw new IllegalArgumentException("a step does one thing; found \"" + op + "\" and \"" + e.getKey() + "\"");
            op = e.getKey();
        }
        if (op == null) throw new IllegalArgumentException("a step needs one of " + new java.util.TreeSet<>(OPERATIONS));
        JsonNode body = def.get(op);
        Step step = switch (op) {
            case "json" -> new JsonStep();
            case "path" -> new PathStep(body != null && body.isString() ? body.asString() : fail("path: give the dotted path as text, for example {\"path\": \"blockdevices\"}"));
            case "table" -> TableStep.parse(body);
            case "rows" -> RowsStep.parse(body);
            case "filter" -> FilterStep.parse(body);
            case "unpivot" -> UnpivotStep.parse(body);
            case "convert" -> ConvertStep.parse(body, vars);
            case "tree" -> TreeStep.parse(body);
            case "pathtree" -> PathTreeStep.parse(body);
            case "document" -> DocumentStep.parse(body);
            case "csv" -> CsvStep.parse(body);
            case "outline" -> new OutlineStep();
            default -> throw new IllegalStateException(op);
        };
        if (when == null) return step;
        if (!when.isObject() || !when.has("var") || !when.has("is")) throw new IllegalArgumentException("\"when\" needs {\"var\": name, \"is\": value}");
        String name = when.get("var").asString();
        if (!vars.contains(name)) throw new IllegalArgumentException("\"when\" uses the undeclared variable \"" + name + "\"");
        Object is = scalar(when.get("is"));
        return (in, run) -> Objects2.equal(run.vars().get(name), is) ? step.apply(in, run) : in;
    }

    // ---------------------------------------------------------------- the steps

    /** Text to parsed JSON. */
    private record JsonStep() implements Step {
        @Override public Data apply(Data in, Run run) {
            String text = need(in, Data.Text.class, "json").value();
            try {
                return new Data.Json(MAPPER.readTree(text));
            } catch (RuntimeException e) {
                throw new RecipeFailure("the output is not JSON");
            }
        }
    }

    /** Picks a value out of JSON by a dotted path, such as {@code blockdevices} or {@code a.b}. */
    private record PathStep(String path) implements Step {
        @Override public Data apply(Data in, Run run) {
            JsonNode n = need(in, Data.Json.class, "path").node();
            for (String key : path.split("\\.")) {
                n = n == null ? null : n.get(key);
                if (n == null || n.isNull()) throw new RecipeFailure("no \"" + path + "\" in the output");
            }
            return new Data.Json(n);
        }
    }

    /**
     * Whitespace-separated text to a table. The first line is the header unless {@code header} is false. {@code columns}
     * names the columns (the header's own words are used when absent); {@code expectHeader} is a regular expression the
     * header line must match; {@code leadingLabel} puts each row's first field in a column of that name (for output such
     * as {@code free}, whose rows start with a label the header lacks); {@code ragged} lets rows have fewer fields.
     * Extra fields join the last column, so a mount point with a space in it stays whole.
     */
    private record TableStep(Pattern expectHeader, List<String> columns, boolean header, String leadingLabel, boolean ragged, boolean tabs, int maxRows) implements Step {
        static TableStep parse(JsonNode b) {
            known(b, "expectHeader", "columns", "header", "leadingLabel", "ragged", "delimiter", "maxRows");
            boolean header = !b.has("header") || b.get("header").asBoolean(true);
            List<String> columns = b.has("columns") ? strings(b.get("columns"), "columns") : null;
            if (!header && columns == null) throw new IllegalArgumentException("table: without a header line, \"columns\" must name the columns");
            return new TableStep(b.has("expectHeader") ? pattern(b.get("expectHeader").asString()) : null, columns, header,
                    text(b, "leadingLabel", null, false), b.has("ragged") && b.get("ragged").asBoolean(), tabs(b), maxRows(b));
        }

        private static int maxRows(JsonNode b) {
            int n = b.has("maxRows") ? b.get("maxRows").asInt(0) : MAX_ROWS;
            if (n < 1 || n > HARD_MAX_ROWS) throw new IllegalArgumentException("table: \"maxRows\" is a number from 1 to " + HARD_MAX_ROWS);
            return n;
        }

        private static boolean tabs(JsonNode b) {
            String d = text(b, "delimiter", null, false);
            if (d != null && !d.equals("\t") && !d.equals("whitespace")) throw new IllegalArgumentException("table: \"delimiter\" is \"whitespace\" (the default) or a tab, \"\\t\"");
            return "\t".equals(d);
        }

        @Override public Data apply(Data in, Run run) {
            String text = need(in, Data.Text.class, "table").value();
            List<String> lines = new ArrayList<>();
            for (String l : text.split("\n")) if (!l.isBlank()) lines.add(l);
            if (lines.isEmpty()) throw new RecipeFailure("no output");
            List<String> names = columns;
            int first = 0;
            if (header) {
                String head = lines.get(0);
                if (expectHeader != null && !run.guard().find(expectHeader, head)) throw new RecipeFailure("the header line is not the expected one");
                if (names == null) names = Arrays.asList(head.trim().split("\\s+"));
                first = 1;
            }
            List<Data.Col> cols = new ArrayList<>();
            if (leadingLabel != null) cols.add(new Data.Col(leadingLabel, "string", null));
            for (String n : names) cols.add(new Data.Col(n, null, null));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (int i = first; i < lines.size(); i++) {
                run.guard().check();
                // With tabs, the fields keep their own spaces, so a path with two spaces in a row comes through as it was.
                String[] f = tabs ? lines.get(i).split("\t", names.size() + (leadingLabel != null ? 1 : 0)) : lines.get(i).trim().split("\\s+");
                int at = 0;
                Map<String, Object> row = new LinkedHashMap<>();
                if (leadingLabel != null) row.put(leadingLabel, f[at++]);
                int have = f.length - at;
                if (have < names.size() && !ragged) throw new RecipeFailure("a row has " + have + " fields, expected " + names.size());
                for (int c = 0; c < names.size() && c < have; c++) {
                    boolean last = c == names.size() - 1;
                    row.put(names.get(c), last && have > names.size() && !tabs ? String.join(" ", Arrays.copyOfRange(f, at + c, f.length)) : f[at + c]);
                }
                for (String n : names) row.putIfAbsent(n, null);
                rows.add(row);
                if (rows.size() > maxRows) throw new RecipeFailure("more than " + maxRows + " rows");
            }
            if (rows.isEmpty()) throw new RecipeFailure("no rows");
            return new Data.Table(cols, rows);
        }
    }

    /**
     * A JSON array of objects to a table. {@code columns} maps each column to a dotted path inside each element (a
     * number picks from a list). A missing value is left empty; an entry with none of the columns fails the recipe.
     */
    private record RowsStep(Map<String, String> columns) implements Step {
        static RowsStep parse(JsonNode b) {
            known(b, "columns");
            JsonNode c = b.get("columns");
            if (c == null || !c.isObject() || c.size() == 0) throw new IllegalArgumentException("rows: \"columns\" must map column names to paths");
            Map<String, String> m = new LinkedHashMap<>();
            for (var e : c.properties()) m.put(e.getKey(), e.getValue().asString());
            return new RowsStep(m);
        }

        @Override public Data apply(Data in, Run run) {
            JsonNode arr = need(in, Data.Json.class, "rows").node();
            if (!arr.isArray() || arr.size() == 0) throw new RecipeFailure("expected a non-empty list");
            if (arr.size() > MAX_ROWS) throw new RecipeFailure("more than " + MAX_ROWS + " rows");
            List<Data.Col> cols = columns.keySet().stream().map(n -> new Data.Col(n, null, null)).toList();
            List<Map<String, Object>> rows = new ArrayList<>();
            for (JsonNode el : arr) {
                run.guard().check();
                if (!el.isObject()) throw new RecipeFailure("expected a list of objects");
                Map<String, Object> row = new LinkedHashMap<>();
                boolean any = false;
                for (var e : columns.entrySet()) {
                    JsonNode v = el;
                    for (String key : e.getValue().split("\\.")) {
                        // A number in a path picks from a list: "addr_info.0.local".
                        v = v == null ? null : v.isArray() && key.matches("\\d{1,6}") ? v.get(Integer.parseInt(key)) : v.get(key);
                    }
                    Object value = v == null || v.isNull() ? null : v.isNumber() ? v.numberValue() : v.isBoolean() ? (Object) v.asBoolean() : v.isString() ? v.asString() : null;
                    any |= value != null;
                    row.put(e.getKey(), value);
                }
                if (!any) throw new RecipeFailure("an entry has none of the columns, so this is not the output the recipe is for");
                rows.add(row);
            }
            return new Data.Table(cols, rows);
        }
    }

    /** Keeps the rows whose column matches a regular expression. Fails if none do. */
    private record FilterStep(String column, Pattern matches) implements Step {
        static FilterStep parse(JsonNode b) {
            known(b, "column", "matches");
            return new FilterStep(text(b, "column", null, true), pattern(text(b, "matches", null, true)));
        }

        @Override public Data apply(Data in, Run run) {
            Data.Table t = need(in, Data.Table.class, "filter");
            if (t.column(column) == null) throw new RecipeFailure("no column \"" + column + "\"");
            List<Map<String, Object>> rows = t.rows().stream()
                    .filter(r -> r.get(column) != null && run.guard().find(matches, String.valueOf(r.get(column)))).toList();
            if (rows.isEmpty()) throw new RecipeFailure("no row matches");
            return new Data.Table(t.columns(), rows);
        }
    }

    /** Turns each remaining column into a row of (name, value): a wide record becomes a list. A missing value fails the recipe. */
    private record UnpivotStep(String nameColumn, String valueColumn, Set<String> drop) implements Step {
        static UnpivotStep parse(JsonNode b) {
            known(b, "nameColumn", "valueColumn", "drop");
            return new UnpivotStep(text(b, "nameColumn", null, true), text(b, "valueColumn", null, true),
                    b.has("drop") ? Set.copyOf(strings(b.get("drop"), "drop")) : Set.of());
        }

        @Override public Data apply(Data in, Run run) {
            Data.Table t = need(in, Data.Table.class, "unpivot");
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> r : t.rows()) {
                for (Data.Col c : t.columns()) {
                    if (drop.contains(c.name())) continue;
                    Object v = r.get(c.name());
                    if (v == null) throw new RecipeFailure("\"" + c.name() + "\" has no value");
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put(nameColumn, c.name());
                    row.put(valueColumn, v);
                    rows.add(row);
                }
            }
            if (rows.isEmpty()) throw new RecipeFailure("nothing to unpivot");
            return new Data.Table(List.of(new Data.Col(nameColumn, "string", null), new Data.Col(valueColumn, null, null)), rows);
        }
    }

    /**
     * Turns text columns into numbers. Each column is one of {@code size} (64G, 1.5Gi, 512, 0B to bytes), {@code percent}
     * (45% to 45), {@code int} or {@code number}, or an object {@code {"as": ..., "times": n or "$variable", "unit": ...}}.
     * A value that does not read as that type fails the recipe: nothing is guessed.
     */
    private record ConvertStep(Map<String, Spec> columns) implements Step {
        record Spec(String as, Object times, String unit) { }

        static ConvertStep parse(JsonNode b, Set<String> vars) {
            if (!b.isObject() || b.size() == 0) throw new IllegalArgumentException("convert: map column names to a type");
            Map<String, Spec> m = new LinkedHashMap<>();
            for (var e : b.properties()) {
                JsonNode v = e.getValue();
                String as = v.isObject() ? text(v, "as", null, true) : v.asString();
                if (v.isObject()) known(v, "as", "times", "unit");
                if (!Set.of("size", "percent", "int", "number").contains(as)) throw new IllegalArgumentException("convert: unknown type \"" + as + "\" for " + e.getKey());
                Object times = null;
                if (v.isObject() && v.has("times")) {
                    JsonNode t = v.get("times");
                    if (t.isString()) {
                        if (!t.asString().startsWith("$") || !vars.contains(t.asString().substring(1))) throw new IllegalArgumentException("convert: \"times\" must be a number or a declared $variable");
                        times = t.asString().substring(1);
                    } else if (t.isNumber()) times = t.numberValue();
                    else throw new IllegalArgumentException("convert: \"times\" must be a number or a $variable");
                }
                String unit = v.isObject() ? text(v, "unit", null, false) : switch (as) { case "size" -> "bytes"; case "percent" -> "percent"; default -> null; };
                if (v.isObject() && unit == null) unit = switch (as) { case "size" -> "bytes"; case "percent" -> "percent"; default -> null; };
                m.put(e.getKey(), new Spec(as, times, unit));
            }
            return new ConvertStep(m);
        }

        private static final Pattern SIZE = Pattern.compile("^(\\d+(?:\\.\\d+)?)([KMGTP])?i?B?$", Pattern.CASE_INSENSITIVE);
        private static final Pattern PERCENT = Pattern.compile("^(\\d{1,3})%$");
        private static final Pattern INT = Pattern.compile("^\\d{1,18}$");
        private static final Pattern NUMBER = Pattern.compile("^-?\\d{1,18}(?:\\.\\d+)?$");

        @Override public Data apply(Data in, Run run) {
            Data.Table t = need(in, Data.Table.class, "convert");
            for (String name : columns.keySet()) if (t.column(name) == null) throw new RecipeFailure("no column \"" + name + "\"");
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> r : t.rows()) {
                run.guard().check();
                Map<String, Object> row = new LinkedHashMap<>(r);
                for (var e : columns.entrySet()) {
                    Object v = r.get(e.getKey());
                    if (!(v instanceof String s)) throw new RecipeFailure("\"" + e.getKey() + "\" has no value");
                    row.put(e.getKey(), convert(s.strip(), e.getValue(), run));
                }
                rows.add(row);
            }
            List<Data.Col> cols = t.columns().stream().map(c -> columns.containsKey(c.name()) ? new Data.Col(c.name(), "number", columns.get(c.name()).unit()) : c).toList();
            return new Data.Table(cols, rows);
        }

        private static Number convert(String s, Spec spec, Run run) {
            double times = 1;
            if (spec.times() instanceof Number n) times = n.doubleValue();
            else if (spec.times() instanceof String var) {
                if (!(run.vars().get(var) instanceof Number n)) throw new RecipeFailure("the variable \"" + var + "\" is not a number");
                times = n.doubleValue();
            }
            Matcher m;
            double value;
            switch (spec.as()) {
                case "size" -> {
                    m = SIZE.matcher(s);
                    if (!m.matches()) throw new RecipeFailure("\"" + s + "\" is not a size");
                    value = Double.parseDouble(m.group(1)) * (m.group(2) == null ? 1 : Math.pow(1024, "KMGTP".indexOf(Character.toUpperCase(m.group(2).charAt(0))) + 1));
                    return tidy(value * times);
                }
                case "percent" -> {
                    m = PERCENT.matcher(s);
                    if (!m.matches()) throw new RecipeFailure("\"" + s + "\" is not a percentage");
                    value = Double.parseDouble(m.group(1));
                }
                case "int" -> {
                    if (!INT.matcher(s).matches()) throw new RecipeFailure("\"" + s + "\" is not a whole number");
                    value = Double.parseDouble(s);
                }
                default -> {
                    if (!NUMBER.matcher(s).matches()) throw new RecipeFailure("\"" + s + "\" is not a number");
                    value = Double.parseDouble(s);
                }
            }
            return tidy(value * times);
        }

        /** Whole values stay whole (so they print as 1610612736, not 1.610612736E9). */
        private static Number tidy(double d) {
            if (Double.isNaN(d) || Double.isInfinite(d)) throw new RecipeFailure("not a finite number");
            return d == Math.rint(d) && Math.abs(d) < 9.0e15 ? (Number) (long) d : (Number) d;
        }
    }


    /**
     * A table of paths and sizes to a tree, for {@code du}: a row whose path lies inside another row's path becomes that
     * row's child, however the rows were ordered. A path whose directory is not listed (the output of
     * {@code du -sh a b}, or {@code du -d2} piped through {@code sort}) starts a tree of its own. Children are shown
     * largest first, each with a {@code share}: its size next to the largest path in the output (which is 100%). Output with more paths than {@code maxNodes} keeps the largest and sums the rest. A final {@code total} row (from {@code du -c}) is the sum, not a path, and is left out.
     */
    private record PathTreeStep(String path, String size, int maxNodes) implements Step {
        static PathTreeStep parse(JsonNode b) {
            known(b, "path", "size", "maxNodes");
            int max = b.has("maxNodes") ? b.get("maxNodes").asInt(0) : 2000;
            if (max < 1 || max > MAX_NODES) throw new IllegalArgumentException("pathtree: \"maxNodes\" is a number from 1 to " + MAX_NODES);
            return new PathTreeStep(text(b, "path", null, true), text(b, "size", null, true), max);
        }

        private static final class Entry {
            final String path; final double bytes; final List<Entry> kids = new ArrayList<>();
            Entry(String path, double bytes) { this.path = path; this.bytes = bytes; }
        }

        @Override public Data apply(Data in, Run run) {
            Data.Table t = need(in, Data.Table.class, "pathtree");
            if (t.column(path) == null || t.column(size) == null) throw new RecipeFailure("pathtree: the table has no \"" + path + "\" and \"" + size + "\" columns");
            Map<String, Entry> byPath = new LinkedHashMap<>();
            for (Map<String, Object> r : t.rows()) {
                run.guard().check();
                if (!(r.get(path) instanceof String p) || !(r.get(size) instanceof Number n)) throw new RecipeFailure("a row has no path or no size");
                String key = normal(p);
                if (key.isEmpty() || byPath.putIfAbsent(key, new Entry(key, n.doubleValue())) != null) throw new RecipeFailure("a path is empty or listed twice");
            }
            List<Entry> top = new ArrayList<>();
            for (Entry e : byPath.values()) {
                Entry parent = null;
                for (String up = parentOf(e.path); up != null && parent == null; up = parentOf(up)) parent = byPath.get(up);
                (parent == null ? top : parent.kids).add(e);
            }
            if (top.size() > 1) { // du -c: a last row, "total", adds up the others
                Entry total = byPath.get("total");
                if (total != null && top.get(top.size() - 1) == total && top.stream().allMatch(e -> e.bytes <= total.bytes)) top.remove(total);
            }
            double biggest = top.stream().mapToDouble(e -> e.bytes).max().orElse(0);
            Set<Entry> kept = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            keepLargest(top, kept, run);
            List<Data.Node> roots = new ArrayList<>(nodes(top, "", biggest, kept));
            return new Data.Tree(roots);
        }

        /**
         * A big directory has more paths than a page can show. The largest {@code maxNodes} are kept, each reached through
         * its parent, down to {@code MAX_DEPTH} levels; the rest are summed into one "smaller items" row where they would
         * have been, so the sizes still add up and nothing is hidden silently.
         */
        private void keepLargest(List<Entry> top, Set<Entry> kept, Run run) {
            java.util.PriorityQueue<Entry> next = new java.util.PriorityQueue<>((x, y) -> x.bytes != y.bytes ? Double.compare(y.bytes, x.bytes) : x.path.compareTo(y.path));
            java.util.Map<Entry, Integer> depth = new java.util.IdentityHashMap<>();
            for (Entry e : top) { next.add(e); depth.put(e, 0); }
            while (!next.isEmpty() && kept.size() < maxNodes) {
                run.guard().check();
                Entry e = next.poll();
                kept.add(e);
                int d = depth.get(e);
                if (d < MAX_DEPTH) for (Entry k : e.kids) { next.add(k); depth.put(k, d + 1); }
            }
        }

        private List<Data.Node> nodes(List<Entry> entries, String parentPath, double scale, Set<Entry> kept) {
            List<Data.Node> out = new ArrayList<>();
            double rest = 0;
            int hidden = 0;
            for (Entry e : sorted(entries)) {
                if (!kept.contains(e)) { rest += e.bytes; hidden++; continue; }
                String label = parentPath.isEmpty() ? e.path : e.path.substring(parentPath.length()).replaceFirst("^/", "");
                out.add(node(e, label, scale, kept));
            }
            if (hidden > 0) out.add(new Data.Node(hidden + (hidden == 1 ? " smaller item" : " smaller items"), describe(rest, scale), List.of(), scale <= 0 ? 0.0 : Math.min(1.0, rest / scale)));
            return out;
        }

        private Data.Node node(Entry e, String label, double scale, Set<Entry> kept) {
            double share = scale <= 0 ? 0.0 : Math.min(1.0, e.bytes / scale);
            return new Data.Node(label, describe(e.bytes, scale), nodes(e.kids, e.path, scale, kept), share);
        }

        /** The size alone: the page shows the percentage in a column of its own, from the share. */
        private static String describe(double bytes, double scale) {
            return bytes(bytes);
        }

        private static List<Entry> sorted(List<Entry> l) {
            List<Entry> out = new ArrayList<>(l);
            out.sort((a, b) -> a.bytes != b.bytes ? Double.compare(b.bytes, a.bytes) : a.path.compareTo(b.path));
            return out;
        }

        /** "./a//b/" and "a/b" are the same place; "/" stays "/". */
        private static String normal(String p) {
            String s = p.replaceAll("/{2,}", "/");
            return s.length() > 1 ? s.replaceFirst("/$", "") : s;
        }

        /** The directory above a path, or null at the top: "./a" is in ".", "/a" in "/", "a" and "." are top level. */
        private static String parentOf(String p) {
            int i = p.lastIndexOf('/');
            if (i < 0) return null;
            return i == 0 ? (p.length() > 1 ? "/" : null) : p.substring(0, i);
        }

        private static String bytes(double b) {
            String[] unit = { "B", "KiB", "MiB", "GiB", "TiB", "PiB" };
            int u = 0;
            while (b >= 1024 && u < unit.length - 1) { b /= 1024; u++; }
            return u == 0 ? String.format("%.0f B", b) : String.format("%.1f %s", b, unit[u]);
        }
    }

    /**
     * A JSON array of objects to a tree. {@code label} is the key shown, {@code children} the key holding the nested
     * array, and {@code detail} the keys whose text values (or lists of text, such as lsblk's mountpoints) are joined, with
     * {@code separator}, after the label.
     */
    private record TreeStep(String label, String children, List<String> detail, String separator) implements Step {
        static TreeStep parse(JsonNode b) {
            known(b, "label", "children", "detail", "separator");
            return new TreeStep(text(b, "label", null, true), text(b, "children", "children", false),
                    b.has("detail") ? strings(b.get("detail"), "detail") : List.of(), text(b, "separator", " · ", false));
        }

        @Override public Data apply(Data in, Run run) {
            JsonNode arr = need(in, Data.Json.class, "tree").node();
            if (!arr.isArray() || arr.size() == 0) throw new RecipeFailure("expected a non-empty list");
            int[] count = { 0 };
            List<Data.Node> roots = new ArrayList<>();
            for (JsonNode n : arr) roots.add(walk(n, 0, count, run));
            return new Data.Tree(roots);
        }

        private Data.Node walk(JsonNode n, int depth, int[] count, Run run) {
            run.guard().check();
            if (!n.isObject()) throw new RecipeFailure("expected objects in the list");
            if (depth > MAX_DEPTH || ++count[0] > MAX_NODES) throw new RecipeFailure("the tree is too large");
            JsonNode l = n.get(label);
            if (l == null || l.isNull()) throw new RecipeFailure("an entry has no \"" + label + "\"");
            List<String> parts = new ArrayList<>();
            for (String d : detail) {
                JsonNode v = n.get(d);
                if (v == null) continue;
                if (v.isString() && !v.asString().isEmpty()) parts.add(v.asString());
                else if (v.isArray()) { // lsblk's "mountpoints": ["/", null]
                    List<String> items = new ArrayList<>();
                    for (JsonNode item : v) if (item.isString() && !item.asString().isEmpty()) items.add(item.asString());
                    if (!items.isEmpty()) parts.add(String.join(", ", items));
                }
            }
            List<Data.Node> kids = new ArrayList<>();
            JsonNode c = n.get(children);
            if (c != null && c.isArray()) for (JsonNode k : c) kids.add(walk(k, depth + 1, count, run));
            return new Data.Node(l.asString(), String.join(separator, parts), kids);
        }
    }

    /** Text to a document. {@code format} is "markdown". */
    private record DocumentStep(String format) implements Step {
        static DocumentStep parse(JsonNode b) {
            known(b, "format");
            String format = text(b, "format", null, true);
            if (!format.equals("markdown")) throw new IllegalArgumentException("document: unknown format \"" + format + "\" (known: markdown)");
            return new DocumentStep(format);
        }

        @Override public Data apply(Data in, Run run) {
            String text = need(in, Data.Text.class, "document").value();
            if (text.isBlank()) throw new RecipeFailure("there is nothing to show");
            return new Data.Doc(format, Markdown.convert(text, run.guard()));
        }
    }

    static final int MAX_COLUMNS = 100;

    /**
     * Text to a table, read as CSV (RFC 4180: quoted fields, doubled quotes, newlines inside quotes). {@code delimiter} is
     * one of a comma, semicolon, tab or bar. {@code header} (default true) says the first line names the columns; otherwise
     * they are called "Column 1", "Column 2". {@code numbers} (default true) turns a column into numbers when every value
     * in it is a plain number. Every row must have as many fields as the header, or the output is not treated as CSV.
     */
    private record CsvStep(char delimiter, boolean header, boolean numbers) implements Step {
        static CsvStep parse(JsonNode b) {
            known(b, "delimiter", "header", "numbers");
            String d = text(b, "delimiter", ",", false);
            if (d.equals("\\t")) d = "\t";
            if (d.length() != 1 || ",;\t|".indexOf(d.charAt(0)) < 0) throw new IllegalArgumentException("csv: \"delimiter\" must be a comma, a semicolon, a tab (\\t) or a bar");
            return new CsvStep(d.charAt(0), flag(b, "header", true), flag(b, "numbers", true));
        }

        @Override public Data apply(Data in, Run run) {
            String text = need(in, Data.Text.class, "csv").value();
            List<List<String>> records = records(text, run);
            if (records.size() < (header ? 2 : 1)) throw new RecipeFailure("there are no rows");
            int width = records.get(0).size();
            if (width < 2) throw new RecipeFailure("one column is not a table");
            if (width > MAX_COLUMNS) throw new RecipeFailure("more than " + MAX_COLUMNS + " columns");
            for (List<String> r : records) if (r.size() != width) throw new RecipeFailure("the rows do not all have " + width + " fields");

            List<String> names = new ArrayList<>();
            for (int i = 0; i < width; i++) {
                String n = header ? records.get(0).get(i).strip() : "";
                if (n.isEmpty()) n = "Column " + (i + 1);
                String unique = n;
                for (int k = 2; names.contains(unique); k++) unique = n + " (" + k + ")";
                names.add(unique);
            }
            List<List<String>> body = records.subList(header ? 1 : 0, records.size());
            boolean[] numeric = new boolean[width];
            for (int c = 0; c < width; c++) {
                numeric[c] = numbers;
                for (List<String> r : body) if (numeric[c] && !NUMBER.matcher(r.get(c).strip()).matches()) numeric[c] = false;
            }
            List<Data.Col> cols = new ArrayList<>();
            for (int c = 0; c < width; c++) cols.add(new Data.Col(names.get(c), numeric[c] ? "number" : "string", null));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (List<String> r : body) {
                run.guard().check();
                Map<String, Object> row = new LinkedHashMap<>();
                for (int c = 0; c < width; c++) {
                    String v = r.get(c);
                    row.put(names.get(c), numeric[c] ? number(v.strip()) : v);
                }
                rows.add(row);
            }
            return new Data.Table(cols, rows);
        }

        private static final Pattern NUMBER = Pattern.compile("-?(?:0|[1-9]\\d{0,14})(?:\\.\\d{1,10})?");

        private static Object number(String s) {
            return s.contains(".") ? (Object) Double.valueOf(s) : (Object) Long.valueOf(s);
        }

        private List<List<String>> records(String text, Run run) {
            List<List<String>> out = new ArrayList<>();
            List<String> fields = new ArrayList<>();
            StringBuilder field = new StringBuilder();
            boolean quoted = false, wasQuoted = false;
            int n = text.length();
            for (int i = 0; i < n; i++) {
                if ((i & 0x3FF) == 0) run.guard().check();
                char c = text.charAt(i);
                if (quoted) {
                    if (c == '"') {
                        if (i + 1 < n && text.charAt(i + 1) == '"') { field.append('"'); i++; } else quoted = false;
                    } else field.append(c);
                } else if (c == '"' && field.length() == 0 && !wasQuoted) {
                    quoted = true;
                    wasQuoted = true;
                } else if (c == delimiter) {
                    fields.add(field.toString());
                    field.setLength(0);
                    wasQuoted = false;
                } else if (c == '\n' || c == '\r') {
                    if (c == '\r' && i + 1 < n && text.charAt(i + 1) == '\n') i++;
                    endRecord(out, fields, field, wasQuoted);
                    wasQuoted = false;
                    if (out.size() > MAX_ROWS + 1) throw new RecipeFailure("more than " + MAX_ROWS + " rows");
                } else {
                    if (wasQuoted) throw new RecipeFailure("text after a closing quote");
                    field.append(c);
                }
            }
            if (quoted) throw new RecipeFailure("a quote is never closed");
            endRecord(out, fields, field, wasQuoted);
            return out;
        }

        /** A line with nothing on it is skipped; anything else ends a record. */
        private static void endRecord(List<List<String>> out, List<String> fields, StringBuilder field, boolean wasQuoted) {
            if (fields.isEmpty() && field.length() == 0 && !wasQuoted) return;
            fields.add(field.toString());
            out.add(new ArrayList<>(fields));
            fields.clear();
            field.setLength(0);
        }
    }

    /**
     * Parsed JSON of any shape to a tree: an object's keys and an array's positions ([0], [1]) are the labels, and a plain
     * value is shown after its label. A single value on its own is not a tree.
     */
    private record OutlineStep() implements Step {
        private static final int MAX_TEXT = 200;

        @Override public Data apply(Data in, Run run) {
            JsonNode root = need(in, Data.Json.class, "outline").node();
            if (!root.isObject() && !root.isArray()) throw new RecipeFailure("a single value is not a tree");
            if (root.size() == 0) throw new RecipeFailure("it is empty");
            int[] count = { 0 };
            List<Data.Node> roots = new ArrayList<>();
            children(root, 0, count, run, roots);
            return new Data.Tree(roots);
        }

        private void children(JsonNode container, int depth, int[] count, Run run, List<Data.Node> into) {
            if (container.isObject()) {
                for (var e : container.properties()) into.add(node(e.getKey(), e.getValue(), depth, count, run));
            } else {
                int i = 0;
                for (JsonNode v : container) into.add(node("[" + i++ + "]", v, depth, count, run));
            }
        }

        private Data.Node node(String label, JsonNode v, int depth, int[] count, Run run) {
            run.guard().check();
            if (depth > MAX_DEPTH || ++count[0] > MAX_NODES) throw new RecipeFailure("the tree is too large");
            List<Data.Node> kids = new ArrayList<>();
            String detail;
            if (v.isObject()) {
                detail = "{" + v.size() + "}";
                children(v, depth + 1, count, run, kids);
            } else if (v.isArray()) {
                detail = "[" + v.size() + "]";
                children(v, depth + 1, count, run, kids);
            } else {
                String s = v.isNull() ? "null" : v.isString() ? v.asString() : v.toString();
                detail = s.length() > MAX_TEXT ? s.substring(0, MAX_TEXT) + "\u2026" : s;
            }
            return new Data.Node(label.length() > MAX_TEXT ? label.substring(0, MAX_TEXT) + "\u2026" : label, detail, kids);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static <T extends Data> T need(Data in, Class<T> type, String step) {
        if (!type.isInstance(in)) throw new RecipeFailure("\"" + step + "\" cannot follow a " + in.getClass().getSimpleName().toLowerCase());
        return type.cast(in);
    }

    /** Rejects options a step does not have, so a typo cannot silently do nothing. */
    static void known(JsonNode b, String... allowed) {
        if (!b.isObject()) throw new IllegalArgumentException("expected an object of options");
        Set<String> ok = Set.of(allowed);
        for (var e : b.properties()) if (!ok.contains(e.getKey())) throw new IllegalArgumentException("unknown option \"" + e.getKey() + "\" (known: " + new java.util.TreeSet<>(ok) + ")");
    }

    /** A true/false option; anything else is an error, so a typo such as "yes" cannot quietly mean something. */
    static boolean flag(JsonNode b, String key, boolean fallback) {
        JsonNode v = b.get(key);
        if (v == null || v.isNull()) return fallback;
        if (!v.isBoolean()) throw new IllegalArgumentException("\"" + key + "\" must be true or false");
        return v.asBoolean();
    }

    static String text(JsonNode b, String key, String fallback, boolean required) {
        JsonNode v = b == null || !b.isObject() ? null : b.get(key);
        if (v == null || v.isNull()) {
            if (required) throw new IllegalArgumentException("missing \"" + key + "\"");
            return fallback;
        }
        if (!v.isString()) throw new IllegalArgumentException("\"" + key + "\" must be text");
        return v.asString();
    }

    static List<String> strings(JsonNode a, String key) {
        if (!a.isArray() || a.size() == 0) throw new IllegalArgumentException("\"" + key + "\" must be a non-empty list of text");
        List<String> out = new ArrayList<>();
        for (JsonNode n : a) {
            if (!n.isString()) throw new IllegalArgumentException("\"" + key + "\" must be a list of text");
            out.add(n.asString());
        }
        return out;
    }

    private static String fail(String message) { throw new IllegalArgumentException(message); }

    static Pattern pattern(String regex) {
        try {
            return Pattern.compile(regex);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("bad regular expression \"" + regex + "\": " + e.getDescription());
        }
    }

    static Object scalar(JsonNode v) {
        if (v.isBoolean()) return v.asBoolean();
        if (v.isIntegralNumber()) return v.longValue();
        if (v.isNumber()) return v.doubleValue();
        if (v.isString()) return v.asString();
        throw new IllegalArgumentException("expected a number, true/false or text");
    }

    /** Equality that treats 1 and 1.0 alike. */
    static final class Objects2 {
        static boolean equal(Object a, Object b) {
            if (a instanceof Number x && b instanceof Number y) return x.doubleValue() == y.doubleValue();
            return java.util.Objects.equals(a, b);
        }
    }
}
