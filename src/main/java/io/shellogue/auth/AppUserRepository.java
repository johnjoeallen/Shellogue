package io.shellogue.auth;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface AppUserRepository extends JpaRepository<AppUser, UUID> {
    Optional<AppUser> findByUsernameIgnoreCase(String username);
    Optional<AppUser> findByEmailIgnoreCase(String email);
    boolean existsByUsernameIgnoreCase(String username);
    boolean existsByEmailIgnoreCase(String email);
    long countByAdminTrueAndEnabledTrue();
    List<AppUser> findAllByOrderByUsernameAsc();
    List<AppUser> findAllByDemoTrueAndExpiresAtBefore(java.time.Instant when);
    long countByDemoTrueAndExpiresAtAfter(java.time.Instant when);
}
