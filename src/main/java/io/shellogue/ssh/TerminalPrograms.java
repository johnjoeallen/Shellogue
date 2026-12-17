package io.shellogue.ssh;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Programs that have been seen to need a terminal on a host. See V8. */
@Component
public class TerminalPrograms {

    public record Entry(UUID id, UUID hostId, String hostName, String program, String evidence, int hits, Instant firstSeen, Instant lastSeen) { }

    private final JdbcClient jdbc;

    TerminalPrograms(JdbcClient jdbc) { this.jdbc = jdbc; }

    public boolean known(UUID hostId, String program) {
        return jdbc.sql("select count(*) from terminal_program where host_id = ? and program = ?")
                .params(hostId, program).query(Integer.class).single() > 0;
    }

    /** Records that this program needed a terminal. Returns true the first time it is seen on this host. */
    public boolean learn(UUID hostId, String program, String evidence) {
        return jdbc.sql("""
                insert into terminal_program (host_id, program, evidence) values (?, ?, ?)
                on conflict (host_id, program) do update set hits = terminal_program.hits + 1, last_seen = now(), evidence = excluded.evidence
                returning (xmax = 0)""")
                .params(hostId, program, evidence).query(Boolean.class).single();
    }

    public List<Entry> all() {
        return jdbc.sql("""
                select t.id, t.host_id, h.name, t.program, t.evidence, t.hits, t.first_seen, t.last_seen
                from terminal_program t join host h on h.id = t.host_id order by h.name, t.program""")
                .query((rs, n) -> new Entry(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getInt(6), rs.getTimestamp(7).toInstant(), rs.getTimestamp(8).toInstant()))
                .list();
    }

    public boolean remove(UUID id) {
        return jdbc.sql("delete from terminal_program where id = ?").param(id).update() > 0;
    }
}
