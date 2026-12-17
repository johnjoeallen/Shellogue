package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.sshd.client.session.ClientSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.shellogue.auth.AccountService;
import io.shellogue.auth.AppUser;

/**
 * Opt-in: provisions a real sandbox on the sandbox VM, connects with the generated key and reads the OS release.
 * Needs the VM running with the demo images loaded (demo-vm/vm.sh start, load-images); run with SHELLOGUE_DEMO_VM=1.
 * It authorises Shellogue's control key on the VM itself, through the operator key.
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "SHELLOGUE_DEMO_VM", matches = "1")
class DemoVmIntegrationTests {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");
    static String vmHostKey;

    static String vm(String... args) throws Exception {
        String[] cmd = new String[args.length + 1];
        cmd[0] = Path.of("demo-vm/vm.sh").toAbsolutePath().toString();
        System.arraycopy(args, 0, cmd, 1, args.length);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(out).isZero();
        return out.strip();
    }

    @BeforeAll
    static void start() throws Exception {
        try {
            Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "no usable Docker environment");
        } catch (RuntimeException e) {
            Assumptions.abort("no usable Docker environment: " + e.getMessage());
        }
        POSTGRES.start();
        vmHostKey = vm("host-key");
    }

    @AfterAll
    static void stop() { POSTGRES.stop(); }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("shellogue.bootstrap.default-admin", () -> "false");
        r.add("shellogue.ssh.allow-loopback", () -> "true");
        r.add("shellogue.demo.enabled", () -> "true");
        r.add("shellogue.demo.reap-interval", () -> "1h");
        r.add("shellogue.demo.control-host-key", () -> vmHostKey);
    }

    @Autowired DemoSandboxService demo;
    @Autowired SshConnector connector;
    @Autowired AccountService accounts;
    @Autowired ShellSessions sessions;
    @Autowired ConversationRepository conversations;

    @Test
    void aDemoUserGetsAWorkingDebianSandbox() throws Exception {
        vm("authorize-control", connector.controlPublicKey());
        String n = UUID.randomUUID().toString().substring(0, 8);
        AppUser user = accounts.createUser("it-" + n, "it-" + n + "@example.com", false, true).user();
        try {
            Host h = demo.provision(user, "debian13");
            try (ClientSession s = connector.connect(h, DemoSandboxService.ACCOUNT, user.id())) {
                assertThat(s.executeRemoteCommand("cat /etc/os-release")).contains("Debian GNU/Linux 13");
                assertThat(s.executeRemoteCommand("id -un").strip()).isEqualTo("demo");
                assertThat(s.executeRemoteCommand("sudo -n true && echo sudo-ok").strip()).isEqualTo("sudo-ok");
            }
            // Providing it again reuses the running container.
            assertThat(demo.provision(user, "debian13").id()).isEqualTo(h.id());
        } finally {
            demo.destroy(user, "debian13");
        }
    }

    private String run(ShellSession s, String command) throws Exception {
        StringBuilder out = new StringBuilder();
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        s.execute(command, new ShellSession.Listener() {
            public void output(String t) { out.append(t); }
            public void finished(int e, String c, long ms, String n) { done.countDown(); }
        });
        assertThat(done.await(60, TimeUnit.SECONDS)).as("finished: " + command).isTrue();
        return out.toString();
    }

    @Test
    void aShellOnAReapedSandboxBringsItBackTransparently() throws Exception {
        vm("authorize-control", connector.controlPublicKey());
        String n = UUID.randomUUID().toString().substring(0, 8);
        AppUser user = accounts.createUser("it2-" + n, "it2-" + n + "@example.com", false, true).user();
        try {
            Host h = demo.provision(user, "ubuntu24");
            Conversation c = conversations.save(new Conversation(user.id(), h.id(), DemoSandboxService.ACCOUNT, "sandbox"));
            assertThat(run(sessions.forUser(user.username(), c.id()), "cat /etc/os-release")).contains("Ubuntu 24.04");

            // The container disappears (idle reaper, absolute lifetime, a restart of the VM). The next visit recreates it.
            sessions.closeAllFor(h.id());
            demo.destroy(user, "ubuntu24");
            String output = run(sessions.forUser(user.username(), c.id()), "echo back; id -un");
            assertThat(output).contains("back").contains("demo");
        } finally {
            demo.destroy(user, "ubuntu24");
        }
    }
}
