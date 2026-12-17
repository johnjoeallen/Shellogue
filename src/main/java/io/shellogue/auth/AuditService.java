package io.shellogue.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * The audit trail: who did what, from where, and when. Append-only (the database refuses changes) and hash-chained
 * (each row's hash covers the previous one), so tampering shows up in {@link #verify()}. Rows are written in their own
 * transaction, so they are kept even when the action that caused them is rolled back. Nothing secret goes in: never
 * passwords, private keys or tokens.
 */
@Service
public class AuditService {

    static final String GENESIS = "0".repeat(64);
    private static final int MAX_DETAIL = 4000;
    private static final long LOCK = 7_364_219L; // serialises writers so the chain has one order

    public record Event(long seq, Instant at, String actor, String action, String target, String detail, String ip) { }

    public record Verification(boolean ok, long events, Long brokenAt) { }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public AuditService(JdbcTemplate jdbc, PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Records an event from the current web request (its address is taken from the request). */
    public void record(String actor, String action, String target, String detail) {
        record(actor, action, target, detail, currentIp());
    }

    public void record(String actor, String action, String target, String detail, String ip) {
        Instant at = Instant.now().truncatedTo(ChronoUnit.MICROS);
        String a = clean(actor, 100, "system"), act = clean(action, 60, "unknown"), tgt = clean(target, 200, ""),
                d = limit(detail), addr = clean(ip, 60, "");
        tx.executeWithoutResult(status -> {
            jdbc.query("select pg_advisory_xact_lock(?)", rs -> { }, LOCK);
            List<String> last = jdbc.queryForList("select hash from audit_event order by seq desc limit 1", String.class);
            String prev = last.isEmpty() ? GENESIS : last.get(0);
            jdbc.update("insert into audit_event (at, actor, action, target, detail, ip, prev_hash, hash) values (?,?,?,?,?,?,?,?)",
                    java.sql.Timestamp.from(at), a, act, tgt, d, addr, prev, hash(prev, at, a, act, tgt, d, addr));
        });
    }

    /** For login and similar paths, where failing to log must not lock everybody out. */
    public void recordQuietly(String actor, String action, String target, String detail, String ip) {
        try {
            record(actor, action, target, detail, ip);
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(AuditService.class).error("audit write failed for {}", action, e);
        }
    }

    public List<Event> recent(int limit, Long before) {
        int n = Math.min(Math.max(limit, 1), 500);
        String sql = "select seq, at, actor, action, target, detail, ip from audit_event " + (before == null ? "" : "where seq < ? ")
                + "order by seq desc limit " + n;
        var mapper = (org.springframework.jdbc.core.RowMapper<Event>) (rs, i) -> new Event(rs.getLong("seq"),
                rs.getTimestamp("at").toInstant(), rs.getString("actor"), rs.getString("action"), rs.getString("target"),
                rs.getString("detail"), rs.getString("ip"));
        return before == null ? jdbc.query(sql, mapper) : jdbc.query(sql, mapper, before);
    }

    public long count() { return jdbc.queryForObject("select count(*) from audit_event", Long.class); }

    /** Recomputes the whole chain. */
    public Verification verify() {
        long[] seen = {0};
        String[] prev = {GENESIS};
        Long[] broken = {null};
        jdbc.query("select seq, at, actor, action, target, detail, ip, prev_hash, hash from audit_event order by seq", rs -> {
            seen[0]++;
            if (broken[0] != null) return;
            String expected = hash(prev[0], rs.getTimestamp("at").toInstant(), rs.getString("actor"), rs.getString("action"),
                    rs.getString("target"), rs.getString("detail"), rs.getString("ip"));
            if (!rs.getString("prev_hash").equals(prev[0]) || !rs.getString("hash").equals(expected)) broken[0] = rs.getLong("seq");
            prev[0] = rs.getString("hash");
        });
        return new Verification(broken[0] == null, seen[0], broken[0]);
    }

    static String hash(String prev, Instant at, String actor, String action, String target, String detail, String ip) {
        String joined = String.join("\u001f", prev, at.toString(), actor, action, target, detail, ip);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(joined.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String currentIp() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a ? ClientIp.of(a.getRequest()) : "";
    }

    private static String clean(String s, int max, String fallback) {
        if (s == null || s.isBlank()) return fallback;
        String t = s.replaceAll("[\\p{Cntrl}&&[^\\n]]", " ").strip();
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static String limit(String s) {
        if (s == null) return "";
        String t = s.replaceAll("[\\p{Cntrl}&&[^\\n]]", " ");
        return t.length() > MAX_DETAIL ? t.substring(0, MAX_DETAIL) + "… (" + t.length() + " characters, truncated)" : t;
    }
}
