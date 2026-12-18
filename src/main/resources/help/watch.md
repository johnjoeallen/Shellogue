# /watch <interval> <cmd>

`/watch 5s uptime` runs a command on an interval and keeps its latest result drawn.

It works on simulated hosts. On a live host it is not available yet: it is planned to run on its own connection, never overlapping runs. Stop one with [`/stop`](help:stop).
