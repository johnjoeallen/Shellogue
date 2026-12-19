# Visualisation recipes

A **recipe** tells Shellogue how to turn one command's output into something it can draw: a table, capacity bars, a
ring, or a tree. Recipes are small JSON files, not code. Adding a command means adding a file; nothing is compiled.

The built-in recipes live in `src/main/resources/visualisers/` (`df`, `df -i`, `free`, `uptime`, `swapon`, `du`, `lsblk`, `findmnt`, `ps`, `top`, `ss`, `pstree`, `ls`, `ip`, `vmstat`, `lsof`, `who`, `w`, `crontab`, `git log`, `iostat`, `git diff`, `systemctl`, `journalctl`, `docker` and `ping`, and `markdown`, `json-file`, `csv-file` and `tsv-file` for files read with `cat`, `bat` or `head`). Read those first:
they are short.

## How it runs

1. A command finishes on a live shell. The server has its output (up to 1 MiB) and strips terminal escape sequences.
2. Recipes are tried in file-name order. A recipe applies when its **command** pattern matches the start of the command
   and its **firstLine** pattern (if any) matches the first non-blank line of the output.
3. Its **steps** run, one after the other, on the output. If any step cannot do its job, the recipe produces nothing and
   the next recipe is tried.
4. The first recipe that produces a dataset wins. The dataset travels to the page with the end of the command; the page
   draws it according to the recipe's **view**.
5. If no recipe produces anything, the output is shown as plain text. The raw output is always kept.

A recipe never guesses. A value that does not read as the type you asked for (`-` where a percentage should be, a
missing field) makes the recipe produce nothing, so you see the real output instead of a wrong chart.

## A recipe

```json
{
  "id": "df",
  "title": "Disk utilisation",
  "match": {
    "command": "^df(\\s|$)",
    "firstLine": "^Filesystem\\s+Size\\s+Used\\s+Avail(?:able)?\\s+Use%\\s+Mounted on"
  },
  "steps": [
    { "table": { "columns": ["Filesystem", "Size", "Used", "Avail", "Use%", "Mounted"] } },
    { "convert": { "Size": "size", "Used": "size", "Avail": "size", "Use%": "percent" } }
  ],
  "view": { "type": "bars", "label": "Mounted", "value": "Use%", "max": 100, "colour": "threshold", "tooltip": "Filesystem" }
}
```

| Field | Meaning |
| --- | --- |
| `id` | Lower case letters, digits and dashes. A recipe in the site directory with the same id replaces a built-in one. |
| `title` | Heading shown over the result. |
| `match.command` | Regular expression tested against the command. Anchor it with `^`: `echo df -h` should not match. |
| `match.firstLine` | Optional regular expression the first non-blank output line must match. This is what stops `df -i` or `ps aux` from being misread. |
| `match.as` | Optional list of names (`["md", "markdown"]`: lower case letters and digits) under which `/render <name>` runs this recipe on the last output, whatever command made it. The command and first-line patterns are not checked then; the steps still must succeed. |
| `vars` | Values read from the command line, for steps to use (below). |
| `steps` | The pipeline, below. |
| `view` | How to draw the result, below. |
| `default` | Optional: `"table"` or `"chart"`, the button the result opens with. Without it, a result opens as its `view` is drawn (bars and rings are the chart, a table is the table). Only for tables and charts: a tree or a document has one view, so `default` is refused there, and `"chart"` needs the view to name a `label` and a `value`. A user's own choice (below) wins over it. |
| `env` | Optional: `{ "COLUMNS": "512" }`. When the command matches this recipe's `match.command`, the server runs it with `COLUMNS` set in front, as `COLUMNS=512 top -b -n 1`. For a program that lays its lines out to the width of a terminal and has none here (`top` stops at 80 columns and loses the right-hand columns). Only `COLUMNS` is accepted, as a width from 40 to 1000: a recipe can change how wide a command prints, not what it does. It applies whatever the `/visual` setting is, because the panel's visual and raw buttons only change how one captured output is shown. A command that starts with its own `COLUMNS=` is not matched, so a user's choice stands. The audit log records the command as typed with `(run with COLUMNS=512)` after it. |

