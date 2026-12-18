package io.shellogue.demo;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs demo-vm/shellogue-sandbox against a stub "podman" that only records what it is asked to do. Proves the
 * hardened options are always applied and that anything malformed starts nothing.
 */
class SandboxWrapperTests {

    private static final Path WRAPPER = Path.of("demo-vm/shellogue-sandbox").toAbsolutePath();
    private static final String USER = "0b9c8a52-1d3e-4f60-9a7b-2c4d5e6f7a8b";
    private static final String KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIBpAHrS+FENQnwD5iLZNMuecFgY/TRzYTKU/tIs2lVr9 shellogue:jallen";

    @TempDir Path dir;
    Path calls;
    Path conf;

    record Result(int exit, String out, String err) { }

    @BeforeEach
    void stub() throws IOException {
        calls = dir.resolve("calls.log");
        conf = dir.resolve("sandbox.conf");
        Files.writeString(conf, "BIND=127.0.0.1\nPORT_MIN=22000\nPORT_MAX=22002\nMAX_CONTAINERS=2\n"
                + "IMAGE_debian13=localhost/shellogue-demo:debian13\nIMAGE_ubuntu24=localhost/shellogue-demo:ubuntu24\n");
        // inspect says "not running"; ps lists the containers named in $STUB_PS; port prints a fixed mapping.
        Path podman = dir.resolve("podman");
        Files.writeString(podman, """
                #!/usr/bin/env bash
                echo "$*" >> "$STUB_CALLS"
                case "$1" in
                  inspect) exit 1 ;;
                  ps) if [[ "$*" == *"--format {{.Ports}}"* ]]; then printf '%s' "${STUB_PORTS:-}"; elif [[ "$*" == *" -q"* ]]; then printf '%s' "${STUB_PS:-}"; else printf '%s' "${STUB_LIST:-}"; fi ;;
                  port) echo "0.0.0.0:22000" ;;
                  exec)
                    if [ -n "${STUB_EXEC_FAILS:-}" ]; then
                      n=$(cat "$STUB_COUNT" 2>/dev/null || echo 0); echo $((n+1)) > "$STUB_COUNT"
                      if [ "$n" -lt "$STUB_EXEC_FAILS" ]; then echo "cat: /etc/ssh/ssh_host_ed25519_key.pub: No such file or directory" >&2; exit 1; fi
                    fi
                    echo "ssh-ed25519 AAAAhostkey root@box" ;;
                esac
                exit 0
                """);
        Files.setPosixFilePermissions(podman, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private Result run(String original, Map<String, String> env) throws Exception {
        var pb = new ProcessBuilder("bash", WRAPPER.toString());
        pb.environment().put("SSH_ORIGINAL_COMMAND", original);
        pb.environment().put("PODMAN", dir.resolve("podman").toString());
        pb.environment().put("SHELLOGUE_SANDBOX_CONF", conf.toString());
        pb.environment().put("SHELLOGUE_SANDBOX_LOCK", dir.resolve("lock").toString());
        pb.environment().put("SHELLOGUE_SANDBOX_NO_WAIT", "1");
        pb.environment().put("STUB_CALLS", calls.toString());
        pb.environment().put("STUB_COUNT", dir.resolve("count").toString());
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return new Result(p.exitValue(), out, err);
    }

    private Result run(String original) throws Exception { return run(original, Map.of()); }

    private static String b64(String s) { return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8)); }

    private String recorded() throws IOException { return Files.exists(calls) ? Files.readString(calls) : ""; }

    private boolean started() throws IOException { return recorded().lines().anyMatch(l -> l.startsWith("run ")); }

    @Test
    void createAlwaysAppliesTheHardenedOptions() throws Exception {
        Result r = run("create " + USER + " debian13 " + b64(KEY));
        assertThat(r.exit()).as(r.err()).isZero();
        assertThat(r.out()).contains("state=created", "port=22000", "hostkey=ssh-ed25519 AAAAhostkey");
        String run = recorded().lines().filter(l -> l.startsWith("run ")).findFirst().orElseThrow();
        assertThat(run).contains("--name shellogue-demo-" + USER + "-debian13",
                "--label shellogue.demo=true", "--label shellogue.demo.user=" + USER,
                "--userns=auto:size=2048", "--cap-drop=ALL", "--cap-add=SETUID", "--cap-add=SETGID", "--cap-add=SYS_CHROOT",
                "--cap-add=CHOWN", "--cap-add=DAC_OVERRIDE", "--cap-add=AUDIT_WRITE",
                "--memory=256m", "--cpus=0.5", "--pids-limit=128",
                "--tmpfs /tmp", "--tmpfs /home/demo", "-p 127.0.0.1:22000:2222",
                "localhost/shellogue-demo:debian13");
        assertThat(run).doesNotContain("--privileged", "docker.sock", "podman.sock", "--net=host", "--network=host", "-v ", "--volume");
        assertThat(run).contains("-e DEMO_PUBKEY=" + KEY);
    }

