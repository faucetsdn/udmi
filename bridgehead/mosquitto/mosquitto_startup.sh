#!/bin/bash
set -euo pipefail
rm -f /etc/mosquitto/mosquitto.ready
UDMI_ROOT=/root/udmi

echo "persistence true
persistence_file mosquitto.db
persistence_location /mosquitto/data/
sys_interval 10

include_dir /etc/mosquitto/conf.d" > /etc/mosquitto/mosquitto.conf

cd "$UDMI_ROOT"

site_model=$(realpath /site_model)
site_config="$site_model/cloud_iot_config.json"
registry_id=$(jq -r .registry_id "$site_config")

bin/setup_ca "$site_model" mosquitto
source "$UDMI_ROOT/etc/mosquitto_ctrl.sh"

bin/start_mosquitto

$MOSQUITTO_CTRL createClient "$SERV_USER" -p "$SERV_PASS" 2>/dev/null || true
$MOSQUITTO_CTRL addClientRole "$SERV_USER" service 2>/dev/null || true
$MOSQUITTO_CTRL addClientRole "$SERV_USER" uufi 2>/dev/null || true

echo "Starting initializing site $site_model"
bin/mosquctl_site --reflector-only "$site_model"
device_clients=$($MOSQUITTO_CTRL listClients 2>/dev/null | grep -E '^/r/[^/]+/d/' | grep -v '^/r/UDMI-REFLECT/' || true)
for client in $device_clients; do
    if $MOSQUITTO_CTRL getClient "$client" 2>/dev/null | grep -E 'Roles:.*[[:space:]]service([[:space:],]|$)|^[[:space:]]+service([[:space:],]|$)' >/dev/null; then
        $MOSQUITTO_CTRL removeClientRole "$client" service 2>/dev/null || true
    fi
done
$MOSQUITTO_CTRL addClientRole "$AUTH_USER" service 2>/dev/null || true

echo "Bridgehead mosquitto initialization complete."
sleep infinity
