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
 * First-run bootstrap. With no accounts, creates the default {@code admin} account with an initial
 * password: read from {@code shellogue.bootstrap.admin-password-file} if that is set, otherwise
 * {@code shellogue.bootstrap.admin-initial-password}, which is {@code admin} unless overridden. The account
 * has no email address and must set one, and a new password that meets the password policy, at its first
 * login, so the initial password can never be kept. Until then it is re-announced every 30 seconds and
 * reset on each restart. A well-known initial password makes an exposed deployment open to the first
 * visitor, so this is for development only.
 *
 * <p>TEMPORARY, for development. The plan's rule is that the first admin is created only through a local
 * CLI or a single-use token (docs/adr/0004). Set {@code shellogue.bootstrap.default-admin=false} to turn
 * this off; it is to be removed when that mechanism exists.
 */
@Component
public class BootstrapService implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BootstrapService.class);

    private final AppUserRepository users;
    private final PasswordEncoder encoder;
    private final String username;
    private final String passwordFile;
    private final String initialPassword;
    private final boolean enabled;
    private final boolean resetAdmin;
    private volatile String oneTimePassword;

    public BootstrapService(AppUserRepository users, PasswordEncoder encoder,
                            @Value("${shellogue.bootstrap.admin-username:admin}") String username,
                            @Value("${shellogue.bootstrap.admin-password-file:}") String passwordFile,
                            @Value("${shellogue.bootstrap.admin-initial-password:admin}") String initialPassword,
                            @Value("${shellogue.bootstrap.default-admin:true}") boolean enabled,
                            @Value("${shellogue.bootstrap.reset-admin:false}") boolean resetAdmin) {
        this.users = users;
        this.encoder = encoder;
        this.username = username;
        this.passwordFile = passwordFile;
        this.initialPassword = initialPassword;
        this.enabled = enabled;
        this.resetAdmin = resetAdmin;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!enabled) {
            log.info("Default administrator bootstrap is disabled (shellogue.bootstrap.default-admin=false).");
            return;
        }
        log.warn("Default administrator bootstrap is ON. It is a development convenience and must not be relied on in production.");
        long count = users.count();
        if (resetAdmin && count > 0) {
            resetAdminAccount();
        } else if (count == 0) {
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
        if (initialPassword == null || initialPassword.isBlank()) throw new IllegalStateException("shellogue.bootstrap.admin-initial-password must not be blank");
        return initialPassword; // deliberately exempt from the password policy: it must be replaced at first login
    }

    private void create() {
        oneTimePassword = choosePassword();
        users.save(new AppUser(username, null, encoder.encode(oneTimePassword), true));
        log.warn("No accounts found: created the default administrator '{}'.", username);
    }

    /**
     * Recovery for a lost admin password (there is no other way yet). With {@code shellogue.bootstrap.reset-admin}
     * set, the admin account is put back to the initial password, enabled, and forced to change it at next login;
     * its email address is kept. Turn the setting off again afterwards: while it is on, every restart does this.
     */
    private void resetAdminAccount() {
        oneTimePassword = choosePassword();
        AppUser u = users.findByUsernameIgnoreCase(username).orElse(null);
        if (u == null) {
            users.save(new AppUser(username, null, encoder.encode(oneTimePassword), true));
            log.warn("RESET: no '{}' account existed, so it was created.", username);
            return;
        }
        u.restoreAdmin(encoder.encode(oneTimePassword));
        users.save(u);
        log.warn("RESET: the password of '{}' was reset to the initial password and must be changed at next login. "
                + "Remove SHELLOGUE_RESET_ADMIN now, or every restart will reset it again.", username);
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
            log.warn("SHELLOGUE SETUP: sign in as '{}' with the initial password '{}', then set your email address and a new password. Do not expose this deployment until you have.", username, p);
        }
    }

    /** For tests. */
    String oneTimePassword() { return oneTimePassword; }
}
