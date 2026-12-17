#!/bin/bash -eu
# Unit tests for bin/uufi_principal using stubbed mosquitto_ctrl and gcloud binaries.

UDMI_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$UDMI_ROOT"

TMP_DIR=$(mktemp -d)
trap 'rm -rf "$TMP_DIR"' EXIT

TMP_BIN="$TMP_DIR/bin"
STATE_DIR="$TMP_DIR/state"
mkdir -p "$TMP_BIN" "$STATE_DIR/mqtt_clients" "$STATE_DIR/mqtt_roles" "$STATE_DIR/ps_subs" "$STATE_DIR/ps_iam"
export STATE_DIR
export PATH="$TMP_BIN:$PATH"

# Stub mosquitto_ctrl (matches real dynsec behavior: exits 0 on broker-side errors)
cat > "$TMP_BIN/mosquitto_ctrl" <<'EOF'
#!/bin/bash -eu
while [[ $# -gt 0 && "$1" != "dynsec" ]]; do
    shift
done
shift # dynsec
cmd="$1"; shift
echo "mosquitto_ctrl $cmd $*" >> "$STATE_DIR/mqtt_calls.log"
case "$cmd" in
    createRole)
        if [[ -f "$STATE_DIR/mqtt_roles/$1" ]]; then
            echo "createRole: Error: Role already exists."
            exit 0
        fi
        : > "$STATE_DIR/mqtt_roles/$1" ;;
    deleteRole)
        if [[ ! -f "$STATE_DIR/mqtt_roles/$1" ]]; then
            echo "deleteRole: Error: Role not found."
            exit 0
        fi
        rm -f "$STATE_DIR/mqtt_roles/$1" ;;
    getRole)
        if [[ ! -f "$STATE_DIR/mqtt_roles/$1" ]]; then
            echo "getRole: Error: Role not found."
            exit 0
        fi
        echo "Rolename: $1"
        cat "$STATE_DIR/mqtt_roles/$1" ;;
    listRoles)
        ls -1 "$STATE_DIR/mqtt_roles" 2>/dev/null || true ;;
    addRoleACL)
        echo "ACLs:     $2 : $4 : $3 (priority: 0)" >> "$STATE_DIR/mqtt_roles/$1" ;;
    createClient)
        if [[ -f "$STATE_DIR/mqtt_clients/$1" ]]; then
            echo "createClient: Error: Client already exists."
            exit 0
        fi
        echo "Username:    $1" > "$STATE_DIR/mqtt_clients/$1" ;;
    deleteClient)
        if [[ ! -f "$STATE_DIR/mqtt_clients/$1" ]]; then
            echo "deleteClient: Error: Client not found."
            exit 0
        fi
        rm -f "$STATE_DIR/mqtt_clients/$1" ;;
    getClient)
        if [[ ! -f "$STATE_DIR/mqtt_clients/$1" ]]; then
            echo "getClient: Error: Client not found."
            exit 0
        fi
        cat "$STATE_DIR/mqtt_clients/$1" ;;
    setClientPassword)
        if [[ ! -f "$STATE_DIR/mqtt_clients/$1" ]]; then
            echo "setClientPassword: Error: Client not found."
            exit 0
        fi
        echo "  pw_updated: yes" >> "$STATE_DIR/mqtt_clients/$1" ;;
    addClientRole)
        echo "Roles:       $2 (priority: -1)" >> "$STATE_DIR/mqtt_clients/$1" ;;
    *)
        echo "Unexpected mosquitto_ctrl cmd: $cmd" >&2
        exit 1 ;;
esac
EOF
chmod +x "$TMP_BIN/mosquitto_ctrl"

# Stub gcloud
cat > "$TMP_BIN/gcloud" <<'EOF'
#!/bin/bash -eu
echo "gcloud $*" >> "$STATE_DIR/gcloud_calls.log"
proj=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        --project=*) proj="${1#--project=}"; shift ;;
        pubsub) shift; break ;;
        *) shift ;;
    esac
