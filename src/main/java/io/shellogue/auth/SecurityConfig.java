package io.shellogue.auth;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;

@Configuration
@EnableScheduling
public class SecurityConfig {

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
                        .contentSecurityPolicy(csp -> csp.policyDirectives(
                                "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
                                        + "base-uri 'self'; form-action 'self'; frame-ancestors 'none'"))
                        .frameOptions(f -> f.deny())
                        // same-origin, not no-referrer: nothing is sent to other sites, but a form post to this site still carries its Origin,
                        // which is how a mailed link learns the public address (no-referrer makes browsers send "Origin: null").
                        .referrerPolicy(r -> r.policy(org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.SAME_ORIGIN)))
                .addFilterBefore(new LoginThrottleFilter(throttle), org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(new ForcePasswordChangeFilter(users), AnonymousAuthenticationFilter.class);
        return http.build();
    }
}
