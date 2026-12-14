#!/bin/bash
# On the primary only. SSH authenticates interactively or with existing keys.
set -euo pipefail
cd "$(dirname "$0")"
case "${1:-}" in
    153) eui=b827ebfffe36d2db ;;
    146) eui=b827ebfffe821a70 ;;
    *) echo "Usage: sudo bash install-remote-spool.sh 153|146" >&2; exit 2 ;;
esac
host=pi@192.168.30.$1
umask 077
temp=$(mktemp -d /run/lorawan-provision.XXXXXX)
trap 'rm -f "$temp/lorawan-gateway-spool" "$temp/control"; rmdir "$temp"' EXIT
control="$temp/control"
ssh -o ConnectTimeout=8 -o ControlMaster=yes -o ControlPersist=120 -S "$control" "$host" \
    "sudo -n grep -iqx 'GATEWAY_HEALTH_EUI=$eui' /etc/default/lorawan-gateway-health"
source /etc/default/lorawan-collector
IFS=',' read -ra entries <<< "$ARCHIVE_GATEWAYS"
for pair in "${entries[@]}"; do
    if [[ "$pair" =~ ^$eui=([a-f0-9]{64})$ ]]; then
        printf 'SPOOL_SECRET=%s\n' "${BASH_REMATCH[1]}" > "$temp/lorawan-gateway-spool"
    fi
done
test -s "$temp/lorawan-gateway-spool"
tar -cf - install-gateway-spool.sh gateway-health.py gateway-spool.py lorawan-gateway-spool.{socket,service} \
    -C "$temp" lorawan-gateway-spool | ssh -S "$control" -o BatchMode=yes "$host" "sudo -n bash -c '
        set -euo pipefail
        umask 077
        stage=\$(mktemp -d /run/lorawan-install.XXXXXX)
        cd \"\$stage\"
        tar -xf -
        install -m600 lorawan-gateway-spool /etc/default/lorawan-gateway-spool
        rm lorawan-gateway-spool
        bash install-gateway-spool.sh $eui
        rm install-gateway-spool.sh gateway-health.py gateway-spool.py lorawan-gateway-spool.{socket,service}
        cd /
        rmdir \"\$stage\"
    '"
ssh -S "$control" -O exit "$host"
