package io.shellogue.ssh;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** A machine an administrator has registered, with its pinned host key. */
@Entity
@Table(name = "host")
public class Host {
    @Id private UUID id;
    @Column(nullable = false) private String name;
    @Column(nullable = false) private String hostname;
    @Column(nullable = false) private int port;
    @Column(name = "management_account") private String managementAccount;
    @Column(name = "host_key", nullable = false) private String hostKey;
    @Column(name = "host_key_fingerprint", nullable = false) private String hostKeyFingerprint;
    @Column(name = "created_at", nullable = false) private Instant createdAt = Instant.now();

    protected Host() { }

    public Host(String name, String hostname, int port, String managementAccount, String hostKey, String fingerprint) {
        this.id = UUID.randomUUID();
        this.name = name;
        this.hostname = hostname;
        this.port = port;
        this.managementAccount = managementAccount;
        this.hostKey = hostKey;
        this.hostKeyFingerprint = fingerprint;
    }

    public UUID id() { return id; }
    public String name() { return name; }
    public String hostname() { return hostname; }
    public int port() { return port; }
    /** The account with sudo that Shellogue uses to manage authorized_keys; null if keys are installed by hand. */
    public String managementAccount() { return managementAccount; }
    public void manageWith(String account) { this.managementAccount = account; }
    public String hostKey() { return hostKey; }
    public String hostKeyFingerprint() { return hostKeyFingerprint; }

    /** Accepting a changed host key is an explicit admin action. */
    public void pin(String key, String fingerprint) {
        this.hostKey = key;
        this.hostKeyFingerprint = fingerprint;
    }
}
