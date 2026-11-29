#!/bin/sh
UDMI_ROOT=/root/udmi

function fail {
    echo error: $*
    false
}

echo "persistence true
persistence_file mosquitto.db
persistence_location /mosquitto/data/ 
sys_interval 10

include_dir /etc/mosquitto/conf.d" > /etc/mosquitto/mosquitto.conf

cd $UDMI_ROOT

site_model=$(realpath /site_model)
site_config=$site_model/cloud_iot_config.json
registry_id=$(jq -r .registry_id $site_config)

source $UDMI_ROOT/etc/mosquitto_ctrl.sh
mkdir -p $CERT_DIR

if [[ -n "$HOST_IP" ]]; then
    sed -i -e "s|IP:127.0.0.1,|IP:127.0.0.1, IP:${HOST_IP},|" bin/keygen
fi
sed -i -e "s|DNS:udmis|DNS:udmis, DNS:proxy|" bin/keygen

bin/setup_ca $site_model mosquitto  
bin/start_mosquitto

$MOSQUITTO_CTRL createClient $SERV_USER -p $SERV_PASS 2>/dev/null || true
$MOSQUITTO_CTRL addClientRole $SERV_USER service 2>/dev/null || true
$MOSQUITTO_CTRL addClientRole $SERV_USER uufi 2>/dev/null || true

echo "Starting initializing site $site_model" | tee -a $UDMIS_LOG
bin/mosquctl_site $site_model
$MOSQUITTO_CTRL addClientRole $AUTH_USER service

sleep infinity