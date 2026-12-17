package io.shellogue.visual;

import org.springframework.stereotype.Service;

import tools.jackson.databind.node.ObjectNode;

/** Turns a command's output into a dataset the page can draw, if a recipe fits; otherwise nothing, and the raw text is shown. */
@Service
public class Visualiser {

    /** Longer output is not parsed: the page keeps no more than this either. */
    public static final int MAX_OUTPUT = 1024 * 1024;

    private final RecipeRegistry registry;

    Visualiser(RecipeRegistry registry) { this.registry = registry; }

    /** True if {@code as} is a name /render accepts. */
    public boolean knows(String as) { return as != null && registry.named(as) != null; }

    /** The names /render accepts. */
    public java.util.List<String> renderNames() { return registry.renderNames(); }

    /**
     * The dataset for output the user says is of a given kind (/render md): the recipe by that name is run on it whatever
     * command produced it. Null if the name is unknown or the output does not fit.
     */
    public ObjectNode visualiseAs(String command, String output, String as) {
        if (command == null || output == null || output.isBlank() || output.length() > MAX_OUTPUT) return null;
        Recipe r = registry.named(as);
        return r == null ? null : r.run(command, output);
    }

    /** {@code output} must already be sanitised (see {@link OutputSanitizer}). Returns null when no recipe fits. */
    public ObjectNode visualise(String command, String output) {
        if (command == null || output == null || output.isBlank() || output.length() > MAX_OUTPUT) return null;
        for (Recipe r : registry.all()) {
            if (!r.applies(command, output)) continue;
            ObjectNode ds = r.run(command, output);
            if (ds != null) return ds;
        }
        return null;
    }
}