done
resource="$1"; action="$2"; shift 2
case "$resource:$action" in
    topics:describe)
        exit 0 ;;
    topics:add-iam-policy-binding|topics:remove-iam-policy-binding)
        echo "{}" ;;
    topics:get-iam-policy)
        echo '{"bindings":[]}' ;;
    subscriptions:describe)
        sub="$1"
        [[ -f "$STATE_DIR/ps_subs/$sub" ]] || exit 1
        cat "$STATE_DIR/ps_subs/$sub" ;;
    subscriptions:create)
        sub="$1"; shift
        topic=""; filter=""
        for a in "$@"; do
            case "$a" in
                --topic=*) topic="${a#--topic=}" ;;
                --message-filter=*) filter="${a#--message-filter=}" ;;
            esac
        done
        jq -nc --arg n "projects/$proj/subscriptions/$sub" \
            --arg t "projects/$proj/topics/$topic" --arg f "$filter" \
            '{name:$n, topic:$t, filter:$f}' > "$STATE_DIR/ps_subs/$sub"
        echo '{"bindings":[]}' > "$STATE_DIR/ps_iam/$sub" ;;
    subscriptions:delete)
        sub="$1"
        rm -f "$STATE_DIR/ps_subs/$sub" "$STATE_DIR/ps_iam/$sub" ;;
    subscriptions:list)
        if compgen -G "$STATE_DIR/ps_subs/*" >/dev/null; then
            jq -s '.' "$STATE_DIR/ps_subs"/*
        else
            echo "[]"
        fi ;;
    subscriptions:get-iam-policy)
        sub="$1"
        cat "$STATE_DIR/ps_iam/$sub" ;;
    subscriptions:add-iam-policy-binding)
        sub="$1"; shift
        member=""; role=""
        for a in "$@"; do
            case "$a" in
                --member=*) member="${a#--member=}" ;;
                --role=*) role="${a#--role=}" ;;
            esac
        done
        jq --arg r "$role" --arg m "$member" \
            '.bindings = ((.bindings // []) + [{role:$r, members:[$m]}])' \
            "$STATE_DIR/ps_iam/$sub" | sponge "$STATE_DIR/ps_iam/$sub"
        echo "{}" ;;
    subscriptions:remove-iam-policy-binding)
        sub="$1"; shift
        member=""
        for a in "$@"; do
            case "$a" in
                --member=*) member="${a#--member=}" ;;
            esac
        done
        jq --arg m "$member" \
            '.bindings |= map(.members |= map(select(. != $m))) | .bindings |= map(select((.members|length) > 0))' \
            "$STATE_DIR/ps_iam/$sub" | sponge "$STATE_DIR/ps_iam/$sub"
        echo "{}" ;;
    *)
        echo "Unexpected gcloud call: $resource:$action $*" >&2
        exit 1 ;;
esac
EOF
chmod +x "$TMP_BIN/gcloud"

# 1. Fail-fast validation checks
for bad in "Bad_Case" "kebab-case" "user@" "/org/client" "app+tag@example.com" "1abc"; do
    if bin/uufi_principal //mqtt/localhost:18833 get "$bad" >/dev/null 2>&1; then
        echo "FAIL: expected invalid principal '$bad' to be rejected" >&2
        exit 1
    fi
done
if bin/uufi_principal mqtt://localhost:18833 list >/dev/null 2>&1; then
    echo "FAIL: expected non-canonical mqtt:// spec to be rejected" >&2
    exit 1
fi
if bin/uufi_principal //mqtt/localhost:18833 create my_svc >/dev/null 2>&1; then
    echo "FAIL: expected MQTT create without --password to fail" >&2
    exit 1
fi
if bin/uufi_principal //pubsub/my-proj create my_svc >/dev/null 2>&1; then
    echo "FAIL: expected Pub/Sub create for snake_case without --member to fail" >&2
    exit 1
fi

# 2. MQTT CRUD (including email -> ~ slug and scoped ACLs)
SA="app@proj.iam.gserviceaccount.com"
SA_SLUG="app~proj.iam.gserviceaccount.com"
bin/uufi_principal //mqtt/localhost:18833 create "$SA" --password "secret1"
if bin/uufi_principal //mqtt/localhost:18833 create "$SA" --password "secret1" >/dev/null 2>&1; then
    echo "FAIL: expected duplicate MQTT create to fail" >&2
    exit 1
fi
out=$(bin/uufi_principal //mqtt/localhost:18833 get "$SA")
grep -qF "/uufi/p/${SA_SLUG}/#" <<<"$out"
grep -qF "subscribePattern : allow : /uufi/r/#" <<<"$out"
grep -qF "subscribePattern : allow : /uufi/c/#" <<<"$out"
if grep -qF "publishClientSend : allow : /uufi/r/#" <<<"$out"; then
    echo "FAIL: MQTT role must not allow publishing to /uufi/r/#" >&2
    exit 1
fi
bin/uufi_principal //mqtt/localhost:18833 list | grep -qx "$SA"
bin/uufi_principal //mqtt/localhost:18833 update "$SA" --password "secret2"
grep -q "setClientPassword ${SA_SLUG} secret2" "$STATE_DIR/mqtt_calls.log"
bin/uufi_principal //mqtt/localhost:18833 delete "$SA"
if bin/uufi_principal //mqtt/localhost:18833 list | grep -qx "$SA"; then
    echo "FAIL: deleted MQTT principal still listed" >&2
    exit 1
fi
if bin/uufi_principal //mqtt/localhost:18833 get "$SA" >/dev/null 2>&1; then
    echo "FAIL: expected get on deleted MQTT principal to fail" >&2
    exit 1
fi
if bin/uufi_principal //mqtt/localhost:18833 delete "$SA" >/dev/null 2>&1; then
    echo "FAIL: expected delete on missing MQTT principal to fail" >&2
    exit 1
fi

# 3. Pub/Sub CRUD (namespaced, SA default member + snake_case explicit --member)
bin/uufi_principal //pubsub/my-proj/dev create "$SA"
ps_out=$(bin/uufi_principal //pubsub/my-proj/dev get "$SA")
[[ "$(jq -r '.subscription.topic' <<<"$ps_out")" == "projects/my-proj/topics/dev~udmi_uufi_out" ]]
[[ "$(jq -r '.subscription.filter' <<<"$ps_out")" == "attributes.principal = \"$SA\" OR NOT attributes:principal" ]]
grep -q "topics add-iam-policy-binding dev~udmi_uufi --member=serviceAccount:${SA} --role=roles/pubsub.publisher" "$STATE_DIR/gcloud_calls.log"
grep -q "subscriptions add-iam-policy-binding dev~udmi_uufi+${SA_SLUG} --member=serviceAccount:${SA} --role=roles/pubsub.subscriber" "$STATE_DIR/gcloud_calls.log"

bin/uufi_principal //pubsub/my-proj/dev create "gummi_prod" --member "serviceAccount:gummi@my-proj.iam.gserviceaccount.com"
bin/uufi_principal //pubsub/my-proj/dev list | grep -qx "$SA"
bin/uufi_principal //pubsub/my-proj/dev list | grep -qx "gummi_prod"
bin/uufi_principal //pubsub/my-proj/dev update "gummi_prod" --member "serviceAccount:gummi2@my-proj.iam.gserviceaccount.com"
grep -q "subscriptions remove-iam-policy-binding dev~udmi_uufi+gummi_prod --member=serviceAccount:gummi@my-proj.iam.gserviceaccount.com" "$STATE_DIR/gcloud_calls.log"
bin/uufi_principal //pubsub/my-proj/dev delete "gummi_prod"
bin/uufi_principal //pubsub/my-proj/dev delete "$SA"
[[ -z "$(bin/uufi_principal //pubsub/my-proj/dev list)" ]]

echo "PASS: test_uufi_principal.sh"
