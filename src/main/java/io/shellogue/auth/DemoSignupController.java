package io.shellogue.auth;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** The public "try a demo" pages: ask with an email address, then open the emailed link to start. */
@Controller
@ConditionalOnProperty(name = {"shellogue.demo.enabled", "shellogue.demo.signup"}, havingValue = "true")
class DemoSignupController {

    private final DemoSignupService signup;
    private final LoginLinkService links;
    private final ShelloguUserDetailsService details;
    private final AuditService audit;
    private final HttpSessionSecurityContextRepository contexts = new HttpSessionSecurityContextRepository();

    DemoSignupController(DemoSignupService signup, LoginLinkService links, ShelloguUserDetailsService details, AuditService audit) {
        this.signup = signup;
        this.links = links;
        this.details = details;
        this.audit = audit;
    }

    @GetMapping("/demo")
    String page(Model m) {
        m.addAttribute("mailEnabled", signup.mailEnabled());
        m.addAttribute("full", signup.full());
        m.addAttribute("minutes", signup.linkMinutes());
        m.addAttribute("hours", signup.accountHours());
        return "demo-request";
    }

    /** The same answer every time, whatever the address. */
    @PostMapping("/demo")
    String request(@RequestParam(defaultValue = "") String email, HttpServletRequest req) {
        signup.request(email, links.baseUrl(req), ClientIp.of(req));
        return "redirect:/demo?sent";
    }

    @GetMapping("/demo/activate")
    String activatePage(@RequestParam(defaultValue = "") String token, Model m) {
        m.addAttribute("token", token);
        m.addAttribute("valid", signup.peek(token).isPresent());
        m.addAttribute("hours", signup.accountHours());
        return "demo-activate";
    }

    @PostMapping("/demo/activate")
    String activate(@RequestParam(defaultValue = "") String token, HttpServletRequest req, HttpServletResponse res, Model m) {
        String ip = ClientIp.of(req);
        var created = signup.activate(token, ip);
        if (created.isEmpty()) {
            audit.recordQuietly("anonymous", "demo.activate.invalid", "", "unknown, used or expired link", ip);
            m.addAttribute("token", token);
            m.addAttribute("valid", false);
            m.addAttribute("hours", signup.accountHours());
            return "demo-activate";
        }
        UserDetails ud = details.loadUserByUsername(created.get().username());
        if (req.getSession(false) != null) req.changeSessionId(); // a fresh session id on sign-in
        SecurityContext ctx = SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(ud, null, ud.getAuthorities()));
        SecurityContextHolder.setContext(ctx);
        contexts.saveContext(ctx, req, res);
        audit.recordQuietly(created.get().username(), "login.success", "", "by demo activation link", ip);
        return "redirect:/";
    }
}
