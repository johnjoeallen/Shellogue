# What you can type

The first character of what you type decides where it goes.

| Start with | What happens |
| --- | --- |
| `/` | a Shellogue command, for example `/visual`. Typing `/` shows a list as you type, and a command that is typed in full runs without the list getting in the way. |
| `?` | a question for the AI assistant, for example `? why is /var full`. It answers in the conversation and can suggest commands, which you run yourself. See [`/ai`](help:ai) for what is sent with it. There is no assistant unless the server has a provider key. |
| `\` | a literal shell command: the backslash is removed and the rest runs exactly as written, shown as plain text with no drawing. `\cat README.md` shows the file as text, `\/visual` sends `/visual` to the shell. |
| anything else | runs in the host's shell. |

Paths and shell inputs that merely look like commands are left alone: `/usr/bin/java`, `find -name 'file?.txt'` and the like go to the shell. Only the names in the [command list](help:index) are Shellogue commands.

A command keeps running until it finishes. If it needs a terminal (an editor, a pager, a program that asks questions), Shellogue offers to open one: see [terminals](help:terminal).

See also [keyboard shortcuts](help:shortcuts).
