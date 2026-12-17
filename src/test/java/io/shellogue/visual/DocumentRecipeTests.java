package io.shellogue.visual;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

/**
 * Files shown as documents, tables and trees: cat, bat and head on a .md, .json, .csv or .tsv file, and /render for
 * output the command rules do not recognise. What must NOT be rendered matters as much: a document that is only part of
 * a file, or changed by a flag, or one of several files, is shown as it is.
 */
class DocumentRecipeTests {

    final Visualiser visual = new Visualiser(new RecipeRegistry(""));

    private JsonNode run(String command, String output) {
        return visual.visualise(command, OutputSanitizer.clean(output));
    }

    private JsonNode md(String markdown) { return run("cat README.md", markdown); }

    private static List<String> types(JsonNode blocks) {
        List<String> out = new ArrayList<>();
        for (JsonNode b : blocks) out.add(b.get("t").asString());
        return out;
    }

    // ---------------------------------------------------------------- which commands

    @Test
    void catBatAndHeadOnOneMarkdownFileAreRendered() {
        for (String cmd : new String[] { "cat README.md", "cat ./docs/readme.MD", "cat /home/u/notes.markdown", "cat 'my notes.md'", "cat \"my notes.md\"",
                "bat README.md", "batcat README.md", "batcat -p README.md", "bat --plain --paging=never README.md", "bat -pp --color=never README.md",
                "head README.md", "head -n 20 README.md", "head -n20 README.md", "head -20 README.md", "head --lines=5 README.md",
                "cat ~/README.md", "cat $HOME/README.md", "  cat README.md  ", "CAT README.MD" }) {
            JsonNode ds = run(cmd, "# Title\n\ntext\n");
            assertThat(ds).as(cmd).isNotNull();
            assertThat(ds.get("adapter").asString()).as(cmd).isEqualTo("markdown");
            assertThat(ds.get("kind").asString()).isEqualTo("document");
        }
    }

    @Test
    void anythingThatChangesTheTextOrIsNotJustOneFileIsLeftAsText() {
        for (String cmd : new String[] { "cat README.md | less", "cat README.md > copy.md", "cat a.md b.md", "cat *.md", "cat 'a.md' 'b.md'", "cat README.md; rm x",
                "cat README.md && ls", "cat $(ls).md", "cat `ls`.md", "cat -n README.md", "cat -A README.md", "bat README.md --style=numbers", "bat -n README.md", "bat --style=full README.md",
                "head -c 100 README.md", "head -n 5 -q README.md", "tail README.md", "tail -n 5 README.md", "less README.md", "more README.md", "cat README.txt", "cat README.md.bak",
                "cat README.mdx", "cat README", "echo cat README.md", "catREADME.md", "cat", "sudo cat README.md", "cat README.md 2>&1", "cat README.md &",
                "cat <README.md", "xargs cat README.md", "cat -- README.md", "cat 'a.md" }) {
            assertThat(run(cmd, "# Title\n\ntext\n")).as(cmd).isNull();
        }
    }

    @Test
    void jsonCsvAndTsvFilesGetTheirOwnViews() {
        JsonNode json = run("cat package.json", "{\"name\": \"x\", \"scripts\": {\"build\": \"mvn package\"}, \"files\": [\"a\", \"b\"]}");
        assertThat(json.get("adapter").asString()).isEqualTo("json-file");
        assertThat(json.get("kind").asString()).isEqualTo("tree");
        assertThat(run("bat data.csv", "name,qty\nbolt,3\nnut,10\n").get("adapter").asString()).isEqualTo("csv-file");
        assertThat(run("head -n 100 data.tsv", "name\tqty\nbolt\t3\n").get("adapter").asString()).isEqualTo("tsv-file");
        // The wrong content for the extension is not guessed at.
        assertThat(run("cat package.json", "this is not json")).isNull();
        assertThat(run("cat data.csv", "just one line of prose")).isNull();
    }

    // ---------------------------------------------------------------- markdown

