package io.shellogue.auth;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Pattern;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {

    public static final int MIN_PASSWORD = 12;
    public static final int MAX_PASSWORD = 72; // bcrypt ignores or rejects anything longer
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Pattern USERNAME = Pattern.compile("^[a-z0-9][a-z0-9._-]{1,31}$");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AppUserRepository users;
    private final PasswordEncoder encoder;

    public AccountService(AppUserRepository users, PasswordEncoder encoder) {
        this.users = users;
        this.encoder = encoder;
    }

    public static String randomPassword() {
        byte[] b = new byte[18];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    public static String normaliseEmail(String email) {
        return email == null ? "" : email.strip().toLowerCase();
    }

    /** Returns a problem description, or null when the password is acceptable. */
    public static String passwordProblem(String password, String username) {
        if (password == null || password.length() < MIN_PASSWORD) return "Use at least " + MIN_PASSWORD + " characters.";
        if (password.length() > MAX_PASSWORD) return "Use at most " + MAX_PASSWORD + " characters.";
        if (password.equalsIgnoreCase(username)) return "The password must not be your username.";
        return null;
    }

    public static boolean validEmail(String email) {
        return email != null && email.length() <= 254 && EMAIL.matcher(email).matches();
    }

    /**
     * Completes the forced first login or an ordinary password change. The account must give its current
     * password; an account with no email must also supply one. Returns an error message, or null on success.
     */
    @Transactional
    public String changeCredentials(String username, String current, String email, String next, String confirm) {
        AppUser u = users.findByUsernameIgnoreCase(username).orElseThrow();
        if (current == null || !encoder.matches(current, u.passwordHash())) return "The current password is not correct.";
        String newEmail = null;
        if (u.email() == null) {
            newEmail = normaliseEmail(email);
            if (!validEmail(newEmail)) return "Enter a valid email address.";
            if (users.existsByEmailIgnoreCase(newEmail)) return "That email address is already in use.";
        }
        String problem = passwordProblem(next, u.username());
        if (problem != null) return problem;
        if (!next.equals(confirm)) return "The two new passwords do not match.";
        if (encoder.matches(next, u.passwordHash())) return "Choose a password different from the current one.";
        u.setChosenPassword(encoder.encode(next), newEmail);
        users.save(u);
        return null;
    }

    public record Created(AppUser user, String temporaryPassword) { }

    /**
     * A self-service demo account: no one knows its password (it signs in through emailed links), it never has to change
     * it, and it ends at {@code expiresAt}.
     */
    @Transactional
    public AppUser createSelfServiceDemo(String email, java.time.Instant expiresAt) {
        String mail = normaliseEmail(email);
        if (!validEmail(mail)) throw new IllegalArgumentException("Enter a valid email address.");
        if (users.existsByEmailIgnoreCase(mail)) throw new IllegalArgumentException("That email address is already in use.");
        return newDemo(mail, expiresAt);
    }

    /** A demo account for someone who opened a link an administrator made: there is no email address, so it gets a placeholder that can never receive mail. */
    @Transactional
    public AppUser createInviteDemo(java.time.Instant expiresAt) { return newDemo(null, expiresAt); }

    private AppUser newDemo(String mail, java.time.Instant expiresAt) {
        String name;
        do {
            name = "demo-" + java.util.HexFormat.of().formatHex(randomBytes(4));
        } while (users.existsByUsernameIgnoreCase(name));
        if (mail == null) mail = name + "@invite.invalid";
        AppUser u = new AppUser(name, mail, encoder.encode(randomPassword()), false);
        u.makeDemo();
        u.setChosenPassword(u.passwordHash(), null); // not a temporary password: nobody is asked to change it
        u.expireAt(expiresAt);
        return users.save(u);
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        new java.security.SecureRandom().nextBytes(b);
        return b;
    }

    /** Creates an account with a generated one-time password that must be changed at first login. */
    @Transactional
    public Created createUser(String username, String email, boolean admin) { return createUser(username, email, admin, false); }

    /** A demo user may only use demo sandboxes and cannot be an administrator. */
    @Transactional
    public Created createUser(String username, String email, boolean admin, boolean demo) {
        if (admin && demo) throw new IllegalArgumentException("A demo user cannot be an administrator.");
        String name = username == null ? "" : username.strip().toLowerCase();
        if (!USERNAME.matcher(name).matches()) throw new IllegalArgumentException("Username: 2 to 32 characters, lowercase letters, digits, dot, dash, underscore.");
        String mail = normaliseEmail(email);
        if (!validEmail(mail)) throw new IllegalArgumentException("Enter a valid email address.");
        if (users.existsByUsernameIgnoreCase(name)) throw new IllegalArgumentException("That username is taken.");
        if (users.existsByEmailIgnoreCase(mail)) throw new IllegalArgumentException("That email address is already in use.");
        String temp = randomPassword();
        AppUser u = new AppUser(name, mail, encoder.encode(temp), admin);
        if (demo) u.makeDemo();
        u = users.save(u);
        return new Created(u, temp);
    }
}
