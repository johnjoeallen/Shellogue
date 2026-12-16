# Test SSH target: key-only auth, password login disabled, host key replaceable.
#   tester           an ordinary account users connect as
#   shellogue-admin  the management account: sudo for exactly one helper script
FROM alpine:3.20
RUN apk add --no-cache openssh bash sudo \
 && adduser -D -s /bin/bash tester \
 && passwd -u tester \
 && adduser -D -s /bin/sh shellogue-admin \
 && passwd -u shellogue-admin \
 && ssh-keygen -A
COPY shellogue-authkeys /usr/local/sbin/shellogue-authkeys
RUN chmod 755 /usr/local/sbin/shellogue-authkeys \
 && echo 'shellogue-admin ALL=(root) NOPASSWD: /usr/local/sbin/shellogue-authkeys *' > /etc/sudoers.d/shellogue \
 && chmod 440 /etc/sudoers.d/shellogue
COPY sshd_config /etc/ssh/sshd_config
EXPOSE 22
CMD ["/usr/sbin/sshd", "-D", "-e"]
