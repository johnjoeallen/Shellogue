package io.shellogue.ssh;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** An administrator's key pair for reaching hosts' management accounts. The private key is encrypted at rest. */
@Entity
@Table(name = "admin_key")
public class AdminKey {
    @Id @Column(name = "user_id") private UUID userId;
    @Column(name = "public_key", nullable = false) private String publicKey;
    @Column(name = "private_key", nullable = false) private String privateKey;
    @Column(name = "created_at", nullable = false) private Instant createdAt = Instant.now();

    protected AdminKey() { }
    public AdminKey(UUID userId, String publicKey, String privateKey) {
        this.userId = userId;
        this.publicKey = publicKey;
        this.privateKey = privateKey;
    }

    public String publicKey() { return publicKey; }
    public String privateKey() { return privateKey; }
}
