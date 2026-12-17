package io.shellogue.auth;

import java.io.IOException;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.authentication.logout.LogoutHandler;
import org.springframework.stereotype.Component;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** Audits and throttles sign-in, failed sign-in and sign-out. */
@Component
public class LoginEvents implements AuthenticationSuccessHandler, AuthenticationFailureHandler, LogoutHandler {

    private final AuditService audit;
    private final LoginThrottle throttle;

    public LoginEvents(AuditService audit, LoginThrottle throttle) {
        this.audit = audit;
        this.throttle = throttle;
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest req, HttpServletResponse res, Authentication auth) throws IOException, ServletException {
        String ip = ClientIp.of(req);
        throttle.success(req.getParameter("username"), ip);
        audit.recordQuietly(auth.getName(), "login.success", "", "", ip);
        res.sendRedirect(req.getContextPath() + "/");
    }

    @Override
    public void onAuthenticationFailure(HttpServletRequest req, HttpServletResponse res, AuthenticationException e) throws IOException, ServletException {
        String ip = ClientIp.of(req);
        String typed = req.getParameter("username");
        boolean lockedNow = throttle.failure(typed, ip);
        audit.recordQuietly(typed == null || typed.isBlank() ? "anonymous" : typed.strip(), "login.failure", "", "", ip);
        if (lockedNow) audit.recordQuietly(typed == null ? "anonymous" : typed.strip(), "login.lockout", "", "too many failed sign-ins", ip);
        res.sendRedirect(req.getContextPath() + "/login?error");
    }

    @Override
    public void logout(HttpServletRequest req, HttpServletResponse res, Authentication auth) {
        if (auth != null) audit.recordQuietly(auth.getName(), "logout", "", "", ClientIp.of(req));
    }
}
