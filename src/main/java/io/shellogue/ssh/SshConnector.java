package io.shellogue.ssh;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.PreDestroy;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.keyverifier.ServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver;
import org.springframework.stereotype.Component;

/** Opens authenticated SSH sessions, always to a pinned host key and always through the egress policy. */
@Component
public class SshConnector {

    private static final int TIMEOUT_SECONDS = 10;

    public record Scanned(String key, String fingerprint) { }

    private final EgressPolicy egress;
    private final KeyCipher cipher;
    private final UserHostKeyRepository keys;
    private final AdminKeyRepository adminKeys;
    private final SshClient client;

    SshConnector(EgressPolicy egress, KeyCipher cipher, UserHostKeyRepository keys, AdminKeyRepository adminKeys) {
        this.egress = egress;
        this.cipher = cipher;
        this.keys = keys;
        this.adminKeys = adminKeys;
        this.client = SshClient.setUpDefaultClient();
        this.client.start();
    }

    @PreDestroy
    void stop() { client.stop(); }

    /** What host key is at this address now? Used by an administrator to pin it. */
    public Scanned scan(String hostname, int port, String account) {
        InetAddress address = egress.resolve(hostname);
        AtomicReference<PublicKey> seen = new AtomicReference<>();
        ServerKeyVerifier capture = (s, remote, key) -> { seen.set(key); return true; };
        SshClient scanner = SshClient.setUpDefaultClient();
        scanner.setServerKeyVerifier(capture);
        scanner.start();
        try (ClientSession s = scanner.connect(account, new InetSocketAddress(address, port)).verify(TIMEOUT_SECONDS, TimeUnit.SECONDS).getSession()) {
            // The key is exchanged before authentication; no credentials are sent.
            if (seen.get() == null) s.auth().verify(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (IOException | RuntimeException e) {
            if (seen.get() == null) throw new IllegalArgumentException("Could not reach " + hostname + ":" + port + " (" + rootMessage(e) + ")");
        } finally {
            scanner.stop();
        }
        PublicKey key = seen.get();
        if (key == null) throw new IllegalArgumentException("The host did not present a key.");
        return new Scanned(PublicKeyEntry.toString(key), KeyUtils.getFingerPrint(key));
    }

    /** Opens an authenticated session for this user on this host as the given account. The caller closes it. */
    public ClientSession connect(Host host, String account, UUID userId) {
        return open(host, account, () -> keyPairFor(host, userId));
    }

    /** Opens a session as the host's management account using this administrator's key. The caller closes it. */
    public ClientSession connectManagement(Host host, UUID adminId) {
        if (host.managementAccount() == null) throw new SshFailure(SshFailure.Kind.NO_ACCESS, "This host has no management account.");
        return open(host, host.managementAccount(), () -> adminKeyPair(adminId));
    }

    /** The identity is produced only after the host key has been verified. */
    private ClientSession open(Host host, String account, java.util.function.Supplier<KeyPair> identity) {
        InetAddress address;
        try {
            address = egress.resolve(host.hostname());
        } catch (IllegalArgumentException e) {
            throw new SshFailure(SshFailure.Kind.UNREACHABLE, e.getMessage(), e);
        }
        PublicKey pinned = parse(host.hostKey());
        AtomicBoolean keyRejected = new AtomicBoolean();
        CountDownLatch decided = new CountDownLatch(1);
        ServerKeyVerifier verifier = (s, remote, presented) -> {
            boolean same = KeyUtils.compareKeys(pinned, presented);
            if (!same) keyRejected.set(true);
            decided.countDown();
            return same;
        };
        SshClient c = SshClient.setUpDefaultClient();
        c.setServerKeyVerifier(verifier);
        c.start();
        ClientSession session = null;
        try {
            session = c.connect(account, new InetSocketAddress(address, host.port())).verify(TIMEOUT_SECONDS, TimeUnit.SECONDS).getSession();
            // Wait for the verdict on the host key before touching any key material of ours.
            if (!decided.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) throw new IOException("timed out waiting for the host key");
            if (keyRejected.get()) throw new IOException("host key rejected");
            session.addPublicKeyIdentity(identity.get());
            session.auth().verify(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            ClientSession ready = session;
            // Stop the private client when this session closes.
            ready.addCloseFutureListener(f -> c.stop());
            return ready;
        } catch (IOException | RuntimeException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            closeQuietly(session);
            c.stop();
            String m = String.valueOf(rootMessage(e)).toLowerCase();
            if (keyRejected.get()) {
                throw new SshFailure(SshFailure.Kind.HOST_KEY_CHANGED, "The host key presented by " + host.name() + " does not match the pinned key. An administrator must review it.", e);
            }
            if (m.contains("no more authentication methods") || m.contains("authentication") || m.contains("auth fail")) {
                throw new SshFailure(SshFailure.Kind.AUTH_FAILED, "The host refused the key for " + account + " on " + host.name() + ". The public key may not be installed for that account.", e);
            }
            if (m.contains("refused")) throw new SshFailure(SshFailure.Kind.REFUSED, "Connection refused by " + host.name() + ".", e);
            throw new SshFailure(SshFailure.Kind.UNREACHABLE, "Could not reach " + host.name() + " (" + rootMessage(e) + ").", e);
        }
    }

    private static void closeQuietly(ClientSession s) {
        if (s != null) s.close(true);
    }

    static String rootMessage(Throwable t) {
        Throwable r = t;
        while (r.getCause() != null && r.getCause() != r) r = r.getCause();
        return r.getMessage() == null ? r.getClass().getSimpleName() : r.getMessage();
    }

    static PublicKey parse(String line) {
        try {
            return PublicKeyEntry.parsePublicKeyEntry(line).resolvePublicKey(null, Collections.emptyMap(), PublicKeyEntryResolver.FAILING);
        } catch (Exception e) {
            throw new IllegalStateException("Stored key is not valid", e);
        }
    }

    /** The public key line the user's key on this host presents; creates the key on first use. */
    public String publicKeyFor(Host host, UUID userId) {
        keyPairFor(host, userId);
        return keys.findById(new UserHostKey.Key(host.id(), userId)).orElseThrow().publicKey();
    }

    /** The administrator's own public key, to be installed on hosts' management accounts; created on first use. */
    public String adminPublicKey(UUID adminId) {
        adminKeyPair(adminId);
        return adminKeys.findById(adminId).orElseThrow().publicKey();
    }

    private synchronized KeyPair keyPairFor(Host host, UUID userId) {
        var id = new UserHostKey.Key(host.id(), userId);
        var stored = keys.findById(id);
        if (stored.isPresent()) {
            KeyPair kp = load(stored.get().privateKey());
            if (kp != null) return kp;
            keys.deleteById(id); // encrypted under a previous secret: replace it
        }
        var fresh = generate("shellogue-" + host.name());
        keys.save(new UserHostKey(host.id(), userId, PublicKeyEntry.toString(fresh.pair().getPublic()), fresh.encryptedPrivate()));
        return fresh.pair();
    }

    private synchronized KeyPair adminKeyPair(UUID adminId) {
        var stored = adminKeys.findById(adminId);
        if (stored.isPresent()) {
            KeyPair kp = load(stored.get().privateKey());
            if (kp != null) return kp;
            adminKeys.deleteById(adminId);
        }
        var fresh = generate("shellogue-admin");
        adminKeys.save(new AdminKey(adminId, PublicKeyEntry.toString(fresh.pair().getPublic()), fresh.encryptedPrivate()));
        return fresh.pair();
    }

    /** The stored key pair, or null if it was encrypted under a previous secret. */
    private KeyPair load(String encrypted) {
        byte[] pem = cipher.decrypt(encrypted);
        if (pem == null) return null;
        try {
            var pairs = SecurityUtils.loadKeyPairIdentities(null, NamedResource.ofName("shellogue"),
                    new ByteArrayInputStream(pem), FilePasswordProvider.EMPTY);
            return pairs.iterator().next();
        } catch (Exception e) {
            throw new IllegalStateException("Stored key is unreadable", e);
        }
    }

    private record Fresh(KeyPair pair, String encryptedPrivate) { }

    private Fresh generate(String comment) {
        try {
            KeyPair kp = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256);
            ByteArrayOutputStream pem = new ByteArrayOutputStream();
            OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(kp, comment, null, pem);
            return new Fresh(kp, cipher.encrypt(pem.toByteArray()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
