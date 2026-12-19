# Visualisation

[`/visual`](help:visual) turns drawing on or off for the conversation. When it is on, output that Shellogue recognises is drawn, and everything else stays as text. The raw output is always kept, and the buttons on a drawn panel switch between Raw, Table, Chart and Tree without running the command again.

## What is recognised

| Command | Drawn as |
| --- | --- |
| `df` | a bar for each filesystem, coloured as it fills, with the exact figures one click away |
| `free` | memory as a ring |
| `du` | a tree of paths, largest first, each with a bar and a percentage of the largest, coloured green to red |
| `ls -l` | a bar for each file, coloured green to red by size (directories are left out) |
| `ss` | a sortable table of sockets |
| `pstree` | the process tree, which you can fold |
| `vmstat` | CPU time over the samples as lines, with the full table under Table |
| `top -b -n 1` | a sortable table of every process, from one snapshot (also with your own choice of columns). It is run with `COLUMNS=512` in front so the lines are not cut at 80 columns; start the command with `COLUMNS=80` to keep it plain |
| `df -i` | a bar for each filesystem's inode use |
| `uptime` | the load average as three bars |
| `swapon --show` | a sortable table of swap areas |
| `findmnt -J` | the mounts as a tree |
| `lsof -i` | a sortable table of open network files |
| `who`, `w` | tables of logged-in sessions |
| `crontab -l` | a table of schedule and command |
| `git log --oneline` | a table of commits |
| `git diff --stat` | a bar of changed lines for each file |
| `git diff` | a heading for each file, with its added and removed lines coloured |
| `iostat -x` | a bar of utilisation for each disk |
| `systemctl` | a sortable table of units |
| `journalctl -o json` | a sortable table of journal entries |
| `docker ps`, `docker images` | sortable tables |
| `docker stats --no-stream` | a bar of CPU use for each container |
| `ping -c N` | a line of the round-trip time |
| `lsblk -J` | the block devices as a tree |
| `ps` | a sortable table, which the Chart button turns into bars of memory use |
| `ip -j` | a sortable table of the interfaces and their addresses |
| `cat`, `bat`, `head` of one `.md` file | a document: headings, lists, tables, links and pictures ([`/images`](help:images)) |
| `cat`, `bat`, `head` of one `.json` file | a tree you can fold |
| `cat`, `bat`, `head` of one `.csv` or `.tsv` file | a table you can sort by clicking a heading |

If a command is not recognised, [`/render`](help:render) can say what it is: `/render md`, `/render json`, `/render csv` or `/render tsv`. To skip drawing for one command, start it with a backslash: `\df -h`.

## Panels

Each drawn panel has buttons to copy it, export it as CSV ([`/export`](help:export)), pin it to the Dashboard ([`/pin`](help:pin)) and keep it live. The circular arrow runs the command again every 5 seconds and redraws the panel, keeping its view, sort order and open branches; press it again, close the panel or wait 10 minutes to stop (a pinned panel has no time limit while the Dashboard is open). It works on panels from a real shell, and only repeats a command that already ran in this page: after a reload the button is greyed out, and you run the command again to make it live. Use it with short read-only commands such as `top -b -n 1`. [`/chart`](help:chart), [`/table`](help:table) and [`/tree`](help:tree) change the view of the selected panel, or of the latest one.

Administrators can add recognisers (recipes) for more commands: each one is a small JSON file. They are described in `docs/visualisation-recipes.md` in the Shellogue project.
