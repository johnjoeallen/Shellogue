package io.shellogue.auth;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Slows password guessing. Failures are counted per account and per client address. Once an account has
 * {@code max-failures} failures inside the window, sign-in for it is refused (even with the right password) until they
 * age out, and the same goes for an address with {@code max-failures-per-ip}. The count is by the account the name
 * resolves to, so using the email address instead of the username does not double the attempts, and unknown names are
 * limited exactly like real ones. An emailed sign-in link is the way back in during a lock-out.
 */
@Component
public class LoginThrottle {

    private final AppUserRepository users;
    private final RateLimiter accounts;
    private final RateLimiter addresses;
    private final int maxFailures;

    public LoginThrottle(AppUserRepository users,
                         @Value("${shellogue.login.max-failures:5}") int maxFailures,
                         @Value("${shellogue.login.max-failures-per-ip:20}") int maxFailuresPerIp,
                         @Value("${shellogue.login.window-minutes:15}") int windowMinutes) {
        this.users = users;
        this.maxFailures = maxFailures;
        this.accounts = new RateLimiter(maxFailures, Duration.ofMinutes(windowMinutes));
        this.addresses = new RateLimiter(maxFailuresPerIp, Duration.ofMinutes(windowMinutes));
    }

    private String account(String typed) {
        String t = typed == null ? "" : typed.strip();
        if (t.length() > 100) t = t.substring(0, 100);
        String name = t;
        return "u:" + users.findByUsernameIgnoreCase(t).or(() -> users.findByEmailIgnoreCase(name)).map(AppUser::username).orElse(t).toLowerCase();
    }

    private static String address(String ip) { return "ip:" + (ip == null ? "" : ip); }

    public boolean locked(String typedName, String ip) {
        return accounts.blocked(account(typedName)) || addresses.blocked(address(ip));
    }

    /** Records a failed sign-in. Returns true when this failure is the one that locked the account. */
    public boolean failure(String typedName, String ip) {
        addresses.record(address(ip));
        return accounts.record(account(typedName)) == maxFailures;
    }

    public void success(String typedName, String ip) { accounts.clear(account(typedName)); }

    /** After the owner proves control of the mailbox (emailed link), the account's failure count starts again. */
    public void reset(String username) { accounts.clear(account(username)); }
}
