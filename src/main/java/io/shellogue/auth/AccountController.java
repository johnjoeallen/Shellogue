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
    private final AuditService audit;
    private final boolean demoSignup;
    private final boolean imageProxy;

    public AccountController(AppUserRepository users, AccountService accounts, AuditService audit,
                             @org.springframework.beans.factory.annotation.Value("${shellogue.demo.enabled:false}") boolean demoEnabled,
                             @org.springframework.beans.factory.annotation.Value("${shellogue.demo.signup:false}") boolean demoSignup,
                             @org.springframework.beans.factory.annotation.Value("${shellogue.images.proxy:false}") boolean imageProxy) {
        this.demoSignup = demoEnabled && demoSignup;
        this.imageProxy = imageProxy;
        this.users = users;
        this.accounts = accounts;
        this.audit = audit;
    }

    @GetMapping("/login")
    String login(Model m) {
        m.addAttribute("demoSignup", demoSignup);
        return "login";
    }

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
        if (error != null) {
            audit.recordQuietly(p.getName(), "password.change.failed", "", error, ClientIp.of(req));
            return form(p, m, error);
        }
        audit.recordQuietly(p.getName(), "password.change", "", "", ClientIp.of(req));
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
        Map<String, Object> me = new java.util.LinkedHashMap<>();
        me.put("username", u.username());
        me.put("admin", u.admin());
        me.put("demo", u.demo());
        me.put("warnings", warnings);
        me.put("remoteImages", imageProxy); // the server will fetch remote images for markdown documents when asked
        if (u.expiresAt() != null) me.put("expiresAt", u.expiresAt().toString()); // a self-service demo account ends then
        me.put("csrf", Map.of("header", csrf.getHeaderName(), "token", csrf.getToken()));
        return me;
    }
}
