# Visualisation

[`/visual`](help:visual) turns drawing on or off for the conversation. When it is on, output that Shellogue recognises is drawn, and everything else stays as text. The raw output is always kept, and the buttons on a drawn panel switch between Raw, Table, Chart and Tree without running the command again.

## What is recognised

| Command | Drawn as |
| --- | --- |
| `df` | a bar for each filesystem, coloured as it fills, with the exact figures one click away |
| `free` | memory as a ring |
| `lsblk -J` | the block devices as a tree |
| `ps` | a sortable table, which the Chart button turns into bars of memory use |
| `ip -j` | a sortable table of the interfaces and their addresses |
| `cat`, `bat`, `head` of one `.md` file | a document: headings, lists, tables, links and pictures ([`/images`](help:images)) |
| `cat`, `bat`, `head` of one `.json` file | a tree you can fold |
| `cat`, `bat`, `head` of one `.csv` or `.tsv` file | a table you can sort by clicking a heading |

If a command is not recognised, [`/render`](help:render) can say what it is: `/render md`, `/render json`, `/render csv` or `/render tsv`. To skip drawing for one command, start it with a backslash: `\df -h`.

## Panels

Each drawn panel has buttons to copy it, export it as CSV ([`/export`](help:export)), pin it to the Dashboard ([`/pin`](help:pin)) and, soon, keep it live. [`/chart`](help:chart), [`/table`](help:table) and [`/tree`](help:tree) change the view of the selected panel, or of the latest one.

Administrators can add recognisers (recipes) for more commands: each one is a small JSON file. They are described in `docs/visualisation-recipes.md` in the Shellogue project.
