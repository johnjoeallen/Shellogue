package io.shellogue.auth;

import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;

/**
 * The address a request came from, for the audit log and rate limits. Behind the Ignition proxy the connecting address
 * is the proxy's, so the first X-Forwarded-For entry is used when it looks like an address. That header can be
 * forged by a client that reaches the app directly, so it only ever feeds logging and a per-address limit; the
 * per-account limit does not depend on it.
 */
public final class ClientIp {

    private static final Pattern ADDRESS = Pattern.compile("[0-9a-fA-F:.]{2,45}");

    private ClientIp() { }

    public static String of(HttpServletRequest r) { return pick(r.getHeader("X-Forwarded-For"), r.getRemoteAddr()); }

    public static String pick(String forwardedFor, String remote) {
        if (forwardedFor != null) {
            String first = forwardedFor.split(",")[0].strip();
            if (ADDRESS.matcher(first).matches()) return first;
        }
        return remote == null ? "" : remote;
    }
}
