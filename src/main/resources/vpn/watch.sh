#!/bin/sh
# Сторож поднятого VPN: пинг через туннель, чтобы сервер не отключил за простой, и переподключение, если туннель всё же пропал.
# Порт SOCKS5 при этом не меняется: контейнер тот же.
set -u
. /run/vpn.env
. /usr/local/bin/vpn-link
echo $$ > /run/watch.pid
log() { echo "$(date '+%F %T') $*"; }

# Не больше трёх попыток подряд, дальше только вручную: иначе при сменённом пароле сервер мог бы заблокировать учётную запись,
# а два человека под одним логином выбивали бы друг друга по кругу. Счёт обнуляется, только если связь продержалась 5 минут
# (подключение, которое тут же оборвалось, тоже в счёт).
MAX=3
STABLE=300
attempts=0
since=0
up_at=$(date +%s)
while [ ! -e /run/vpn.stop ]; do
    if linked; then
        [ $attempts -gt 0 ] && [ $(( $(date +%s) - up_at )) -ge $STABLE ] && attempts=0
        if [ "$PING" -gt 0 ] && [ $since -ge "$PING" ]; then
            # адрес другого конца туннеля; ответ не обязателен, важен сам трафик
            peer=$(ip -4 -o addr show ppp0 | sed -n 's/.* peer \([0-9.]*\).*/\1/p')
            [ -n "$peer" ] && ping -c 1 -W 3 "$peer" >/dev/null 2>&1
            since=0
        fi
        sleep 1
        since=$((since+1))
    else
        if [ $attempts -ge $MAX ]; then
            log "link lost after $MAX attempts, giving up: reconnect by hand"
            break
        fi
        attempts=$((attempts+1))
        log "link lost, reconnecting (attempt $attempts of $MAX)"
        [ -p /run/xl2tpd.control ] && echo "d vpn" > /run/xl2tpd.control
        swanctl --terminate --ike vpn --timeout 5 >/dev/null 2>&1
        # паузы 2, 10, 20 секунд
        if [ $attempts -eq 1 ]; then sleep 2; else sleep $(( (attempts - 1) * 10 )); fi
        [ -e /run/vpn.stop ] && break
        if ipsec_up >/dev/null 2>&1 && l2tp_up && routes && socks_up; then
            up_at=$(date +%s)
            log "reconnected"
        else
            log "attempt $attempts failed"
        fi
    fi
done
