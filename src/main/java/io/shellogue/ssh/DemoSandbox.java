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

/** A sandbox a visitor has been given. The container is on the sandbox VM and may already be gone. */
@Entity
@Table(name = "demo_sandbox")
public class DemoSandbox {

    @Embeddable
    public record Key(@Column(name = "user_id") UUID userId, @Column(name = "image_key") String imageKey) implements Serializable {
        public Key { Objects.requireNonNull(userId); Objects.requireNonNull(imageKey); }
    }

    @EmbeddedId private Key id;
    @Column(name = "host_id", nullable = false) private UUID hostId;
    @Column(name = "created_at", nullable = false) private Instant createdAt = Instant.now();
    @Column(name = "last_used", nullable = false) private Instant lastUsed = Instant.now();

    protected DemoSandbox() { }
    public DemoSandbox(UUID userId, String imageKey, UUID hostId) {
        this.id = new Key(userId, imageKey);
        this.hostId = hostId;
    }

    public Key id() { return id; }
    public UUID hostId() { return hostId; }
    public Instant lastUsed() { return lastUsed; }
    public void touch() { this.lastUsed = Instant.now(); }
    public void moveTo(UUID hostId) { this.hostId = hostId; }
}
