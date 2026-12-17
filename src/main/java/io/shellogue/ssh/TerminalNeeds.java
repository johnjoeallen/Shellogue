package io.shellogue.ssh;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Which commands need a real terminal. The conversational shell has no terminal, so a full-screen program either
 * fails or waits for input that never comes. Three things look for them: this class's list of programs that always
 * need one (checked before running), its patterns for the messages programs print when they do not get one (checked
 * after a failure), and a page-side timer for the ones that just sit there.
 *
 * <p>Everything here is a hint for the user to act on, never a reason to run or refuse anything by itself. A command is
 * only looked at when it is one simple command: a pipeline, a list or a redirect is left alone, because
 * {@code vim x | cat} and {@code less file | head} do not need a terminal.
 */
final class TerminalNeeds {

    private TerminalNeeds() { }

    /** The program a simple command runs, and its arguments. */
    record Call(String program, List<String> args) { }

    private static final Pattern OPERATORS = Pattern.compile("[|;&<>`\\n\\r]|\\$\\(");
    private static final Pattern ASSIGNMENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*=.*");

    /** Programs that run another one: the other one is the one that matters. Value is the options that take a value. */
    private static final Map<String, Set<String>> WRAPPERS = Map.of(
            "sudo", Set.of("-u", "-g", "-h", "-p", "-C", "-D", "-R", "-T", "-U", "-r", "-t"),
            "doas", Set.of("-u", "-C"),
            "env", Set.of("-u", "-C", "-S"),
            "nohup", Set.of(),
            "time", Set.of("-f", "-o"),
            "command", Set.of(),
            "exec", Set.of("-a"),
            "nice", Set.of("-n"),
            "ionice", Set.of("-c", "-n", "-p"),
            "timeout", Set.of("-k", "-s"));

    /** The program a command runs, or empty if it is not one simple command. */
    static Optional<Call> parse(String command) {
        if (command == null) return Optional.empty();
        String c = command.strip();
        if (c.isEmpty() || OPERATORS.matcher(c).find()) return Optional.empty();
        List<String> tokens = new ArrayList<>(List.of(c.split("\\s+")));
        int i = 0;
        while (i < tokens.size()) {
            String t = tokens.get(i);
            if (ASSIGNMENT.matcher(t).matches()) { i++; continue; }
            Set<String> valued = WRAPPERS.get(base(t));
            if (valued == null) break;
            i++;
            String wrapper = base(t);
            while (i < tokens.size() && tokens.get(i).startsWith("-")) {
                String opt = tokens.get(i++);
                if (valued.contains(opt) && i < tokens.size()) i++;
            }
            if (wrapper.equals("timeout") && i < tokens.size()) i++; // the duration
            while (wrapper.equals("env") && i < tokens.size() && ASSIGNMENT.matcher(tokens.get(i)).matches()) i++;
        }
        if (i >= tokens.size()) return Optional.empty();
        String program = base(tokens.get(i));
        if (!program.matches("[A-Za-z0-9._+-]{1,64}")) return Optional.empty();
        return Optional.of(new Call(program, List.copyOf(tokens.subList(i + 1, tokens.size()))));
    }

    private static String base(String word) {
        int slash = word.lastIndexOf('/');
        return slash >= 0 ? word.substring(slash + 1) : word;
    }

    // ---- before running: programs that always need a terminal ----

    private static final Set<String> EDITORS = Set.of("vim", "vi", "nvim", "view", "vimdiff", "rvim", "nano", "pico", "emacs",
            "micro", "joe", "jed", "ne", "mcedit", "mc", "ranger", "nnn", "vifm", "tig", "lazygit", "k9s", "cmus", "mutt", "alpine",
            "irssi", "weechat", "htop", "btop", "bpytop", "nload", "glances", "nmon", "iotop", "iftop", "ncdu", "atop",
            "lynx", "w3m", "links", "watch", "visudo", "passwd", "chsh", "chfn", "su");

    /** Options that make an otherwise full-screen program print and exit. */
    private static final Map<String, Set<String>> BATCH_FLAGS = Map.ofEntries(
            Map.entry("vim", Set.of("-es", "-Es")), Map.entry("vi", Set.of("-es", "-Es")), Map.entry("nvim", Set.of("--headless")),
            Map.entry("emacs", Set.of("--batch", "-batch")), Map.entry("iotop", Set.of("-b", "--batch")),
            Map.entry("iftop", Set.of("-t")), Map.entry("nmon", Set.of("-f")), Map.entry("glances", Set.of("--stdout", "-q", "--quiet")),
            Map.entry("ncdu", Set.of("-o")), Map.entry("lynx", Set.of("-dump", "-source")), Map.entry("w3m", Set.of("-dump")),
            Map.entry("links", Set.of("-dump")), Map.entry("atop", Set.of("-w", "-r")), Map.entry("watch", Set.of()));