    private static final String SAMPLE = """
            # Title

            Some *emphasis*, **strong**, `code`, ~~gone~~ and a [link](https://example.org/x).

            - one
            - two
              - nested

            1. first
            2. second

            - [x] done
            - [ ] todo

            > quoted

            ```java
            int x = 1;
            ```

            | a | b |
            |---|:-:|
            | 1 | 2 |

            ---
            """;

    @Test
    void markdownBecomesPlainDataWithEveryBlockKind() {
        JsonNode ds = md(SAMPLE);
        assertThat(ds.get("view").get("type").asString()).isEqualTo("document");
        assertThat(ds.get("format").asString()).isEqualTo("markdown");
        JsonNode b = ds.get("blocks");
        assertThat(types(b)).containsExactly("h", "p", "ul", "ol", "ul", "quote", "code", "table", "hr");
        assertThat(b.get(0).get("level").asInt()).isEqualTo(1);
        assertThat(b.get(0).get("c").get(0).get("s").asString()).isEqualTo("Title");

        JsonNode inline = b.get(1).get("c");
        List<String> kinds = new ArrayList<>();
        for (JsonNode n : inline) kinds.add(n.get("t").asString());
        assertThat(kinds).containsExactly("text", "em", "text", "strong", "text", "code", "text", "del", "text", "link", "text");
        assertThat(inline.get(9).get("url").asString()).isEqualTo("https://example.org/x");
        assertThat(inline.get(9).get("c").get(0).get("s").asString()).isEqualTo("link");

        JsonNode ul = b.get(2).get("items");
        assertThat(ul).hasSize(2);
        assertThat(types(ul.get(1).get("c"))).containsExactly("p", "ul");
        assertThat(b.get(3).get("start").asInt()).isEqualTo(1);
        assertThat(b.get(3).get("items")).hasSize(2);

        JsonNode tasks = b.get(4).get("items");
        assertThat(tasks.get(0).get("task").asBoolean()).isTrue();
        assertThat(tasks.get(1).get("task").asBoolean()).isFalse();
        assertThat(tasks.get(0).get("c").get(0).get("c").get(0).get("s").asString()).as("the [x] marker is not left in the text").isEqualTo("done");
        assertThat(ul.get(0).has("task")).isFalse();

        assertThat(b.get(6).get("lang").asString()).isEqualTo("java");
        assertThat(b.get(6).get("text").asString()).isEqualTo("int x = 1;");
        JsonNode table = b.get(7);
        assertThat(table.get("head")).hasSize(2);
        assertThat(table.get("align").get(1).asString()).isEqualTo("center");
        assertThat(table.get("rows")).hasSize(1);
        assertThat(table.get("rows").get(0).get(1).get(0).get("s").asString()).isEqualTo("2");
    }

    @Test
    void onlyHttpAndHttpsLinksKeepTheirAddress() {
        String doc = "[a](javascript:alert(1)) [b](docs/other.md) [c](data:text/html,<b>x</b>) [d](HTTPS://Example.org/Path) [e](http://example.org) "
                + "[f](//evil.example/x) [g](mailto:a@b.c) [h](file:///etc/passwd) [i](vbscript:x) <javascript:alert(1)> <https://auto.example/> [j](https:///nohost) "
                // Schemes that have a host, so only the scheme check stops them (the classic javascript://host/%0aalert bypass among them).
                + "[k](javascript://example.org/%0Aalert(1)) [l](ftp://example.org/f) [m](ws://example.org/) [n](ssh://example.org) [o](data://example.org/x) [p](HTTP:example.org)";
        JsonNode inline = md(doc).get("blocks").get(0).get("c");
        List<String> urls = new ArrayList<>();
        StringBuilder words = new StringBuilder();
        for (JsonNode n : inline) {
            if (n.get("t").asString().equals("link")) urls.add(n.get("url").asString());
            else if (n.get("t").asString().equals("text")) words.append(n.get("s").asString());
        }
        assertThat(urls).containsExactly("HTTPS://Example.org/Path", "http://example.org", "https://auto.example/");
        assertThat(words.toString()).as("the words of a dropped link are still shown").contains("a", "b", "c", "f", "g", "h", "i", "j", "k", "l", "m", "n", "o");
        // A dropped link leaves its words as text (including the address of <javascript:...>), but never as an address.
        assertThat(md(doc).toString()).doesNotContain("\"url\":\"javascript", "\"url\":\"vbscript", "\"url\":\"file:", "\"url\":\"data:", "\"url\":\"mailto:", "\"url\":\"//", "\"url\":\"ftp:", "\"url\":\"ws:", "\"url\":\"ssh:", "\"url\":\"data:");
    }

