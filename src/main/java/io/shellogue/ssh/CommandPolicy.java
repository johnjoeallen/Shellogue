package io.shellogue.ssh;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Optional global restriction on what a browser user may run. It is off by default now: every command a user with a
 * grant types is run, and is recorded in the audit log first. Set {@code SHELLOGUE_RESTRICT_COMMANDS=true} to turn it
 * back on. When enabled, a command is accepted only if it is one simple command whose name is on a short list
 * of read-only commands and whose arguments use a deliberately narrow character set.
 *
 * <p>The checks are strict rather than clever: the input is never parsed as shell. Anything that could chain,
 * substitute, redirect, expand or quote (newline, {@code ; & | < > ` $ ( ) { } * ? ~ ! # \ " '}) simply does not
 * match the argument pattern, and the command name must be a bare word, so paths, assignments and aliases
 * cannot be named. Commands that can change the host when given an argument ({@code date}, {@code hostname}) are
 * allowed without arguments only.
 */
@Component
public class CommandPolicy {

    /** Arguments: words of letters, digits and {@code _ . / : = , @ % + -}, separated by single spaces. */
    private static final Pattern ARGUMENTS = Pattern.compile("[A-Za-z0-9_./:=,@%+-]+( [A-Za-z0-9_./:=,@%+-]+)*");
    private static final Pattern NAME = Pattern.compile("[a-z]+");

    /** Safe to run with no arguments only, because an argument can change state or be used to read data. */
    private static final Set<String> NO_ARGUMENTS = Set.of("date", "hostname", "pwd", "uptime", "whoami");

    /**
     * Options that turn an informative command into one that acts, never ends or reads a file the user did not name as an
     * argument to look at. Each is matched as a whole word of the arguments.
     */
    private static final Map<String, Pattern> FORBIDDEN = Map.of(
            "ss", forbid("-[a-zA-Z]*[KNFE][a-zA-Z]*", "--kill", "--net", "--filter", "--events"), // -K closes sockets; -F reads a filter file; -E never ends
            "lsof", forbid("-[a-zA-Z]*r\\d*", "\\+r\\d*"), // repeat mode never ends
            "du", forbid("--files0-from=\\S*"), // names listed in a file, which are echoed back in error messages
            "findmnt", forbid("-[a-zA-Z]*[Fw][a-zA-Z]*", "--tab-file", "--poll")); // another table file; waiting for changes

    private static Pattern forbid(String... words) {
        return Pattern.compile("(?:^| )(?:" + String.join("|", words) + ")(?=[ =]|$)");
    }

    private final boolean enabled;
    private final Set<String> allowed;

    public CommandPolicy(
            @Value("${shellogue.commands.restrict:false}") boolean enabled,
            @Value("${shellogue.commands.allowed:ps,who,whoami,id,uname,hostname,uptime,date,w,last,df,du,free,ls,pwd,lsblk,findmnt,ss,pstree,lsof,vmstat,iostat,nproc,lscpu,lsmem,lspci,lsusb,cd}") String allowed) {
        this.enabled = enabled;
        this.allowed = new LinkedHashSet<>(Arrays.stream(allowed.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList());
    }

    public boolean enabled() { return enabled; }

    public Set<String> allowed() { return Set.copyOf(allowed); }

    /** Throws {@link IllegalArgumentException} (shown to the user) if the command may not run. */
    public void check(String command) {
        if (!enabled) return;
        String c = command == null ? "" : command.strip();
        if (c.isEmpty()) throw refused("Empty command.");
        int sp = c.indexOf(' ');
        String name = sp < 0 ? c : c.substring(0, sp);
        String args = sp < 0 ? "" : c.substring(sp + 1).strip();
        if (!NAME.matcher(name).matches() || !allowed.contains(name)) {
            throw refused("'" + printable(name) + "' is not allowed. Allowed commands: " + String.join(", ", allowed) + ".");
        }
        if (args.isEmpty()) return;
        if (NO_ARGUMENTS.contains(name)) throw refused("'" + name + "' does not take arguments here.");
        Pattern banned = FORBIDDEN.get(name);
        if (banned != null && banned.matcher(args).find()) throw refused("That option of '" + name + "' is not allowed here.");
        if (!ARGUMENTS.matcher(args).matches()) {
            throw refused("Only plain arguments are allowed: no pipes, chaining, redirects, quotes, variables, globs or substitution.");
        }
    }

    private static IllegalArgumentException refused(String why) {
        return new IllegalArgumentException("Restricted mode: " + why);
    }

    private static String printable(String s) {
        String t = s.length() > 40 ? s.substring(0, 40) + "…" : s;
        return t.replaceAll("[^\\x20-\\x7E]", "?");
    }
}
