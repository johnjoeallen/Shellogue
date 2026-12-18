package io.shellogue.ssh;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import io.shellogue.auth.AppUser;
import io.shellogue.auth.AppUserRepository;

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
    private final HostAccountRepository accounts;
    private final ShellSessions sessions;
    private final AppUserRepository users;

    HostService(HostRepository hosts, HostAccessRepository access, HostAccountRepository accounts, ShellSessions sessions,
                AppUserRepository users) {
        this.users = users;
        this.hosts = hosts;
        this.access = access;
        this.accounts = accounts;
        this.sessions = sessions;
    }

    /** The hosts an administrator registered. Demo sandboxes are not listed: they belong to the demo service. */
    public List<Host> all() { return hosts.findAllByKindOrderByNameAsc(Host.Kind.MANAGED); }
    public List<Host> accessibleTo(UUID userId) {
        return hosts.findAccessibleTo(userId).stream().filter(h -> allowedKind(userId, h.id())).toList();
    }
    public Optional<Host> find(UUID id) { return hosts.findById(id); }
    public Optional<Host> findByName(String name) { return hosts.findByNameIgnoreCase(name); }
    public boolean canUse(UUID userId, UUID hostId) {
        return access.existsById_HostIdAndId_UserId(hostId, userId) && allowedKind(userId, hostId);
    }
    public boolean canUse(UUID userId, UUID hostId, String account) {
        return access.existsById_HostIdAndId_UserIdAndId_Account(hostId, userId, account) && allowedKind(userId, hostId);
    }
    /** A demo user may only use demo sandboxes, whatever grants exist. */
    private boolean allowedKind(UUID userId, UUID hostId) {
        return users.findById(userId).map(u -> !u.demo() || hosts.findById(hostId).map(Host::isDemo).orElse(false)).orElse(false);
    }
    /** Demo sandboxes are looked after by the demo service only; the administrator paths refuse to touch them. */
    private Host managed(UUID hostId) {
        Host h = hosts.findById(hostId).orElseThrow();
        if (h.isDemo()) throw new IllegalArgumentException("Demo sandboxes are managed by the demo service, not by hand.");
        return h;
    }
    /** The accounts on this host this user may connect as. */
    public List<String> accountsFor(UUID userId, UUID hostId) {
        if (!allowedKind(userId, hostId)) return List.of();
        return access.findAllById_HostIdAndId_UserId(hostId, userId).stream().map(a -> a.id().account()).sorted().toList();
    }
    /** Every grant on a host: who may connect as which account. */
    public List<HostAccess.Key> grants(UUID hostId) {
        return access.findAllById_HostId(hostId).stream().map(HostAccess::id)
                .sorted(java.util.Comparator.comparing(HostAccess.Key::account)).toList();
    }
    /** The accounts on this host that can be granted. */
    public List<String> accounts(UUID hostId) { return accounts.findAllById_HostIdOrderById_Account(hostId).stream().map(HostAccount::account).toList(); }

    /** Throws IllegalArgumentException with a message fit to show an administrator. */
    public static void validate(String name, String hostname, int port, String managementAccount) {
        if (!NAME.matcher(name).matches()) throw new IllegalArgumentException("Name: lowercase letters, digits and dashes, up to 39 characters.");
        if (!HOSTNAME.matcher(hostname).matches()) throw new IllegalArgumentException("That is not a valid host name or address.");
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Port must be between 1 and 65535.");
        if (managementAccount != null) validateAccount(managementAccount);
    }

    public static void validateAccount(String account) {
        if (!ACCOUNT.matcher(account).matches()) throw new IllegalArgumentException("That is not a valid account name.");
        if (account.equals("root")) throw new IllegalArgumentException("The root account is not allowed.");
    }

    /** The management account is optional; blank means keys are installed by hand. */
    public static String blankToNull(String s) { return s == null || s.isBlank() ? null : s.strip(); }

    @Transactional
    public Host add(String name, String hostname, int port, String managementAccount, String hostKey, String fingerprint) {
        managementAccount = blankToNull(managementAccount);
        validate(name, hostname, port, managementAccount);
        if (hosts.existsByNameIgnoreCase(name)) throw new IllegalArgumentException("A host with that name already exists.");
        return hosts.save(new Host(name, hostname, port, managementAccount, hostKey, fingerprint));
    }

    @Transactional
    public void setManagementAccount(UUID hostId, String account) {
        account = blankToNull(account);
        if (account != null) validateAccount(account);
        Host h = managed(hostId);
        h.manageWith(account);
        hosts.save(h);
    }

    /** Allows users to be granted this account on the host. */
    @Transactional
    public void addAccount(UUID hostId, String account) {
        managed(hostId);
        account = account == null ? "" : account.strip();
        validateAccount(account);
        if (!accounts.existsById(new HostAccount.Key(hostId, account))) accounts.save(new HostAccount(hostId, account));
    }

    /** Removing an account removes every grant for it and ends the shells that use it. */
    @Transactional
    public void removeAccount(UUID hostId, String account) {
        managed(hostId);
        accounts.deleteById(new HostAccount.Key(hostId, account));
        sessions.closeAccount(hostId, account);
    }

    @Transactional
    public void grant(UUID hostId, UUID userId, String account) {
        managed(hostId);
        if (users.findById(userId).map(AppUser::demo).orElse(false)) throw new IllegalArgumentException("A demo user can only use demo sandboxes.");
        if (!accounts.existsById(new HostAccount.Key(hostId, account))) throw new IllegalArgumentException("That account is not on this host's list of allowed accounts.");
        if (!access.existsById_HostIdAndId_UserIdAndId_Account(hostId, userId, account)) access.save(new HostAccess(hostId, userId, account));
    }

    /** Removing access ends the user's live shells as that account straight away. */
    @Transactional
    public void revoke(UUID hostId, UUID userId, String account) {
        managed(hostId);
        access.deleteById(new HostAccess.Key(hostId, userId, account));
        sessions.closeFor(userId, hostId, account);
    }

    /** An administrator explicitly accepts a new host key. */
    @Transactional
    public void repin(UUID hostId, String key, String fingerprint) {
        Host h = managed(hostId);
        h.pin(key, fingerprint);
        hosts.save(h);
        sessions.closeAllFor(hostId);
    }

    @Transactional
    public void delete(UUID hostId) {
        managed(hostId);
        sessions.closeAllFor(hostId);
        hosts.deleteById(hostId);
    }

    // ---- Used by the demo sandbox service only. The approval bypass lives here, on a DEMO host, and nowhere else. ----

    /** The sandbox host for this name, created on first use. The caller sets its address and key before it is used. */
    @Transactional
    Host demoHost(String name, String hostname) {
        return hosts.findByNameIgnoreCase(name).map(h -> {
            if (!h.isDemo()) throw new IllegalStateException("a managed host already has the name " + name);
            return h;
        }).orElseGet(() -> hosts.save(Host.demo(name, hostname, 22, "pending", "pending")));
    }

    @Transactional
    void relocateDemo(UUID hostId, String hostname, int port, String key, String fingerprint) {
        Host h = hosts.findById(hostId).filter(Host::isDemo).orElseThrow();
        // The VM's address is part of the record: one made before SHELLOGUE_DEMO_HOST was set would otherwise keep pointing at 127.0.0.1.
        boolean changed = !h.hostname().equals(hostname) || h.port() != port || !h.hostKey().equals(key);
        h.relocate(hostname, port, key, fingerprint);
        hosts.save(h);
        if (changed) sessions.closeAllFor(hostId);
    }

    /** Removes a sandbox host (and with it its grants and conversations). */
    @Transactional
    void deleteDemo(UUID hostId) {
        hosts.findById(hostId).filter(Host::isDemo).ifPresent(h -> {
            sessions.closeAllFor(hostId);
            hosts.deleteById(hostId);
        });
    }

    /** Whoever asked for a sandbox (a demo visitor or a registered user) is granted the one allowed account on their own sandbox without anyone approving it. */
    @Transactional
    void grantDemo(UUID hostId, UUID userId, String account) {
        Host h = hosts.findById(hostId).filter(Host::isDemo).orElseThrow();
        if (!users.findById(userId).map(AppUser::enabled).orElse(false)) throw new IllegalArgumentException("This account cannot use demo sandboxes.");
        if (!accounts.existsById(new HostAccount.Key(h.id(), account))) accounts.save(new HostAccount(h.id(), account));
        if (!access.existsById_HostIdAndId_UserIdAndId_Account(h.id(), userId, account)) access.save(new HostAccess(h.id(), userId, account));
    }
}
