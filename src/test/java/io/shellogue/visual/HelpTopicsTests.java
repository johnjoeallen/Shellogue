package io.shellogue.visual;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import tools.jackson.databind.JsonNode;

/**
 * Shellogue's own help: every page draws, every link goes somewhere, and every slash command has a page and a line in the
 * full help, so adding a command without documenting it fails here.
 */
class HelpTopicsTests {

    static final Path HELP = Path.of("src", "main", "resources", "help");
    static final Path COMMANDS_JS = Path.of("src", "main", "resources", "static", "js", "commands.js");

    final Visualiser visual = new Visualiser(new RecipeRegistry(""));

    HelpTopicsController controller() throws IOException { return new HelpTopicsController(visual); }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<Map<String, Object>> r) { return r.getBody(); }

    private static List<String> commandNames() throws IOException {
        List<String> names = new ArrayList<>();
        Matcher m = Pattern.compile("\\{ name: '([a-z]+)'").matcher(Files.readString(COMMANDS_JS));
        while (m.find()) names.add(m.group(1));
        return names;
    }

    private static void collectLinks(JsonNode n, List<String> out) {
        if (n == null) return;
        if (n.isObject()) {
            if (n.has("t") && "link".equals(n.get("t").asString()) && n.has("url")) out.add(n.get("url").asString());
            n.properties().forEach(e -> collectLinks(e.getValue(), out));
        } else if (n.isArray()) {
            for (JsonNode x : n) collectLinks(x, out);
        }
    }

    @Test
    void everyCommandHasAPageAndIsListedInTheFullHelp() throws IOException {
        List<String> commands = commandNames();
        assertThat(commands).as("commands found in commands.js").hasSizeGreaterThan(20).contains("help", "images", "visual");
        String index = Files.readString(HELP.resolve("index.md"));
        for (String c : commands) {
            assertThat(HELP.resolve(c + ".md")).as("a help page for /" + c).exists();
            assertThat(index).as("/" + c + " in the full help").contains("(help:" + c + ")");
        }
    }

    @Test
    void everyPageDrawsAsADocumentWithATitle() throws IOException {
        HelpTopicsController c = controller();
        List<Map<String, String>> topics = (List<Map<String, String>>) c.list().get("topics");
        assertThat(topics).hasSizeGreaterThan(30);
        assertThat(topics.get(0).get("topic")).as("the full page comes first").isEqualTo("index");
        for (Map<String, String> t : topics) {
            ResponseEntity<Map<String, Object>> r = c.page(t.get("topic"));
            assertThat(r.getStatusCode()).as(t.get("topic")).isEqualTo(HttpStatus.OK);
            JsonNode ds = (JsonNode) body(r).get("dataset");
            assertThat(ds.get("kind").asString()).as(t.get("topic")).isEqualTo("document");
            assertThat(ds.get("blocks").size()).as(t.get("topic")).isGreaterThan(1);
            assertThat(t.get("title")).as(t.get("topic")).isNotBlank();
        }
    }

    @Test
    void everyHelpLinkNamesAPageThatExistsAndNoPageLinksToTheOutsideWorld() throws IOException {
        HelpTopicsController c = controller();
        List<Map<String, String>> topics = (List<Map<String, String>>) c.list().get("topics");
        List<String> ids = topics.stream().map(t -> t.get("topic")).toList();
        int links = 0;
        for (String id : ids) {
            List<String> found = new ArrayList<>();
            collectLinks((JsonNode) body(c.page(id)).get("dataset"), found);
            for (String url : found) {
                links++;
                assertThat(url).as("link in " + id).startsWith("help:");
                assertThat(ids).as("target of " + url + " in " + id).contains(url.substring("help:".length()));
            }
        }
        assertThat(links).isGreaterThan(100);
    }

    @Test
    void theCommandTableInTheFullHelpHasARowForEveryCommand() throws IOException {
        JsonNode ds = (JsonNode) body(controller().page("index")).get("dataset");
        JsonNode last = null;
        for (JsonNode b : ds.get("blocks")) if (b.get("t").asString().equals("table")) last = b;
        assertThat(last).isNotNull();
        assertThat(last.get("rows").size()).as("the pipes in /info and /render are escaped, so no row is split").isEqualTo(commandNames().size());
        for (JsonNode row : last.get("rows")) assertThat(row.size()).isEqualTo(2);
    }

    @Test
    void anUnknownOrMalformedTopicIsRefusedAndTheKnownOnesAreOffered() throws IOException {
        HelpTopicsController c = controller();
        for (String bad : new String[] {"nope", "Visual", "../etc/passwd", "a".repeat(80), "has space", ""}) {
            ResponseEntity<Map<String, Object>> r = c.page(bad);
            assertThat(r.getStatusCode()).as(bad).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(body(r).get("message").toString()).contains("no help page");
            assertThat(((java.util.Collection<?>) body(r).get("topics")).stream().map(Object::toString).toList()).contains("visual", "index");
        }
    }

    @Test
    void helpLinksInAnyMarkdownOnlyEverNameATopic() {
        JsonNode ds = visual.visualise("cat a.md", "[ok](help:visual) [bad](help:Visual) [bad2](help:../x) [bad3](help:) [bad4](help:a b) [web](https://example.org/x) [js](javascript:alert(1))");
        List<String> urls = new ArrayList<>();
        collectLinks(ds, urls);
        assertThat(urls).containsExactly("help:visual", "https://example.org/x");
    }
}
