# /visual [reset]

`/visual` turns graphical output on or off for this conversation. It is shown at the bottom of the window as **Visualisation ON** or off, and a click on it does the same.

When it is on, output that Shellogue recognises is drawn: see [visualisation](help:visualisation) for which commands. Earlier output is not changed, and the raw text is always kept.

Every output panel that was drawn visually also has a bar-chart button in its top right corner. It switches that one panel between the picture and the raw text, whether `/visual` is on or off. On a panel shown as text, it brings the picture back.

`/visual reset` forgets your remembered Table or Chart choices, so every recipe goes back to its own default view.

Several commands need it on: [`/pin`](help:pin), [`/chart`](help:chart), [`/table`](help:table), [`/tree`](help:tree) and [`/render`](help:render).

Whether visualisation is on is yours, not the conversation's: it is kept on the server, so every new or reopened conversation starts the way you last left it, after a reload, an update or signing in again. The button and `/visual` change it.
