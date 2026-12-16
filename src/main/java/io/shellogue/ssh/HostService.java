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
    private final HostAccountRepository accounts;
    private final ShellSessions sessions;

    HostService(HostRepository hosts, HostAccessRepository access, HostAccountRepository accounts, ShellSessions sessions) {
        this.hosts = hosts;
        this.access = access;
        this.accounts = accounts;
        this.sessions = sessions;
    }

    public List<Host> all() { return hosts.findAllByOrderByNameAsc(); }
    public List<Host> accessibleTo(UUID userId) { return hosts.findAccessibleTo(userId); }
    public Optional<Host> find(UUID id) { return hosts.findById(id); }
    public Optional<Host> findByName(String name) { return hosts.findByNameIgnoreCase(name); }
    public boolean canUse(UUID userId, UUID hostId) { return access.existsById_HostIdAndId_UserId(hostId, userId); }
    public boolean canUse(UUID userId, UUID hostId, String account) { return access.existsById_HostIdAndId_UserIdAndId_Account(hostId, userId, account); }
    /** The accounts on this host this user may connect as. */
    public List<String> accountsFor(UUID userId, UUID hostId) {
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
        Host h = hosts.findById(hostId).orElseThrow();
        h.manageWith(account);
        hosts.save(h);
    }

    /** Allows users to be granted this account on the host. */
    @Transactional
    public void addAccount(UUID hostId, String account) {
        account = account == null ? "" : account.strip();
        validateAccount(account);
        if (!accounts.existsById(new HostAccount.Key(hostId, account))) accounts.save(new HostAccount(hostId, account));
    }

    /** Removing an account removes every grant for it and ends the shells that use it. */
    @Transactional
    public void removeAccount(UUID hostId, String account) {
        accounts.deleteById(new HostAccount.Key(hostId, account));
        sessions.closeAccount(hostId, account);
    }

    @Transactional
    public void grant(UUID hostId, UUID userId, String account) {
        if (!accounts.existsById(new HostAccount.Key(hostId, account))) throw new IllegalArgumentException("That account is not on this host's list of allowed accounts.");
        if (!access.existsById_HostIdAndId_UserIdAndId_Account(hostId, userId, account)) access.save(new HostAccess(hostId, userId, account));
    }

    /** Removing access ends the user's live shells as that account straight away. */
    @Transactional
    public void revoke(UUID hostId, UUID userId, String account) {
        access.deleteById(new HostAccess.Key(hostId, userId, account));
        sessions.closeFor(userId, hostId, account);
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
