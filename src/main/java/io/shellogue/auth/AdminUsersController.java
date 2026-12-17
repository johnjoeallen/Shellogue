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

    public AdminUsersController(AppUserRepository users, AccountService accounts, AuditService audit) {
        this.users = users;
        this.accounts = accounts;
        this.audit = audit;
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
        return "users";
    }
}
