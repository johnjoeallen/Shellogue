package io.shellogue.auth;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** Forgot password: ask for an emailed link, then use it to sign in or to choose a new password. */
@Controller
public class PasswordLinkController {

    private final LoginLinkService links;
    private final AppUserRepository users;
    private final ShelloguUserDetailsService details;
    private final PasswordEncoder encoder;
    private final LoginThrottle throttle;
    private final AuditService audit;
    private final org.springframework.beans.factory.ObjectProvider<DemoSignupService> demos;
    private final HttpSessionSecurityContextRepository contexts = new HttpSessionSecurityContextRepository();

    public PasswordLinkController(LoginLinkService links, AppUserRepository users, ShelloguUserDetailsService details,
                                  PasswordEncoder encoder, LoginThrottle throttle, AuditService audit,
                                  org.springframework.beans.factory.ObjectProvider<DemoSignupService> demos) {
        this.demos = demos;
        this.links = links;
        this.users = users;
        this.details = details;
        this.encoder = encoder;
        this.throttle = throttle;
        this.audit = audit;
    }

    @GetMapping("/forgot")
    String forgot(Model m) {
        m.addAttribute("mailEnabled", links.mailEnabled());
        m.addAttribute("minutes", links.minutes());
        return "forgot";
    }

    /** The same answer every time, whatever the account. */
    @PostMapping("/forgot")
    String request(@RequestParam(defaultValue = "") String identifier, @RequestParam(defaultValue = "reset") String kind, HttpServletRequest req) {
        // A running self-service demo has no password to reset: whichever they asked for, they get a link back into the demo
        // (which lasts as long as it does and offers a resend when it runs out) rather than a short sign-in link.
        DemoSignupService demo = demos.getIfAvailable();
        String who = identifier.strip();
        AppUser target = who.isEmpty() ? null : users.findByEmailIgnoreCase(who).or(() -> users.findByUsernameIgnoreCase(who)).orElse(null);
        if (demo != null && target != null && target.demo() && target.enabled() && target.expiresAt() != null) {
            demo.request(target.email(), links.baseUrl(req), ClientIp.of(req));
            return "redirect:/forgot?sent";
        }
        var purpose = "login".equals(kind) ? LoginLinkService.Purpose.LOGIN : LoginLinkService.Purpose.RESET;
        links.request(identifier, purpose, links.baseUrl(req), ClientIp.of(req));
        return "redirect:/forgot?sent";
    }

    // ---- sign in with an emailed link ----

    @GetMapping("/login/link")
    String signInPage(@RequestParam(defaultValue = "") String token, Model m) {
        var u = links.peek(token, LoginLinkService.Purpose.LOGIN);
        m.addAttribute("token", token);
        m.addAttribute("username", u.map(AppUser::username).orElse(null));
        return "link-sign-in";
    }

    @PostMapping("/login/link")
    String signIn(@RequestParam(defaultValue = "") String token, HttpServletRequest req, HttpServletResponse res, Model m) {
        String ip = ClientIp.of(req);
        var found = links.consume(token, LoginLinkService.Purpose.LOGIN);
        if (found.isEmpty()) {
            audit.recordQuietly("anonymous", "link.sign-in.invalid", "", "unknown, used or expired link", ip);
            m.addAttribute("token", token);
            m.addAttribute("username", null);
            return "link-sign-in";
        }
        AppUser u = found.get();
        UserDetails ud = details.loadUserByUsername(u.username());
        if (!ud.isEnabled()) {
            audit.recordQuietly(u.username(), "link.sign-in.refused", "", "account disabled", ip);
            m.addAttribute("token", token);
            m.addAttribute("username", null);
            return "link-sign-in";
        }
        if (req.getSession(false) != null) req.changeSessionId(); // a fresh session id on sign-in
        SecurityContext ctx = SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(ud, null, ud.getAuthorities()));
        SecurityContextHolder.setContext(ctx);
        contexts.saveContext(ctx, req, res);
        throttle.reset(u.username());
        audit.recordQuietly(u.username(), "login.success", "", "by emailed link", ip);
        return "redirect:/";
    }

    // ---- choose a new password from an emailed link ----

    @GetMapping("/password/reset")
    String resetPage(@RequestParam(defaultValue = "") String token, Model m) {
        return resetForm(token, links.peek(token, LoginLinkService.Purpose.RESET).orElse(null), null, m);
    }

    @PostMapping("/password/reset")
    String reset(@RequestParam(defaultValue = "") String token, @RequestParam(defaultValue = "") String next,
                 @RequestParam(defaultValue = "") String confirm, HttpServletRequest req, Model m) {
        String ip = ClientIp.of(req);
        AppUser u = links.peek(token, LoginLinkService.Purpose.RESET).orElse(null);
        if (u == null) {
            audit.recordQuietly("anonymous", "link.reset.invalid", "", "unknown, used or expired link", ip);
            return resetForm(token, null, null, m);
        }
        String problem = AccountService.passwordProblem(next, u.username());
        if (problem == null && !next.equals(confirm)) problem = "The two passwords do not match.";
        if (problem != null) return resetForm(token, u, problem, m); // the link is kept so they can try again
        if (links.consume(token, LoginLinkService.Purpose.RESET).isEmpty()) return resetForm(token, null, null, m);
        u.setChosenPassword(encoder.encode(next), null);
        users.save(u);
        links.voidAll(u.id());
        throttle.reset(u.username());
        audit.recordQuietly(u.username(), "password.reset", "", "by emailed link", ip);
        return "redirect:/login?reset";
    }

    private String resetForm(String token, AppUser u, String error, Model m) {
        m.addAttribute("token", token);
        m.addAttribute("username", u == null ? null : u.username());
        m.addAttribute("error", error);
        m.addAttribute("minPassword", AccountService.MIN_PASSWORD);
        return "reset-password";
    }
}
