package io.shellogue.ssh;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** A key pair Shellogue holds for itself, such as the one that reaches the sandbox VM. Private half encrypted at rest. */
@Entity
@Table(name = "service_key")
public class ServiceKey {
    @Id private String name;
    @Column(name = "public_key", nullable = false) private String publicKey;
    @Column(name = "private_key", nullable = false) private String privateKey;
    @Column(name = "created_at", nullable = false) private Instant createdAt = Instant.now();

    protected ServiceKey() { }
    public ServiceKey(String name, String publicKey, String privateKey) {
        this.name = name;
        this.publicKey = publicKey;
        this.privateKey = privateKey;
    }

    public String publicKey() { return publicKey; }
    public String privateKey() { return privateKey; }
}
