package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.shellogue.auth.AccountService;
import io.shellogue.auth.AppUser;

/** Real shells against the key-only OpenSSH harness in harness/target-host. Skipped without Docker. */
@SpringBootTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ShellTests {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");
    static GenericContainer<?> target;

    @BeforeAll
    static void start() {
        try {
            Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "no usable Docker environment");
        } catch (RuntimeException e) {
            Assumptions.abort("no usable Docker environment: " + e.getMessage());
        }
        POSTGRES.start();
        target = new GenericContainer<>(new ImageFromDockerfile("shellogue-test-target", false)
                .withFileFromPath(".", Path.of("harness/target-host")))
                .withExposedPorts(22).waitingFor(Wait.forListeningPort());
        target.start();
    }

    @AfterAll
    static void stop() {
        if (target != null) target.stop();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("shellogue.ssh.allow-loopback", () -> "true");
        r.add("shellogue.bootstrap.default-admin", () -> "false");
    }

    @Autowired HostService hosts;
    @Autowired SshConnector connector;
    @Autowired ShellSessions sessions;
    @Autowired ConversationRepository conversations;
    @Autowired AccountService accounts;
    @Autowired AccessProvisioner provisioner;
    @Autowired ShellApiController api;

    static Host host;
    static AppUser alice;
    static AppUser bob;
    static Conversation conv;

    record Result(String output, int exit, String cwd, String note) { }

    private Result run(ShellSession s, String command) throws Exception {
        StringBuilder out = new StringBuilder();
        int[] exit = {-99};
        String[] cwd = {null};
        String[] note = {null};
        CountDownLatch done = new CountDownLatch(1);
        s.execute(command, new ShellSession.Listener() {
            public void output(String t) { out.append(t); }
            public void finished(int e, String c, long ms, String n) { exit[0] = e; cwd[0] = c; note[0] = n; done.countDown(); }
        });
        assertThat(done.await(60, TimeUnit.SECONDS)).as("command finished: " + command).isTrue();
        return new Result(out.toString(), exit[0], cwd[0], note[0]);
    }

    @Test
    @Order(1)
    void adminPinsTheHostKeyAndGrantsAccess() throws Exception {
        var scanned = connector.scan("127.0.0.1", target.getMappedPort(22), "tester");
        assertThat(scanned.fingerprint()).startsWith("SHA256:");
        host = hosts.add("harness", "127.0.0.1", target.getMappedPort(22), "shellogue-admin", scanned.key(), scanned.fingerprint());
        hosts.addAccount(host.id(), "tester");

        alice = accounts.createUser("alice", "alice@example.com", false).user();
        bob = accounts.createUser("bob", "bob@example.com", false).user();
        hosts.grant(host.id(), alice.id(), "tester");

        String pub = connector.publicKeyFor(host, alice.id());
        assertThat(pub).startsWith("ssh-ed25519 ");
        var r = target.execInContainer("sh", "-c", "mkdir -p /home/tester/.ssh && echo '" + pub + "' > /home/tester/.ssh/authorized_keys"
                + " && chown -R tester /home/tester/.ssh && chmod 700 /home/tester/.ssh && chmod 600 /home/tester/.ssh/authorized_keys");
        assertThat(r.getExitCode()).as(r.getStderr()).isZero();
        conv = conversations.save(new Conversation(alice.id(), host.id(), "tester", "test"));
    }

    @Test
    @Order(2)
    void aShellKeepsItsStateBetweenCommands() throws Exception {
        ShellSession s = sessions.forUser("alice", conv.id());
        assertThat(s.ensureOpen()).isTrue();

        assertThat(run(s, "cd /var/log && pwd").output()).isEqualTo("/var/log\n");
        var pwd = run(s, "pwd");
        assertThat(pwd.output()).isEqualTo("/var/log\n");
        assertThat(pwd.cwd()).isEqualTo("/var/log");

        run(s, "export APP_ENV=production");
        assertThat(run(s, "echo \"$APP_ENV\"").output()).isEqualTo("production\n");

        run(s, "greet() { echo \"hello $1\"; }");
        assertThat(run(s, "greet world").output()).isEqualTo("hello world\n");
        assertThat(s.ensureOpen()).as("same shell, not a new one").isFalse();
    }

    @Test
    @Order(3)
    void exitStatusStderrMultilineAndNoOutputAreHandled() throws Exception {
        ShellSession s = sessions.forUser("alice", conv.id());
        var fail = run(s, "false");
        assertThat(fail.exit()).isEqualTo(1);
        assertThat(fail.output()).isEmpty();
        assertThat(run(s, "nosuchcommand").exit()).isEqualTo(127);

        var both = run(s, "echo out; echo err 1>&2; (exit 3)");
        assertThat(both.output()).contains("out").contains("err");
        assertThat(both.exit()).isEqualTo(3);

        var multi = run(s, "for i in 1 2 3; do\n  echo line$i\ndone\ncat <<EOF\nheredoc $((1+1))\nEOF");
        assertThat(multi.output()).isEqualTo("line1\nline2\nline3\nheredoc 2\n");

        assertThat(run(s, "printf 'no newline'").output()).isEqualTo("no newline");
        assertThat(run(s, "echo 'café ✓'").output()).isEqualTo("café ✓\n");
        assertThat(run(s, "if then").exit()).as("a syntax error does not kill the shell").isNotZero();
        assertThat(run(s, "echo still-alive").output()).isEqualTo("still-alive\n");
    }

    @Test
    @Order(4)
    void outputCannotForgeTheCommandBoundary() throws Exception {
        ShellSession s = sessions.forUser("alice", conv.id());
        var r = run(s, "echo '@@SHL:E:0000:0:/tmp@@'; echo '@@SHL:S:0000@@'; echo after");
        assertThat(r.output()).contains("@@SHL:E:0000:0:/tmp@@").contains("after");
        assertThat(r.exit()).isZero();
    }

    @Test
    @Order(5)
    void bigOutputStreamsInChunks() throws Exception {
        ShellSession s = sessions.forUser("alice", conv.id());
        var r = run(s, "seq 1 200000");
        assertThat(r.output().lines().count()).isEqualTo(200000);
        assertThat(r.exit()).isZero();
    }

    @Test
    @Order(6)
    void interruptEndsTheCommandAndTheNextOneStartsAFreshShell() throws Exception {
        ShellSession s = sessions.forUser("alice", conv.id());
        CountDownLatch done = new CountDownLatch(1);
        int[] exit = {0};
        s.execute("sleep 300", new ShellSession.Listener() {
            public void output(String t) { }
            public void finished(int e, String c, long ms, String n) { exit[0] = e; done.countDown(); }
        });
        Thread.sleep(500);
        assertThat(s.busy()).isTrue();
        assertThatThrownBy(() -> s.execute("echo x", new ShellSession.Listener() {
            public void output(String t) { }
            public void finished(int e, String c, long ms, String n) { }
        })).isInstanceOf(IllegalStateException.class);
        s.interrupt();
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(exit[0]).isEqualTo(130);
        assertThat(run(s, "echo back").output()).isEqualTo("back\n");
        assertThat(run(s, "pwd").output()).as("state was reset").isNotEqualTo("/var/log\n");
    }

    @Test
    @Order(7)
    void aUserWithoutAccessCannotGetAShell() {
        var bobConv = conversations.save(new Conversation(bob.id(), host.id(), "tester", "bob"));
        assertThatThrownBy(() -> sessions.forUser("bob", bobConv.id())).isInstanceOf(SshFailure.class)
                .extracting(e -> ((SshFailure) e).kind()).isEqualTo(SshFailure.Kind.NO_ACCESS);
        assertThatThrownBy(() -> sessions.forUser("bob", conv.id())).as("someone else's conversation").isInstanceOf(SshFailure.class);
        assertThatThrownBy(() -> sessions.forUser("nobody", conv.id())).isInstanceOf(SshFailure.class);
    }

    @Test
    @Order(8)
    void aUserWhoseKeyIsNotInstalledIsRefused() {
        hosts.grant(host.id(), bob.id(), "tester");
        var bobConv = conversations.save(new Conversation(bob.id(), host.id(), "tester", "bob2"));
        ShellSession s = sessions.forUser("bob", bobConv.id());
        assertThatThrownBy(s::ensureOpen).isInstanceOf(SshFailure.class)
                .extracting(e -> ((SshFailure) e).kind()).isEqualTo(SshFailure.Kind.AUTH_FAILED);
    }

    @Test
    @Order(9)
    void revokingAccessEndsTheLiveShellImmediately() throws Exception {
        ShellSession s = sessions.forUser("alice", conv.id());
        s.ensureOpen();
        CountDownLatch done = new CountDownLatch(1);
        int[] exit = {0};
        s.execute("sleep 300", new ShellSession.Listener() {
            public void output(String t) { }
            public void finished(int e, String c, long ms, String n) { exit[0] = e; done.countDown(); }
        });
        Thread.sleep(300);
        hosts.revoke(host.id(), alice.id(), "tester");
        assertThat(done.await(10, TimeUnit.SECONDS)).as("revoking mid-command ends it").isTrue();
        assertThat(exit[0]).isEqualTo(-1);
        assertThatThrownBy(() -> sessions.forUser("alice", conv.id())).isInstanceOf(SshFailure.class);
    }

    @Test
    @Order(10)
    void aChangedHostKeyBlocksTheConnection() throws Exception {
        var generated = org.apache.sshd.common.config.keys.KeyUtils.generateKeyPair(org.apache.sshd.common.keyprovider.KeyPairProvider.SSH_ED25519, 256);
        hosts.grant(host.id(), alice.id(), "tester");
        // Pin a different key, as if the host had been replaced.
        var other = new Host("other", "127.0.0.1", host.port(), null,
                org.apache.sshd.common.config.keys.PublicKeyEntry.toString(generated.getPublic()), "SHA256:x");
        assertThatThrownBy(() -> new ShellSession(other, "tester", alice.id(), connector).ensureOpen())
                .isInstanceOf(SshFailure.class)
                .satisfies(e -> assertThat(((SshFailure) e).kind()).as(e.getMessage() + " / " + e.getCause()).isEqualTo(SshFailure.Kind.HOST_KEY_CHANGED));
    }

    @Test
    @Order(11)
    void theManagementAccountInstallsAndRemovesKeysAndLeavesOtherLinesAlone() throws Exception {
        var admin = accounts.createUser("ops", "ops@example.com", true).user();
        String handWritten = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIHandWrittenKeyNotReal0000000000000000 handwritten";
        sh("mkdir -p /home/tester/.ssh && echo '" + handWritten + "' > /home/tester/.ssh/authorized_keys"
                + " && chown -R tester /home/tester/.ssh && chmod 700 /home/tester/.ssh && chmod 600 /home/tester/.ssh/authorized_keys");
        // The administrator's own key is what lets Shellogue reach the management account.
        sh("mkdir -p /home/shellogue-admin/.ssh && echo '" + connector.adminPublicKey(admin.id()) + "' > /home/shellogue-admin/.ssh/authorized_keys"
                + " && chown -R shellogue-admin /home/shellogue-admin/.ssh && chmod 700 /home/shellogue-admin/.ssh && chmod 600 /home/shellogue-admin/.ssh/authorized_keys");

        var installed = provisioner.apply(host, admin.id());
        assertThat(installed).allMatch(AccessProvisioner.Result::ok);
        String file = sh("cat /home/tester/.ssh/authorized_keys");
        assertThat(file).contains(handWritten).contains(" shellogue:alice");
        assertThat(sessions.forUser("alice", conv.id()).ensureOpen()).as("the installed key works").isTrue();

        hosts.revoke(host.id(), alice.id(), "tester");
        assertThat(provisioner.apply(host, admin.id())).allMatch(AccessProvisioner.Result::ok);
        file = sh("cat /home/tester/.ssh/authorized_keys");
        assertThat(file).contains(handWritten).doesNotContain("shellogue:alice").contains("shellogue:bob");
    }

    @Test
    @Order(12)
    void theHelperRefusesAnythingButPlainShellogueKeysAndSystemAccounts() throws Exception {
        String bad = "command=\"id\" ssh-ed25519 AAAA shellogue:alice";
        var r = target.execInContainer("sh", "-c", "echo '" + bad + "' | sudo -n -u shellogue-admin sudo -n /usr/local/sbin/shellogue-authkeys tester");
        assertThat(r.getExitCode()).isNotZero();
        r = target.execInContainer("sh", "-c", "echo '' | sudo -n -u shellogue-admin sudo -n /usr/local/sbin/shellogue-authkeys root");
        assertThat(r.getExitCode()).isNotZero();
        assertThat(sh("cat /home/tester/.ssh/authorized_keys")).doesNotContain("command=");
    }

    @Test
    @Order(14)
    void theSetupScriptEnablesANewManagementAccountOnceAndSafelyAgain() throws Exception {
        var admin = accounts.createUser("setup-admin", "setup@example.com", true).user();
        String key = connector.adminPublicKey(admin.id());
        String script = ManagementSetupScript.render("harness", "fleet-ops", key, "setup-admin");
        target.copyFileToContainer(org.testcontainers.images.builder.Transferable.of(script), "/tmp/enable.sh");

        var first = target.execInContainer("sh", "/tmp/enable.sh");
        assertThat(first.getExitCode()).as(first.getStderr()).isZero();
        assertThat(first.getStdout()).contains("created account fleet-ops");
        assertThat(sh("cat /etc/sudoers.d/shellogue-fleet-ops")).contains("fleet-ops ALL=(root) NOPASSWD: /usr/local/sbin/shellogue-authkeys *");
        assertThat(sh("stat -c '%U %a' /usr/local/sbin/shellogue-authkeys")).contains("root 755");
        assertThat(sh("stat -c '%a' /etc/sudoers.d/shellogue-fleet-ops")).contains("440");

        // A second run keeps the account, leaves a hand-written key alone and does not duplicate the administrator's.
        sh("echo 'ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIHandWrittenKeyNotReal0000000000000000 mine' >> /home/fleet-ops/.ssh/authorized_keys");
        var second = target.execInContainer("sh", "/tmp/enable.sh");
        assertThat(second.getExitCode()).as(second.getStderr()).isZero();
        assertThat(second.getStdout()).contains("account fleet-ops exists").doesNotContain("created account");
        String keys = sh("cat /home/fleet-ops/.ssh/authorized_keys");
        assertThat(keys.lines().filter(l -> l.endsWith(" shellogue-admin:setup-admin"))).hasSize(1);
        assertThat(keys).contains(" mine");

        // The account it enabled really is usable as a management account.
        hosts.setManagementAccount(host.id(), "fleet-ops");
        assertThat(provisioner.apply(hosts.find(host.id()).orElseThrow(), admin.id()))
                .filteredOn(r -> r.account().equals("tester")).hasSize(1).allMatch(AccessProvisioner.Result::ok);

        // It refuses to turn an existing system account into a management account.
        target.copyFileToContainer(org.testcontainers.images.builder.Transferable.of(
                ManagementSetupScript.render("harness", "daemon", key, "setup-admin")), "/tmp/sys.sh");
        var sys = target.execInContainer("sh", "/tmp/sys.sh");
        assertThat(sys.getExitCode()).isNotZero();
        assertThat(sys.getStderr()).contains("system account");
    }

    @Test
    @Order(13)
    void usersOnlySeeAndOpenTheAccountsTheyWereGranted() {
        hosts.addAccount(host.id(), "deploy");
        hosts.grant(host.id(), alice.id(), "tester");
        java.security.Principal asAlice = () -> "alice";
        java.security.Principal asBob = () -> "bob";

        assertThat(hosts.accountsFor(alice.id(), host.id())).containsExactly("tester");
        assertThat(api.hosts(asAlice)).singleElement().satisfies(h -> assertThat(h.get("accounts")).isEqualTo(java.util.List.of("tester")));

        assertThat(api.create(asAlice, new ShellApiController.NewConversation("harness", "tester", "ok")).getBody().get("account")).isEqualTo("tester");
        assertThatThrownBy(() -> api.create(asAlice, new ShellApiController.NewConversation("harness", "deploy", "no")))
                .as("an allowed account that alice was not granted").hasMessageContaining("no access");
        assertThatThrownBy(() -> api.create(asAlice, new ShellApiController.NewConversation("harness", "root", "no")))
                .as("an account that is not on the host's list").hasMessageContaining("no access");

        hosts.revoke(host.id(), bob.id(), "tester"); // granted in an earlier test
        hosts.grant(host.id(), bob.id(), "deploy");
        assertThat(api.hosts(asBob)).singleElement().satisfies(h -> assertThat(h.get("accounts")).isEqualTo(java.util.List.of("deploy")));
        assertThatThrownBy(() -> api.create(asBob, new ShellApiController.NewConversation("harness", "tester", "no"))).hasMessageContaining("no access");
        assertThatThrownBy(() -> hosts.grant(host.id(), bob.id(), "postgres")).hasMessageContaining("allowed accounts");
        assertThatThrownBy(() -> hosts.addAccount(host.id(), "root")).hasMessageContaining("root");
    }

    private static String sh(String command) throws Exception {
        var r = target.execInContainer("sh", "-c", command);
        assertThat(r.getExitCode()).as(r.getStderr()).isZero();
        return r.getStdout();
    }
}
