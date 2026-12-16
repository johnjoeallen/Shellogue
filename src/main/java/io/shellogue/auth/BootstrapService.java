package io.shellogue.auth;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * First-run bootstrap. With no accounts, creates the default {@code admin} account with a one-time
 * password: read from {@code shellogue.bootstrap.admin-password-file} if that is set, otherwise random and
 * written to the log. There is no fixed default password. The account has no email address and must set
 * one, and a new password, at its first login. Until then the one-time password is re-announced every
 * 30 seconds and renewed on each restart.
 */
@Component
public class BootstrapService implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BootstrapService.class);

    private final AppUserRepository users;
    private final PasswordEncoder encoder;
    private final String username;
    private final String passwordFile;
    private volatile String oneTimePassword;

    public BootstrapService(AppUserRepository users, PasswordEncoder encoder,
                            @Value("${shellogue.bootstrap.admin-username:admin}") String username,
                            @Value("${shellogue.bootstrap.admin-password-file:}") String passwordFile) {
        this.users = users;
        this.encoder = encoder;
        this.username = username;
        this.passwordFile = passwordFile;
    }

    @Override
    public void run(ApplicationArguments args) {
        long count = users.count();
        if (count == 0) {
            create();
        } else if (count == 1) {
            // Still the untouched bootstrap account (never logged in and changed its password): renew the one-time password.
            users.findByUsernameIgnoreCase(username)
                    .filter(u -> u.mustChangePassword() && u.passwordChangedAt() == null && u.email() == null)
                    .ifPresent(this::renew);
        }
        announce();
    }

    private String choosePassword() {
        if (passwordFile != null && !passwordFile.isBlank()) {
            try {
                String p = Files.readString(Path.of(passwordFile)).strip();
                if (AccountService.passwordProblem(p, username) != null) throw new IllegalStateException("admin-password-file: " + AccountService.passwordProblem(p, username));
                return p;
            } catch (IOException e) {
                throw new IllegalStateException("cannot read admin-password-file " + passwordFile, e);
            }
        }
        return AccountService.randomPassword();
    }

    private void create() {
        oneTimePassword = choosePassword();
        users.save(new AppUser(username, null, encoder.encode(oneTimePassword), true));
        log.warn("No accounts found: created the default administrator '{}'.", username);
    }

    private void renew(AppUser u) {
        oneTimePassword = choosePassword();
        u.setTemporaryPassword(encoder.encode(oneTimePassword));
        users.save(u);
    }

    /** Re-announce while the bootstrap account is still unclaimed. */
    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    void announce() {
        String p = oneTimePassword;
        if (p == null) return;
        boolean pending = users.findByUsernameIgnoreCase(username).map(AppUser::mustChangePassword).orElse(false);
        if (!pending) {
            oneTimePassword = null;
            return;
        }
        if (passwordFile != null && !passwordFile.isBlank()) {
            log.warn("SHELLOGUE SETUP: sign in as '{}' with the password from {}, then set your email address and a new password.", username, passwordFile);
        } else {
            log.warn("SHELLOGUE SETUP: sign in as '{}' with the one-time password {}, then set your email address and a new password.", username, p);
        }
    }

    /** For tests. */
    String oneTimePassword() { return oneTimePassword; }
}
