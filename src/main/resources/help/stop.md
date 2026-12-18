# /stop

`/stop` interrupts the command that is running in this chat. The chat's shell is restarted, so its working directory and environment are reset, and the output so far is kept. If nothing is running it says so.

On a simulated host it stops the most recent [`/watch`](help:watch) instead.
