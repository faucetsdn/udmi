#!/bin/bash
rm -f /etc/mosquitto/mosquitto.ready
UDMI_ROOT=/root/udmi

fail() {
    echo "error: $*" >&2
    exit 1
}

is_valid_persistent_ca() {
    local reflector_dir="$1"
    local ca_crt="$reflector_dir/ca.crt"
    local ca_key="$reflector_dir/rsa_private.pem"
    [[ -s "$ca_crt" && -s "$ca_key" ]] || return 1

    # Reject the non-CA /CN=UDMI-reflector placeholder written by bin/start_bridgehead.
    if openssl x509 -in "$ca_crt" -noout -subject -nameopt RFC2253 2>/dev/null | grep -Fq "CN=UDMI-reflector"; then
        return 1
    fi

    openssl x509 -in "$ca_crt" -noout -ext basicConstraints 2>/dev/null | grep -Fq "CA:TRUE" || return 1
    openssl x509 -in "$ca_crt" -checkend 86400 -noout >/dev/null 2>&1 || return 1

    local ca_pub key_pub
    ca_pub=$(openssl x509 -in "$ca_crt" -pubkey -noout 2>/dev/null) || return 1
    key_pub=$(openssl pkey -in "$ca_key" -pubout 2>/dev/null) || return 1
    [[ -n "$ca_pub" && "$ca_pub" == "$key_pub" ]]
}

is_valid_server_cert() {
    local reflector_dir="$1"
    local ca_crt="$reflector_dir/ca.crt"
    local ca_key="$reflector_dir/rsa_private.pem"
    local server_crt="$reflector_dir/rsa_private.crt"
    [[ -s "$server_crt" ]] || return 1

    openssl verify -CAfile "$ca_crt" "$server_crt" >/dev/null 2>&1 || return 1
    openssl x509 -in "$server_crt" -checkend 86400 -noout >/dev/null 2>&1 || return 1

    local cert_pub key_pub
    cert_pub=$(openssl x509 -in "$server_crt" -pubkey -noout 2>/dev/null) || return 1
    key_pub=$(openssl pkey -in "$ca_key" -pubout 2>/dev/null) || return 1
    [[ -n "$cert_pub" && "$cert_pub" == "$key_pub" ]] || return 1

    local san
    san=$(openssl x509 -in "$server_crt" -noout -ext subjectAltName 2>/dev/null) || return 1
    grep -Eq '(^|[,[:space:]])DNS:mosquitto([,[:space:]]|$)' <<< "$san" || return 1
    grep -Eq '(^|[,[:space:]])DNS:proxy([,[:space:]]|$)' <<< "$san" || return 1
    if [[ -n "${HOST_IP:-}" ]]; then
        local escaped_ip="${HOST_IP//./\\.}"
        grep -Eq "(^|[,[:space:]])IP Address:${escaped_ip}([,[:space:]]|$)" <<< "$san" || return 1
    fi
    return 0
}

sync_certs_to_mosquitto() {
    local reflector_dir="$1"
    mkdir -p "$CERT_DIR"
    cp -f "$reflector_dir"/ca.* "$CERT_DIR/"
    cp -f "$reflector_dir"/rsa_private.* "$CERT_DIR/"
    chmod 0755 "$CERT_DIR"
    chmod 0644 "$CERT_DIR"/*
    if [[ $(id -u) == 0 ]]; then
        chown -R mosquitto:mosquitto "$CERT_DIR" 2>/dev/null || chgrp -R mosquitto "$CERT_DIR" 2>/dev/null || true
    else
        chgrp -R mosquitto "$CERT_DIR" 2>/dev/null || true
    fi
}

echo "persistence true
persistence_file mosquitto.db
persistence_location /mosquitto/data/ 
sys_interval 10

include_dir /etc/mosquitto/conf.d" > /etc/mosquitto/mosquitto.conf

cd "$UDMI_ROOT" || fail "Failed to cd to $UDMI_ROOT"

site_model=$(realpath /site_model)
site_config="$site_model/cloud_iot_config.json"
registry_id=$(jq -r .registry_id "$site_config")
reflector_dir="$site_model/reflector"

source "$UDMI_ROOT/etc/mosquitto_ctrl.sh"
mkdir -p "$CERT_DIR"

# Preserve an existing valid CA certificate across restarts so enrolled hardware
# devices do not have to re-import reflector/ca.crt.
if is_valid_persistent_ca "$reflector_dir"; then
    echo "Preserving existing persistent CA in $reflector_dir/ca.crt"
    if [[ ! -s "$reflector_dir/rsa_private.pkcs8" ]]; then
        openssl pkcs8 -topk8 -inform PEM -outform DER -in "$reflector_dir/rsa_private.pem" -nocrypt > "$reflector_dir/rsa_private.pkcs8" || fail "Failed to derive reflector rsa_private.pkcs8"
    fi
    if ! is_valid_server_cert "$reflector_dir"; then
        echo "Re-signing $reflector_dir/rsa_private.crt against existing CA for current SANs..."
        bin/keygen CERT/mosquitto "$reflector_dir" || fail "Failed to re-sign server certificate against existing CA"
    fi
    sync_certs_to_mosquitto "$reflector_dir"
else
    echo "Initializing Bridgehead CA and server certificates in $reflector_dir..."
    bin/setup_ca "$site_model" mosquitto || fail "Failed to initialize CA certificates"
fi

bin/start_mosquitto

$MOSQUITTO_CTRL createClient $SERV_USER -p $SERV_PASS 2>/dev/null || true
$MOSQUITTO_CTRL addClientRole $SERV_USER service 2>/dev/null || true
$MOSQUITTO_CTRL addClientRole $SERV_USER uufi 2>/dev/null || true

REFLECT_USER="/r/UDMI-REFLECT/d/${registry_id}"
if $MOSQUITTO_CTRL listClients 2>/dev/null | grep -Fxq "$REFLECT_USER"; then
    echo "Preserving existing Mosquitto dynamic security clients and roles across restart"
else
    echo "Starting initializing site $site_model" | tee -a $UDMIS_LOG
    bin/mosquctl_site --reflector-only "$site_model"
fi
for client in $($MOSQUITTO_CTRL listClients 2>/dev/null | grep -E '^/r/[^/]+/d/' | grep -v '^/r/UDMI-REFLECT/' || true); do
    $MOSQUITTO_CTRL removeClientRole "$client" service 2>/dev/null || true
done
$MOSQUITTO_CTRL addClientRole $AUTH_USER service

sleep infinity
