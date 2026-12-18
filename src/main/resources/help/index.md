# Shellogue help

Shellogue is a conversational shell for your own hosts. You type a command, it runs on the host over SSH, and the output comes back in the conversation. When Shellogue recognises the output it can draw it as a chart, table, tree or document instead of a wall of text. The raw output is always kept.

Type `/help <topic>` for a page on one thing, for example `/help visual`, `/help render` or `/help terminal`. Every link below opens its page here.

## What you can type

| Start with | What happens |
| --- | --- |
| `/` | a Shellogue command such as `/visual` or `/man ls`. Typing `/` on its own lists them. |
| `?` | a question for the AI assistant, if this server has one: `? why is /var full`. It advises; you run anything it suggests. |
| `\` | the rest runs in the host's shell exactly as written, with no drawing: `\cat README.md` |
| anything else | runs in the host's shell: `df -h`, `cd /var/log`, `/usr/bin/java -version` |

More on this in [what you can type](help:input) and [keyboard shortcuts](help:shortcuts).

## Hosts, chats and terminals

Each host account you may use appears in the sidebar. On it you work in **chats**, where you type commands and see results, and **terminals**, which are real terminals for programs that need one (`vim`, `top`, `less`). A chat keeps its working directory and environment between commands. Both are tabs, and you can have several of each: see [chats and terminals](help:chats-and-terminals).

- [`/chat`](help:chat) opens another chat, [`/terminal`](help:terminal) another terminal, [`/title`](help:title) names either.
- [`/hosts`](help:hosts), [`/connect`](help:connect), [`/sessions`](help:sessions) and [`/disconnect`](help:disconnect) list and open hosts and conversations.

## Seeing output as a picture

Turn drawing on with [`/visual`](help:visual). Then `df -h`, `free`, `lsblk -J`, `ps` and `ip -j` come back as bars, rings and tables, and `cat` or `bat` of a `.md`, `.json`, `.csv` or `.tsv` file comes back as a document, a tree or a table. See [visualisation](help:visualisation) for what is recognised.

- Change how an earlier output looks, without running it again: [`/chart`](help:chart), [`/table`](help:table), [`/tree`](help:tree) and [`/render`](help:render).
- Show the pictures in a markdown document: [`/images`](help:images).
- Keep a panel: [`/pin`](help:pin) puts it on the Dashboard and [`/export`](help:export) saves it as CSV.
- Find earlier commands: [`/history`](help:history).

## Reading manuals

[`/man`](help:man) and [`/info`](help:info) show the host's own manual pages in a panel beside the chat, with cross-references you can click. Esc closes the panel.

## Everything else

[`/clear`](help:clear), [`/forget`](help:forget), [`/wrap`](help:wrap), [`/timestamps`](help:timestamps), [`/keys`](help:keys), [`/watch`](help:watch), [`/stop`](help:stop) and [`/ai`](help:ai). If you are on a demo machine, read [demo machines](help:demo).

## Every command

| Command | What it does |
| --- | --- |
| [`/help`](help:help) | Open help and command discovery |
| [`/hosts`](help:hosts) | List authorised host profiles |
| [`/connect <host> [account]`](help:connect) | Connect or open a conversation on a host |
| [`/disconnect`](help:disconnect) | Close the current SSH connection |
| [`/sessions`](help:sessions) | List active conversations and sessions |
| [`/visual [reset]`](help:visual) | Toggle graphical output; reset forgets your Table/Chart choices |
| [`/man [section] <topic>`](help:man) | Show a manual page from the host in a panel beside the chat |
| [`/info <topic> \| <manual> <node>`](help:info) | Show an Info manual from the host in a panel beside the chat |
| [`/terminal`](help:terminal) | Open another terminal on this host |
| [`/chat [name]`](help:chat) | Open another chat on this host |
| [`/title <name> \| terminal <n> <name>`](help:title) | Name this chat or a terminal |
| [`/chart [bar]`](help:chart) | Chart selected output |
| [`/table`](help:table) | Render selected output as a table |
| [`/tree`](help:tree) | Render selected hierarchical output |
| [`/render [md\|json\|csv\|tsv]`](help:render) | Show the last output as a document, tree or table |
| [`/images [on\|off]`](help:images) | Load the remote images in the last document, or turn loading on or off for every document |
| [`/watch <interval> <cmd>`](help:watch) | Monitor a command (simulated hosts only so far) |
| [`/stop`](help:stop) | Stop the running command or watch |
| [`/pin`](help:pin) | Pin selected output to the dashboard |
| [`/export csv`](help:export) | Export selected structured output |
| [`/history [text]`](help:history) | Search past commands; open one to see its output, or show it again |
| [`/clear`](help:clear) | Clear the visible conversation (the saved history and audit log are kept) |
| [`/forget`](help:forget) | Clear this chat and delete its saved history, so it does not come back after a restart |
| [`/keys`](help:keys) | Manage SSH identities and host profiles |
| [`/ai [on\|off\|chat\|shell\|panel]`](help:ai) | Turn the AI assistant on or off, choose whether it sees your shell, show its panel |
| [`/wrap`](help:wrap) | Toggle line wrapping |
| [`/timestamps`](help:timestamps) | Toggle timestamps on output |
