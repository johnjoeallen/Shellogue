package io.shellogue.ssh;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

interface HostRepository extends JpaRepository<Host, UUID> {
    Optional<Host> findByNameIgnoreCase(String name);
    boolean existsByNameIgnoreCase(String name);
    List<Host> findAllByOrderByNameAsc();
    List<Host> findAllByKindOrderByNameAsc(Host.Kind kind);

    @Query("select h from Host h where h.id in (select a.id.hostId from HostAccess a where a.id.userId = ?1) order by h.name")
    List<Host> findAccessibleTo(UUID userId);
}

interface HostAccessRepository extends JpaRepository<HostAccess, HostAccess.Key> {
    List<HostAccess> findAllById_HostId(UUID hostId);
    List<HostAccess> findAllById_HostIdAndId_UserId(UUID hostId, UUID userId);
    boolean existsById_HostIdAndId_UserId(UUID hostId, UUID userId);
    boolean existsById_HostIdAndId_UserIdAndId_Account(UUID hostId, UUID userId, String account);
}

interface HostAccountRepository extends JpaRepository<HostAccount, HostAccount.Key> {
    List<HostAccount> findAllById_HostIdOrderById_Account(UUID hostId);
}

interface AdminKeyRepository extends JpaRepository<AdminKey, UUID> { }

interface UserHostKeyRepository extends JpaRepository<UserHostKey, UserHostKey.Key> { }

interface ConversationRepository extends JpaRepository<Conversation, UUID> {
    List<Conversation> findAllByUserIdOrderByCreatedAtAsc(UUID userId);

    /** The chats on one host account, oldest first. */
    List<Conversation> findAllByUserIdAndHostIdAndAccountOrderByCreatedAtAsc(UUID userId, UUID hostId, String account);
}

interface ServiceKeyRepository extends JpaRepository<ServiceKey, String> { }

interface DemoSandboxRepository extends JpaRepository<DemoSandbox, DemoSandbox.Key> {
    List<DemoSandbox> findAllById_UserId(UUID userId);
    java.util.Optional<DemoSandbox> findByHostId(UUID hostId);
}
