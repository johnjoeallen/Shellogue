package io.shellogue.ssh;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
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
    @Enumerated(EnumType.STRING) @Column(nullable = false) private Kind kind = Kind.MANAGED;

    /** Who registered the host. Approval logic branches on this and nothing else (ADR 0007). */
    public enum Kind { MANAGED, DEMO }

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

    /** A sandbox host. Only the demo sandbox service creates these; the add-host paths always make MANAGED hosts. */
    static Host demo(String name, String hostname, int port, String hostKey, String fingerprint) {
        Host h = new Host(name, hostname, port, null, hostKey, fingerprint);
        h.kind = Kind.DEMO;
        return h;
    }

    public UUID id() { return id; }
    public Kind kind() { return kind; }
    public boolean isDemo() { return kind == Kind.DEMO; }
    /** A recreated sandbox listens on a new port with a new host key; the VM itself may have moved too. */
    void relocate(String hostname, int port, String key, String fingerprint) {
        this.hostname = hostname;
        this.port = port;
        this.hostKey = key;
        this.hostKeyFingerprint = fingerprint;
    }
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
