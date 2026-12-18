package io.shellogue.visual;

import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

/** What flows between the steps of a recipe. */
sealed interface Data {

    /** Raw command output. */
    record Text(String value) implements Data { }

    /** Parsed JSON. */
    record Json(JsonNode node) implements Data { }

    /** A column. {@code type} is "string" or "number" (null: worked out from the values); {@code unit} is "bytes", "percent" or null. */
    record Col(String name, String type, String unit) { }

    /** Values are strings until a convert step makes them numbers. */
    record Table(List<Col> columns, List<Map<String, Object>> rows) implements Data {
        Col column(String name) {
            return columns.stream().filter(c -> c.name().equals(name)).findFirst().orElse(null);
        }
    }

    /** {@code share} (0 to 1, or null) is how big the node is next to its siblings' scale, drawn as a bar by the page. */
    record Node(String label, String detail, List<Node> children, Double share) {
        Node(String label, String detail, List<Node> children) { this(label, detail, children, null); }
    }

    record Tree(List<Node> roots) implements Data { }

    /** A formatted document: {@code format} says how it was written ("markdown"), {@code blocks} is the plain-data tree built from it. */
    record Doc(String format, ArrayNode blocks) implements Data { }
}
