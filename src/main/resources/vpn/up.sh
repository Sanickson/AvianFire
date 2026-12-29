#!/bin/sh
# Поднимает L2TP/IPsec и SOCKS5 на порту 1080. Из stdin пять строк: сервер, пользователь, пароль, общий ключ, период пинга в секундах (0: не пинговать).
# Пароли не попадают ни в аргументы, ни в окружение (их было бы видно в docker inspect); /run это tmpfs.
set -u
IFS= read -r SERVER; IFS= read -r VPNUSER; IFS= read -r PASS; IFS= read -r PSK; IFS= read -r PING
fail() { echo "ERROR: $*"; tail -n 40 /run/charon.log /run/xl2tpd.log 2>/dev/null; exit 1; }
. /usr/local/bin/vpn-link
quote() { printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'; }

for m in af_key xfrm_user esp4 ppp_generic l2tp_netlink l2tp_ppp; do
    modprobe "$m" 2>/dev/null || grep -qw "$m" /proc/modules || echo "module $m: not loaded"
done
[ -e /dev/ppp ] || fail "no /dev/ppp"

IP=$(getent ahostsv4 "$SERVER" | awk '{print $1; exit}')
[ -n "$IP" ] || fail "cannot resolve $SERVER"
GW=$(ip -4 route show default | awk '{print $3; exit}')

umask 077
mkdir -p /run/xl2tpd
PSK_Q=$(quote "$PSK")
cat > /etc/swanctl/swanctl.conf <<CONF
connections {
  vpn {
    version = 1
    remote_addrs = $IP
    proposals = aes256-sha256-modp2048,aes256-sha1-modp2048,aes256-sha1-modp1024,aes128-sha1-modp2048,aes128-sha1-modp1024,3des-sha1-modp1024
    local { auth = psk }
    remote { auth = psk
             id = %any }
    children {
      l2tp {
        mode = transport
        local_ts = dynamic[udp/1701]
        remote_ts = dynamic[udp/1701]
        esp_proposals = aes256-sha256,aes256-sha1,aes128-sha1,3des-sha1
      }
    }
  }
}
secrets {
  ike-vpn {
    secret = "$PSK_Q"
  }
}
CONF
cat > /run/xl2tpd.conf <<CONF
[lac vpn]
lns = $IP
pppoptfile = /run/ppp.options
length bit = yes
CONF
cat > /run/ppp.options <<CONF
noauth
name "$(quote "$VPNUSER")"
password "$(quote "$PASS")"
refuse-eap
nodefaultroute
noipdefault
ipcp-accept-local
ipcp-accept-remote
usepeerdns
mtu 1280
mru 1280
lcp-echo-interval 20
lcp-echo-failure 4
CONF

# что нужно сторожу для переподключения; паролей здесь нет (они в настройках выше, в tmpfs)
printf 'SERVER=%s\nIP=%s\nGW=%s\nPING=%s\n' "'$SERVER'" "$IP" "$GW" "${PING:-0}" > /run/vpn.env

echo "IPsec: $SERVER ($IP)"
/usr/lib/strongswan/charon >/run/charon.log 2>&1 &
i=0; until swanctl --stats >/dev/null 2>&1; do i=$((i+1)); [ $i -gt 200 ] && fail "charon did not start"; sleep 0.1; done
swanctl --load-all >/dev/null 2>&1 || fail "swanctl config"
ipsec_up || fail "IPsec"

echo "L2TP"
l2tp_up || fail "$LINK_ERROR"
routes
socks_up || { cat /run/sockd.log; fail "SOCKS5"; }
rm -f /run/vpn.stop
setsid vpn-watch >>/run/watch.log 2>&1 </dev/null &
echo "OK $(ip -4 -o addr show ppp0 | awk '{print $4}')"
