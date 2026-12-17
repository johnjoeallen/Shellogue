package io.shellogue.visual;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

/**
 * Loads the recipes: the ones shipped in {@code visualisers/*.json}, and any in the directory named by
 * {@code shellogue.visual.recipes-dir}. A recipe in that directory replaces a shipped one with the same id and is tried
 * first. Files are tried in name order and the first recipe that produces a dataset wins. A recipe that does not load
 * stops the application starting, with the file name and the reason.
 */
@Component
public class RecipeRegistry {

    private static final Logger log = LoggerFactory.getLogger(RecipeRegistry.class);

    private final List<Recipe> recipes;

    RecipeRegistry(@Value("${shellogue.visual.recipes-dir:}") String dir) {
        List<Recipe> site = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        if (!dir.isBlank()) {
            try (Stream<Path> files = Files.list(Path.of(dir))) {
                for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".json")).sorted(Comparator.comparing(Path::toString)).toList()) {
                    site.add(read(f.toString(), Files.readString(f, StandardCharsets.UTF_8), ids));
                }
            } catch (IOException e) {
                throw new IllegalStateException("cannot read the visualisation recipes in " + dir + ": " + e.getMessage(), e);
            }
        }
        List<Recipe> all = new ArrayList<>(site);
        try {
            Resource[] shipped = new PathMatchingResourcePatternResolver().getResources("classpath*:visualisers/*.json");
            List<Resource> sorted = new ArrayList<>(List.of(shipped));
            sorted.sort(Comparator.comparing(r -> String.valueOf(r.getFilename())));
            for (Resource r : sorted) {
                try (InputStream in = r.getInputStream()) {
                    String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    Recipe recipe = read("visualisers/" + r.getFilename(), text, new HashSet<>());
                    if (ids.add(recipe.id())) all.add(recipe); // a site recipe with the same id replaces it
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot read the shipped visualisation recipes: " + e.getMessage(), e);
        }
        this.recipes = List.copyOf(all);
        log.info("Visualisation recipes: {}", recipes.stream().map(Recipe::id).toList());
    }

    private static Recipe read(String where, String text, Set<String> ids) {
        try {
            Recipe r = Recipe.parse(text);
            if (!ids.add(r.id())) throw new IllegalArgumentException("another recipe already has the id \"" + r.id() + "\"");
            return r;
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("visualisation recipe " + where + " is not valid: " + e.getMessage(), e);
        }
    }

    List<Recipe> all() { return recipes; }

    /** The recipe a /render name asks for, or null. */
    Recipe named(String name) {
        for (Recipe r : recipes) if (r.answersTo(name)) return r;
        return null;
    }

    /** Every name /render accepts, sorted. */
    public List<String> renderNames() {
        return recipes.stream().flatMap(r -> r.names().stream()).distinct().sorted().toList();
    }

    public List<String> ids() { return recipes.stream().map(Recipe::id).toList(); }
}
