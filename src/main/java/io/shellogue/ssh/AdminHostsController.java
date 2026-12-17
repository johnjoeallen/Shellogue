package io.shellogue.ssh;

import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import io.shellogue.auth.AppUser;
import io.shellogue.auth.AppUserRepository;

/**
 * Administrators register hosts, pin their keys, list the accounts that may be used on them, decide which
 * Shellogue user may connect as which account, and install the matching keys through the management account.
 */
@Controller
public class AdminHostsController {

    private final HostService hosts;
    private final SshConnector connector;
    private final AppUserRepository users;
    private final AccessProvisioner provisioner;
    private final io.shellogue.auth.AuditService audit;

    AdminHostsController(HostService hosts, SshConnector connector, AppUserRepository users, AccessProvisioner provisioner,
                         io.shellogue.auth.AuditService audit) {
        this.audit = audit;
        this.hosts = hosts;
        this.connector = connector;
        this.users = users;
        this.provisioner = provisioner;
    }

    private String hostName(UUID id) { return hosts.find(id).map(Host::name).orElse(id.toString()); }
    private String userName(UUID id) { return users.findById(id).map(AppUser::username).orElse(id.toString()); }

    private AppUser admin(Principal p) {
        return users.findByUsernameIgnoreCase(p.getName()).orElseThrow();
    }

    @GetMapping("/admin/hosts")
    String list(Model m) {
        m.addAttribute("hosts", hosts.all());
        return "hosts";
    }

    /** Step 1 of adding a host: fetch the key the host presents so the administrator can check its fingerprint. */
    @PostMapping("/admin/hosts/scan")
    String scan(Model m, Principal p, @RequestParam String name, @RequestParam String hostname,
                @RequestParam(defaultValue = "22") int port, @RequestParam(defaultValue = "") String management) {
        try {
            String mgmt = HostService.blankToNull(management);
            HostService.validate(name.strip().toLowerCase(), hostname.strip(), port, mgmt);
            // The key is exchanged before login, so the user name here is only a label.
            var s = connector.scan(hostname.strip(), port, mgmt == null ? "shellogue" : mgmt);
            audit.record(p.getName(), "host.scan", name.strip().toLowerCase(), hostname.strip() + ":" + port);
            m.addAttribute("mode", "add");
            m.addAttribute("name", name.strip().toLowerCase());
            m.addAttribute("hostname", hostname.strip());
            m.addAttribute("port", port);
            m.addAttribute("management", mgmt == null ? "" : mgmt);
            m.addAttribute("key", s.key());
            m.addAttribute("fingerprint", s.fingerprint());
            return "host-confirm";
        } catch (IllegalArgumentException e) {
            m.addAttribute("error", e.getMessage());
            return list(m);
        }
    }

    /** Step 2: the administrator confirms the fingerprint, which pins the key. */
    @PostMapping("/admin/hosts")
    String add(Model m, Principal p, @RequestParam String name, @RequestParam String hostname, @RequestParam int port,
               @RequestParam(defaultValue = "") String management, @RequestParam String key, @RequestParam String fingerprint) {
        try {
            Host h = hosts.add(name, hostname, port, management, key, fingerprint);
            audit.record(p.getName(), "host.add", h.name(), hostname + ":" + port + " key " + fingerprint + (management.isBlank() ? "" : " management " + management));
            return "redirect:/admin/hosts/" + h.id();
        } catch (IllegalArgumentException e) {
            m.addAttribute("error", e.getMessage());
            return list(m);
        }
    }

    @GetMapping("/admin/hosts/{id}")
    String detail(@PathVariable UUID id, Principal p, Model m) {
        return page(id, p, m);
    }

    public record GrantRow(AppUser user, String account, String authorizedKey) { }

