package io.shellogue.ssh;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import io.shellogue.ai.Redactor;

/**
 * What happened in each chat, kept so the chat can be shown again after a restart or a new sign-in. It records commands,
 * their output and exit status, and the questions put to the AI assistant with its answers. It never restores the shell:
 * working directory, variables and anything running are gone with the old process, and the page says so.
 *
 * <p>Output is redacted before it is stored and cut to {@link #OUTPUT_LIMIT} bytes a command; a chat keeps at most
 * {@link #CHAT_LIMIT} bytes (the oldest entries go first); entries are removed after the retention period. Demo accounts
 * are never stored. {@code shellogue.transcript.retention-days=0} turns it all off.
 */
@Service
public class Transcript {

    private static final Logger log = LoggerFactory.getLogger(Transcript.class);
    public static final int OUTPUT_LIMIT = 64 * 1024;
    public static final int CHAT_LIMIT = 2 * 1024 * 1024;

    public record Entry(long id, String kind, String command, String output, boolean truncated, Integer exit, String cwd,
                        Long durationMs, String question, String answer, String commands, long at) { }

    private final JdbcTemplate jdbc;
    private final int retentionDays;

    Transcript(JdbcTemplate jdbc, @Value("${shellogue.transcript.retention-days:30}") int retentionDays) {
        this.jdbc = jdbc;
        this.retentionDays = retentionDays;
    }

    public boolean enabled() { return retentionDays > 0; }

    public int retentionDays() { return retentionDays; }

    /** Records a finished command. Never throws: losing a history entry must not fail the command. */
    public void recordCommand(UUID conversation, String command, String output, int exit, String cwd, long millis) {
        if (!enabled()) return;
        try {
            if (!storable(conversation)) return;
            String clean = Redactor.clean(output == null ? "" : output);
            boolean cut = false;
            if (size(clean) > OUTPUT_LIMIT) { clean = keepEnd(clean, OUTPUT_LIMIT); cut = true; }
            insert(conversation, "command", Redactor.clean(command), clean, cut, exit, cwd, millis, null, null, null);
        } catch (RuntimeException e) {
            log.debug("transcript entry not stored: {}", e.toString());
        }
    }

    /** Records a question and its answer, if the chat is the user's. */
    public void recordAi(String user, UUID conversation, String question, String answer, List<String> commands) {
        if (!enabled() || conversation == null) return;
        try {
            if (!owns(user, conversation) || !storable(conversation)) return;
            String cmds = String.join("\n", commands == null ? List.of() : commands);
            insert(conversation, "ai", null, null, false, null, null, null, Redactor.clean(question), Redactor.clean(answer), Redactor.clean(cmds));
        } catch (RuntimeException e) {
            log.debug("transcript entry not stored: {}", e.toString());
        }
    }

    public List<Entry> entries(UUID conversation) {
        if (!enabled()) return List.of();
        return jdbc.query("select id, kind, command, output, truncated, exit_code, cwd, duration_ms, question, answer, commands, created_at from chat_entry where conversation_id = ? order by id",
                (rs, n) -> new Entry(rs.getLong("id"), rs.getString("kind"), rs.getString("command"), rs.getString("output"), rs.getBoolean("truncated"),
                        (Integer) rs.getObject("exit_code"), rs.getString("cwd"), (Long) rs.getObject("duration_ms"), rs.getString("question"),
                        rs.getString("answer"), rs.getString("commands"), rs.getTimestamp("created_at").getTime()),
                conversation);
    }

    public void clear(UUID conversation) {
        jdbc.update("delete from chat_entry where conversation_id = ?", conversation);
    }

    @Scheduled(fixedDelayString = "${shellogue.transcript.sweep-interval:1h}", initialDelayString = "1m")
    void sweep() {
        if (!enabled()) return;
        try {
            int n = jdbc.update("delete from chat_entry where created_at < now() - make_interval(days => ?)", retentionDays);
            if (n > 0) log.info("removed {} chat entries older than {} days", n, retentionDays);
        } catch (RuntimeException e) {
            log.warn("chat history sweep failed: {}", e.toString());
        }
    }

    private void insert(UUID conversation, String kind, String command, String output, boolean truncated, Integer exit, String cwd, Long millis,
                        String question, String answer, String commands) {
        int bytes = size(command) + size(output) + size(question) + size(answer) + size(commands);
        jdbc.update("insert into chat_entry (conversation_id, kind, command, output, truncated, exit_code, cwd, duration_ms, question, answer, commands, bytes) values (?,?,?,?,?,?,?,?,?,?,?,?)",
                conversation, kind, command, output, truncated, exit, cwd, millis, question, answer, commands, bytes);
        // Keep the newest entries that fit in the chat's budget; the oldest go first.
        jdbc.update("""
                delete from chat_entry where conversation_id = ? and id in (
                  select id from (select id, sum(bytes) over (order by id desc) as running from chat_entry where conversation_id = ?) t where running > ?)
                """, conversation, conversation, CHAT_LIMIT);
    }

    /** False for a demo account: its machine and everything on it are thrown away, so nothing of it is kept. */
    private boolean storable(UUID conversation) {
        Boolean demo = jdbc.query("select u.demo from conversation c join app_user u on u.id = c.user_id where c.id = ?",
                rs -> rs.next() ? rs.getBoolean(1) : null, conversation);
        return demo != null && !demo;
    }

    private boolean owns(String user, UUID conversation) {
        Integer n = jdbc.queryForObject("select count(*) from conversation c join app_user u on u.id = c.user_id where c.id = ? and lower(u.username) = lower(?)", Integer.class, conversation, user);
        return n != null && n > 0;
    }

    private static int size(String s) { return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length; }

    /** The last {@code bytes} bytes of the text, starting on a character boundary. */
    private static String keepEnd(String s, int bytes) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        int from = b.length - bytes;
        while (from < b.length && (b[from] & 0xC0) == 0x80) from++;
        return new String(b, from, b.length - from, StandardCharsets.UTF_8);
    }
}
