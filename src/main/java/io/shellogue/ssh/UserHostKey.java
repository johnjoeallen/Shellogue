package io.shellogue.ssh;

import java.io.Serializable;
import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

@Entity
@Table(name = "user_host_key")
public class UserHostKey {

    @Embeddable
    public record Key(@Column(name = "host_id") UUID hostId, @Column(name = "user_id") UUID userId) implements Serializable { }

    @EmbeddedId private Key id;
    @Column(name = "public_key", nullable = false) private String publicKey;
    @Column(name = "private_key", nullable = false) private String privateKey;
    @Column(name = "created_at", nullable = false) private Instant createdAt = Instant.now();

    protected UserHostKey() { }
    public UserHostKey(UUID hostId, UUID userId, String publicKey, String privateKey) {
        this.id = new Key(hostId, userId);
        this.publicKey = publicKey;
        this.privateKey = privateKey;
    }

    public String publicKey() { return publicKey; }
    public String privateKey() { return privateKey; }
}