    private String page(UUID id, Principal p, Model m) {
        Host h = hosts.find(id).orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND));
        Map<UUID, AppUser> byId = new LinkedHashMap<>();
        List<AppUser> all = users.findAllByOrderByUsernameAsc();
        all.forEach(u -> byId.put(u.id(), u));
        m.addAttribute("host", h);
        m.addAttribute("accounts", hosts.accounts(id));
        m.addAttribute("grants", hosts.grants(id).stream().filter(g -> byId.containsKey(g.userId()))
                .map(g -> new GrantRow(byId.get(g.userId()), g.account(), connector.publicKeyFor(h, g.userId()) + " shellogue:" + byId.get(g.userId()).username()))
                .sorted(java.util.Comparator.comparing((GrantRow r) -> r.user().username()).thenComparing(GrantRow::account)).toList());
        m.addAttribute("candidates", all.stream().filter(AppUser::enabled).toList());
        m.addAttribute("adminKey", connector.adminPublicKey(admin(p).id()) + " shellogue-admin:" + p.getName());
        m.addAttribute("helper", AccessProvisioner.HELPER);
        return "host";
    }

    /** Lets users be granted another account on this host. */
    @PostMapping("/admin/hosts/{id}/accounts")
    String addAccount(@PathVariable UUID id, @RequestParam String account, Principal p, Model m, RedirectAttributes flash) {
        try {
            hosts.addAccount(id, account);
            audit.record(p.getName(), "host.account.add", hostName(id), account);
        } catch (IllegalArgumentException e) {
            m.addAttribute("error", e.getMessage());
            return page(id, p, m);
        }
        return "redirect:/admin/hosts/" + id;
    }

    @PostMapping("/admin/hosts/{id}/accounts/remove")
    String removeAccount(@PathVariable UUID id, @RequestParam String account, Principal p, RedirectAttributes flash) {
        // Clear the account's Shellogue keys on the host first, then stop listing it.
        for (var g : hosts.grants(id)) if (g.account().equals(account)) hosts.revoke(id, g.userId(), account);
        reinstall(id, p, flash);
        hosts.removeAccount(id, account);
        audit.record(p.getName(), "host.account.remove", hostName(id), account);
        return "redirect:/admin/hosts/" + id;
    }

    @PostMapping("/admin/hosts/{id}/management")
    String management(@PathVariable UUID id, @RequestParam(defaultValue = "") String account, Principal p, Model m) {
        try {
            hosts.setManagementAccount(id, account);
            audit.record(p.getName(), "host.management.set", hostName(id), account.isBlank() ? "(none)" : account);
        } catch (IllegalArgumentException e) {
            m.addAttribute("error", e.getMessage());
            return page(id, p, m);
        }
        return "redirect:/admin/hosts/" + id;
    }

    /** Which Shellogue user may connect to the host as which account. */
    @PostMapping("/admin/hosts/{id}/grant")
    String grant(@PathVariable UUID id, @RequestParam UUID userId, @RequestParam(required = false) List<String> account,
                 Principal p, Model m, RedirectAttributes flash) {
        if (account == null || account.isEmpty()) {
            m.addAttribute("error", "Choose at least one account.");
            return page(id, p, m);
        }
        try {
            for (String a : account) {
                hosts.grant(id, userId, a);
                audit.record(p.getName(), "access.grant", hostName(id), userName(userId) + " as " + a);
            }
        } catch (IllegalArgumentException e) {
            m.addAttribute("error", e.getMessage());
            return page(id, p, m);
        }
        reinstall(id, p, flash);
        return "redirect:/admin/hosts/" + id;
    }

    @PostMapping("/admin/hosts/{id}/revoke")
    String revoke(@PathVariable UUID id, @RequestParam UUID userId, @RequestParam String account, Principal p, RedirectAttributes flash) {
        hosts.revoke(id, userId, account);
        audit.record(p.getName(), "access.revoke", hostName(id), userName(userId) + " as " + account);
        reinstall(id, p, flash);
        return "redirect:/admin/hosts/" + id;
    }

    /** Pushes the current grants to the host's authorized_keys files. */
    @PostMapping("/admin/hosts/{id}/install")
    String install(@PathVariable UUID id, Principal p, RedirectAttributes flash) {
        audit.record(p.getName(), "host.install-keys", hostName(id), "");
        reinstall(id, p, flash);
        return "redirect:/admin/hosts/" + id;
    }

    /** Best effort after a change: a host without a management account is managed by hand. */
    private void reinstall(UUID id, Principal p, RedirectAttributes flash) {
        Host h = hosts.find(id).orElse(null);
        if (h == null || h.managementAccount() == null) return;
        try {
            var results = provisioner.apply(h, admin(p).id());
            boolean ok = results.stream().allMatch(AccessProvisioner.Result::ok);
            flash.addFlashAttribute(ok ? "notice" : "error", results.isEmpty() ? "No accounts to update." : results.stream()
                    .map(r -> r.account() + ": " + (r.ok() ? "ok" : "failed (" + r.message() + ")")).reduce((a, b) -> a + "; " + b).orElse(""));
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", "Could not update the host's authorized keys: " + e.getMessage());
        }
    }

    /** The one-off setup script for this host's management account, carrying the signed-in administrator's public key. */
    @GetMapping(value = "/admin/hosts/{id}/enable-management.sh", produces = MediaType.TEXT_PLAIN_VALUE)
    ResponseEntity<byte[]> enableManagementScript(@PathVariable UUID id, Principal p) throws java.io.IOException {
        Host h = hosts.find(id).orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND));
        if (h.managementAccount() == null) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "This host has no management account.");
        audit.record(p.getName(), "host.setup-script.download", h.name(), "management account " + h.managementAccount());
        String script = ManagementSetupScript.render(h.name(), h.managementAccount(), connector.adminPublicKey(admin(p).id()), p.getName());
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + ManagementSetupScript.fileName(h.name()) + "\"")
                .body(script.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** The helper script an operator installs on the target host. */
    @GetMapping(value = "/admin/provisioner/shellogue-authkeys", produces = MediaType.TEXT_PLAIN_VALUE)
    ResponseEntity<byte[]> helperScript() throws java.io.IOException {
        byte[] body = new org.springframework.core.io.ClassPathResource("provisioner/shellogue-authkeys").getContentAsByteArray();
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"shellogue-authkeys\"").body(body);
    }

    /** Looks at the key the host presents now. If it differs from the pinned one, the administrator decides. */
    @PostMapping("/admin/hosts/{id}/check")
    String check(@PathVariable UUID id, Principal p, Model m) {
        Host h = hosts.find(id).orElseThrow();
        try {
            var s = connector.scan(h.hostname(), h.port(), h.managementAccount() == null ? "shellogue" : h.managementAccount());
            m.addAttribute("mode", "repin");
            m.addAttribute("hostId", h.id());
            m.addAttribute("name", h.name());
            m.addAttribute("hostname", h.hostname());
            m.addAttribute("port", h.port());
            m.addAttribute("management", h.managementAccount() == null ? "" : h.managementAccount());
            m.addAttribute("key", s.key());
            m.addAttribute("fingerprint", s.fingerprint());
            m.addAttribute("pinnedFingerprint", h.hostKeyFingerprint());
            m.addAttribute("changed", !s.fingerprint().equals(h.hostKeyFingerprint()));
            return "host-confirm";
        } catch (IllegalArgumentException e) {
            m.addAttribute("error", e.getMessage());
            return page(id, p, m);
        }
    }

    @PostMapping("/admin/hosts/{id}/repin")
    String repin(@PathVariable UUID id, Principal p, @RequestParam String key, @RequestParam String fingerprint) {
        hosts.repin(id, key, fingerprint);
        audit.record(p.getName(), "host.repin", hostName(id), "new key " + fingerprint);
        return "redirect:/admin/hosts/" + id;
    }

    @PostMapping("/admin/hosts/{id}/delete")
    String delete(@PathVariable UUID id, Principal p) {
        String name = hostName(id);
        hosts.delete(id);
        audit.record(p.getName(), "host.delete", name, "");
        return "redirect:/admin/hosts";
    }
}