Regular expressions are Java regular expressions, written in JSON, so a backslash is doubled: `\\s` for `\s`.

## Steps

Each step takes the result of the one before and passes its own on. There are no loops and no variables except the
ones you declare in `vars`. Unknown steps and unknown options are rejected when the recipe loads, so a typo cannot
quietly do nothing.

| Step | Takes | Gives | Options |
| --- | --- | --- | --- |
| `json` | text | JSON | none (`true`) |
| `path` | JSON | JSON | the dotted path as text: `"blockdevices"`, `"a.b"`. Fails if it is not there. |
| `table` | text | table | `columns` (names; otherwise the header line's own words), `expectHeader` (regex the header must match), `header` (false if there is no header line, then `columns` is required), `leadingLabel` (put each row's first field in a column of this name), `ragged` (rows may have fewer fields; the rest are empty), `delimiter` (`"\t"` splits on tabs, so the last column keeps its spaces exactly; `"columns"` reads fixed-width output such as `docker ps`, cutting each row where the header's names start, with names of more than one word, and an empty cell is empty; default is whitespace), `maxRows` (default 5000, at most 100000), `skip` (lines to ignore before the header, 0 to 10: vmstat's first line only groups the columns), `findHeader` (true: the header is the first of the opening 15 lines that matches `expectHeader`, which is then required; for output with a preamble of varying length, such as `top` with some of its summary lines switched off; not with `skip`) |
| `rows` | JSON list of objects | table | `columns`: a map of column name to dotted path inside each element. A number picks from a list: `"addr_info.0.local"`. A missing value is left empty; an entry with none of the columns fails. |
| `filter` | table | table | `column`, `matches` (regex). Keeps matching rows; fails if none match. |
| `unpivot` | table | table | `nameColumn`, `valueColumn`, `drop`: turns each remaining column of each row into a (name, value) row. A missing value fails. |
| `convert` | table | table | A map of column to type (below). |
| `pathtree` | table | tree | `path` and `size` (column names; size must be numeric, so `convert` it first), `maxNodes` (default 2000: with more paths than that the largest are kept, down to 16 levels, and the rest of each directory is one "N smaller items" row with their total). A row whose path lies inside another row's path becomes its child, in any order; a path whose directory is not listed starts its own tree. Children are largest first and carry a `share` (its size as a fraction of the largest path in the output, which is 100%; the page shows it as a percentage in a column of its own, next to the size in `detail`), drawn as a bar behind the row, coloured on a straight scale from green (smallest) through yellow (half of the largest) to red (the largest). A last `total` row (`du -c`) is dropped. Fails on an empty path or one listed twice. |
| `extract` | text | table | `pattern` (a regular expression) and `columns` (one name for each group in it). Every line the pattern finds gives a row; other lines (legends, notes, comments) are skipped. Fails if none match. For output that is not a plain table: `uptime`'s sentence, `systemctl`'s bullet before failed units, `git diff --stat`'s bar, `ping`'s replies. |
| `jsonlines` | text | JSON | none (`true`). One JSON object a line (`journalctl -o json`) to a list of them. Fails on a line that is not an object. |
| `pstree` | text | tree | none (`true`). Reads the drawn output of `pstree`: names joined by `─`, with `─┬─` opening a branch and `├─` or `└─` lines below it in the same column. The plain-character form (`-+-`, `|-`, `` `- ``, `---`) is read the same way. Anything else (`-a`, a branch that does not line up) fails. |
| `tree` | JSON list of objects | tree | `label` (key shown), `children` (key holding the nested list, default `children`), `detail` (keys joined after the label; text, or lists of text), `separator` |

| `document` | text | document | `format` (required): `"markdown"` or `"diff"` (the output of `git diff`: a heading for each file with its added and removed lines, and its lines as a coloured code block; it fails unless the text starts with a file's diff). Parses CommonMark with GitHub tables, strikethrough and task lists into plain data (below). Fails on blank text, on more than 256 KiB, or on too many nodes or levels. |
| `csv` | text | table | `delimiter` (a comma, `;`, a tab `"\t"` or `\|`; default comma), `header` (default true: the first line names the columns, otherwise "Column 1", "Column 2"), `numbers` (default true: a column whose every value is a plain number becomes numbers). RFC 4180 quoting. Fails unless every row has as many fields as the header, with at most 5000 rows and 100 columns. |
| `outline` | JSON of any shape | tree | none (`true`). An object's keys and an array's positions (`[0]`, `[1]`) are the labels; a plain value is the detail, and a container shows `{n}` or `[n]`. A single value or an empty container fails. |

A `table` step puts every field after the last named column into the last column, so a mount point with a space in it
stays whole. Any step can carry `"when": {"var": "human", "is": true}` to run only when a declared variable has that value.

**Optional columns:** end a column's name with `?` in `convert` (`"PPID?": "int"`) and it is converted if the table has it and skipped if not. Without the `?`, a missing column fails the recipe, which is what you want when the recipe depends on it. `top` uses this because its columns can be chosen.

**`convert` types:** `kibibytes` (top's memory columns: a bare number is KiB and a letter `k`, `m`, `g`, `t` or `p` says the unit; the result is bytes), `microseconds` (microseconds since 1970, as `journalctl` gives them, to text such as `2024-12-18 10:19:05` in UTC), `size` (`64G`, `1.5Gi`, `512`, `0B` to bytes), `percent` (`45%` or `0.07%` to a number), `int`, `number`. Use the
object form to scale or label: `{"as": "int", "times": 1024, "unit": "bytes"}`. `times` is a number or a declared
variable (`"$unit"`). Converted columns become numbers, so they sort and chart. The name `"*"` stands for every column not named (`{"*": "int"}` turns the whole table into numbers); give it the object form with `"except": ["Device"]` to leave some columns as they are.

## Variables

Some output depends on how the command was run. `free -m` prints mebibytes and `free -h` prints suffixes. A variable is
read from the command's arguments, left to right; the last argument that matches a rule wins.

```json
"vars": {
  "unit": { "default": 1024, "rules": [ { "arg": "^-[a-z]*m[a-z]*$|^--mebi$", "value": 1048576 } ] },
  "human": { "default": false, "rules": [ { "arg": "^--human$|^-[a-z]*h[a-z]*$", "value": true } ] }
}
```

Within one bundle of short flags (`-bm`), the first rule that matches wins, not the last letter.

## Views

| `type` | Draws | Options |
| --- | --- | --- |
| `bars` | One bar per row | `label` and `value` (column names; value must be numeric), `max` (default 100 for percentages, otherwise the largest value), `colour` (`threshold` turns amber, then red, as it fills; `scale` runs green, yellow, red from nothing to the largest; default blue), `tooltip` (a column shown on hover) |
| `lines` | A line for each of several columns over the rows | `series`: one to six numeric columns, and `unit` (a short label, default `%`, for the axis: `ms` for ping). The axis ends at a round number that holds the values. One row is shown as the table. |
| `donut` | A ring of used against total | `label` and `value` (columns), `total`, `used`, `remaining` (the row labels to take the figures from) |
| `table` | A sortable table | `sortable`, and optionally `label` and `value`, which enable the Chart button (a bar chart of the largest values) |
| `tree` | A tree whose branches open and close | none. Click an arrow or its row (or use Enter and Space on the arrow); Expand all and Collapse all are above it. A tree of up to 60 nodes opens fully, a larger one opens two levels. |
| `document` | A formatted document | none; needs a `document` step |

**Which view opens first.** For each new output, in this order: the user's own last Table or Chart choice for this recipe, then the recipe's `default`, then the way its `view` is drawn. Clicking Table or Chart on an output saves that choice for the recipe's later outputs (per user, kept on the server, so it follows them to another browser). Raw is never saved: looking at the raw text once does not turn graphics off for good, and `/visual` is the switch for that. `/visual reset` forgets every saved choice. A saved choice that does not fit an output is ignored.

Columns not shown on the line are available under the arrow at the start of each bar. The view may only name columns
and rows that exist and are the right type; otherwise the recipe produces nothing.

## The dataset

This is what the page receives, and what any future consumer (such as the AI assistant) will get too:

```json
{ "adapter": "df", "title": "Disk utilisation", "source": "df -h", "kind": "table",
  "columns": [ { "name": "Size", "type": "number", "unit": "bytes" }, ... ],
  "rows": [ { "Filesystem": "tmpfs", "Size": 833617920, "Use%": 1, "Mounted": "/etc/hosts" }, ... ],
  "labelColumn": "Mounted", "valueColumn": "Use%", "view": { "type": "bars", ... }, "defaultView": "table" }
```

`defaultView` is only there when the recipe sets `default`. A tree has `"kind": "tree"` and `roots`, each `{label, detail, children}` and, from `pathtree`, a `share` between 0 and 1.

A document has `"kind": "document"`, `"format": "markdown"` and `blocks`: headings `{t:"h", level, c}`, paragraphs `{t:"p", c}`, code `{t:"code", lang, text}`, quotes, lists (`ul`/`ol` with `items`, each with an optional `task` and its blocks), tables, rules, and raw HTML kept as literal text `{t:"html", text}`. Inline content `c` is a list of `text`, `code`, `em`, `strong`, `del`, `br`, `link` (an `http`/`https` `url`, or `help:<topic>`, which opens one of Shellogue's own help pages) and `img` (named, never fetched; an image embedded in the file as a `data:` PNG, JPEG, GIF or WebP that passes the server's checks carries it as `data` and is drawn, see the README). A remote `https` image keeps its `url`; the page offers to load it through the image proxy when that is on (README, "Remote images"). Nothing in it is markup.

## Writing your own

Say you want `ss -tnp` as a table. The output looks like:

```
State   Recv-Q  Send-Q   Local Address:Port    Peer Address:Port  Process
LISTEN  0       128            0.0.0.0:22           0.0.0.0:*      users:(("sshd",pid=812,fd=3))
ESTAB   0       0           10.0.0.138:22         10.0.0.1:51234
```

`docs/examples/ss.json` does it (and is tested, so it keeps working):

```json
{
  "id": "ss",
  "title": "Sockets",
  "match": {
    "command": "^ss(\\s|$)",
    "firstLine": "^\\s*State\\s+Recv-Q\\s+Send-Q\\s+Local Address:Port\\s+Peer Address:Port"
  },
  "steps": [
    { "table": { "columns": ["State", "Recv-Q", "Send-Q", "Local", "Peer", "Process"], "ragged": true } },
    { "convert": { "Recv-Q": "int", "Send-Q": "int" } }
  ],
  "view": { "type": "table", "sortable": true }
}
```

The header has spaces in its names, so the columns are named explicitly. `ragged` lets the second row, which has no
process, through. Save the file in a directory and set `SHELLOGUE_VISUAL_RECIPES_DIR` to it; restart Shellogue. Recipes there
are tried before the built-in ones, and a file whose `id` matches a built-in one replaces it. A recipe that does not load
stops Shellogue starting, with the file name and the reason, rather than failing later.

To check a recipe, run the command, copy the output, and add a test like the ones in
`src/test/java/io/shellogue/visual/RecipeTests.java`: the real output in, the dataset out, and at least one output
that must be left as text.

## Limits and safety

Output comes from a machine Shellogue does not control, so a recipe treats it as hostile:

- Recipes are data. They cannot run code, read files, open connections or call anything. The steps are the whole language.
- Every recipe ends: there are no loops, and a run has a time limit (1.5 seconds, enforced inside every regular expression
  match, so a pattern that backtracks badly is cut off) and size limits (1 MiB of output, 5000 rows, 5000 tree nodes, 16
  levels deep). Hitting a limit means the raw text is shown.
- A view can only name columns and rows that exist. Datasets are plain data; the page draws them with fixed components
  and inserts every value as text, never as HTML.
- Recipes are added by whoever runs Shellogue (a file on the server), not by users of it, and not by command output.
- A recipe failing never affects the command: its output is shown as text.

## Not (yet) supported

- Output that is not text or JSON (binary, `-o json` variants that wrap values in strings are fine).
- Joining two commands, or timing (`/watch`): the recipe sees one command's output.
- `--si` units (powers of 1000) for `free -h`: the output is read as powers of 1024.
