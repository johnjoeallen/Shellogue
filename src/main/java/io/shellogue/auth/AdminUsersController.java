package io.shellogue.auth;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/** Minimal user administration (admins only): list accounts and create one with a one-time password. */
@Controller
public class AdminUsersController {

    private final AppUserRepository users;
    private final AccountService accounts;
    private final AuditService audit;
    private final org.springframework.beans.factory.ObjectProvider<DemoSignupService> demos;
    private final LoginLinkService links;

    public AdminUsersController(AppUserRepository users, AccountService accounts, AuditService audit,
                                org.springframework.beans.factory.ObjectProvider<DemoSignupService> demos, LoginLinkService links) {
        this.users = users;
        this.accounts = accounts;
        this.audit = audit;
        this.demos = demos;
        this.links = links;
    }

    /** A link to send to anyone: whoever opens it gets a demo of their own, and can return to it with the same link until it ends. */
    @PostMapping("/admin/users/demo-links")
    String createDemoLink(Model m, java.security.Principal p, jakarta.servlet.http.HttpServletRequest req,
                          @RequestParam(defaultValue = "") String note, @RequestParam(defaultValue = "7") int days) {
        DemoSignupService demo = demos.getIfAvailable();
        if (demo == null) {
            m.addAttribute("error", "Demos are not switched on for this server.");
        } else {
            m.addAttribute("inviteLink", demo.createInvite(p.getName(), note, days, links.baseUrl(req), ClientIp.of(req)));
            m.addAttribute("inviteDays", Math.min(Math.max(days, 1), 30));
        }
        return page(m); // rendered directly, never redirected, so the link is shown once and not kept in a session
    }

    @PostMapping("/admin/users/demo-links/{id}/revoke")
    String revokeDemoLink(java.security.Principal p, jakarta.servlet.http.HttpServletRequest req, @org.springframework.web.bind.annotation.PathVariable java.util.UUID id) {
        DemoSignupService demo = demos.getIfAvailable();
        if (demo != null) demo.revokeInvite(id, p.getName(), ClientIp.of(req));
        return "redirect:/admin/users";
    }

    @GetMapping("/admin/users")
    String list(Model m) {
        return page(m);
    }

    @PostMapping("/admin/users")
    String create(Model m, java.security.Principal p, @RequestParam String username, @RequestParam String email,
                  @RequestParam(defaultValue = "false") boolean admin,
                  @RequestParam(defaultValue = "false") boolean demo) {
        try {
            var created = accounts.createUser(username, email, admin, demo);
            audit.record(p.getName(), "user.create", created.user().username(), admin ? "administrator" : demo ? "demo user" : "user");
            m.addAttribute("createdName", created.user().username());
            m.addAttribute("createdPassword", created.temporaryPassword());
        } catch (IllegalArgumentException e) {
            m.addAttribute("error", e.getMessage());
        }
        return page(m); // rendered directly, never redirected, so the one-time password is not stored in a session
    }

    private String page(Model m) {
        m.addAttribute("accounts", users.findAllByOrderByUsernameAsc());
        m.addAttribute("admins", users.countByAdminTrueAndEnabledTrue());
        DemoSignupService demo = demos.getIfAvailable();
        m.addAttribute("demoLinks", demo != null);
        m.addAttribute("invites", demo == null ? java.util.List.of() : demo.invites());
        return "users";
    }
}
