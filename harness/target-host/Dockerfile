# Test SSH target: key-only auth, password login disabled, host key replaceable.
FROM alpine:3.20
RUN apk add --no-cache openssh bash \
 && adduser -D -s /bin/bash tester \
 && passwd -u tester \
 && ssh-keygen -A
COPY sshd_config /etc/ssh/sshd_config
EXPOSE 22
CMD ["/usr/sbin/sshd", "-D", "-e"]
