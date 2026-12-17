package io.shellogue.ssh;

/** Runs one command on the sandbox VM's forced-command wrapper. The only way Shellogue reaches the VM. */
public interface SandboxControl {

    record Result(int exit, String out, String err) {
        public boolean ok() { return exit == 0; }
    }

    /** {@code command} is what the wrapper receives as SSH_ORIGINAL_COMMAND, e.g. {@code list}. */
    Result run(String command);
}
