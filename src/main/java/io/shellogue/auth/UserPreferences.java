package io.shellogue.auth;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * A user's own on/off switches. Three fixed names, each true, false or never chosen (absent). Nothing a user sends is
 * written as a column name: only these names are known, so the table cannot be made to hold anything else.
 */
@Service
public class UserPreferences {

    /** The switches, and the column each is kept in. */
    static final Map<String, String> COLUMNS = Map.of("visual", "visual", "aiOn", "ai_on", "aiShell", "ai_shell");

    private final JdbcTemplate jdbc;

    UserPreferences(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** What the user has chosen; a switch they never chose is not in the map. */
    public Map<String, Boolean> forUser(String username) {
        Map<String, Boolean> out = new LinkedHashMap<>();
        jdbc.query("select p.visual, p.ai_on, p.ai_shell from user_preference p join app_user u on u.id = p.user_id where lower(u.username) = lower(?)", rs -> {
            for (String name : List.of("visual", "aiOn", "aiShell")) {
                boolean v = rs.getBoolean(COLUMNS.get(name));
                if (!rs.wasNull()) out.put(name, v);
            }
        }, username);
        return out;
    }

    /** Sets the named switches and leaves the others as they were. The names must be known: the caller checks. */
    public void set(String username, Map<String, Boolean> changes) {
        for (String name : changes.keySet()) if (!COLUMNS.containsKey(name)) throw new IllegalArgumentException("unknown preference " + name);
        Boolean visual = changes.get("visual"), aiOn = changes.get("aiOn"), aiShell = changes.get("aiShell");
        jdbc.update("insert into user_preference (user_id, visual, ai_on, ai_shell) select id, ?, ?, ? from app_user where lower(username) = lower(?) "
                + "on conflict (user_id) do update set visual = coalesce(?, user_preference.visual), ai_on = coalesce(?, user_preference.ai_on), "
                + "ai_shell = coalesce(?, user_preference.ai_shell), updated_at = now()", visual, aiOn, aiShell, username, visual, aiOn, aiShell);
    }
}
