package io.shellogue.auth;

import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

/** Loads an {@link AppUser} for form login, by username or by email address. */
@Service
public class ShelloguUserDetailsService implements UserDetailsService {

    private final AppUserRepository users;

    public ShelloguUserDetailsService(AppUserRepository users) { this.users = users; }

    @Override
    public UserDetails loadUserByUsername(String login) throws UsernameNotFoundException {
        String l = login.strip();
        AppUser u = users.findByUsernameIgnoreCase(l)
                .or(() -> users.findByEmailIgnoreCase(l))
                .orElseThrow(() -> new UsernameNotFoundException("no such account"));
        return User.withUsername(u.username())
                .password(u.passwordHash())
                .roles(u.admin() ? new String[] {"USER", "ADMIN"} : new String[] {"USER"})
                .disabled(!u.enabled())
                .build();
    }
}
