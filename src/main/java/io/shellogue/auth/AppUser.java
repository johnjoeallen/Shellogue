package io.shellogue.auth;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** A person with a Shellogue login. Row in {@code app_user}. */
@Entity
@Table(name = "app_user")
public class AppUser {

    @Id
    private UUID id;

    @Column(nullable = false)
    private String username;

    private String email;

    @Column(name = "password_hash", nullable = false)
    private String passwordHash;

    @Column(name = "is_admin", nullable = false)
    private boolean admin;

    @Column(nullable = false)
    private boolean enabled = true;

    @Column(name = "must_change_password", nullable = false)
    private boolean mustChangePassword = true;

    @Column(nullable = false)
    private boolean demo;

    /** When a self-service demo account ends; null for every other account. */
    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "password_changed_at")
    private Instant passwordChangedAt;

    protected AppUser() {
    }

    public AppUser(String username, String email, String passwordHash, boolean admin) {
        this.id = UUID.randomUUID();
        this.username = username;
        this.email = email;
        this.passwordHash = passwordHash;
        this.admin = admin;
    }

    public UUID id() { return id; }
    public String username() { return username; }
    public String email() { return email; }
    public String passwordHash() { return passwordHash; }
    public boolean admin() { return admin; }
    /** Usable now: switched on, and not past its expiry. */
    public boolean enabled() { return enabled && !expired(); }
    public boolean expired() { return expiresAt != null && !expiresAt.isAfter(Instant.now()); }
    public Instant expiresAt() { return expiresAt; }
    void expireAt(Instant when) { this.expiresAt = when; }
    /** A demo user may only connect to demo sandboxes, and is never an administrator. */
    public boolean demo() { return demo; }
    void makeDemo() {
        if (admin) throw new IllegalStateException("an administrator cannot be a demo user");
        this.demo = true;
    }
    public boolean mustChangePassword() { return mustChangePassword; }
    public Instant passwordChangedAt() { return passwordChangedAt; }

    /** A password the user chose: clears the forced-change flag. */
    public void setChosenPassword(String hash, String email) {
        this.passwordHash = hash;
        if (email != null) this.email = email;
        this.mustChangePassword = false;
        this.passwordChangedAt = Instant.now();
    }

    /** Recovery: back to an enabled administrator whose password must be replaced at next login. */
    public void restoreAdmin(String hash) {
        this.admin = true;
        this.enabled = true;
        setTemporaryPassword(hash);
    }

    /** A password somebody else generated: must be replaced at next login. */
    public void setTemporaryPassword(String hash) {
        this.passwordHash = hash;
        this.mustChangePassword = true;
        this.passwordChangedAt = null;
    }
}
