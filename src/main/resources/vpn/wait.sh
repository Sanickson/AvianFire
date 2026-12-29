#!/bin/sh
# Главный процесс контейнера: ждёт, а при остановке Docker (colima stop, docker stop) прощается с сервером VPN.
# Без обработчика процесс с номером 1 сигнал не получает, и контейнер через 10 секунд убивают молча.
trap 'vpn-down; exit 0' TERM INT
sleep infinity &
wait $!
