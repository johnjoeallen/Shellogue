package io.shellogue.ssh;

import java.util.UUID;

/** Makes sure a demo host's container exists before a shell is opened on it. Implemented by the demo sandbox service. */
public interface SandboxEnsurer {
    /** Throws SshFailure if the sandbox cannot be made ready. A no-op for a host that is not a sandbox. */
    void ensure(Host host, UUID userId);
}
