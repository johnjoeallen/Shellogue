package io.shellogue.ssh;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import io.shellogue.auth.AppUser;
import io.shellogue.auth.AppUserRepository;

/** Administrators register hosts, pin their keys, and decide who may use them. */
@Controller
public class AdminHostsController {

    private final HostService hosts;
    private final SshConnector connector;
    private final AppUserRepository users;

    AdminHostsController(HostService hosts, SshConnector connector, AppUserRepository users) {
        this.hosts = hosts;
        this.connector = connector;
        this.users = users;
    }

    @GetMapping("/admin/hosts")
    String list(Model m) {
        m.addAttribute("hosts", hosts.all());
        return "hosts";
    }

    /** Step 1 of adding a host: fetch the key the host presents so the administrator can check its fingerprint. */
    @PostMapping("/admin/hosts/scan")
    String scan(Model m, @RequestParam String name, @RequestParam String hostname,
                @RequestParam(defaultValue = "22") int port, @RequestParam String account) {
        try {
            HostService.validate(name.strip().toLowerCase(), hostname.strip(), port, account.strip());
            var s = connector.scan(hostname.strip(), port, account.strip());
            m.addAttribute("mode", "add");
            m.addAttribute("name", name.strip().toLowerCase());
            m.addAttribute("hostname", hostname.strip());
            m.addAttribute("port", port);
            m.addAttribute("account", account.strip());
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
    String add(Model m, @RequestParam String name, @RequestParam String hostname, @RequestParam int port,
               @RequestParam String account, @RequestParam String key, @RequestParam String fingerprint) {
        try {
            Host h = hosts.add(name, hostname, port, account, key, fingerprint);
            return "redirect:/admin/hosts/" + h.id();
        } catch (IllegalArgumentException e) {
            m.addAttribute("error", e.getMessage());
            return list(m);
        }
    }

    @GetMapping("/admin/hosts/{id}")
    String detail(@PathVariable UUID id, Model m) {
        return page(id, m);
    }

    private String page(UUID id, Model m) {
        Host h = hosts.find(id).orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND));
        List<UUID> granted = hosts.usersWithAccess(id);
        List<AppUser> all = users.findAllByOrderByUsernameAsc();
        m.addAttribute("host", h);
        m.addAttribute("granted", all.stream().filter(u -> granted.contains(u.id())).map(u -> new Grant(u, connector.publicKeyFor(h, u.id()) + " shellogue:" + u.username())).toList());
        m.addAttribute("candidates", all.stream().filter(u -> u.enabled() && !granted.contains(u.id())).toList());
        return "host";
    }

    public record Grant(AppUser user, String authorizedKey) { }

    @PostMapping("/admin/hosts/{id}/grant")
    String grant(@PathVariable UUID id, @RequestParam UUID userId) {
        hosts.grant(id, userId);
        return "redirect:/admin/hosts/" + id;
    }

    @PostMapping("/admin/hosts/{id}/revoke")
    String revoke(@PathVariable UUID id, @RequestParam UUID userId) {
        hosts.revoke(id, userId);
        return "redirect:/admin/hosts/" + id;
    }

    /** Looks at the key the host presents now. If it differs from the pinned one, the administrator decides. */
    @PostMapping("/admin/hosts/{id}/check")
    String check(@PathVariable UUID id, Model m) {
        Host h = hosts.find(id).orElseThrow();
        try {
            var s = connector.scan(h.hostname(), h.port(), h.account());
            m.addAttribute("mode", "repin");
            m.addAttribute("hostId", h.id());
            m.addAttribute("name", h.name());
            m.addAttribute("hostname", h.hostname());
            m.addAttribute("port", h.port());
            m.addAttribute("account", h.account());
            m.addAttribute("key", s.key());
            m.addAttribute("fingerprint", s.fingerprint());
            m.addAttribute("pinnedFingerprint", h.hostKeyFingerprint());
            m.addAttribute("changed", !s.fingerprint().equals(h.hostKeyFingerprint()));
            return "host-confirm";
        } catch (IllegalArgumentException e) {
            m.addAttribute("error", e.getMessage());
            return page(id, m);
        }
    }

    @PostMapping("/admin/hosts/{id}/repin")
    String repin(@PathVariable UUID id, @RequestParam String key, @RequestParam String fingerprint) {
        hosts.repin(id, key, fingerprint);
        return "redirect:/admin/hosts/" + id;
    }

    @PostMapping("/admin/hosts/{id}/delete")
    String delete(@PathVariable UUID id) {
        hosts.delete(id);
        return "redirect:/admin/hosts";
    }
}
