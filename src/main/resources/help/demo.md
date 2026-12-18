# Demo machines

Demo machines are throwaway Linux machines to try Shellogue on: you get one from a demo link, and registered users can start one too. It is a demo of Shellogue, not a hosting service.

- Pick **Debian 13**, **Ubuntu 24.04** or **Rocky Linux 9** under Demo machines. Rocky is a Red Hat-family machine, so it shows `dnf` and the layout of an enterprise server. It is created for you in a few seconds.
- It has no internet access, and nothing on it is kept. It is thrown away when it has sat idle for a while, and **Reset** gives you a fresh one.
- Your demo lasts 24 hours from when you first used the link, and the link keeps working until then. If you were sent the link by an administrator it also works after that, until its own end date: it takes you back to your demo while it runs and starts a new one if it has ended.
- Your home folder has a `README.md`, `servers.csv` and `metrics.json` to try [`/visual`](help:visual) on: `cat README.md`, `cat servers.csv`, `cat metrics.json`. `df -hl` shows several filesystems.
- The AI assistant works here with your recent commands as context, up to 50 questions on a demo account. Try `df -h` and then `? what is using the disk`.
- If every machine is in use you wait in a queue and are connected as soon as one is free.

Start with `/visual`, then `df -hl`. [`/help`](help:index) has the rest.