    @Test
    void aHostKeyThatIsNotThereYetIsAskedForAgain() throws Exception {
        // A first start: the container is answering but its host key is still being made.
        Result r = run("create " + USER + " debian13 " + b64(KEY), Map.of("STUB_EXEC_FAILS", "3"));
        assertThat(r.exit()).as(r.err()).isZero();
        assertThat(r.out()).contains("hostkey=ssh-ed25519 AAAAhostkey");
        assertThat(recorded().lines().filter(l -> l.startsWith("exec ")).count()).isEqualTo(4);
    }

    @Test
    void aHostKeyThatNeverAppearsIsAClearFailureNotABlankKey() throws Exception {
        Result r = run("create " + USER + " debian13 " + b64(KEY), Map.of("STUB_EXEC_FAILS", "100", "SHELLOGUE_SANDBOX_KEY_TRIES", "2"));
        assertThat(r.exit()).isNotZero();
        assertThat(r.out() + r.err()).contains("did not report its host key").doesNotContain("hostkey=");
    }

    @Test
    void theWrapperKnowsTheShippedImagesWithoutAnyConfiguration() throws Exception {
        // An already-built VM has an older configuration file: `vm.sh update` must be enough to offer a new distribution.
        Files.writeString(conf, "BIND=127.0.0.1\nPORT_MIN=22000\nPORT_MAX=22002\nMAX_CONTAINERS=2\n");
        for (String key : new String[] {"debian13", "ubuntu24", "rocky9"}) {
            Result r = run("create " + USER + " " + key + " " + b64(KEY));
            assertThat(r.exit()).as(key + ": " + r.err()).isZero();
            assertThat(recorded()).contains("localhost/shellogue-demo:" + key);
        }
        assertThat(run("create " + USER + " alpine " + b64(KEY)).exit()).as("an image that is in neither place").isNotZero();
    }

    @Test
    void anUnknownImageStartsNothing() throws Exception {
        Result r = run("create " + USER + " alpine " + b64(KEY));
        assertThat(r.exit()).isNotZero();
        assertThat(r.err()).contains("unknown image");
        assertThat(started()).isFalse();
    }

    @Test
    void malformedArgumentsStartNothing() throws Exception {
        List<String> bad = List.of(
                "create",
                "create not-a-uuid debian13 " + b64(KEY),
                "create " + USER + " ../debian13 " + b64(KEY),
                "create " + USER + " debian13 !!!notbase64",
                "create " + USER + " debian13 " + b64("ssh-rsa AAAAB3Nza user"),
                "create " + USER + " debian13 " + b64("ssh-ed25519 AAAA\nssh-ed25519 BBBB"),
                "create " + USER + " debian13 " + b64(KEY + "; rm -rf /"),
                "create " + USER + " debian13 " + b64(KEY + " --privileged"),
                "create " + USER + " debian13 " + b64(KEY) + " extra",
                "run alpine",
                "$(touch " + dir.resolve("pwned") + ")",
                "create " + USER + " `touch " + dir.resolve("pwned") + "` " + b64(KEY),
                "");
        for (String command : bad) {
            Result r = run(command);
            assertThat(r.exit()).as("should refuse: " + command).isNotZero();
        }
        assertThat(started()).isFalse();
        assertThat(dir.resolve("pwned")).doesNotExist();
    }

    @Test
    void theCapStopsNewSandboxesWithAFriendlyMessage() throws Exception {
        Result r = run("create " + USER + " debian13 " + b64(KEY), Map.of("STUB_PS", "abc\ndef\n"));
        assertThat(r.exit()).isEqualTo(3);
        assertThat(r.err()).contains("capacity");
        assertThat(started()).isFalse();
    }

    @Test
    void portsAlreadyInUseAreSkipped() throws Exception {
        Result r = run("create " + USER + " debian13 " + b64(KEY), Map.of("STUB_PORTS", "127.0.0.1:22000->2222/tcp"));
        assertThat(r.out()).contains("port=22001");
        assertThat(recorded()).contains("-p 127.0.0.1:22001:2222");
    }

    @Test
    void destroyRemovesOnlyTheNamedSandbox() throws Exception {
        Result r = run("destroy " + USER + " ubuntu24");
        assertThat(r.exit()).isZero();
        assertThat(recorded()).contains("rm -f shellogue-demo-" + USER + "-ubuntu24");
        assertThat(run("destroy " + USER).exit()).isNotZero();
    }

    @Test
    void reapRemovesOnlyOldSandboxes() throws Exception {
        long old = System.currentTimeMillis() / 1000 - 5 * 3600;
        long fresh = System.currentTimeMillis() / 1000 - 60;
        String listing = "shellogue-demo-a-debian13 " + old + "\nshellogue-demo-b-debian13 " + fresh + "\n";
        Result r = run("reap", Map.of("STUB_LIST", listing));
        assertThat(r.exit()).as(r.err()).isZero();
        assertThat(r.out()).contains("removed shellogue-demo-a-debian13").doesNotContain("shellogue-demo-b-debian13");
        assertThat(recorded()).contains("rm -f shellogue-demo-a-debian13").doesNotContain("rm -f shellogue-demo-b-debian13");
    }

    @Test
    void everyListingIsLimitedToLabelledContainers() throws Exception {
        run("list");
        run("reap");
        assertThat(recorded().lines().filter(l -> l.startsWith("ps "))).isNotEmpty()
                .allMatch(l -> l.contains("label=shellogue.demo=true"));
    }
}
