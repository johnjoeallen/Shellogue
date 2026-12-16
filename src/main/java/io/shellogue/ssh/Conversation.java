package io.shellogue.ssh;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "conversation")
public class Conversation {
    @Id private UUID id;
    @Column(name = "user_id", nullable = false) private UUID userId;
    @Column(name = "host_id", nullable = false) private UUID hostId;
    @Column(nullable = false) private String title;
    @Column(name = "created_at", nullable = false) private Instant createdAt = Instant.now();

    protected Conversation() { }
    public Conversation(UUID userId, UUID hostId, String title) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.hostId = hostId;
        this.title = title;
    }

    public UUID id() { return id; }
    public UUID userId() { return userId; }
    public UUID hostId() { return hostId; }
    public String title() { return title; }
}
