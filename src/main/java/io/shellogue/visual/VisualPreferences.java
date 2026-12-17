package io.shellogue.visual;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * A user's chosen view (table or chart) for the output of each recipe. At most one row per recipe, and only for
 * recipes that exist, so the table cannot be filled with anything a user makes up.
 */
@Service
class VisualPreferences {

    static final java.util.Set<String> VIEWS = java.util.Set.of("table", "chart");

    private final JdbcTemplate jdbc;

    VisualPreferences(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    Map<String, String> forUser(String username) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.query("select p.recipe, p.view from visual_preference p join app_user u on u.id = p.user_id "
                + "where lower(u.username) = lower(?) order by p.recipe", rs -> { out.put(rs.getString(1), rs.getString(2)); }, username);
        return out;
    }

    void set(String username, String recipe, String view) {
        jdbc.update("insert into visual_preference (user_id, recipe, view) select id, ?, ? from app_user where lower(username) = lower(?) "
                + "on conflict (user_id, recipe) do update set view = excluded.view, updated_at = now()", recipe, view, username);
    }

    /** Forgets one recipe's choice, or all of them when {@code recipe} is null. */
    int clear(String username, String recipe) {
        return jdbc.update("delete from visual_preference where user_id = (select id from app_user where lower(username) = lower(?)) "
                + "and (?::text is null or recipe = ?)", username, recipe, recipe);
    }
}
