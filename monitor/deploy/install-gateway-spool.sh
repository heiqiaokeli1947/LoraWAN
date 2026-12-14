#!/bin/bash
# Run as root from the deploy directory. Provision /etc/default/lorawan-gateway-spool first.
set -euo pipefail
cd "$(dirname "$0")"
source /etc/default/lorawan-gateway-health
source /etc/default/lorawan-gateway-spool
[[ "$SPOOL_SECRET" =~ ^[0-9a-f]{64}$ ]]
[[ "$GATEWAY_HEALTH_EUI" == "${1:?expected gateway EUI}" ]]
cfg=/opt/ttn-gateway/packet_forwarder/lora_pkt_fwd/global_conf.json
grep -Eq '"server_address"[[:space:]]*:[[:space:]]*"127.0.0.1"' "$cfg"
grep -Eq '"serv_port_down"[[:space:]]*:[[:space:]]*1700,' "$cfg"
grep -Eq '"serv_port_up"[[:space:]]*:[[:space:]]*170[02],' "$cfg"
command -v mosquitto_pub mosquitto_sub >/dev/null
install -m 644 gateway-health.py gateway-spool.py /opt/lorawan-gateway-health/
install -m 644 lorawan-gateway-spool.{socket,service} /etc/systemd/system/
bridge=/etc/chirpstack-gateway-bridge/chirpstack-gateway-bridge.toml
# Keep the concentrator running. On standard installations change only the
# network bridge bind address. Existing split-port gateways keep direct downlink.
if grep -Eq '"serv_port_up"[[:space:]]*:[[:space:]]*1700,' "$cfg"; then
    grep -Eq '^[[:space:]]*udp_bind[[:space:]]*=[[:space:]]*"(0.0.0.0:1700|127.0.0.1:1701)"' "$bridge"
    sed -i 's/127.0.0.1:1702/127.0.0.1:1700/' /etc/systemd/system/lorawan-gateway-spool.socket
    sed -i '/^BRIDGE_PORT=/d' /etc/default/lorawan-gateway-spool
    echo 'BRIDGE_PORT=1701' >>/etc/default/lorawan-gateway-spool
    if grep -q 'udp_bind.*0.0.0.0:1700' "$bridge"; then
        cp -p "$bridge" "$bridge.before-spool"
        rollback() {
            systemctl disable --now lorawan-gateway-spool.socket lorawan-gateway-spool.service || true
            cp -p "$bridge.before-spool" "$bridge"
            systemctl restart chirpstack-gateway-bridge
            echo "Restored direct gateway bridge" >&2
        }
        trap rollback ERR
        sed -i '/udp_bind/s/0.0.0.0:1700/127.0.0.1:1701/' "$bridge"
        systemctl restart chirpstack-gateway-bridge
    fi
fi
systemctl daemon-reload
systemctl enable --now lorawan-gateway-spool.socket lorawan-gateway-spool.service
systemctl restart lorawan-gateway-spool.service
sleep 4
systemctl is-active --quiet lorawan-gateway-spool.service
systemctl is-active --quiet chirpstack-gateway-bridge
test -r /run/lorawan-gateway-spool/status.json
if [ -n "$(grep '^BRIDGE_PORT=1701' /etc/default/lorawan-gateway-spool)" ]; then
    ss -lun | grep -q '127.0.0.1:1701'
    ss -lun | grep -q '127.0.0.1:1700'
fi
trap - ERR
systemctl start lorawan-gateway-health.service
cat /run/lorawan-gateway-spool/status.json
