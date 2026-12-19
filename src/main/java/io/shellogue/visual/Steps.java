package io.shellogue.visual;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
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

    static final Set<String> OPERATIONS = Set.of("json", "path", "table", "rows", "filter", "unpivot", "convert", "tree", "pathtree", "pstree", "extract", "jsonlines", "document", "csv", "outline");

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
            case "pstree" -> new PsTreeStep();
            case "extract" -> ExtractStep.parse(body);
            case "jsonlines" -> new JsonLinesStep();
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

    /** Text of one JSON object a line (journalctl -o json) to a JSON list of them. Fails on any line that is not an object. */
    private record JsonLinesStep() implements Step {
        @Override public Data apply(Data in, Run run) {
            String text = need(in, Data.Text.class, "jsonlines").value();
            tools.jackson.databind.node.ArrayNode out = MAPPER.createArrayNode();
            for (String line : text.split("\n")) {
                if (line.isBlank()) continue;
                run.guard().check();
                JsonNode n;
                try { n = MAPPER.readTree(line); } catch (RuntimeException e) { throw new RecipeFailure("a line is not JSON"); }
                if (!n.isObject()) throw new RecipeFailure("a line is not a JSON object");
                out.add(n);
                if (out.size() > MAX_ROWS) throw new RecipeFailure("more than " + MAX_ROWS + " lines");
            }
            if (out.size() == 0) throw new RecipeFailure("no lines");
            return new Data.Json(out);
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
    private record TableStep(Pattern expectHeader, List<String> columns, boolean header, String leadingLabel, boolean ragged, boolean tabs, boolean aligned, int maxRows, int skip, boolean findHeader) implements Step {
        static TableStep parse(JsonNode b) {
            known(b, "expectHeader", "columns", "header", "leadingLabel", "ragged", "delimiter", "maxRows", "skip", "findHeader");
            boolean header = !b.has("header") || b.get("header").asBoolean(true);
            List<String> columns = b.has("columns") ? strings(b.get("columns"), "columns") : null;
            if (!header && columns == null) throw new IllegalArgumentException("table: without a header line, \"columns\" must name the columns");
            return new TableStep(b.has("expectHeader") ? pattern(b.get("expectHeader").asString()) : null, columns, header,
                    text(b, "leadingLabel", null, false), b.has("ragged") && b.get("ragged").asBoolean(), "\t".equals(delimiter(b)), "columns".equals(delimiter(b)), maxRows(b), skip(b), findHeader(b));
        }

        /** The header is the first of the opening lines that matches {@code expectHeader}, wherever it is: for output with a varying preamble. */
        private static boolean findHeader(JsonNode b) {
            boolean f = b.has("findHeader") && b.get("findHeader").asBoolean();
            if (f && !b.has("expectHeader")) throw new IllegalArgumentException("table: \"findHeader\" needs \"expectHeader\", which says what the header looks like");
            if (f && b.has("skip")) throw new IllegalArgumentException("table: use \"skip\" or \"findHeader\", not both");
            return f;
        }

        private static int skip(JsonNode b) {
            int n = b.has("skip") ? b.get("skip").asInt(-1) : 0;
            if (n < 0 || n > 10) throw new IllegalArgumentException("table: \"skip\" is a number of lines, 0 to 10");
            return n;
        }

        private static int maxRows(JsonNode b) {
            int n = b.has("maxRows") ? b.get("maxRows").asInt(0) : MAX_ROWS;
            if (n < 1 || n > HARD_MAX_ROWS) throw new IllegalArgumentException("table: \"maxRows\" is a number from 1 to " + HARD_MAX_ROWS);
            return n;
        }

        private static String delimiter(JsonNode b) {
            String d = text(b, "delimiter", "whitespace", false);
            if (!Set.of("whitespace", "\t", "columns").contains(d)) throw new IllegalArgumentException("table: \"delimiter\" is \"whitespace\" (the default), a tab \"\\t\", or \"columns\" (read the columns by where the header's names start)");
            if (d.equals("columns") && b.has("header") && !b.get("header").asBoolean(true)) throw new IllegalArgumentException("table: \"columns\" needs the header line, which tells where the columns are");
            return d;
        }

        private static final int FIND_HEADER_WITHIN = 15;

        @Override public Data apply(Data in, Run run) {
            String text = need(in, Data.Text.class, "table").value();
            List<String> lines = new ArrayList<>();
            for (String l : text.split("\n")) if (!l.isBlank()) lines.add(l);
            if (lines.isEmpty()) throw new RecipeFailure("no output");
            List<String> names = columns;
            if (!findHeader && this.skip >= lines.size()) throw new RecipeFailure("fewer lines than the table skips");
            List<Integer> starts = null;
            int skip = this.skip;
            if (findHeader) {
                skip = -1;
                for (int i = 0; i < Math.min(lines.size(), FIND_HEADER_WITHIN) && skip < 0; i++) if (run.guard().find(expectHeader, lines.get(i))) skip = i;
                if (skip < 0) throw new RecipeFailure("no header line in the first " + FIND_HEADER_WITHIN + " lines");
            }
            int first = skip; // lines before the header (vmstat's grouping line) are not part of the table
            if (header) {
                String head = lines.get(skip);
                if (expectHeader != null && !run.guard().find(expectHeader, head)) throw new RecipeFailure("the header line is not the expected one");
                if (aligned) {
                    Matcher words = Pattern.compile("\\S+(?: \\S+)*").matcher(head);
                    List<String> found = new ArrayList<>();
                    starts = new ArrayList<>();
                    while (words.find()) { found.add(words.group()); starts.add(words.start()); }
                    if (names != null && names.size() != found.size()) throw new RecipeFailure("the header has " + found.size() + " columns, expected " + names.size());
                    if (names == null) names = found;
                } else if (names == null) names = Arrays.asList(head.trim().split("\\s+"));
                first = skip + 1;
            }
            List<Data.Col> cols = new ArrayList<>();
            if (leadingLabel != null) cols.add(new Data.Col(leadingLabel, "string", null));
            for (String n : names) cols.add(new Data.Col(n, null, null));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (int i = first; i < lines.size(); i++) {
                run.guard().check();
                // With tabs, the fields keep their own spaces, so a path with two spaces in a row comes through as it was.
                if (aligned) {
                    String line = lines.get(i);
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int c = 0; c < names.size(); c++) {
                        int from = Math.min(starts.get(c), line.length());
                        int to = c + 1 < names.size() ? Math.min(starts.get(c + 1), line.length()) : line.length();
                        String cell = line.substring(from, to).strip();
                        row.put(names.get(c), cell.isEmpty() ? null : cell);
                    }
                    rows.add(row);
                    if (rows.size() > maxRows) throw new RecipeFailure("more than " + maxRows + " rows");
                    continue;
                }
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
    private record ConvertStep(Map<String, Spec> columns, Set<String> optional) implements Step {
        record Spec(String as, Object times, String unit, List<String> except) { }

        static ConvertStep parse(JsonNode b, Set<String> vars) {
            if (!b.isObject() || b.size() == 0) throw new IllegalArgumentException("convert: map column names to a type");
            Map<String, Spec> m = new LinkedHashMap<>();
            Set<String> optional = new HashSet<>();
            for (var e : b.properties()) {
                JsonNode v = e.getValue();
                String key = e.getKey().endsWith("?") && e.getKey().length() > 1 ? e.getKey().substring(0, e.getKey().length() - 1) : e.getKey();
                if (!key.equals(e.getKey())) optional.add(key);
                String as = v.isObject() ? text(v, "as", null, true) : v.asString();
                if (v.isObject()) known(v, "as", "times", "unit", "except");
                if (!Set.of("size", "percent", "int", "number", "microseconds", "kibibytes").contains(as)) throw new IllegalArgumentException("convert: unknown type \"" + as + "\" for " + e.getKey());
                Object times = null;
                if (v.isObject() && v.has("times")) {
                    JsonNode t = v.get("times");
                    if (t.isString()) {
                        if (!t.asString().startsWith("$") || !vars.contains(t.asString().substring(1))) throw new IllegalArgumentException("convert: \"times\" must be a number or a declared $variable");
                        times = t.asString().substring(1);
                    } else if (t.isNumber()) times = t.numberValue();
                    else throw new IllegalArgumentException("convert: \"times\" must be a number or a $variable");
                }
                String unit = v.isObject() ? text(v, "unit", null, false) : switch (as) { case "size", "kibibytes" -> "bytes"; case "percent" -> "percent"; default -> null; };
                if (v.isObject() && unit == null) unit = switch (as) { case "size", "kibibytes" -> "bytes"; case "percent" -> "percent"; default -> null; };
                List<String> except = v.isObject() && v.has("except") ? strings(v.get("except"), "except") : List.of();
                if (!except.isEmpty() && !key.equals("*")) throw new IllegalArgumentException("convert: \"except\" only goes with \"*\"");
                m.put(key, new Spec(as, times, unit, except));
            }
            return new ConvertStep(m, optional);
        }

        private static final Pattern SIZE = Pattern.compile("^(\\d+(?:\\.\\d+)?)([KMGTP])?i?B?$", Pattern.CASE_INSENSITIVE);
        private static final Pattern KIBI = Pattern.compile("^(\\d+(?:\\.\\d+)?)([kmgtpKMGTP])?$");
        private static final Pattern PERCENT = Pattern.compile("^(\\d{1,4}(?:\\.\\d+)?)%$");
        private static final Pattern INT = Pattern.compile("^\\d{1,18}$");
        private static final Pattern NUMBER = Pattern.compile("^-?\\d{1,18}(?:\\.\\d+)?$");

        @Override public Data apply(Data in, Run run) {
            Data.Table t = need(in, Data.Table.class, "convert");
            Map<String, Spec> columns = new LinkedHashMap<>(this.columns); // "*" stands for every column not named
            Spec rest = columns.remove("*");
            if (rest != null) for (Data.Col c : t.columns()) if (!rest.except().contains(c.name())) columns.putIfAbsent(c.name(), rest);
            columns.keySet().removeIf((name) -> optional.contains(name) && t.column(name) == null); // a column "NAME?" that is not there is skipped
            for (String name : columns.keySet()) if (t.column(name) == null) throw new RecipeFailure("no column \"" + name + "\"");
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> r : t.rows()) {
                run.guard().check();
                Map<String, Object> row = new LinkedHashMap<>(r);
                for (var e : columns.entrySet()) {
                    Object v = r.get(e.getKey());
                    if (!(v instanceof String s)) throw new RecipeFailure("\"" + e.getKey() + "\" has no value");
                    row.put(e.getKey(), e.getValue().as().equals("microseconds") ? time(s.strip()) : convert(s.strip(), e.getValue(), run));
                }
                rows.add(row);
            }
            List<Data.Col> cols = t.columns().stream().map(c -> columns.containsKey(c.name()) ? new Data.Col(c.name(), columns.get(c.name()).as().equals("microseconds") ? "string" : "number", columns.get(c.name()).unit()) : c).toList();
            return new Data.Table(cols, rows);
        }

        private static final java.time.format.DateTimeFormatter TIME = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(java.time.ZoneOffset.UTC);

        /** Microseconds since 1970 (journalctl's __REALTIME_TIMESTAMP) as "2024-12-18 10:19:05", in UTC. */
        private static String time(String s) {
            if (!INT.matcher(s).matches()) throw new RecipeFailure("\"" + s + "\" is not a time");
            long micros = Long.parseLong(s);
            if (micros < 0 || micros > 253_402_300_799_000_000L) throw new RecipeFailure("\"" + s + "\" is not a plausible time");
            return TIME.format(java.time.Instant.ofEpochSecond(micros / 1_000_000L));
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
                case "kibibytes" -> { // top's VIRT, RES and SHR: a bare number is KiB, and a letter says the unit (m, g, t, p)
                    m = KIBI.matcher(s);
                    if (!m.matches()) throw new RecipeFailure("\"" + s + "\" is not a size in KiB");
                    int power = m.group(2) == null ? 1 : "kmgtp".indexOf(Character.toLowerCase(m.group(2).charAt(0))) + 1;
                    return tidy(Double.parseDouble(m.group(1)) * Math.pow(1024, power) * times);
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
     * Text to a table with a regular expression: every line it matches gives a row, one column for each group, and a line
     * it does not match is skipped (legends, notes, blank lines). For output that is not a plain table: a sentence such as
     * uptime's, a bullet before some rows, a "|" between a name and a count. A group that did not take part is left empty.
     * Fails if no line matches.
     */
    private record ExtractStep(Pattern pattern, List<String> columns) implements Step {
        static ExtractStep parse(JsonNode b) {
            known(b, "pattern", "columns");
            Pattern p = Steps.pattern(text(b, "pattern", null, true));
            if (!b.has("columns")) throw new IllegalArgumentException("extract: \"columns\" names one column for each group");
            List<String> columns = strings(b.get("columns"), "columns");
            if (p.matcher("").groupCount() != columns.size()) throw new IllegalArgumentException("extract: the pattern has " + p.matcher("").groupCount() + " groups and there are " + columns.size() + " columns; give one column for each group");
            return new ExtractStep(p, columns);
        }

        @Override public Data apply(Data in, Run run) {
            String text = need(in, Data.Text.class, "extract").value();
            List<Data.Col> cols = columns.stream().map(n -> new Data.Col(n, null, null)).toList();
            List<Map<String, Object>> rows = new ArrayList<>();
            for (String line : text.split("\n")) {
                run.guard().check();
                Matcher m = run.guard().matcher(pattern, line);
                if (!m.find()) continue;
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 0; i < columns.size(); i++) row.put(columns.get(i), m.group(i + 1));
                rows.add(row);
                if (rows.size() > MAX_ROWS) throw new RecipeFailure("more than " + MAX_ROWS + " rows");
            }
            if (rows.isEmpty()) throw new RecipeFailure("no line matched");
            return new Data.Table(cols, rows);
        }
    }

    /**
     * The text of {@code pstree} (drawn with box characters, or with plain ones outside a UTF-8 locale) to a tree. A line is a chain of names joined by "─"; "─┬─" opens
     * a branch, and a later line that starts with "├─" or "└─" in the same column is another child of the name before that
     * "┬". Anything that does not fit this ({@code -a}, a stray character) fails, so a wrong tree is not drawn.
     */
    private record PsTreeStep() implements Step {
        private static final int DEPTH = 64;

        private static final class P {
            final String name; final List<P> kids = new ArrayList<>();
            P(String name) { this.name = name; }
        }

        @Override public Data apply(Data in, Run run) {
            String text = need(in, Data.Text.class, "pstree").value();
            List<P> roots = new ArrayList<>();
            Map<Integer, P> branch = new java.util.HashMap<>(); // column of a "┬" -> the process before it
            int count = 0;
            for (String line : text.split("\n")) {
                if (line.isBlank()) continue;
                run.guard().check();
                int[] c = drawn(line.stripTrailing()).codePoints().toArray();
                int n = c.length, i = 0;
                P parent = null;
                while (i < n && (c[i] == ' ' || c[i] == '\u2502')) i++;
                if (i < n && (c[i] == '\u251c' || c[i] == '\u2514')) {
                    parent = branch.get(i);
                    if (parent == null) throw new RecipeFailure("a branch with nothing above it");
                    i++;
                    if (i >= n || c[i] != '\u2500') throw new RecipeFailure("a branch without its line");
                    while (i < n && c[i] == '\u2500') i++;
                } else if (i > 0 || !roots.isEmpty()) {
                    throw new RecipeFailure("a line that does not start a branch");
                }
                while (true) {
                    int start = i;
                    while (i < n && c[i] != '\u2500') i++;
                    String name = new String(c, start, i - start).strip();
                    if (name.isEmpty() || name.indexOf('\u2502') >= 0 || name.indexOf('\u251c') >= 0 || name.indexOf('\u2514') >= 0) throw new RecipeFailure("no process name");
                    if (++count > MAX_NODES) throw new RecipeFailure("the tree is too large");
                    P node = new P(name);
                    (parent == null ? roots : parent.kids).add(node);
                    parent = node;
                    if (i >= n) break;
                    while (i < n && c[i] == '\u2500') i++;
                    if (i < n && c[i] == '\u252c') { // "┬": more children below, in this column
                        branch.put(i, node);
                        i++;
                        if (i >= n || c[i] != '\u2500') throw new RecipeFailure("a branch without its line");
                        while (i < n && c[i] == '\u2500') i++;
                    }
                    if (i >= n) throw new RecipeFailure("a line ends in a connector");
                }
            }
            if (roots.size() != 1 || count < 2) throw new RecipeFailure("not a process tree");
            return new Data.Tree(List.of(node(roots.get(0), 0, run)));
        }

        /**
         * The plain-character form pstree draws outside a UTF-8 locale ("-+-", "|-", "`-", "---") written as the box
         * characters, one for one, so columns still line up. Output already in box characters is left alone.
         */
        private static String drawn(String line) {
            if (line.indexOf('\u2500') >= 0) return line;
            StringBuilder lead = new StringBuilder();
            int i = 0;
            while (i < line.length()) {
                char ch = line.charAt(i);
                boolean next = i + 1 < line.length() && line.charAt(i + 1) == '-';
                if (ch == ' ') lead.append(' ');
                else if (ch == '|' && !next) lead.append('\u2502');
                else if (ch == '|') { lead.append("\u251c\u2500"); i += 2; break; }
                else if (ch == '`' && next) { lead.append("\u2514\u2500"); i += 2; break; }
                else break;
                i++;
            }
            return lead + line.substring(i).replace("-+-", "\u2500\u252c\u2500").replace("---", "\u2500\u2500\u2500");
        }

        private Data.Node node(P p, int depth, Run run) {
            run.guard().check();
            if (depth > DEPTH) throw new RecipeFailure("the tree is too deep");
            List<Data.Node> kids = new ArrayList<>();
            for (P k : p.kids) kids.add(node(k, depth + 1, run));
            return new Data.Node(p.name, "", kids);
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
            if (!format.equals("markdown") && !format.equals("diff")) throw new IllegalArgumentException("document: unknown format \"" + format + "\" (known: markdown, diff)");
            return new DocumentStep(format);
        }

        @Override public Data apply(Data in, Run run) {
            String text = need(in, Data.Text.class, "document").value();
            if (text.isBlank()) throw new RecipeFailure("there is nothing to show");
            return new Data.Doc(format, format.equals("diff") ? diff(text, run) : Markdown.convert(text, run.guard()));
        }

        private static final Pattern DIFF_FILE = Pattern.compile("^diff --git a/.+ b/(.+)$");

        /**
         * The output of {@code git diff} as a document: a heading for each file with its added and removed line counts,
         * and its lines as a "diff" code block, which the page colours. Fails unless the text starts with a file's diff.
         */
        private static tools.jackson.databind.node.ArrayNode diff(String text, Run run) {
            if (text.length() > 512 * 1024) throw new RecipeFailure("the diff is too large");
            tools.jackson.databind.node.ArrayNode out = MAPPER.createArrayNode();
            String name = null;
            StringBuilder body = new StringBuilder();
            int added = 0, removed = 0, files = 0;
            boolean inHunk = false;
            for (String line : (text + "\ndiff --git a/ b/\n").split("\n", -1)) {
                run.guard().check();
                Matcher m = line.startsWith("diff --git ") ? DIFF_FILE.matcher(line) : null;
                if (m != null && (m.find() || line.equals("diff --git a/ b/"))) {
                    if (name != null) {
                        if (++files > 500) throw new RecipeFailure("more than 500 files");
                        addFile(out, name, added, removed, body.toString().stripTrailing());
                    } else if (out.size() == 0 && body.length() > 0) {
                        throw new RecipeFailure("the output does not start with a diff");
                    }
                    name = line.equals("diff --git a/ b/") ? null : m.group(1);
                    body.setLength(0); added = 0; removed = 0; inHunk = false;
                    continue;
                }
                if (name == null) { if (!line.isBlank()) throw new RecipeFailure("the output does not start with a diff"); continue; }
                if (line.startsWith("@@")) inHunk = true;
                else if (inHunk && line.startsWith("+")) added++;
                else if (inHunk && line.startsWith("-")) removed++;
                body.append(line).append('\n');
            }
            if (out.size() == 0) throw new RecipeFailure("no file in the diff");
            return out;
        }

        private static void addFile(tools.jackson.databind.node.ArrayNode out, String name, int added, int removed, String body) {
            var h = out.addObject();
            h.put("t", "h");
            h.put("level", 3);
            var c = h.putArray("c");
            c.addObject().put("t", "text").put("s", name);
            c.addObject().put("t", "text").put("s", "   +" + added + " \u2212" + removed);
            var code = out.addObject();
            code.put("t", "code");
            code.put("lang", "diff");
            code.put("text", body);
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
