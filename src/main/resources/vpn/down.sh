#!/bin/sh
# Прощается с сервером перед удалением контейнера, иначе тот какое-то время считает соединение живым.
# Сначала останавливается сторож: иначе он переподключил бы то, что здесь отключается.
touch /run/vpn.stop
kill "$(cat /run/watch.pid 2>/dev/null)" 2>/dev/null
[ -p /run/xl2tpd.control ] && echo "d vpn" > /run/xl2tpd.control && sleep 1
swanctl --terminate --ike vpn --timeout 3 >/dev/null 2>&1
exit 0
