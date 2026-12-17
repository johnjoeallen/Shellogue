package io.shellogue.ssh;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.session.ClientSession;
import org.springframework.stereotype.Service;

import io.shellogue.auth.AppUserRepository;

/**
 * Installs users' public keys into the allowed accounts of a host. It connects as the host's management
 * account with the administrator's key and runs one fixed command through sudo; no general root access.
 */
@Service
public class AccessProvisioner {

    public static final String HELPER = "/usr/local/sbin/shellogue-authkeys";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    public record Result(String account, boolean ok, String message) { }

    private final SshConnector connector;
    private final HostService hosts;
    private final AppUserRepository users;

    AccessProvisioner(SshConnector connector, HostService hosts, AppUserRepository users) {
        this.connector = connector;
        this.hosts = hosts;
        this.users = users;
    }

    /** Makes each allowed account's Shellogue-managed keys match the current grants. */
    public List<Result> apply(Host host, UUID adminId) {
        if (host.managementAccount() == null) throw new IllegalArgumentException("This host has no management account, so keys must be installed by hand.");
        var grants = hosts.grants(host.id());
        List<Result> results = new ArrayList<>();
        try (ClientSession session = connector.connectManagement(host, adminId)) {
            for (String account : hosts.accounts(host.id())) {
                StringBuilder keys = new StringBuilder();
                for (var g : grants) {
                    if (!g.account().equals(account)) continue;
                    users.findById(g.userId()).filter(u -> u.enabled()).ifPresent(u ->
                            keys.append(connector.publicKeyFor(host, u.id())).append(" shellogue:").append(u.username()).append('\n'));
                }
                results.add(install(session, account, keys.toString()));
            }
        } catch (SshFailure e) {
            throw new IllegalArgumentException(e.getMessage());
        } catch (IOException e) {
            throw new IllegalArgumentException("The management connection failed: " + SshConnector.rootMessage(e));
        }
        return results;
    }

    private Result install(ClientSession session, String account, String keys) {
        try (ChannelExec ch = session.createExecChannel("sudo -n " + HELPER + " " + account)) {
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            ch.setIn(new ByteArrayInputStream(keys.getBytes(StandardCharsets.UTF_8)));
            ch.setOut(new ByteArrayOutputStream());
            ch.setErr(err);
            ch.open().verify(TIMEOUT);
            ch.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), TIMEOUT);
            Integer status = ch.getExitStatus();
            if (status != null && status == 0) return new Result(account, true, "Keys installed.");
            String why = err.toString(StandardCharsets.UTF_8).strip();
            if (why.length() > 300) why = why.substring(0, 300);
            return new Result(account, false, status == null ? "No result from the host." : "Exit " + status + (why.isEmpty() ? "" : ": " + why));
        } catch (IOException e) {
            return new Result(account, false, SshConnector.rootMessage(e));
        }
    }
}
