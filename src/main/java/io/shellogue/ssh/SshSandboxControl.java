package io.shellogue.ssh;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.EnumSet;

import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.session.ClientSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Reaches the sandbox VM over SSH with Shellogue's own control key, to a pinned host key, through the egress policy. */
@Component
@ConditionalOnProperty(name = "shellogue.demo.enabled", havingValue = "true")
class SshSandboxControl implements SandboxControl {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    private final SshConnector connector;
    private final String host;
    private final int port;
    private final String user;
    private final String hostKey;

    SshSandboxControl(SshConnector connector,
                      @Value("${shellogue.demo.sandbox-host}") String host,
                      @Value("${shellogue.demo.control-port}") int port,
                      @Value("${shellogue.demo.control-user}") String user,
                      @Value("${shellogue.demo.control-host-key:}") String hostKey) {
        this.connector = connector;
        this.host = host;
        this.port = port;
        this.user = user;
        this.hostKey = hostKey == null ? "" : hostKey.strip();
    }

    @Override
    public Result run(String command) {
        if (hostKey.isEmpty()) {
            throw new SshFailure(SshFailure.Kind.UNREACHABLE,
                    "The sandbox VM's host key is not configured (SHELLOGUE_DEMO_CONTROL_HOST_KEY). Run: demo-vm/vm.sh host-key");
        }
        Host control = new Host("sandbox-control", host, port, null, hostKey, SshConnector.fingerprintOf(hostKey));
        try (ClientSession session = connector.connectControl(control, user);
             ChannelExec ch = session.createExecChannel(command)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            ch.setOut(out);
            ch.setErr(err);
            ch.open().verify(TIMEOUT);
            ch.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), TIMEOUT);
            Integer status = ch.getExitStatus();
            return new Result(status == null ? 255 : status, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new SshFailure(SshFailure.Kind.UNREACHABLE, "The sandbox machine could not be reached (" + SshConnector.rootMessage(e) + ").", e);
        }
    }
}