    /** Interactive consoles that sit waiting for input when started with no arguments. */
    private static final Set<String> CONSOLES = Set.of("python", "python2", "python3", "ipython", "ipython3", "bpython", "node", "nodejs",
            "irb", "pry", "lua", "luajit", "psql", "mysql", "mariadb", "sqlite3", "redis-cli", "mongosh", "bash", "sh", "zsh", "fish", "dash",
            "ksh", "tcsh", "csh");

    private static final Set<String> CONTAINER_TOOLS = Set.of("docker", "podman", "kubectl", "nerdctl");

    /** True if this command needs a terminal whatever its output would be. */
    static boolean needsTerminal(Call c) {
        String p = c.program();
        List<String> a = c.args();
        // Asking for help or the version prints and exits. Only the first argument counts: in `watch df -h` the -h is df's.
        if (!a.isEmpty() && Set.of("--version", "--help", "-V", "-h").contains(a.get(0))) return false;
        if (p.equals("top")) return !hasFlag(a, "-b");
        if (p.equals("crontab")) return hasFlag(a, "-e");
        if (p.equals("tmux")) return a.isEmpty() || Set.of("new", "new-session", "attach", "attach-session", "a", "at").contains(a.get(0));
        if (p.equals("screen")) return a.isEmpty() || hasFlag(a, "-r") || hasFlag(a, "-R") || hasFlag(a, "-x");
        if (CONTAINER_TOOLS.contains(p)) return a.stream().anyMatch(x -> x.equals("--tty") || x.equals("-it") || x.equals("-ti") || x.equals("-t"));
        if (CONSOLES.contains(p)) return a.isEmpty();
        if (EDITORS.contains(p)) {
            Set<String> batch = BATCH_FLAGS.getOrDefault(p, Set.of());
            return a.stream().noneMatch(batch::contains);
        }
        return false;
    }

    /** True if a short option (such as -b) is present, alone or inside a bundle like -bn1. */
    private static boolean hasFlag(List<String> args, String flag) {
        char letter = flag.charAt(1);
        for (String x : args) {
            if (x.equals(flag)) return true;
            if (x.length() > 2 && x.charAt(0) == '-' && x.charAt(1) != '-' && x.chars().skip(1).allMatch(Character::isLetterOrDigit) && x.indexOf(letter) > 0) return true;
        }
        return false;
    }

    // ---- after a failure: what programs say when they do not get a terminal ----

    private static final Pattern SIGNATURE = Pattern.compile("(?i)("
            + "not a tty|not a terminal|is not a tty|no tty present|must be run from a terminal|must be run in a terminal|"
            + "needs a terminal|requires a terminal|terminal is required|a terminal is required|term environment variable not set|"
            + "error opening terminal|failed tty get|can'?t open tty|cannot open /dev/tty|unable to open terminal|"
            + "raw mode is not supported|stdin is not a tty|input is not a terminal|inappropriate ioctl for device|"
            + "output is not to a terminal|input is not from a terminal|unknown terminal type|terminal type not set)");

    /** The line of output that shows the program needed a terminal, or empty. Looks at the end of the output only. */
    static Optional<String> evidence(int exit, String output) {
        if (exit == 0 || output == null || output.isEmpty()) return Optional.empty();
        String tail = output.length() > 4000 ? output.substring(output.length() - 4000) : output;
        for (String line : tail.split("\\R")) {
            if (SIGNATURE.matcher(line).find()) {
                String clean = line.replaceAll("[^\\x20-\\x7E]", "?").strip();
                return Optional.of(clean.length() > 200 ? clean.substring(0, 200) : clean);
            }
        }
        return Optional.empty();
    }

    /**
     * Programs whose need for a terminal depends on how they are called: shells and interpreters, wrappers, and tools
     * with many subcommands. A failure of one of these says little about the program, so it is never learned.
     */
    private static final Set<String> AMBIGUOUS = Set.of("sh", "bash", "zsh", "dash", "ksh", "fish", "tcsh", "csh", "env", "sudo", "doas", "su",
            "python", "python2", "python3", "node", "nodejs", "perl", "ruby", "php", "java", "lua", "awk", "gawk", "sed", "ssh", "scp", "sftp",
            "xargs", "nohup", "time", "timeout", "exec", "nice", "ionice", "stdbuf", "command", "git", "make", "docker", "podman", "kubectl",
            "nerdctl", "apt", "apt-get", "dpkg", "yum", "dnf", "zypper", "pip", "pip3", "npm", "npx", "yarn", "cargo", "go", "mvn", "gradle",
            "systemctl", "journalctl", "ansible", "ansible-playbook", "terraform", "eval", "source", ".");

    static boolean learnable(String program) {
        return program != null && !AMBIGUOUS.contains(program.toLowerCase(Locale.ROOT));
    }
}