    @Test
    void addressesWithSpacesQuotesOrControlCharactersAreNeverLinks() {
        for (String url : new String[] { "https://a b.example/", "https://a.example/\"x", "https://a.example/<x>", "https://a.example/\\x", "https://a.example/\u0001" }) {
            assertThat(Markdown.safeUrl(url)).as(url).isNull();
        }
        assertThat(Markdown.safeUrl("https://example.org/ok?q=1#f")).isEqualTo("https://example.org/ok?q=1#f");
        assertThat(Markdown.safeUrl("https://example.org/" + "a".repeat(2000))).isNull();
    }

    @Test
    void imagesAreNamedAndLinkedNeverFetched() {
        JsonNode inline = md("![the logo](https://example.org/a.png) ![bad](javascript:alert(1)) ![](https://example.org/b.png)").get("blocks").get(0).get("c");
        assertThat(inline.get(0).get("t").asString()).isEqualTo("img");
        assertThat(inline.get(0).get("alt").asString()).isEqualTo("the logo");
        assertThat(inline.get(0).get("url").asString()).isEqualTo("https://example.org/a.png");
        JsonNode bad = null;
        for (JsonNode n : inline) if (n.get("t").asString().equals("img") && n.get("alt").asString().equals("bad")) bad = n;
        assertThat(bad).isNotNull();
        assertThat(bad.has("url")).isFalse();
    }

    @Test
    void rawHtmlIsKeptAsLiteralTextAndCommentsAreDropped() {
        JsonNode ds = md("<script>alert(1)</script>\n\n<!-- hidden note -->\n\nA <b>bold</b> <img src=x onerror=alert(1)> word <!-- inline comment --> end\n\n<div align=\"center\">\n  <img src=\"https://example.org/x.png\">\n</div>\n");
        JsonNode b = ds.get("blocks");
        assertThat(types(b)).containsExactly("html", "p", "html");
        assertThat(b.get(0).get("text").asString()).isEqualTo("<script>alert(1)</script>");
        StringBuilder text = new StringBuilder();
        for (JsonNode n : b.get(1).get("c")) text.append(n.has("s") ? n.get("s").asString() : "");
        assertThat(text.toString()).contains("<b>bold</b>").contains("<img src=x onerror=alert(1)>").doesNotContain("hidden").doesNotContain("inline comment");
        assertThat(ds.toString()).doesNotContain("hidden note");
    }

    @Test
    void headingsLevelsAndSetextAndEscapesAndSoftBreaks() {
        JsonNode b = md("Setext\n======\n\n###### six\n\nline one\nline two  \nafter break \\*not em\\*\n").get("blocks");
        assertThat(b.get(0).get("level").asInt()).isEqualTo(1);
        assertThat(b.get(1).get("level").asInt()).isEqualTo(6);
        StringBuilder all = new StringBuilder();
        for (JsonNode n : b.get(2).get("c")) all.append(n.get("t").asString().equals("br") ? "<BR>" : n.get("s").asString());
        assertThat(all.toString()).isEqualTo("line one line two<BR>after break *not em*");
    }

    @Test
    void emptyOrBlankOutputIsNotADocument() {
        assertThat(md("")).isNull();
        assertThat(md("   \n\n  ")).isNull();
    }

    // ---------------------------------------------------------------- limits

    @Test
    void aHugeDocumentIsLeftAsText() {
        assertThat(md("word ".repeat(Markdown.MAX_CHARS / 5 + 10))).isNull();
        assertThat(md("word ".repeat(1000))).isNotNull();
    }

