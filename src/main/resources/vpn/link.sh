# Шаги подъёма туннеля, общие для первого подключения (vpn-up) и переподключения (vpn-watch). Подключается через `.`;
# нужны переменные IP и GW, настройки swanctl, xl2tpd и pppd уже лежат в /run.

ipsec_up() {
    # сервер после обрыва может молчать десятки секунд: ждём повторных запросов
    swanctl --initiate --child l2tp --timeout 100
}

l2tp_up() {
    LINK_ERROR="xl2tpd did not start"
    if ! { [ -p /run/xl2tpd.control ] && kill -0 "$(cat /run/xl2tpd.pid 2>/dev/null)" 2>/dev/null; }; then
        xl2tpd -D -c /run/xl2tpd.conf -C /run/xl2tpd.control -p /run/xl2tpd.pid >>/run/xl2tpd.log 2>&1 &
        i=0; until [ -p /run/xl2tpd.control ]; do i=$((i+1)); [ $i -gt 50 ] && return 1; sleep 0.1; done
    fi
    LINK_ERROR="PPP"
    echo "c vpn" > /run/xl2tpd.control
    i=0; until linked; do i=$((i+1)); [ $i -gt 150 ] && return 1; sleep 0.2; done
}

linked() { ip -4 addr show ppp0 2>/dev/null | grep -q inet; }

# весь трафик контейнера в VPN, кроме пакетов самому серверу VPN. Пока ppp0 нет, маршрута по умолчанию нет вовсе:
# мимо VPN ничего не уходит
routes() {
    ip route replace "$IP" via "$GW" dev eth0
    ip route replace default dev ppp0
    [ -s /etc/ppp/resolv.conf ] && cat /etc/ppp/resolv.conf > /etc/resolv.conf
    return 0
}

socks_up() {
    kill "$(cat /run/sockd.pid 2>/dev/null)" 2>/dev/null && sleep 0.3
    cat > /run/sockd.conf <<CONF
logoutput: stderr
internal: eth0 port = 1080
external: ppp0
socksmethod: none
clientmethod: none
user.unprivileged: nobody
client pass { from: 0.0.0.0/0 to: 0.0.0.0/0 }
socks pass { from: 0.0.0.0/0 to: 0.0.0.0/0 }
CONF
    sockd -D -f /run/sockd.conf -p /run/sockd.pid 2>/run/sockd.log
    sleep 0.5
    kill -0 "$(cat /run/sockd.pid 2>/dev/null)" 2>/dev/null
}
