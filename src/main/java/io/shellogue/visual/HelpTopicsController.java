package io.shellogue.visual;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.JsonNode;

/**
 * Shellogue's own help, written as markdown in {@code src/main/resources/help/} (one file per topic) and drawn by the page
 * like any other markdown document. The server turns it into the same data a {@code cat README.md} gives, so the help
 * looks like the rest of the application and links between pages are {@code help:topic} links. Nothing here touches a host,
 * so it works for every signed-in user and every conversation.
 */
@RestController
class HelpTopicsController {

    static final Pattern TOPIC = Pattern.compile("[a-z0-9][a-z0-9-]{0,39}");

    record Topic(String id, String title, String markdown) { }

    private final Visualiser visual;
    private final Map<String, Topic> topics = new LinkedHashMap<>();
    private final Map<String, JsonNode> drawn = new ConcurrentHashMap<>();

    HelpTopicsController(Visualiser visual) throws IOException {
        this.visual = visual;
        Resource[] files = new PathMatchingResourcePatternResolver(getClass().getClassLoader()).getResources("classpath:help/*.md");
        List<Topic> found = new ArrayList<>();
        for (Resource r : files) {
            String name = r.getFilename();
            if (name == null || !name.endsWith(".md")) continue;
            String id = name.substring(0, name.length() - 3);
            if (!TOPIC.matcher(id).matches()) continue;
            String text = new String(r.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            found.add(new Topic(id, titleOf(text, id), text));
        }
        found.sort((a, b) -> a.id().equals("index") ? -1 : b.id().equals("index") ? 1 : a.id().compareTo(b.id()));
        for (Topic t : found) topics.put(t.id(), t);
    }

    /** The first heading of the page, without its marks. */
    static String titleOf(String markdown, String fallback) {
        for (String line : markdown.split("\n", 20)) {
            if (line.startsWith("# ")) return line.substring(2).strip();
        }
        return fallback;
    }

    @GetMapping("/api/help/topics")
    Map<String, Object> list() {
        return Map.of("topics", topics.values().stream().map(t -> Map.of("topic", t.id(), "title", t.title())).toList());
    }

    @GetMapping("/api/help/topics/{topic}")
    ResponseEntity<Map<String, Object>> page(@PathVariable String topic) {
        Topic t = TOPIC.matcher(topic).matches() ? topics.get(topic) : null;
        if (t == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                    "message", "There is no help page called \"" + (topic.length() > 40 ? topic.substring(0, 40) : topic) + "\".",
                    "topics", topics.keySet()));
        }
        JsonNode dataset = drawn.computeIfAbsent(t.id(), id -> visual.visualise("cat " + id + ".md", OutputSanitizer.clean(t.markdown())));
        if (dataset == null) return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("message", "That help page could not be drawn."));
        return ResponseEntity.ok(Map.of("topic", t.id(), "title", t.title(), "dataset", dataset));
    }
}
