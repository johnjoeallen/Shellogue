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

/** An administrator's decision that a user may use a host. */
@Entity
@Table(name = "host_access")
public class HostAccess {

    @Embeddable
    public record Key(@Column(name = "host_id") UUID hostId, @Column(name = "user_id") UUID userId) implements Serializable {
        public Key { Objects.requireNonNull(hostId); Objects.requireNonNull(userId); }
    }

    @EmbeddedId private Key id;
    @Column(name = "granted_at", nullable = false) private Instant grantedAt = Instant.now();

    protected HostAccess() { }
    public HostAccess(UUID hostId, UUID userId) { this.id = new Key(hostId, userId); }
    public Key id() { return id; }
}
