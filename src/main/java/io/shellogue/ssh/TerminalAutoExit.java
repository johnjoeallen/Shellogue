package io.shellogue.ssh;

/**
 * For a terminal Shellogue opened by itself to run one program (the offer to "Open in terminal"), so that the terminal
 * can close itself when the program is done. The command is typed into the terminal's own shell, as a user would, with
 * "leave the shell if it succeeded" added after it:
 *
 * <pre>vim notes.txt; [ $? -eq 0 ] &amp;&amp; exit</pre>
 *
 * A program that ends normally closes the terminal. One that fails (command not found, Ctrl-C, a non-zero exit) leaves
 * the shell open, so the error can be read. Typing into the shell, rather than running the program some other way, keeps
 * the user's own environment, aliases and working directory.
 *
 * <p>The suffix is only added where appending text to the line cannot change what the line means. A command that has a
 * comment, a line break, a trailing {@code &} (background), {@code |} or {@code \}, a here-document or an unbalanced
 * quote is typed as it is, and the terminal then stays open: closing itself is a convenience, never worth running
 * something differently.
 */
final class TerminalAutoExit {

    static final String SUFFIX = "; [ $? -eq 0 ] && exit";

    private TerminalAutoExit() { }

    /** The line to type: the command with the suffix, or just the command if the suffix cannot be added safely. */
    static String wrap(String command) {
        String c = command == null ? "" : command.strip();
        while (c.endsWith(";")) c = c.substring(0, c.length() - 1).stripTrailing(); // "a;" + "; x" would be a syntax error
        if (c.isEmpty() || !safeToAppendTo(c)) return command == null ? "" : command.strip();
        return c + SUFFIX;
    }

    static boolean safeToAppendTo(String c) {
        if (c.indexOf('\n') >= 0 || c.indexOf('\r') >= 0 || c.indexOf('#') >= 0 || c.contains("<<")) return false;
        char last = c.charAt(c.length() - 1);
        if (last == '&' && !c.endsWith("&&")) return false; // background: "x &; y" is a syntax error
        if (last == '&' || last == '|' || last == '\\') return false; // unfinished
        // Walk the line the way the shell reads quotes: nothing is special inside single quotes, a backslash escapes the
        // next character outside them, and a quote of the other kind inside double quotes is just a character. The line
        // is only safe when every quote, bracket and brace it opened is closed.
        boolean single = false, dbl = false;
        int parens = 0, braces = 0, backticks = 0;
        for (int i = 0; i < c.length(); i++) {
            char ch = c.charAt(i);
            if (single) { if (ch == '\'') single = false; continue; }
            if (ch == '\\') { i++; continue; }
            if (ch == '`') { backticks++; continue; }
            if (dbl) { if (ch == '"') dbl = false; continue; }
            switch (ch) {
                case '\'' -> single = true;
                case '"' -> dbl = true;
                case '(' -> parens++;
                case ')' -> parens--;
                case '{' -> braces++;
                case '}' -> braces--;
                default -> { }
            }
        }
        return !single && !dbl && parens == 0 && braces == 0 && backticks % 2 == 0;
    }
}
