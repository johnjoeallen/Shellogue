package io.shellogue.auth;

import java.security.Principal;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

@Controller
public class AccountController {

    private final AppUserRepository users;
    private final AccountService accounts;

    public AccountController(AppUserRepository users, AccountService accounts) {
        this.users = users;
        this.accounts = accounts;
    }

    @GetMapping("/login")
    String login() { return "login"; }

    @GetMapping("/account")
    String account(Principal p, Model m) {
        return form(p, m, null);
    }

    @PostMapping("/account")
    String change(Principal p, Model m, HttpServletRequest req,
                  @RequestParam(defaultValue = "") String email,
                  @RequestParam(defaultValue = "") String current,
                  @RequestParam(defaultValue = "") String next,
                  @RequestParam(defaultValue = "") String confirm) {
        String error = accounts.changeCredentials(p.getName(), current, email, next, confirm);
        if (error != null) return form(p, m, error);
        req.changeSessionId(); // new credentials: do not keep the old session id
        return "redirect:/";
    }

    private String form(Principal p, Model m, String error) {
        AppUser u = users.findByUsernameIgnoreCase(p.getName()).orElseThrow();
        m.addAttribute("username", u.username());
        m.addAttribute("needsEmail", u.email() == null);
        m.addAttribute("forced", u.mustChangePassword());
        m.addAttribute("minPassword", AccountService.MIN_PASSWORD);
        m.addAttribute("error", error);
        return "account";
    }

    /** What the single-page UI needs to know about the signed-in user, plus a CSRF token for its POSTs. */
    @GetMapping("/api/me")
    @ResponseBody
    Map<String, Object> me(Principal p, CsrfToken csrf) {
        AppUser u = users.findByUsernameIgnoreCase(p.getName()).orElseThrow();
        List<String> warnings = u.admin() && users.countByAdminTrueAndEnabledTrue() < 2 ? List.of("single-admin") : List.of();
        return Map.of("username", u.username(), "admin", u.admin(), "warnings", warnings,
                "csrf", Map.of("header", csrf.getHeaderName(), "token", csrf.getToken()));
    }
}
