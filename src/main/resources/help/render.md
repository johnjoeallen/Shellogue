# /render [md|json|csv|tsv]

`/render` shows the last output in its best form, without running anything again.

- `/render` on its own switches to the view a recognised output wants (a chart for `df`, a tree for JSON and so on).
- `/render md`, `/render json`, `/render csv` or `/render tsv` says what the text is, for when Shellogue cannot tell, for example `curl -s https://…/README` or a file with no extension.

Files are drawn without asking: `cat`, `bat` or `head` of a single `.md`, `.json`, `.csv` or `.tsv` file. `/render` is for everything else. It refuses output that was cut off at the size limit, because that would not be the whole file.

Visualisation must be on: see [`/visual`](help:visual). To see a file as plain text, start the command with a backslash: `\cat README.md`.
