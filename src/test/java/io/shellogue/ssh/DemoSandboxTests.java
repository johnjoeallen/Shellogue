package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.shellogue.auth.AccountService;
import io.shellogue.auth.AppUser;

/** The demo sandbox service against a scripted sandbox VM: the approval bypass and the rules around it. */
@SpringBootTest
class DemoSandboxTests {

    static final String KEY_A = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIJYfuFbKb/fGXt9FR8B7iFdZERXKEBt1zXEB38F+wgH7";
    static final String KEY_B = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIDP5I9YxXhES/Tw5UJWiAUTV0laRyOPAAmM1NxkcBfep";

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    /** Stands in for the VM's wrapper: records every command and answers from a script. */
    static class FakeControl implements SandboxControl {
        final List<String> commands = new ArrayList<>();
        Function<String, Result> script = c -> new Result(0, "", "");
        @Override public synchronized Result run(String command) { commands.add(command); return script.apply(command); }
        List<String> starting(String verb) { return commands.stream().filter(c -> c.startsWith(verb + " ")).toList(); }
    }

    @TestConfiguration
    static class Config {
        @Bean @Primary FakeControl fakeControl() { return new FakeControl(); }
    }

    @BeforeAll
    static void start() {
        try {
            Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "no usable Docker environment");
        } catch (RuntimeException e) {
            Assumptions.abort("no usable Docker environment: " + e.getMessage());
        }
        POSTGRES.start();
    }

    @AfterAll
    static void stop() { POSTGRES.stop(); }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("shellogue.bootstrap.default-admin", () -> "false");
        r.add("shellogue.demo.enabled", () -> "true");
        r.add("shellogue.demo.reap-interval", () -> "1h");
        r.add("shellogue.demo.idle-ttl", () -> "30m");
    }

    @Autowired DemoSandboxService demo;
    @Autowired FakeControl control;
    @Autowired HostService hosts;
    @Autowired SshConnector connector;
    @Autowired AccountService accounts;
    @Autowired io.shellogue.auth.AppUserRepository users;
    @Autowired JdbcTemplate jdbc;

    AppUser demoUser;
    AppUser normalUser;

    @BeforeEach
    void setUp() {
        control.commands.clear();
        control.script = DemoSandboxTests::created;
        String n = UUID.randomUUID().toString().substring(0, 8);
        demoUser = accounts.createUser("demo-" + n, "demo-" + n + "@example.com", false, true).user();
        normalUser = accounts.createUser("user-" + n, "user-" + n + "@example.com", false, false).user();
    }

    static SandboxControl.Result created(String command) {
        if (command.startsWith("create ")) return new SandboxControl.Result(0, "state=created\nport=22007\nhostkey=" + KEY_A + "\n", "");
        return new SandboxControl.Result(0, "ok\n", "");
    }

    @Test
    void provisioningCreatesADemoHostPinsItsKeyAndGrantsAccessWithoutApproval() {
        Host h = demo.provision(demoUser, "debian13");

        assertThat(h.kind()).isEqualTo(Host.Kind.DEMO);
        assertThat(h.port()).isEqualTo(22007);
        assertThat(h.hostKey()).isEqualTo(KEY_A);
        assertThat(h.hostKeyFingerprint()).isEqualTo(SshConnector.fingerprintOf(KEY_A));
        assertThat(hosts.canUse(demoUser.id(), h.id(), "demo")).isTrue();
        assertThat(hosts.accessibleTo(demoUser.id())).extracting(Host::name).contains(h.name());

        // The wrapper got the user's own per-host public key, base64 encoded, and nothing it could use to widen the request.
        String create = control.starting("create").get(0);
        String[] parts = create.split(" ");
        assertThat(parts).hasSize(4);
        assertThat(parts[1]).isEqualTo(demoUser.id().toString());
        assertThat(parts[2]).isEqualTo("debian13");
        assertThat(new String(Base64.getDecoder().decode(parts[3]), StandardCharsets.UTF_8)).isEqualTo(connector.publicKeyFor(h, demoUser.id()));
    }

    @Test
    void aRecreatedContainerIsRepinnedByTheService() {
        Host first = demo.provision(demoUser, "debian13");
        control.script = c -> new SandboxControl.Result(0, "state=created\nport=22011\nhostkey=" + KEY_B + "\n", "");
        Host second = demo.provision(demoUser, "debian13");

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.port()).isEqualTo(22011);
        assertThat(second.hostKey()).isEqualTo(KEY_B);
    }

    @Test
    void unknownImagesAndDisabledAccountsGetNoSandbox() {
        assertThatThrownBy(() -> demo.provision(demoUser, "alpine")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unknown image");
        jdbc.update("update app_user set enabled = false where id = ?", normalUser.id());
        AppUser disabled = users.findById(normalUser.id()).orElseThrow();
        assertThatThrownBy(() -> demo.provision(disabled, "debian13")).isInstanceOf(IllegalArgumentException.class);
        assertThat(control.commands).isEmpty();
    }

    @Test
    void aRegisteredUserCanHaveASandboxOfTheirOwn() {
        Host h = demo.provision(normalUser, "debian13");
        assertThat(h.isDemo()).isTrue();
        assertThat(hosts.canUse(normalUser.id(), h.id(), "demo")).isTrue();
        assertThat(demo.existing(normalUser.id(), "debian13")).map(Host::id).contains(h.id());
        // It is theirs alone, and it grants nothing beyond that one account on that one machine.
        assertThat(hosts.canUse(demoUser.id(), h.id())).isFalse();
        assertThat(hosts.accountsFor(normalUser.id(), h.id())).containsExactly("demo");
        assertThat(hosts.all()).extracting(Host::id).doesNotContain(h.id());
    }

    @Test
    void aRegisteredUsersSandboxIsNotAnotherUsersSandbox() {
        Host mine = demo.provision(normalUser, "debian13");
        Host theirs = demo.provision(demoUser, "debian13");
        assertThat(mine.id()).isNotEqualTo(theirs.id());
        assertThat(hosts.canUse(normalUser.id(), theirs.id())).isFalse();
        assertThat(hosts.canUse(demoUser.id(), mine.id())).isFalse();
    }

    @Test
    void aDemoUserCannotBeAnAdministrator() {
        assertThatThrownBy(() -> accounts.createUser("boss-" + UUID.randomUUID().toString().substring(0, 6), "boss@example.com", true, true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void managedHostsNeverBypassApprovalAndDemoUsersCannotUseThem() {
        Host managed = hosts.add("m-" + UUID.randomUUID().toString().substring(0, 8), "10.9.9.9", 22, null, KEY_A, SshConnector.fingerprintOf(KEY_A));
        assertThat(managed.kind()).isEqualTo(Host.Kind.MANAGED);
        hosts.addAccount(managed.id(), "tester");

        // The administrator path refuses to grant a demo user anything...
        assertThatThrownBy(() -> hosts.grant(managed.id(), demoUser.id(), "tester")).isInstanceOf(IllegalArgumentException.class);
        // ...and even a grant written straight into the database does not let a demo user near a managed host.
        jdbc.update("insert into host_access (host_id, user_id, account) values (?, ?, ?)", managed.id(), demoUser.id(), "tester");
        assertThat(hosts.canUse(demoUser.id(), managed.id())).isFalse();
        assertThat(hosts.canUse(demoUser.id(), managed.id(), "tester")).isFalse();
        assertThat(hosts.accessibleTo(demoUser.id())).extracting(Host::id).doesNotContain(managed.id());
        assertThat(hosts.accountsFor(demoUser.id(), managed.id())).isEmpty();

        // Creating a sandbox grants nothing on managed hosts, and an ordinary user still needs an administrator.
        assertThat(hosts.canUse(normalUser.id(), managed.id())).isFalse();
        assertThatThrownBy(() -> hosts.grantDemo(managed.id(), demoUser.id(), "tester")).isInstanceOf(java.util.NoSuchElementException.class);
    }

    @Test
    void theAdministratorPathsRefuseToTouchASandbox() {
        Host h = demo.provision(demoUser, "debian13");

        assertThat(hosts.all()).extracting(Host::id).doesNotContain(h.id());
        assertThatThrownBy(() -> hosts.grant(h.id(), normalUser.id(), "demo")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hosts.revoke(h.id(), demoUser.id(), "demo")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hosts.addAccount(h.id(), "root2")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hosts.removeAccount(h.id(), "demo")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hosts.setManagementAccount(h.id(), "x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hosts.repin(h.id(), KEY_B, "x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hosts.delete(h.id())).isInstanceOf(IllegalArgumentException.class);
        assertThat(hosts.canUse(demoUser.id(), h.id(), "demo")).isTrue();
    }

    @Test
    void anOrdinaryUserCannotUseSomeoneElsesSandbox() {
        Host h = demo.provision(demoUser, "debian13");
        assertThat(hosts.canUse(normalUser.id(), h.id())).isFalse();
        assertThat(hosts.accessibleTo(normalUser.id())).extracting(Host::id).doesNotContain(h.id());
    }

    @Test
    void theCapacityLimitReachesTheVisitorAsAFriendlyMessage() {
        control.script = c -> new SandboxControl.Result(3, "", "error: Sandbox capacity reached. Please try again in a few minutes.\n");
        assertThatThrownBy(() -> demo.provision(demoUser, "debian13"))
                .isInstanceOf(DemoSandboxService.SandboxUnavailable.class)
                .hasMessage("Sandbox capacity reached. Please try again in a few minutes.");
    }

    @Test
    void destroyKeepsTheHostSoTheNextConnectReprovisions() {
        Host h = demo.provision(demoUser, "debian13");
        demo.destroy(demoUser, "debian13");

        assertThat(control.starting("destroy")).containsExactly("destroy " + demoUser.id() + " debian13");
        assertThat(hosts.find(h.id())).isPresent();
        assertThat(hosts.canUse(demoUser.id(), h.id(), "demo")).isTrue();
        control.commands.clear();
        demo.ensure(hosts.find(h.id()).orElseThrow(), demoUser.id());
        assertThat(control.starting("create")).hasSize(1);
    }

    @Test
    void theReaperRemovesOnlyIdleSandboxesThatAreStillRunning() {
        Host idle = demo.provision(demoUser, "debian13");
        AppUser other = accounts.createUser("demo2-" + UUID.randomUUID().toString().substring(0, 6), "d2-" + UUID.randomUUID() + "@example.com", false, true).user();
        Host busy = demo.provision(other, "debian13");
        AppUser gone = accounts.createUser("demo3-" + UUID.randomUUID().toString().substring(0, 6), "d3-" + UUID.randomUUID() + "@example.com", false, true).user();
        demo.provision(gone, "debian13");

        Instant old = Instant.now().minusSeconds(3 * 3600);
        jdbc.update("update demo_sandbox set last_used = ? where user_id in (?, ?)", java.sql.Timestamp.from(old), demoUser.id(), gone.id());
        String listing = "shellogue-demo-" + demoUser.id() + "-debian13 " + demoUser.id() + " debian13 1\n"
                + "shellogue-demo-" + other.id() + "-debian13 " + other.id() + " debian13 1\n"; // "gone" is not running any more
        control.commands.clear();
        control.script = c -> c.equals("list") ? new SandboxControl.Result(0, listing, "") : new SandboxControl.Result(0, "ok\n", "");

        demo.reapIdle();

        assertThat(control.starting("destroy")).containsExactly("destroy " + demoUser.id() + " debian13");
        assertThat(busy.id()).isNotEqualTo(idle.id());
    }

    @Test
    void aVmThatIsDownIsNotAnErrorForTheReaper() {
        control.script = c -> { throw new SshFailure(SshFailure.Kind.UNREACHABLE, "down"); };
        demo.reapIdle();
    }

    // ---- more people than machines: they wait their turn and are connected as machines free up ----

    private AppUser newDemoUser() {
        String n = UUID.randomUUID().toString().substring(0, 8);
        return accounts.createUser("q-" + n, "q-" + n + "@example.com", false, true).user();
    }

    private static SandboxControl.Result full() {
        return new SandboxControl.Result(3, "", "error: Sandbox capacity reached. Please try again in a few minutes.\n");
    }

    @Test
    void whenEveryMachineIsInUsePeopleQueueInOrderAndAreConnectedAsMachinesFree() {
        AppUser first = newDemoUser(), second = newDemoUser(), third = newDemoUser();
        control.script = c -> c.startsWith("create ") ? full() : created(c);

        assertThat(demo.start(first, "debian13")).isEqualTo(new DemoSandboxService.Waiting(1));
        assertThat(demo.start(second, "debian13")).isEqualTo(new DemoSandboxService.Waiting(2));
        assertThat(demo.start(third, "debian13")).isEqualTo(new DemoSandboxService.Waiting(3));
        // Only the front of the queue tries for a machine: the others cause no work on the VM.
        long creates = control.starting("create").stream().filter(c -> c.contains(second.id().toString()) || c.contains(third.id().toString())).count();
        assertThat(creates).isZero();

        // Keeping asking changes nothing while full.
        assertThat(demo.start(second, "debian13")).isEqualTo(new DemoSandboxService.Waiting(2));

        // One machine frees up: the person at the front gets it, not whoever asks first.
        control.script = DemoSandboxTests::created;
        assertThat(demo.start(third, "debian13")).as("not their turn").isEqualTo(new DemoSandboxService.Waiting(3));
        assertThat(demo.start(first, "debian13")).isInstanceOf(DemoSandboxService.Ready.class);
        assertThat(demo.start(second, "debian13")).isInstanceOf(DemoSandboxService.Ready.class);
        assertThat(demo.start(third, "debian13")).isInstanceOf(DemoSandboxService.Ready.class);
        assertThat(demo.waiting()).isZero();
    }

    @Test
    void stillFullWhenYourTurnComesKeepsYouAtTheFront() {
        AppUser a = newDemoUser(), b = newDemoUser();
        control.script = c -> c.startsWith("create ") ? full() : created(c);
        demo.start(a, "debian13");
        demo.start(b, "debian13");
        assertThat(demo.start(a, "debian13")).as("tried again, still full").isEqualTo(new DemoSandboxService.Waiting(1));
        assertThat(demo.start(b, "debian13")).isEqualTo(new DemoSandboxService.Waiting(2));
        demo.cancelWaiting(a);
        demo.cancelWaiting(b);
        assertThat(demo.waiting()).isZero();
    }

    @Test
    void cancellingLeavesTheQueueAndTheNextPersonMovesUp() {
        AppUser a = newDemoUser(), b = newDemoUser();
        control.script = c -> c.startsWith("create ") ? full() : created(c);
        demo.start(a, "debian13");
        demo.start(b, "debian13");
        demo.cancelWaiting(a);
        control.script = DemoSandboxTests::created;
        assertThat(demo.start(b, "debian13")).isInstanceOf(DemoSandboxService.Ready.class);
    }

    @Test
    void someoneWithAMachineAlreadyIsNotMadeToQueueForIt() {
        AppUser owner = newDemoUser(), waiter = newDemoUser();
        demo.start(owner, "debian13"); // has a machine and a host record
        control.script = c -> c.startsWith("create " + waiter.id()) ? full() : created(c);
        assertThat(demo.start(waiter, "debian13")).isEqualTo(new DemoSandboxService.Waiting(1));
        // The owner comes back while somebody waits: their running machine is reused without waiting.
        assertThat(demo.start(owner, "debian13")).isInstanceOf(DemoSandboxService.Ready.class);
        demo.cancelWaiting(waiter);
    }

    @Test
    void theAdministratorIsToldWhyTheVmCannotBeUsed() {
        assertThat(demo.connectionProblem()).isNull();
        control.script = c -> { throw new SshFailure(SshFailure.Kind.REFUSED, "Connection refused by sandbox-control."); };
        assertThat(demo.connectionProblem()).isEqualTo("Connection refused by sandbox-control.");
        control.script = c -> new SandboxControl.Result(2, "", "error: unknown command\n");
        assertThat(demo.connectionProblem()).contains("unknown command");
        control.script = DemoSandboxTests::created;
    }

    @Test
    void aSandboxRecordMadeWithAnOldVmAddressIsPointedAtTheCurrentOne() {
        AppUser user = newDemoUser();
        Host first = demo.provision(user, "debian13");
        String current = first.hostname();
        // As if the record had been made before SHELLOGUE_DEMO_HOST was set: it would point at this server's own loopback.
        jdbc.update("update host set hostname = '127.0.0.1' where id = ?", first.id());
        assertThat(hosts.find(first.id()).orElseThrow().hostname()).isEqualTo("127.0.0.1");

        Host again = demo.provision(user, "debian13");
        assertThat(again.hostname()).isEqualTo(current);
    }
}
