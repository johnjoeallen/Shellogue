package io.shellogue.ssh;

/** A connection problem with a message that is safe to show the user. */
public class SshFailure extends RuntimeException {
    public enum Kind { HOST_KEY_CHANGED, AUTH_FAILED, UNREACHABLE, REFUSED, NO_ACCESS }
    private final Kind kind;
    public SshFailure(Kind kind, String message) { super(message); this.kind = kind; }
    public SshFailure(Kind kind, String message, Throwable cause) { super(message, cause); this.kind = kind; }
    public Kind kind() { return kind; }
}
