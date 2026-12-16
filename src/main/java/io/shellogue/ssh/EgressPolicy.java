package io.shellogue.ssh;

import java.net.InetAddress;
import java.net.UnknownHostException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Where Shellogue may open SSH connections to. Names are resolved once, every address must be acceptable,
 * and the caller connects to the resolved address rather than the name, so a later DNS change cannot move
 * a connection somewhere else (rebinding). Loopback is refused unless explicitly allowed for development.
 */
@Component
public class EgressPolicy {

    private final boolean allowLoopback;

    public EgressPolicy(@Value("${shellogue.ssh.allow-loopback:false}") boolean allowLoopback) {
        this.allowLoopback = allowLoopback;
    }

    /** Resolve {@code hostname} and return the address to connect to, or throw if any address is not allowed. */
    public InetAddress resolve(String hostname) {
        InetAddress[] all;
        try {
            all = InetAddress.getAllByName(hostname);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("Cannot resolve " + hostname);
        }
        for (InetAddress a : all) {
            String why = refusal(a);
            if (why != null) throw new IllegalArgumentException(hostname + " resolves to " + a.getHostAddress() + ", which is " + why + ".");
        }
        return all[0];
    }

    private String refusal(InetAddress a) {
        if (a.isAnyLocalAddress()) return "the unspecified address";
        if (a.isMulticastAddress()) return "a multicast address";
        if (a.isLinkLocalAddress()) return "a link-local address (this includes cloud metadata services)";
        if (a.isLoopbackAddress() && !allowLoopback) return "a loopback address";
        byte[] b = a.getAddress();
        if (b.length == 16 && (b[0] & 0xff) == 0xfd && b[1] == 0x00 && b[2] == 0x0e && b[3] == (byte) 0xc2) return "a cloud metadata address";
        return null;
    }
}
