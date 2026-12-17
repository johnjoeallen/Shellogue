package io.shellogue.ssh;

import java.io.Serializable;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

/** An account on a host that users may be granted. Accounts not listed here can never be connected to. */
@Entity
@Table(name = "host_account")
public class HostAccount {

    @Embeddable
    public record Key(@Column(name = "host_id") UUID hostId, @Column(name = "account") String account) implements Serializable { }

    @EmbeddedId private Key id;

    protected HostAccount() { }
    public HostAccount(UUID hostId, String account) { this.id = new Key(hostId, account); }
    public Key id() { return id; }
    public String account() { return id.account(); }
}
