# /terminal

`/terminal` opens another terminal on this host as a tab beside your chats. It is a real terminal on its own connection, so it can run programs that need one: `vim`, `nano`, `top`, `htop`, `less`.

It starts in the directory your chat is in at that moment, and then lives on its own: it does not share the chat's variables or aliases. Terminals are kept when you reload the page, and each has a **×** to close it.

You do not have to open one yourself. If you run a program that needs a terminal in a chat, Shellogue offers **Open in terminal**, and for a program opened that way the terminal closes by itself when the program finishes (if it failed, the terminal stays so you can read the error).

See [chats and terminals](help:chats-and-terminals), and [`/title`](help:title) to name one.
