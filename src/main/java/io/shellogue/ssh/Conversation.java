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
    @Column(nullable = false) private String account;
    @Column(nullable = false) private String title;
    @Column(name = "created_at", nullable = false) private Instant createdAt = Instant.now();

    protected Conversation() { }
    public Conversation(UUID userId, UUID hostId, String account, String title) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.hostId = hostId;
        this.account = account;
        this.title = title;
    }

    public UUID id() { return id; }
    public UUID userId() { return userId; }
    public UUID hostId() { return hostId; }
    public String account() { return account; }
    public String title() { return title; }

    /** Gives the chat a new name; the caller has already checked it (see {@link ShellApiController}). */
    public void rename(String newTitle) { this.title = newTitle; }
}
