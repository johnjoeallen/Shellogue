package io.shellogue.ssh;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

/** An administrator's decision that a Shellogue user may connect to a host as one particular account. */
@Entity
@Table(name = "host_access")
public class HostAccess {

    @Embeddable
    public record Key(@Column(name = "host_id") UUID hostId, @Column(name = "user_id") UUID userId, @Column(name = "account") String account) implements Serializable {
        public Key { Objects.requireNonNull(hostId); Objects.requireNonNull(userId); Objects.requireNonNull(account); }
    }

    @EmbeddedId private Key id;
    @Column(name = "granted_at", nullable = false) private Instant grantedAt = Instant.now();

    protected HostAccess() { }
    public HostAccess(UUID hostId, UUID userId, String account) { this.id = new Key(hostId, userId, account); }
    public Key id() { return id; }
}
