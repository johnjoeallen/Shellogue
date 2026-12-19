<p align="center"><img src="src/main/resources/static/logo.svg" alt="Shellogue" width="360"></p>

# Shellogue

Beyond the command line. Command. Converse. Visualise.

A self-hosted, browser-based SSH workspace that presents shell sessions as conversations rather than continuous terminal screens. You run ordinary shell commands, inspect each result as an independent output block, manage several servers, optionally visualise the data, and call an AI assistant only when you ask.

**A shell first. A visualisation workspace when required. An AI assistant on demand.**

Shellogue is fully functional without an AI provider, an API key or any external AI service. Remote hosts need only standard SSH access; no agent is installed on them.

![Shellogue with three panes: the chat showing df -hl drawn as a bar chart, the AI assistant's answer with suggested commands in its own panel, and the df manual page in a panel on the right](docs/images/ui-overview.png)

*A real conversation on a demo machine: `df -hl` drawn as a chart, the assistant's answer in its own panel beside the chat (with its suggested commands), and `/man df` open on the right. The raw output is always one click away. The assistant's answer here was written by a local stand-in service that reads the `df` output it is sent, not by a real model: no particular AI service is needed or assumed.*

> **Status: early development, not yet safe to expose to the internet.** Working today: accounts and an audit log, an admin-managed host inventory with pinned keys, real persistent SSH shells, a real terminal, native visualisation of command output and files, manual pages beside the chat, and throwaway demo machines. Not built yet: the separate signer and approval flow, passkeys, a refreshing dashboard, and AI that can act (the advice-only assistant works). The sign-in uses a temporary default administrator. See [What works today](#what-works-today) and the [Roadmap](#roadmap).
>
> The interface screenshots below are of the running application, connected over SSH to a real host. The AI approval images and the diagrams are design mock-ups of features that are not built yet, and are labelled as such.

**Contents:** [How it works](#how-it-works) · [Security model](#security-model) · [What works today](#what-works-today) · [Roadmap](#roadmap) · [Running locally](#running-locally) · [Configuration](#configuration) · [Documentation](#documentation)

![A df -h response drawn as capacity bars for each mount point, with the chat and terminal tabs above the conversation](docs/images/ui-disk-utilisation.png)

*A `df -h` response with visualisation on: commands on the right, output blocks on the left.*

## How it works

The interface resembles a messaging app. Your commands appear on the right and the responses on the left. Each response records its host, timestamp, duration, exit status and the original output, and output streams in as it arrives.

| You type | It goes to | Example |
| --- | --- | --- |
| An ordinary command | The remote shell | `df -h` |
| `/` | The application command palette | `/visual` |
| `?` | The optional AI assistant | `? why is /var full` |

- Ordinary commands never touch AI. Registered slash commands are handled locally.
- Unknown slash input, such as `/usr/bin/java -version`, goes to the shell.
- A leading `\` forces literal shell execution, for example `\/visual` or `\? `. It also turns off rendering for that command: `\cat README.md` or `\df -h` runs normally and shows plain text, with no document, table or chart.
- Typing `/` opens a searchable palette with help and argument hints. `?` calls the AI only when submitted as a request.

![The command palette after typing a slash, listing /help, /hosts, /connect, /disconnect, /sessions, /visual, /man and /info, each with a one-line description and its arguments](docs/images/ui-command-discovery.png)

*Typing `/` opens the command palette.*

### Persistent sessions

Each conversation owns one persistent remote shell, so the working directory, environment, functions and shell options carry from one command to the next:

```
> cd /var/log
> pwd
  /var/log
> export APP_ENV=production
> echo "$APP_ENV"
  production
```

You can switch conversations without closing the remote sessions. A lost connection or restart ends the shell state. The chat's history stays and comes back (see below), and the interface says plainly when the live shell is no longer attached.

**Saved history.** Each chat's commands, their output and your questions to the AI assistant with its answers are saved on the server, so a chat is still there after a restart, a reload or a new sign-in. It is shown above a line saying the shell was restarted: only text comes back, never the shell, so the working directory, variables and anything that was running are gone. Output has secrets removed first (the same redaction the AI assistant gets) and is cut at 64 KB a command; a chat keeps about 2 MB, oldest first out; entries are deleted after 30 days, with the chat when it is closed, and by `/forget`. Demo accounts are never saved. `SHELLOGUE_TRANSCRIPT_RETENTION_DAYS` changes the 30 days, and `0` turns saving off.

### Visualisation

Visualisation is off by default, independent of AI, and toggled per conversation with `/visual`. It changes how later output is shown, not what runs or how earlier blocks look.

- Deterministic **recipes** turn a command's output into a typed dataset. A recipe is a small JSON file: which commands it applies to, a short pipeline of steps, and how to draw the result. The server runs them when a command ends (so they are tested in CI), and the page only draws datasets. See [Visualisation recipes](docs/visualisation-recipes.md).
- Renderers are native components (capacity bars, a memory donut, device trees, sortable tables, bar charts and live line plots), never generated JavaScript or HTML.
- Unrecognised or ambiguous output falls back to raw text. Raw output is always kept, and the renderer never invents columns, units or values.
- Each recipe can say whether its output opens as a table or a chart (`default`), and your own choice wins: click Table or Chart and later output of that kind opens the same way, kept per user on the server. Raw is never remembered, and `/visual reset` forgets all your choices.
- Three switches are yours and kept per user on the server (`user_preference`, V15), so they come back after a reload, an update, a new sign-in or another browser: whether new conversations start with visualisation on (`/visual`), whether the AI assistant is on, and its context level (`/ai`). A switch you never chose has no stored value, so a default applies (a demo account's context starts on). A browser that had your earlier AI choices in its own storage sends them up the first time. Each change is audited as `preference.set`.
- Trees (device lists, JSON files) open and close: click an arrow or its row, or tab to it and press Enter or Space; Expand all and Collapse all sit above. A tree of up to 60 nodes opens fully; a larger one opens two levels, so a big file is not a wall of rows.
- Any compatible earlier block can be converted without re-running the command, using the Raw, Table, Chart, Tree and Document buttons or `/chart`, `/table`, `/tree` and `/render`.

Commands with a visualisation today. The match is on the command's first word, then the output must have the expected shape; otherwise it stays raw text.

| Command | Shown as | Requirements |
| --- | --- | --- |
| `df -h` | Capacity bars per mount point, with used, size and free under each, and an arrow for the other columns | The standard table. `df -i` and `df -T` are not recognised. |
| `free -h` | A ring of memory used against total, with used and available | Any of `-b`, `-k`, `-m`, `-g` or `-h`. |
| `du -h` (also `-s`, `-k`, `-m`, `-b`, `-c`, `-d N`, `-a`) | Expandable tree of paths, largest first, each with a bar, its size and a percentage of the largest path (100%), coloured green to yellow to red as it grows | Not `--si`, `-H`, `--time` or `-0`. Without `-h`, sizes are read as 1 KiB blocks. A big directory shows its 2000 largest paths and sums the rest into "N smaller items" rows. Output over 1 MiB is not drawn. A pipe through `sort` is fine; lines that are not `size<tab>path` (permission errors) are skipped. |
| `ls -l` (also `-la`, `-lh`, `-lS`, `-lt`) | Bars of file sizes, coloured green to yellow to red by size, with the permissions under the arrow. Directories are left out of the bars. | The long form only. `-g`, `-o`, `-G`, `-i`, `-s`, `-Z`, `--full-time` and `--time-style` change the columns, so those stay text. Names with runs of spaces are shown with single spaces. |
| `ss` (`-tn`, `-tnp`, `-tuln`, `-a`) | Sortable table of sockets: state, queues, local and peer address, process | The default columns, with or without the `Netid` column that `-t -u` adds. `-s` (summary) stays text. |
| `pstree` (also `-p`, `-n`, `-s`, `-u`) | Expandable tree of processes | Drawn with box characters or plain ones (`-A`, or a non-UTF-8 locale). `-G` and `-a` stay text. |
| `vmstat` (also `vmstat 1 5`, `-a`, `-w`, `-S M`) | Lines of user, system, I/O-wait and steal CPU over the samples, with the full table under Table | Needs two or more samples for a line (one sample opens as the table). `-s`, `-d`, `-D`, `-f`, `-m`, `-p` and `-t` stay text. |
| `top -b -n 1` (also `-bn1`, `-w N`) | Sortable table of every process: CPU, memory, size and state, with the memory columns read as bytes (`3.3g` and bare KiB alike) | Its columns can be your own: with a `COMMAND` column the table is by process name and sized by `RES`, and without one it is by PID and sized by `%CPU`. The command is run with `COLUMNS=512` in front, because without a terminal `top` cuts every line at 80 columns and loses the right-hand columns, `COMMAND` often among them; the audit log shows it. Type `COLUMNS=80 top -b -n 1` to keep the plain output (it then stays text). A single snapshot only. `top` on its own, `-b` without `-n 1`, `-1`, `-e`, `-E` and `-O` stay text. The summary lines above the table are not shown. |
| `df -i` | Bars of inode use per mount point, coloured as they fill | Not with `-h`. Filesystems that report no inodes (`-`) are left out. |
| `uptime` | Bars of the 1, 5 and 15 minute load average | The default output; `-p` and `-s` stay text. |
| `swapon --show` | Sortable table of swap areas | Not with `--bytes`, `--raw`, `--noheadings` or `--output`. |
| `findmnt -J` | Expandable tree of mounts, with source and file system type | Needs the JSON flag. Plain `findmnt` stays text. |
| `lsof -i` | Sortable table of open network files | Not with `-F`, `-t`, `-r` or `-s`, which change the output. |
| `who` | Table of logged-in sessions | The default columns; `-a`, `-b`, `-H` and similar stay text. |
| `w` | Table of sessions with what each is running | The default output; `-s`, `-f` and `-i` stay text. |
| `crontab -l` | Table of schedule and command, without comments and variables | `-u user` is accepted. `@reboot` style schedules work. |
| `git log --oneline` | Table of commit and subject | Not with `--graph`, `--format` or `--pretty`. |
| `git diff --stat` | Bars of changed lines per file, coloured green to red | Not with `--shortstat`, `--numstat` or `--stat-width`. Binary files are left out. |
| `git diff` | A document with a heading for each file (with `+added −removed`) and its lines coloured | The patch form only; the output must start with the diff. |
| `iostat -x` (also `-dx`) | Bars of disk utilisation (`%util`), coloured as they fill, with every column under Table | One report. Without `-x`, or with an interval and count, it stays text. |
| `systemctl` (also `list-units`, `--failed`, `--type=service`) | Sortable table of units: load, active, sub state, description | Not `status`, `show`, `cat`, `list-unit-files` or `list-timers`. |
| `journalctl -o json` | Sortable table of time (UTC), priority, unit, identifier and message | Needs `-o json` (not `json-pretty`). A count such as `-n 200` keeps it small. |
| `docker ps` (also `docker container ls`) | Sortable table of containers | Not with `--format` or `-q`. |
| `docker stats --no-stream` | Bars of CPU use per container, with the rest of the columns under Table | Needs `--no-stream`, or the command never ends. |
| `docker images` | Sortable table of images | Not with `--format`, `-q` or `--digests`. |
| `ping -c N host` | A line of the round-trip time in milliseconds over the replies | Needs a count, or the command never ends. `-f` and `-q` stay text. |
| `lsblk -J` | Expandable tree of block devices | Needs the JSON flag. Plain `lsblk` stays text. |
| `ps -eo pid,user,rss,comm` | Sortable table | Exactly those four columns in that order. Plain `ps aux` stays text. |
| `ip -j addr` (also `link`, `-json`) | Sortable table of interfaces: state, MTU, MAC, first address | Needs the JSON flag. Plain `ip addr` stays text. |
| `cat`, `bat` / `batcat` or `head -n N` on one `.md` or `.markdown` file | A rendered document: headings, lists, task lists, code, tables, quotes, links | Exactly one file and no other flags (`bat` may have `--plain`, `-p`, `-P`, `--paging=never`, `--color=never`). A pipe, a redirect, several files or `cat -n` stays text, because the text is no longer the file. |
| the same on a `.json` file | Tree of any JSON that opens and closes: an arrow on every object and list, with Expand all and Collapse all | Must parse as JSON. |
| the same on a `.csv` or `.tsv` file | Sortable table; columns that are all numbers become numbers | Every row must have the same number of fields as the header. |

![Network interfaces from ip -j addr as a table of interface, state, MTU, MAC and first address](docs/images/ui-network-interfaces.png)

*`ip -j addr`, drawn by a recipe: this one is a short JSON file, not code.*

### Files as documents, and /render

`cat README.md` with visualisation on shows the file as a document rather than as marked-up text, and `cat data.csv` or `cat package.json` as a table or a tree. The extension on the one file you named decides, and the raw text is always one click away on the Raw button.

![A README drawn as a document: a heading, a paragraph, an embedded diagram image, and a table of commands to try](docs/images/ui-markdown.png)

If the command does not say what the text is (`curl -s https://…/README`, or a file with no extension), say so afterwards: `/render md`, `/render json`, `/render csv` or `/render tsv` reads the last output (or the selected one) as that, without running anything again. `/render` on its own shows the structured view a block already has. `/render` needs visualisation on, like `/chart`, and refuses output that was cut off at the size limit, so you never see half a file presented as the whole.

![cat servers.csv drawn as a sortable table of hosts with numbers right-aligned](docs/images/ui-csv-file.png)

A markdown file is untrusted text, so it is never turned into HTML. The server parses it with [commonmark-java](https://github.com/commonmark/commonmark-java) (CommonMark with GitHub tables, strikethrough and task lists) into plain data, and the page draws that data with fixed components, inserting every string as text. Raw HTML in a file is shown as text, never run, and HTML comments are dropped. A link keeps its address only if it is `http` or `https` (a `javascript:` address, a relative path or anything else leaves just the words), links open in a new tab with `noopener noreferrer`, and images are never fetched: they show as `[image] alt text` with a link. The one exception is a picture written into the file itself as a `data:` address (`![](data:image/png;base64,...)`): it carries its own bytes and makes no request, so the server checks that it is really a PNG, JPEG, GIF or WebP (never SVG), no larger than 128 KiB and 4096 pixels a side, and the page then draws it. A document over 256 KiB, or one with an extreme number of nodes or levels of nesting, is shown as text.

**Remote images (off by default).** With `SHELLOGUE_IMAGES_PROXY=true` the server can fetch an image on your behalf, but only when you ask. Each remote image shows as `[image] alt text` with a **Load from example.org** button naming the host; a click loads that one image. `/images` loads the images in the last document (it says which hosts it is contacting, up to 20 images), and `/images on` or `/images off` does the same for every document until the page is reloaded. The page never fetches an image itself and its security policy still refuses remote images: the server fetches, checks and hands over the bytes. It accepts only `https` on port 443 and a real host name (never an IP address or a user name in the address), resolves the name once and refuses loopback, private, link-local, cloud-metadata, carrier-grade NAT and reserved addresses (written any way, including an IPv4 address inside an IPv6 one), connects to the address it checked, follows at most three redirects and checks each one the same way, sends no cookies or referrer, and refuses anything over 2 MiB, over 8192 pixels a side, slower than a few seconds, or that is not really a PNG, JPEG, GIF or WebP (the host's content type is not trusted; SVG is refused). Each fetch is audited by host only, and each person is limited to 60 a minute.

Adding a command is adding a file, not code: a recipe in `src/main/resources/visualisers/`, or in a directory named by `SHELLOGUE_VISUAL_RECIPES_DIR` (which can replace a built-in one). The language has no loops or code, every run has time and size limits, and a recipe that does not fit the output shows the raw text. [Visualisation recipes](docs/visualisation-recipes.md) is the reference, with a worked example (`ss`).

Every output panel has a chevron that folds it down to a one-line heading (with how many lines it holds) and back, and a ✕ that removes the panel from the conversation; the command above it stays. ✕ is not offered while the command is still running (use `/stop`). A closed panel is gone: it no longer appears in `/history` or in what "chat + shell" sends the assistant, though a copy pinned to the Dashboard stays there.

With visualisation off, output stays as raw text, with copy, fold and close buttons:

![Raw df output as plain text with copy, fold and close buttons, and Visualisation OFF under the command box](docs/images/ui-raw-output-toolbar.png)

When output is long, Ctrl+click anywhere in a panel folds it (Ctrl+Shift+click folds every panel), and **Ctrl+Up / Ctrl+Down** hop between panels: Ctrl+Up goes to the top of the panel above (the top of the one you are in, if it starts off the screen), and Ctrl+Down to the bottom of the panel that runs below the screen and then the top of the next one. The same on the Dashboard. See [`/shortcuts`](src/main/resources/help/shortcuts.md).

With it on, recognised output is drawn natively:

| Memory (`free -h`) | Devices (`lsblk -J`) |
| --- | --- |
| ![A memory ring showing 18% of 123 GiB used, with used and available](docs/images/ui-memory.png) | ![A device tree of nvme0n1 and its seven partitions, with sizes and mount points](docs/images/ui-block-devices.png) |

Earlier output can be converted afterwards without re-running anything. Here `ps` was run first with visualisation off, then `/visual` and `/chart bar` turned it into a chart:

![A bar chart of process memory for sshd-session, sshd, ps and bash, converted from earlier ps output](docs/images/ui-retrospective-chart.png)

The pipeline is deterministic. Raw output is always stored, and anything that does not parse into a valid dataset stays a raw text block:

![Flow from SSH command output through the raw store, format detection and adapters to a typed dataset, then tables, charts and trees, or a raw text block](docs/images/diagram-visualisation-pipeline.png)

Planned recipes: `last`, `mpstat`, `kubectl get`, and `git status`.

### Slash commands

`/help` `/hosts` `/connect` `/disconnect` `/sessions` `/chat` `/title` `/forget` `/visual` `/man` `/info` `/terminal` `/chart` `/table` `/tree` `/render` `/images` `/watch` `/stop` `/pin` `/export` `/history` `/clear` `/keys` `/ai` `/wrap` `/timestamps`, with `/upload` and `/download` planned. These are application features, not shell commands.

### Help: /help

`/help` opens Shellogue's own help in the same panel as `/man` and `/info`, beside the chat: one page covering what you can type, hosts, chats and terminals, visualisation and every command. `/help <topic>` shows one page (`/help visual`, `/help /render`, `/help terminal`); a name that is not a page lists the ones that are. Links between pages open in the panel, and the arrows and Esc work as they do for manual pages. It needs no host, so it works on every conversation, including simulated ones.

The pages are markdown files in `src/main/resources/help/`, one per topic, drawn by the same document renderer as any other markdown (see "Files as documents"). A link to another page is written `[/visual](help:visual)`; a `help:` link can only name a page. A test fails if a slash command has no page or is missing from the full page, or if a link points at a page that does not exist, so the help cannot quietly fall behind the commands.

### Manual pages: /man and /info

`/man ls`, `/man 5 passwd` and `/info coreutils "ls invocation"` open the host's own manual in a panel beside the conversation, so you can read about a command while you build it. They read from the connected host, so they show what is installed there (and say so if `man` or `info` is not installed). Cross-references are links: `date(1)` opens that page, an Info menu entry or `*note` opens that node, web addresses open in a new tab, and Info's Prev, Up and Next sit above the text. Back and Forward step through what you have read; Esc or the cross closes the panel.

![The manual page for ls in a panel beside the conversation, with SEE ALSO references and web addresses as links](docs/images/ui-man-panel.png)

![An Info node for ls in the panel, with its menu entries as links and Up and Next buttons](docs/images/ui-info-panel.png)

It runs a fixed `man` or `info` command on a separate channel of the conversation's SSH connection, so it works while a command is running and never touches the shell's variables or markers. Only plain names are accepted (letters, digits and `. _ + -`; section and node names are checked the same way), checked in the page and again on the server, so nothing you type is ever passed to a shell. Output is cleaned of escape sequences, cut at 2 MiB, shown as text only, and each request is limited per user and written to the audit log as `help.view`. It works in restricted mode too, because it can run nothing but that fixed command.

### Chats and terminals

A host account (you as `demo` on `web-01`, say) opens with one **Chat** and one **Terminal** tab. Each group has its own **+** and its own **x**, so you can have as many of either as you like, up to the limits below. The last chat and the last terminal tab cannot be closed.

- **Several chats.** **+ Chat** (or `/chat`, or `/chat Deploys` to name it) opens another conversation on the same host account, with its own shell, working directory and history. The first is called Chat 1, the next Chat 2, and so on. Double-click a tab to rename it, or type `/title Deploys` (`/title terminal 2 logs` for a terminal; one line of plain text, up to 80 characters for a chat and 40 for a terminal); closing a chat ends its shell and deletes it.
- **Terminals belong to the host account, not to a chat.** A new terminal starts in the working directory of the chat you opened it from, then lives on its own: closing that chat does not touch it, and any of your chats on that host account shows the same terminals. Terminals can be renamed the same way (40 characters).
- **Programs that need a terminal close theirs.** When Shellogue offers *Open in terminal* for `vim`, `top` and the like, the terminal it opens closes itself when the program ends well. If the program fails (command not found, Ctrl-C) the tab stays so you can read the error. A terminal you open yourself is never closed for you.

### Terminal mode

`/terminal` (or **+ Terminal**) opens a real terminal for full-screen programs such as `vim`, `top`, `htop` and `nano`: xterm.js in the browser, a pseudo-terminal on the host, with resize, colours and the mouse.

![Tabs for two chats and two terminals, and top running in the second terminal](docs/images/ui-terminal.png)

Each terminal is a separate shell on its own SSH connection, started in the current directory of the chat it was opened from. It does not share a chat's variables or aliases, and stopping a command in a chat never affects it.

- **Switching tabs ends nothing.** A hidden terminal keeps running, and the chat keeps working while you are in a terminal. The **x** on a tab closes that terminal (and what runs in it) and nothing else.
- **A terminal outlives the page.** Reload, or lose the connection, and the terminal and its program keep running. A reloaded page lists the running terminals as tabs; pick one to reattach, and you see its recent output again (the last 64 KiB of text, kept in memory only) and carry on. A full-screen program redraws itself. A tab marked *disconnected* reconnects when clicked.
- **One window at a time.** Opening a terminal in a second window takes it from the first, which shows *moved*; click the tab there to take it back.
- **When a terminal ends:** you close it, its program exits, your access to the host account is blocked or revoked (every terminal of that host account closes at once), the session has had no typing for 30 minutes, or nobody has looked at it for 15 minutes.
- **Limits** (settings, see below): 4 terminals per host account and 8 per user, 6 chats per host account, and 2 of each for a self-service demo account, so a runaway page cannot flood a host. A connection the host refuses or does not answer is retried twice before the tab reports it.

Access is checked on every message, so removing a user's access closes every terminal at once.

You rarely need to ask for it. Shellogue notices when a command needs a terminal:

![A prompt saying vi needs a terminal, with Open in terminal and Run here anyway buttons](docs/images/ui-terminal-offer.png)

- **Before running**, a single command such as `vim`, `htop`, `nano`, `tmux` or `python3` with no arguments is not run; you are offered the terminal, or "Run here anyway". Non-interactive forms such as `top -b`, `tmux ls` and `python3 script.py` run normally.
- **After a failure** that says it needed a terminal ("not a tty", "TERM environment variable not set", "a terminal is required"), you are offered "Run in terminal", and the program's name is remembered for that host so the terminal is offered first next time. Only the name is kept, never its arguments, and shells, interpreters and `sudo`, `git`, `docker` and similar are never remembered. Administrators can review and remove what was learned under *Terminal programs* in the admin pages.
- **A command that goes quiet** for eight seconds gets a note offering a terminal or Stop.

Nothing is re-run for you. **The audit log records that a terminal was opened and closed, not what was typed or shown in it**, because passwords are typed there; in restricted mode (`SHELLOGUE_RESTRICT_COMMANDS=true`) the terminal is refused. See [ADR 0008](docs/adr/0008-terminal.md).

### Monitoring and dashboards

`/watch 5s uptime` creates a cancellable scheduled collection job with an explicit host, command, interval and resource limits. Pin charts, tables and status views to a dashboard; none of this needs AI. Each visual panel has copy, export, pin and "make live" buttons. A pinned panel keeps the output it was pinned with.

**Live panels.** The live button (the circular arrow) on a panel from a real shell runs its command again every 5 seconds and redraws the panel in place, so `top -b -n 1`, `df -h`, `ss -tn` or `vmstat 1 2` can be left open and watched. The panel keeps how you were looking at it: the view (visual or raw), the table's sort order, which tree branches are open and its fold. A line under the panel says when it was last updated. The server does the repeating, under these rules:
- It repeats only a command it ran for you, never text sent by the page, and applies the command policy to every repeat.
- After the page is reloaded, panels replayed from history keep their live button but greyed out, because the server only repeats commands it ran for this page. Run the command again to make it live.
- It runs in the folder the command first ran in, in a subshell, so your own shell's folder and variables are not touched.
- The gap between runs is at least 2 seconds whatever the page asks, only one run at a time, and a round is skipped while you are running something else. A panel that is folded, in another chat, or in a hidden tab does not refresh.
- It stops when you press the button again, close the panel, or close the page, and by itself after 10 minutes, unless the panel is pinned (see below). A user can have at most 5 live panels.
- The audit log has one entry when it starts (`command.live.start`, with the command and interval) and one when it ends (`command.live.stop`, with the reason and the number of refreshes). The repeats are not logged one by one. Pick a short, read-only command: a live panel is a command run every 5 seconds. Stale data, collection errors and disconnected hosts are shown as such, never as zero measurements.

The pin works today, whether or not `/visual` is on: the pin icon on any panel that has a visual view (or `/pin`) adds it to the **Dashboard** page in the sidebar, and pinning again removes it. A dashboard here is not a fleet monitor. It is a page of the panels you pinned from your own commands, for example the `df -h` chart from one host next to a `free` ring from another. A pinned panel is the panel itself, not a copy of its output: it keeps all its buttons (visual or raw, live, copy, export, fold, unpin, close) and is redrawn when it refreshes. A live panel that you pin keeps refreshing while the Dashboard is open, and the 10-minute limit does not apply to it; the audit log records `command.live.pin` when that starts. It does not refresh while the Dashboard is not showing, and it stops when you close the page. Closing a pinned panel unpins it. One thing is still missing: pins live in the page, so reloading it loses them.

### Optional AI

`?` asks the assistant a question, for example `? why is /var full`. It is **advice only**: it explains output and suggests commands, and it never runs anything by itself. Each suggested command has **Copy**, **Paste** (into the command box, to read and press Enter) and **Run**. A click on Run asks you to confirm; Ctrl+click (Cmd+click on a Mac) runs it at once. A command run this way is tagged "from AI" in the conversation. Questions and answers appear in an **AI panel** to the right of the chat (before the manual panel), so the chat keeps only commands and their output (`/ai panel` shows or hides it).

![The chat shows df -hl as a bar chart with /opt/backups at 91%. The AI panel on the right answers a question about disk use, names that filesystem, and offers two suggested commands, each with Copy, Paste and Run buttons, with a note of what was sent and to where](docs/images/ui-ai-panel.png)

*A question with "chat + shell" context: the answer names the fullest filesystem in the `df` output that was sent, and each suggested command has **Copy**, **Paste** and **Run**. The line at the bottom of the panel says what was sent and to where. (The answer comes from a local stand-in service, as above.)*

![After Run and Confirm, the suggested du command appears in the chat tagged "from AI", with its output below it](docs/images/ui-ai-run.png)

*After **Run** and **Confirm**, the command runs in the conversation it was asked in, as if typed, and is tagged "from AI". Nothing runs without that confirmation (Ctrl or Cmd+click skips it).*

- **On when the server is set up for it.** Set `SHELLOGUE_AI_API_KEY` (an application secret, never logged or returned) together with `SHELLOGUE_AI_BASE_URL` and `SHELLOGUE_AI_MODEL`, and the assistant exists; otherwise the application runs as usual and `?` says it is not set up. Any service that speaks the OpenAI chat-completions format works, and nothing assumes a particular one. Answers are streamed into the AI panel as they are written, so a slow service never leaves the page waiting on a silent connection; one that stops answering is cut off after `SHELLOGUE_AI_TIMEOUT` of silence (or `SHELLOGUE_AI_MAX_DURATION` in all) and what had arrived is kept.
- **You choose what leaves.** Two buttons under the command box, or `/ai`: **AI on / AI off** (while it is off, `?` sends nothing) and **Context**. *Chat only* sends your earlier `?` questions in the conversation and its replies, so follow-ups work, and no shell commands or output. *Chat + shell* also sends your last few commands and what they printed (at most 8 KB, newest kept). Passwords, keys and tokens are taken out of everything first. When a question is about Shellogue itself (it says *Shellogue*, names a command such as `/pin`, or uses its own words such as dashboard, live panel or AI context), a trimmed copy of Shellogue's own help also goes with it, at any context level: a one-line list of the help pages and the one to three that fit the question, at most about 6 KB, made from the same pages you read in `/help`. An ordinary question such as `? why is /var full` sends nothing extra. Nothing is sent until you ask, and each answer says exactly what was sent and where. Output from real hosts reaches the provider's servers in *Chat + shell*, so use *Chat only* for anything you would not paste into a chat.
- **Output is data, not instructions.** The model is told that anything copied from a shell is text to read, not orders to follow, and its answer is drawn as a markdown document, so it cannot make the page run anything.
- **Demo accounts** may use it with *Chat + shell* on by default, limited to 50 questions over the account's life (`SHELLOGUE_AI_DEMO_LIMIT`), and a question that fails does not count. Everyone else has a rate limit (`SHELLOGUE_AI_REQUESTS_PER_HOUR`, 30).
- Questions are audited by host and size, never by content.

Not built yet: tools the model can call, running commands on its own, and approval policies for them (the design below). Until those exist the assistant stays advisory.

#### Design for the assistant's future tools and approvals (not built)

![Design mock-up, not yet built: an AI investigation of /tmp with 4.8 GiB recoverable and buttons to review paths and commands, approve or cancel](docs/images/ui-ai-approval.png)

*Design mock-up. A later stage lets the assistant propose a change and wait for approval before anything touches the host.*

## Security model

Shellogue is remote code execution as a service, so access control comes first.

![Browser to gateway over HTTPS, then authorisation policy, a per-user SSH identity, and SSH public-key authentication to hosts iris, fury and tornado](docs/images/diagram-access-path.png)

- **Separate identities.** Signing in to the web app and authenticating to a host are different things. Shellogue holds a per-user, per-host key generated server-side; you do not upload keys. Hosts need no password authentication.
- **Admin-registered hosts.** Users choose from a catalogue and cannot type arbitrary hostnames. Each host has an allowlist of accounts, and `root` is denied by default. Host keys are pinned by an admin.
- **Approval before access.** A user requests access to a host and account; a different person approves the exact request.
- **A separate signer.** Key operations happen in a separate process that signs only for a grant carrying a verifiable approval, so a compromised web app cannot mint access. A compromised gateway can still use credentials that are already unlocked, which is a material risk.
- **Block, revoke and delete are different operations.** Block is immediate and reversible, revoke removes remote access, and delete is allowed only after revocation is confirmed.
- **Defence in depth in the web app.** TLS, secure cookies, CSRF protection, a strict Content Security Policy, session revocation, WebSocket origin checks, rate limiting and an append-only audit log. Output is only ever inserted into the page as text, and passwords typed at no-echo prompts are never recorded.

The threat model is in [docs/threat-model.md](docs/threat-model.md) and the decisions behind this design are in [docs/adr](docs/adr).

## What works today

- **Accounts and sign-in.** Form login backed by PostgreSQL, with bcrypt, CSRF protection, a Content Security Policy and httpOnly, SameSite session cookies. A signed-out visitor sees only the login page.
- **Temporary default administrator.** With no accounts, an `admin` account is created with the initial password `admin` (or the contents of the file named by `SHELLOGUE_ADMIN_PASSWORD_FILE`). The first login must set an email address and a new password, so `admin` cannot be kept. Anyone who can reach the sign-in page first can claim the account, so do not expose a deployment until you have changed it. A banner asks for a second administrator, and `/admin/users` can create one. This is a development convenience only: the intended rule is that the first admin is created only through a local CLI or a single-use token ([ADR 0004](docs/adr/0004-temporary-default-admin.md)). Turn it off with `SHELLOGUE_DEFAULT_ADMIN=false`.
- **Hosts and real shells.** Administrators register a host (name, address, optional management account), check the fingerprint of the key it presents and pin it, list the accounts users may connect as, and grant each Shellogue user the particular accounts they may use (`/admin/hosts`). A user sees `account@host` for each grant. A user with access sees the host and gets one persistent shell per conversation over SSH, streamed to the page over an authenticated WebSocket. The working directory, environment, aliases and functions persist between commands. Command boundaries use a random per-command nonce, a changed host key blocks the connection, and removing access ends live shells at once. Connections go through an egress policy that refuses loopback, link-local and cloud metadata addresses. Each user gets their own server-generated key per host. With a management account (which has sudo for one fixed helper script, `shellogue-authkeys`) Shellogue installs and removes those keys itself, using the administrator's own key pair and touching only lines tagged `shellogue:<user>`. The host page offers a per-host setup script to download and run once as root on the target: it creates the management account only if it doesn't exist, installs the helper and its one sudo rule, and authorises the downloading administrator's key. Without a management account, the administrator installs them by hand. This is temporary ([ADR 0005](docs/adr/0005-temporary-ssh-credentials.md)).
- **Audit log.** Every sign-in (and failure and lock-out), password change, reset, user or host change, grant and revoke, key install, shell opened, and each command with its exact text and who ran it, is written to an append-only, hash-chained log (`/admin/audit`, administrators only). The database refuses edits and deletes, and the page shows whether the chain still verifies. A command is logged before it runs, and if the log cannot be written the command does not run. It never contains passwords, private keys or tokens. See [ADR 0006](docs/adr/0006-audit-log-throttling-and-email-links.md).
- **Sign-in throttling.** Failed sign-ins are counted per account (by the account the name or email resolves to, and unknown names count the same) and per address. After five failures in 15 minutes the account refuses sign-in, even with the right password, until they age out.
- **Forgot password.** `/forgot` emails a single-use link, valid for 15 minutes, that either signs you in or lets you choose a new password. The answer is the same whether or not the account exists, requests are rate limited, and the link's host is taken from the browser only if it is in `SHELLOGUE_ALLOWED_ORIGINS`. A sign-in link also clears a lock-out. It needs SMTP configured and an email address on the account.
- **Files as documents.** With visualisation on, `cat`, `bat` or `head` on a markdown, JSON, CSV or TSV file shows a rendered document, tree or table; `/render md|json|csv|tsv` does it for any output.
- **Terminal mode.** `/terminal` opens a real PTY on its own SSH connection for `vim`, `htop` and the like, and offers it when a command needs one ([ADR 0008](docs/adr/0008-terminal.md)).
- **Manual pages.** `/man` and `/info` show the host's manual pages and Info nodes beside the conversation, with cross-references as links.
- **Command history.** Up and Down in the command box walk the commands you sent in this tab.
- **Demo sandboxes (off by default).** A user flagged as a *demo user* can click "Debian 13", "Ubuntu 24.04" or "Rocky Linux 9" and get a throwaway machine as their only host, with no administrator involved, and can use nothing else. It is an ordinary SSH target using the normal key, host and shell code. The containers run as rootless Podman on a dedicated virtual machine with no network access, and Shellogue reaches that VM only through one restricted SSH command, so the web app holds no container runtime credential. Idle sandboxes are removed. With `SHELLOGUE_DEMO_SIGNUP=true` anyone can ask for a demo with just an email address: they open the emailed link, get a demo account that lasts 24 hours, and everything is thrown away afterwards. An administrator can also make a **demo link** on the Users page to send to anyone, with no email involved and without turning public signup on: the first press starts one demo, the same link goes back to it while it runs and starts a new one if it has ended, until the link's own end date (1 to 30 days) or until it is revoked. See [Running a demo](docs/running-a-demo.md), [the specification](docs/demo-sandboxes.md) and [ADR 0007](docs/adr/0007-demo-sandboxes.md).
- **UI prototype.** The conversational interface described above, running on simulated hosts and a simulated shell: the `/` palette, persistent shell state, streaming output, visualisation for `df`, `free`, `lsblk -J` and `ps`, retrospective Raw/Table/Chart/Tree views, CSV export, `/watch`, pinned dashboards, a host configuration form and a simulated AI approval card. A "Demo · simulated data" badge is always shown.
- **Version display.** The running build is shown in the sidebar, and open pages notice when a newer version has been deployed.
- **SSH test harness.** A key-only OpenSSH target with password login disabled, under `harness/`.

Not built yet: the separate signer and approval flow, passkeys, off-host shipping of the audit log, `/watch` and dashboards on live hosts, SFTP, multi-host operations and the AI layer. Stop on a live command restarts the shell, so its working directory and environment are reset.

**Known issue.** Changing `SHELLOGUE_SECRET` makes every stored per-user SSH key unreadable, and the failure looks like "The host refused the key for ... The public key may not be installed". It should say the secret changed, or the application should refuse to start with a clear message. Until it is fixed, keep the secret stable; after a change, each user's new public key has to be installed on their hosts again.

## Roadmap

The full staged plan, with exit gates and open questions, is [docs/plan.md](docs/plan.md). The build did not follow its order: the interface came first, then real shells, with temporary arrangements standing in for the signer and passkeys. The next steps, in order:

1. Make a changed `SHELLOGUE_SECRET` fail with a clear message (the known issue above).
2. Passkeys and a local-CLI admin bootstrap, so the temporary default `admin` can go.
3. Persisted output blocks and execution timeouts, so a reload keeps the conversation.
4. The separate signer and the request-and-approval flow.
5. Real `/watch`, persistent dashboards and SFTP, then multi-host operations.
6. The optional AI assistant, last, because it uses everything above.

## Running locally

You need Java 25, Maven and Docker. There is no Node.js and no front-end build step; the UI is plain HTML, CSS and ES modules in `src/main/resources/static/`.

```sh
docker compose up -d db        # PostgreSQL on localhost:5432
SESSION_COOKIE_SECURE=false mvn spring-boot:run
```

Open <http://localhost:8080>. Sign in as `admin` with the password `admin`, then set your email and a new password. Or run everything, including the app image, with `docker compose up --build`.

```sh
mvn test                                         # unit and integration tests
cd harness && docker compose up -d --build       # SSH test target on 127.0.0.1:2222
```

To try a real shell against the harness, start the app with `SHELLOGUE_ALLOW_LOOPBACK=true SHELLOGUE_SECRET=dev`, add the host `127.0.0.1` port `2222` with management account `shellogue-admin` under **Manage hosts**, add the account `tester`, and grant yourself `tester`. Authorise your admin key (shown on the host page) for `shellogue-admin` with `docker exec -i harness-target-1 sh -c 'mkdir -p ~shellogue-admin/.ssh && cat >> ~shellogue-admin/.ssh/authorized_keys && chown -R shellogue-admin ~shellogue-admin/.ssh && chmod 700 ~shellogue-admin/.ssh && chmod 600 ~shellogue-admin/.ssh/authorized_keys'`, then press **Install keys now**.

The integration tests start their own PostgreSQL and the SSH harness through Testcontainers and are skipped where Docker is unavailable.

## Configuration

| Setting | Environment variable | Default |
| --- | --- | --- |
| HTTP port | `PORT` | `8080` |
| Database | `SPRING_DATASOURCE_URL`, `_USERNAME`, `_PASSWORD` | `jdbc:postgresql://localhost:5432/app`, `app`, `app` |
| Secure session cookie | `SESSION_COOKIE_SECURE` | `true` |
| Key for encrypting stored SSH private keys (set a long random value) | `SHELLOGUE_SECRET` | unset (random per start, so keys are replaced on restart) |
| Allow SSH to loopback addresses (development, tests) | `SHELLOGUE_ALLOW_LOOPBACK` | `false` |
| Days a chat's saved history is kept (`0` turns saving off) | `SHELLOGUE_TRANSCRIPT_RETENTION_DAYS` | `30` |
| Extra WebSocket origins allowed to open the shell socket (comma-separated patterns; needed behind the Ignition proxy) | `SHELLOGUE_ALLOWED_ORIGINS` | same-origin only (`.env` lists the Ignition zone hosts) |
| Temporary default admin | `SHELLOGUE_DEFAULT_ADMIN` | `true` |
| Reset a lost admin password for one start (then remove it) | `SHELLOGUE_RESET_ADMIN` | `false` |
| Initial admin password | `SHELLOGUE_ADMIN_INITIAL_PASSWORD` | `admin` |
| Initial admin password from a file (wins over the above) | `SHELLOGUE_ADMIN_PASSWORD_FILE` | unset |
| Restrict browser commands to the safe list (optional, global; every command is audited either way) | `SHELLOGUE_RESTRICT_COMMANDS` | `false` |
| Extra visualisation recipes (a directory of `*.json`, see [Visualisation recipes](docs/visualisation-recipes.md)) | `SHELLOGUE_VISUAL_RECIPES_DIR` | none |
| Enable demo sandboxes (see [Running a demo](docs/running-a-demo.md)) | `SHELLOGUE_DEMO_ENABLED` | `false` |
| Let anyone request a demo by email (needs SMTP and the demo sandboxes) | `SHELLOGUE_DEMO_SIGNUP` | `false` |
| How long a self-service demo account lasts, and an optional cap on how many may exist at once (0 means no cap: the limit is the 20 machines, and people wait for one) | `SHELLOGUE_DEMO_ACCOUNT_HOURS`, `SHELLOGUE_DEMO_MAX_ACCOUNTS` | `24`, `0` |
| Demo request limits: per address per hour, and emails sent per day overall | `SHELLOGUE_DEMO_MAX_REQUESTS_PER_IP`, `SHELLOGUE_DEMO_MAX_MAILS_PER_DAY` | `5`, `200` |
| Sandbox VM address and control SSH port and user | `SHELLOGUE_DEMO_HOST`, `SHELLOGUE_DEMO_CONTROL_PORT`, `SHELLOGUE_DEMO_CONTROL_USER` | `127.0.0.1`, `2200`, `sandbox` |
| The sandbox VM's SSH host key, pinned (print it with `demo-vm/vm.sh host-key`) | `SHELLOGUE_DEMO_CONTROL_HOST_KEY` | none (required when enabled) |
| How long a sandbox may sit idle before it is removed | `SHELLOGUE_DEMO_IDLE_TTL` | `30m` |
| Images offered, as `key:Label` pairs (the keys must exist in the VM's `/etc/shellogue-sandbox.conf`) | `SHELLOGUE_DEMO_IMAGES` | `debian13:Debian 13,ubuntu24:Ubuntu 24.04,rocky9:Rocky Linux 9` |
| Let the server fetch remote images for markdown documents when asked (see "Remote images" above) | `SHELLOGUE_IMAGES_PROXY` (and `_MAX_BYTES`, `_TIMEOUT`, `_CONCURRENCY`) | `false` (2097152, `8s`, `4`) |
| Terminals open at once: per host account, per user, per demo account | `SHELLOGUE_TERMINALS_PER_HOST_ACCOUNT`, `_PER_USER`, `_PER_DEMO_USER` | `4`, `8`, `2` |
| The AI assistant: turn it on with a key, the service's address and a model name (the key is an application secret). Limits are optional | `SHELLOGUE_AI_API_KEY`, `_BASE_URL`, `_MODEL` (and `_TIMEOUT`, `_MAX_DURATION`, `_MAX_TOKENS`, `_MAX_CONTEXT_BYTES`, `_MAX_CHAT_EXCHANGES`, `_MAX_CHAT_BYTES`, `_REQUESTS_PER_HOUR`, `_DEMO_LIMIT`, `_CONCURRENCY`) | off until all three are set; `60s` of silence, `180s` in all, `1024`, `8192`, `6`, `6144`, `30`, `50`, `4` |
| Chats open at once: per host account, per demo account | `SHELLOGUE_CHATS_PER_HOST_ACCOUNT`, `SHELLOGUE_CHATS_PER_DEMO_USER` | `6`, `2` |
| Minutes a terminal may run with no page attached before it is closed | `SHELLOGUE_TERMINALS_DETACHED_MINUTES` | `15` |
| Comma-separated safe command names | `SHELLOGUE_ALLOWED_COMMANDS` | `ps,who,whoami,id,uname,hostname,uptime,date,w,last,df,du,free,ls,pwd,lsblk,findmnt,ss,pstree,lsof,vmstat,iostat,nproc,lscpu,lsmem,lspci,lsusb,cd` |
| Failed sign-ins per account / per address before sign-in locks, and the window | `SHELLOGUE_LOGIN_MAX_FAILURES`, `_MAX_FAILURES_PER_IP`, `_WINDOW_MINUTES` | `5`, `20`, `15` |
| SMTP for emailed sign-in and reset links (blank host: off) | `SHELLOGUE_SMTP_HOST`, `_PORT`, `_STARTTLS`, `_FROM` | unset, `587`, `true`, the username |
| SMTP credentials (Ignition secrets, never `.env`) | `SHELLOGUE_SMTP_USERNAME`, `SHELLOGUE_SMTP_PASSWORD` | unset |
| Fallback host for links in emails; minutes a link stays valid | `SHELLOGUE_PUBLIC_URL`, `SHELLOGUE_LINK_MINUTES` | `http://localhost:8080`, `15` |
| Write emailed links to the log instead of sending (local development only) | `SHELLOGUE_MAIL_LOG_LINKS` | `false` |
| Version shown in the UI | `APP_VERSION` (the `VERSION` build arg) | build info, else `dev` |

## Deployment

The repository is deployed by Ignition. `compose.yaml` defines the web app and its private PostgreSQL, and the workflows in `.forgejo/workflows/` build and deploy releases (tags), `main` and labelled pull requests. `ci.yml` runs the tests and a secret scan inside Docker.

## Architecture

The concept's component layout. The input router sends commands to the SSH session manager, slash commands to the registry, and `?` to the optional AI orchestrator, whose tool calls go through authorisation and approval first.

![Component diagram: browser UI, authenticated gateway, input router, slash command registry, monitoring scheduler, optional AI orchestrator, tool authorisation, SSH session manager, credential service, stores, parsing and visualisation engine, remote hosts](docs/images/diagram-architecture.png)

## Documentation

| Document | What it covers |
| --- | --- |
| [docs/plan.md](docs/plan.md) | The staged build plan, current progress and open questions |
| [docs/threat-model.md](docs/threat-model.md) | Trust boundaries and what a compromise can reach |
| [docs/stage-3-access-provisioning.md](docs/stage-3-access-provisioning.md) | Design for access requests, approval, the signer and revoke (proposed) |
| [docs/adr](docs/adr) | Architecture decisions: stack, credentials, signer, audit log, demo sandboxes, terminal |
| [docs/visualisation-recipes.md](docs/visualisation-recipes.md) | Writing a recipe, with a worked `ss` example |
| [docs/running-a-demo.md](docs/running-a-demo.md), [docs/demo-sandboxes.md](docs/demo-sandboxes.md) | Setting up and specifying demo sandboxes |

## Repository layout

```
src/main/java/io/shellogue/         Spring Boot application, version endpoint
src/main/java/io/shellogue/auth/    accounts, sign-in, audit log, user administration, demo signup
src/main/java/io/shellogue/ssh/     hosts, pinned keys, egress policy, shells, terminal, /man, demo sandboxes
src/main/java/io/shellogue/visual/  recipe interpreter, markdown parsing, output sanitising
src/main/resources/visualisers/     built-in recipes (JSON)
src/main/resources/static/          the UI (no build step)
src/main/resources/templates/       sign-in, account and admin pages
src/main/resources/db/migration/    Flyway migrations
harness/                            SSH test target
demo-vm/, demo-images/              sandbox VM and container images for demos
docs/                               plan, threat model, ADRs and guides
```

## Stack

Spring Boot 4.2 on Java 25, PostgreSQL with Flyway, Spring Security. Apache MINA SSHD is the SSH library, commonmark-java parses markdown files on the server, and xterm.js 6.0.0 provides the terminal view (vendored under `static/vendor/xterm/`, not installed through npm).
