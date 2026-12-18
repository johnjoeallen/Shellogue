package io.shellogue.auth;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.header.writers.ContentSecurityPolicyHeaderWriter;
import org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;

@Configuration
@EnableScheduling
public class SecurityConfig {

    static final String STRICT_CSP = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; "
            + "base-uri 'self'; form-action 'self'; frame-ancestors 'none'";
    static final String TERMINAL_CSP = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
            + "base-uri 'self'; form-action 'none'; frame-ancestors 'self'";
    static final org.springframework.security.web.util.matcher.RequestMatcher TERMINAL_PAGE =
            PathPatternRequestMatcher.withDefaults().matcher("/terminal.html");

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http, AppUserRepository users, LoginEvents events, LoginThrottle throttle) throws Exception {
        http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health/**", "/error", "/login", "/forgot", "/login/link", "/password/reset", "/demo", "/demo/activate", "/demo/resend", "/api/version", "/css/pages.css", "/favicon.ico", "/favicon.svg", "/apple-touch-icon.png", "/icon-192.png", "/icon-512.png", "/logo.svg", "/site.webmanifest").permitAll()
                        .requestMatchers("/admin/**").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .formLogin(form -> form
                        .loginPage("/login")
                        .loginProcessingUrl("/login")
                        .usernameParameter("username")
                        .passwordParameter("password")
                        .successHandler(events)
                        .failureHandler(events))
                .logout(out -> out.logoutUrl("/logout").logoutSuccessUrl("/login?out").addLogoutHandler(events))
                .httpBasic(AbstractHttpConfigurer::disable)
                .headers(h -> h
                        // Two policies by path, never both on one response (browsers would apply both). Every page is strict. The
                        // terminal page, which holds nothing but xterm.js, also lets it add the <style> elements it builds itself.
                        // Scripts stay 'self' only, and the page is framed by the app (same origin) so the app's own policy stays strict.
                        .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(TERMINAL_PAGE, new ContentSecurityPolicyHeaderWriter(TERMINAL_CSP)))
                        .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(new NegatedRequestMatcher(TERMINAL_PAGE), new ContentSecurityPolicyHeaderWriter(STRICT_CSP)))
                        .frameOptions(f -> f.sameOrigin())
                        // same-origin, not no-referrer: nothing is sent to other sites, but a form post to this site still carries its Origin,
                        // which is how a mailed link learns the public address (no-referrer makes browsers send "Origin: null").
                        .referrerPolicy(r -> r.policy(org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.SAME_ORIGIN)))
                .addFilterBefore(new LoginThrottleFilter(throttle), org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(new ForcePasswordChangeFilter(users), AnonymousAuthenticationFilter.class);
        return http.build();
    }
}
