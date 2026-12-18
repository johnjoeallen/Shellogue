# /man [section] <topic>

`/man <topic>` shows the host's manual page in a panel beside the chat, formatted for the width of the panel. Examples: `/man ls`, `/man 5 passwd`, `/man passwd(5)`.

Cross-references (the `SEE ALSO` list, mentions like `ls(1)`) are links: click one to follow it. The arrows at the top go back and forward and Esc closes the panel.

It reads the page from the host, so it needs a live conversation. If the host has no such page it says so. [`/info`](help:info) does the same for Info manuals.
