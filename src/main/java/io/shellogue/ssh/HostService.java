package io.shellogue.ssh;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The host inventory and who may use which host. Administrators change it; users only read what they were granted. */
@Service
public class HostService {

    private static final Pattern NAME = Pattern.compile("^[a-z0-9][a-z0-9-]{0,38}$");
    private static final Pattern HOSTNAME = Pattern.compile("^[A-Za-z0-9]([A-Za-z0-9.:-]{0,251}[A-Za-z0-9])?$");
    private static final Pattern ACCOUNT = Pattern.compile("^[a-z_][a-z0-9_-]{0,31}$");

    private final HostRepository hosts;
    private final HostAccessRepository access;
    private final ShellSessions sessions;

    HostService(HostRepository hosts, HostAccessRepository access, ShellSessions sessions) {
        this.hosts = hosts;
        this.access = access;
        this.sessions = sessions;
    }

    public List<Host> all() { return hosts.findAllByOrderByNameAsc(); }
    public List<Host> accessibleTo(UUID userId) { return hosts.findAccessibleTo(userId); }
    public Optional<Host> find(UUID id) { return hosts.findById(id); }
    public Optional<Host> findByName(String name) { return hosts.findByNameIgnoreCase(name); }
    public boolean canUse(UUID userId, UUID hostId) { return access.existsById_HostIdAndId_UserId(hostId, userId); }
    public List<UUID> usersWithAccess(UUID hostId) { return access.findAllById_HostId(hostId).stream().map(a -> a.id().userId()).toList(); }

    /** Throws IllegalArgumentException with a message fit to show an administrator. */
    public static void validate(String name, String hostname, int port, String account) {
        if (!NAME.matcher(name).matches()) throw new IllegalArgumentException("Name: lowercase letters, digits and dashes, up to 39 characters.");
        if (!HOSTNAME.matcher(hostname).matches()) throw new IllegalArgumentException("That is not a valid host name or address.");
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Port must be between 1 and 65535.");
        if (!ACCOUNT.matcher(account).matches()) throw new IllegalArgumentException("That is not a valid account name.");
        if (account.equals("root")) throw new IllegalArgumentException("The root account is not allowed.");
    }

    @Transactional
    public Host add(String name, String hostname, int port, String account, String hostKey, String fingerprint) {
        validate(name, hostname, port, account);
        if (hosts.existsByNameIgnoreCase(name)) throw new IllegalArgumentException("A host with that name already exists.");
        return hosts.save(new Host(name, hostname, port, account, hostKey, fingerprint));
    }

    @Transactional
    public void grant(UUID hostId, UUID userId) {
        if (!access.existsById_HostIdAndId_UserId(hostId, userId)) access.save(new HostAccess(hostId, userId));
    }

    /** Removing access ends the user's live shells on that host straight away. */
    @Transactional
    public void revoke(UUID hostId, UUID userId) {
        access.deleteById(new HostAccess.Key(hostId, userId));
        sessions.closeFor(userId, hostId);
    }

    /** An administrator explicitly accepts a new host key. */
    @Transactional
    public void repin(UUID hostId, String key, String fingerprint) {
        Host h = hosts.findById(hostId).orElseThrow();
        h.pin(key, fingerprint);
        hosts.save(h);
        sessions.closeAllFor(hostId);
    }

    @Transactional
    public void delete(UUID hostId) {
        sessions.closeAllFor(hostId);
        hosts.deleteById(hostId);
    }
}
