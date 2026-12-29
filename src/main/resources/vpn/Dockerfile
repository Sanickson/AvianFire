FROM alpine:3.22
RUN apk add --no-cache strongswan xl2tpd ppp dante-server kmod iproute2
# bypass-lan исключил бы из шифрования локальную подсеть: L2TP до сервера VPN в ней ушёл бы открытым
RUN printf 'bypass-lan {\n    load = no\n}\n' > /etc/strongswan.d/charon/bypass-lan.conf
COPY up.sh /usr/local/bin/vpn-up
COPY down.sh /usr/local/bin/vpn-down
COPY wait.sh /usr/local/bin/vpn-wait
COPY watch.sh /usr/local/bin/vpn-watch
COPY link.sh /usr/local/bin/vpn-link
RUN chmod +x /usr/local/bin/vpn-up /usr/local/bin/vpn-down /usr/local/bin/vpn-wait /usr/local/bin/vpn-watch
# Контейнер только ждёт: настройки и пароли передаются позже в stdin команды vpn-up
CMD ["vpn-wait"]