    @Test
    void tooManyNodesOrTooMuchNestingIsLeftAsText() {
        assertThat(md("- a\n".repeat(40_000))).as("40,000 list items").isNull();
        assertThat(md("- a\n".repeat(2_000))).isNotNull();
        assertThat(md("> ".repeat(100) + "x")).as("100 levels of quote").isNull();
        StringBuilder nested = new StringBuilder();
        for (int i = 0; i < 60; i++) nested.append("  ".repeat(i)).append("- item\n");
        assertThat(md(nested.toString())).as("60 levels of list").isNull();
        assertThat(md("> ".repeat(8) + "x")).isNotNull();
    }

    @Test
    void hostileMarkdownFinishesQuickly() {
        for (String hostile : new String[] { "*a ".repeat(20_000), "[a](".repeat(20_000), "[".repeat(50_000), "`".repeat(50_000), "<".repeat(50_000), "|a".repeat(20_000) + "\n" + "|-".repeat(20_000),
                "![".repeat(20_000), "_a".repeat(40_000), "&#x;".repeat(30_000) }) {
            long t0 = System.nanoTime();
            md(hostile); // the result may be a document or nothing; it must not hang
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).as(hostile.substring(0, 6)).isLessThan(Duration.ofSeconds(5));
        }
    }

    // ---------------------------------------------------------------- csv and tsv

    private JsonNode csv(String output) { return run("cat data.csv", output); }

    @Test
    void csvBecomesATableWithNumbersWhereEveryValueIsANumber() {
        JsonNode ds = csv("name,qty,price,note\nbolt,3,0.25,\"a, b\"\nnut,10,1.5,plain\n");
        assertThat(ds.get("kind").asString()).isEqualTo("table");
        assertThat(ds.get("view").get("type").asString()).isEqualTo("table");
        assertThat(ds.get("sortable").asBoolean()).isTrue();
        assertThat(ds.get("columns")).extracting(c -> c.get("name").asString() + ":" + c.get("type").asString()).containsExactly("name:string", "qty:number", "price:number", "note:string");
        assertThat(ds.get("rows").get(0).get("qty").isNumber()).isTrue();
        assertThat(ds.get("rows").get(1).get("qty").asLong()).isEqualTo(10);
        assertThat(ds.get("rows").get(0).get("price").asDouble()).isEqualTo(0.25);
        assertThat(ds.get("rows").get(0).get("note").asString()).isEqualTo("a, b");
    }

    @Test
    void csvQuotingNewlinesAndLineEndings() {
        JsonNode ds = csv("a,b\r\n\"say \"\"hi\"\"\",\"two\nlines\"\r\n\r\nx,y\r\n");
        assertThat(ds.get("rows")).hasSize(2);
        assertThat(ds.get("rows").get(0).get("a").asString()).isEqualTo("say \"hi\"");
        assertThat(ds.get("rows").get(0).get("b").asString()).isEqualTo("two\nlines");
        assertThat(ds.get("rows").get(1).get("a").asString()).isEqualTo("x");
    }

    @Test
    void csvNamesBlankAndRepeatedHeadersAndKeepsMixedColumnsAsText() {
        JsonNode ds = csv("id,,id,mixed\n1,a,2,5\n3,b,4,five\n");
        assertThat(ds.get("columns")).extracting(c -> c.get("name").asString()).containsExactly("id", "Column 2", "id (2)", "mixed");
        assertThat(ds.get("columns").get(0).get("type").asString()).isEqualTo("number");
        assertThat(ds.get("columns").get(3).get("type").asString()).isEqualTo("string");
        assertThat(ds.get("rows").get(0).get("mixed").asString()).isEqualTo("5");
    }

    @Test
    void outputThatIsNotConsistentCsvIsLeftAsText() {
        assertThat(csv("a,b\n1,2\n3\n")).as("a short row").isNull();
        assertThat(csv("a,b\n1,2,3\n")).as("a long row").isNull();
        assertThat(csv("a,b\n")).as("a header and nothing else").isNull();
        assertThat(csv("just text\nmore text\n")).as("one column").isNull();
        assertThat(csv("a,b\n\"1,2\n")).as("a quote never closed").isNull();
        assertThat(csv("a,b\n\"x\"y,2\n")).as("text after a closing quote").isNull();
        assertThat(csv("")).isNull();
    }

    @Test
    void csvLimitsRowsAndColumns() {
        StringBuilder rows = new StringBuilder("a,b\n");
        for (int i = 0; i < 5001; i++) rows.append(i).append(",x\n");
        assertThat(csv(rows.toString())).isNull();
        StringBuilder ok = new StringBuilder("a,b\n");
        for (int i = 0; i < 4000; i++) ok.append(i).append(",x\n");
        assertThat(csv(ok.toString())).isNotNull();
        String wide = String.join(",", java.util.Collections.nCopies(101, "c")) + "\n" + String.join(",", java.util.Collections.nCopies(101, "1")) + "\n";
        assertThat(csv(wide)).isNull();
    }

    @Test
    void tsvUsesTabs() {
        JsonNode ds = run("cat data.tsv", "name\tqty\nbolt, nut\t3\n");
        assertThat(ds.get("rows").get(0).get("name").asString()).isEqualTo("bolt, nut");
        assertThat(ds.get("rows").get(0).get("qty").asLong()).isEqualTo(3);
    }

    // ---------------------------------------------------------------- json files

    private JsonNode json(String output) { return run("cat x.json", output); }

    @Test
    void jsonOfAnyShapeBecomesATree() {
        JsonNode ds = json("{\"name\":\"x\",\"n\":3,\"ok\":true,\"nothing\":null,\"scripts\":{\"build\":\"mvn\",\"test\":\"mvn test\"},\"files\":[\"a\",{\"k\":1}]}");
        JsonNode roots = ds.get("roots");
        assertThat(roots).extracting(n -> n.get("label").asString()).containsExactly("name", "n", "ok", "nothing", "scripts", "files");
        assertThat(roots.get(0).get("detail").asString()).isEqualTo("x");
        assertThat(roots.get(1).get("detail").asString()).isEqualTo("3");
        assertThat(roots.get(2).get("detail").asString()).isEqualTo("true");
        assertThat(roots.get(3).get("detail").asString()).isEqualTo("null");
        assertThat(roots.get(4).get("detail").asString()).isEqualTo("{2}");
        assertThat(roots.get(4).get("children")).extracting(n -> n.get("label").asString()).containsExactly("build", "test");
        assertThat(roots.get(5).get("detail").asString()).isEqualTo("[2]");
        assertThat(roots.get(5).get("children").get(1).get("label").asString()).isEqualTo("[1]");
        assertThat(roots.get(5).get("children").get(1).get("children").get(0).get("label").asString()).isEqualTo("k");
        assertThat(json("[1,2,3]").get("roots")).extracting(n -> n.get("label").asString()).containsExactly("[0]", "[1]", "[2]");
    }

    @Test
    void jsonThatIsNotATreeIsLeftAsText() {
        assertThat(json("42")).isNull();
        assertThat(json("\"text\"")).isNull();
        assertThat(json("{}")).isNull();
        assertThat(json("[]")).isNull();
        assertThat(json("{\"a\": ")).isNull();
        assertThat(json("not json")).isNull();
    }

    @Test
    void jsonTreeLimitsSizeAndDepthAndLongValues() {
        StringBuilder wide = new StringBuilder("[");
        for (int i = 0; i < 5001; i++) wide.append(i == 0 ? "" : ",").append(i);
        assertThat(json(wide + "]")).isNull();
        assertThat(json("[" + "[".repeat(30) + "]".repeat(30) + "]")).as("30 levels").isNull();
        JsonNode longText = json("{\"k\":\"" + "x".repeat(500) + "\"}");
        assertThat(longText.get("roots").get(0).get("detail").asString()).hasSize(201).endsWith("…");
    }

    // ---------------------------------------------------------------- /render

    @Test
    void renderAsRunsTheNamedRecipeOnAnyOutput() {
        assertThat(visual.knows("md")).isTrue();
        assertThat(visual.renderNames()).containsExactly("csv", "json", "markdown", "md", "tsv");
        JsonNode doc = visual.visualiseAs("curl -s https://example.org/README", "# Hi\n\ntext\n", "md");
        assertThat(doc.get("adapter").asString()).isEqualTo("markdown");
        assertThat(doc.get("source").asString()).isEqualTo("curl -s https://example.org/README");
        assertThat(visual.visualiseAs("whatever", "a,b\n1,2\n", "csv").get("kind").asString()).isEqualTo("table");
        assertThat(visual.visualiseAs("whatever", "{\"a\":1}", "json").get("kind").asString()).isEqualTo("tree");
        assertThat(visual.visualiseAs("whatever", "a\tb\n1\t2\n", "tsv").get("rows")).hasSize(1);
    }

    @Test
    void renderAsRefusesUnknownNamesAndOutputThatDoesNotFit() {
        assertThat(visual.knows("df")).as("a recipe id is not a /render name").isFalse();
        assertThat(visual.knows("nope")).isFalse();
        assertThat(visual.knows(null)).isFalse();
        assertThat(visual.visualiseAs("x", "# Hi", "nope")).isNull();
        assertThat(visual.visualiseAs("x", "just some words", "csv")).isNull();
        assertThat(visual.visualiseAs("x", "not json", "json")).isNull();
        assertThat(visual.visualiseAs("x", "", "md")).isNull();
        assertThat(visual.visualiseAs("x", "a".repeat(Visualiser.MAX_OUTPUT + 1), "md")).isNull();
    }

    // ---------------------------------------------------------------- recipe checks

    private static void assertBad(String steps, String view, String as, String reason) {
        String json = "{\"id\":\"t\",\"match\":{\"command\":\"^t\"" + as + "},\"steps\":[" + steps + "],\"view\":" + view + "}";
        assertThatThrownBy(() -> Recipe.parse(json)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(reason);
    }

    @Test
    void theNewStepsAndOptionsAreChecked() {
        String doc = "{\"type\":\"document\"}";
        assertBad("{\"document\":{\"format\":\"html\"}}", doc, "", "unknown format \"html\"");
        assertBad("{\"document\":{}}", doc, "", "missing \"format\"");
        assertBad("{\"document\":{\"format\":\"markdown\",\"extra\":1}}", doc, "", "unknown option \"extra\"");
        assertBad("{\"csv\":{\"delimiter\":\"::\"}}", "{\"type\":\"table\"}", "", "\"delimiter\" must be");
        assertBad("{\"csv\":{\"header\":\"yes\"}}", "{\"type\":\"table\"}", "", "must be true or false");
        assertBad("{\"document\":{\"format\":\"markdown\"}}", "{\"type\":\"document\",\"x\":1}", "", "unknown option \"x\"");
        assertBad("{\"document\":{\"format\":\"markdown\"}}", doc, ",\"as\":\"md\"", "must be a list");
        assertBad("{\"document\":{\"format\":\"markdown\"}}", doc, ",\"as\":[\"Not Ok\"]", "lower case letters and digits");
        assertBad("{\"document\":{\"format\":\"markdown\"}}", doc, ",\"as\":[3]", "lower case letters and digits");
        // A document needs the document view, and the document view needs a document.
        Recipe wrongView = Recipe.parse("{\"id\":\"t\",\"match\":{\"command\":\"^t\"},\"steps\":[{\"document\":{\"format\":\"markdown\"}}],\"view\":{\"type\":\"table\"}}");
        assertThat(wrongView.run("t", "# x")).isNull();
        Recipe tableAsDoc = Recipe.parse("{\"id\":\"t\",\"match\":{\"command\":\"^t\"},\"steps\":[{\"csv\":{}}],\"view\":{\"type\":\"document\"}}");
        assertThat(tableAsDoc.run("t", "a,b\n1,2\n")).isNull();
    }

    @Test
    void csvWithoutAHeaderNamesItsColumns() {
        Recipe r = Recipe.parse("{\"id\":\"t\",\"match\":{\"command\":\"^t\"},\"steps\":[{\"csv\":{\"header\":false,\"numbers\":false}}],\"view\":{\"type\":\"table\"}}");
        JsonNode ds = r.run("t", "1,2\n3,4\n");
        assertThat(ds.get("columns")).extracting(c -> c.get("name").asString()).containsExactly("Column 1", "Column 2");
        assertThat(ds.get("rows")).hasSize(2);
        assertThat(ds.get("rows").get(0).get("Column 1").asString()).isEqualTo("1");
    }
}
