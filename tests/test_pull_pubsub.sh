#!/bin/bash -e

# Test script for bin/pull_pubsub to verify PubSub payload parsing, UUFI attributes, and topic selection

UDMI_ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$UDMI_ROOT"

TMP_BIN=$(mktemp -d)
trap 'rm -rf "$TMP_BIN"' EXIT

cat <<EOF > "$TMP_BIN/gcloud"
#!/bin/bash
echo "\$*" > "$TMP_BIN/gcloud_args.txt"
cat <<'JSON'
[
  {
    "message": {
      "attributes": {
        "deviceId": "test-device",
        "deviceRegistryId": "test-registry",
        "subFolder": "update",
        "subType": "events"
      },
      "publishTime": "2026-07-16T12:00:00Z",
      "data": "eyJmb28iOiJiYXIifQ=="
    }
  },
  {
    "message": {
      "attributes": {
        "deviceId": "",
        "deviceRegistryId": "test-registry",
        "subFolder": "update",
        "subType": "events"
      },
      "publishTime": "2026-07-16T12:00:00Z",
      "data": "eyJmb28iOiJiYXIifQ=="
    }
  },
  {
    "message": {
      "attributes": {
        "deviceId": null,
        "deviceRegistryId": "test-registry",
        "subFolder": "update",
        "subType": "events"
      },
      "publishTime": "2026-07-16T12:00:00Z",
      "data": "eyJmb28iOiJiYXIifQ=="
    }
  },
  {
    "message": {
      "attributes": {
        "plane": "data",
        "principal": "app@",
        "source": "udmis",
        "transactionId": "UUFI:9",
        "updateFrom": "4",
        "deviceId": "AHU-1",
        "deviceRegistryId": "test-registry",
        "subFolder": "pointset",
        "subType": "config",
        "subSetKey": "zone_temp",
        "publishTime": "2026-07-16T12:00:05Z"
      },
      "publishTime": "2026-07-16T12:00:00Z",
      "data": "eyJzZXRfdmFsdWUiOjIyLjV9"
    }
  },
  {
    "message": {
      "attributes": {
        "plane": "control",
        "principal": "app@",
        "source": "app",
        "transactionId": "UUFI:sess",
        "subFolder": "udmi",
        "subType": "config",
        "publishTime": "2026-07-16T12:00:06Z"
      },
      "publishTime": "2026-07-16T12:00:00Z",
      "data": "eyJ2ZXJzaW9uIjoiMS41LjciLCJ0aW1lc3RhbXAiOiIyMDI2LTA3LTE2VDEyOjAwOjA2WiIsImNvbnRyb2wiOnsiYWN0aW9uIjoicXVlcnkifX0="
    }
  }
]
JSON
EOF
chmod +x "$TMP_BIN/gcloud"

export PATH="$TMP_BIN:$PATH"

echo "Running pull_pubsub tests..."
output_file=$(mktemp)
err_file=$(mktemp)
trap 'rm -rf "$TMP_BIN" "$output_file" "$err_file"' EXIT
bin/pull_pubsub //pubsub/test-project/test-namespace+test-suffix udmi_uufi 2>"$err_file" | head -n 5 > "$output_file"

grep -q 'test-namespace~udmi_uufi+test-suffix' "$TMP_BIN/gcloud_args.txt" || { echo "FAIL subscription: $(cat "$TMP_BIN/gcloud_args.txt")"; exit 1; }

line1=$(sed -n '1p' "$output_file")
line2=$(sed -n '2p' "$output_file")
line3=$(sed -n '3p' "$output_file")
line4=$(sed -n '4p' "$output_file")
line5=$(sed -n '5p' "$output_file")

# Legacy UDMI cases 1-3
[[ $(echo "$line1" | jq -r '.envelope.deviceId') == "test-device" ]] || { echo "FAIL line1: $line1"; exit 1; }
[[ $(echo "$line2" | jq -r '.envelope.deviceId') == "empty" ]] || { echo "FAIL line2: $line2"; exit 1; }
[[ $(echo "$line3" | jq -r '.envelope.deviceId') == "null" ]] || { echo "FAIL line3: $line3"; exit 1; }
[[ $(echo "$line1" | jq -r '.envelope | has("subSetKey")') == "false" ]] || { echo "FAIL line1 subSetKey: $line1"; exit 1; }

# UUFI scoped config case 4
[[ $(echo "$line4" | jq -r '.envelope.plane') == "data" ]] || { echo "FAIL line4 plane: $line4"; exit 1; }
[[ $(echo "$line4" | jq -r '.envelope.principal') == "app@" ]] || { echo "FAIL line4 principal: $line4"; exit 1; }
[[ $(echo "$line4" | jq -r '.envelope.source') == "udmis" ]] || { echo "FAIL line4 source: $line4"; exit 1; }
[[ $(echo "$line4" | jq -r '.envelope.transactionId') == "UUFI:9" ]] || { echo "FAIL line4 txn: $line4"; exit 1; }
[[ $(echo "$line4" | jq -r '.envelope.updateFrom') == "4" ]] || { echo "FAIL line4 updateFrom: $line4"; exit 1; }
[[ $(echo "$line4" | jq -r '.envelope.subSetKey') == "zone_temp" ]] || { echo "FAIL line4 subSetKey: $line4"; exit 1; }
[[ $(echo "$line4" | jq -r '.envelope.publishTime') == "2026-07-16T12:00:05Z" ]] || { echo "FAIL line4 ts: $line4"; exit 1; }
[[ $(echo "$line4" | jq -r '.envelope | has("schemaVersion")') == "false" ]] || { echo "FAIL line4 schemaVersion: $line4"; exit 1; }
[[ $(echo "$line4" | jq -r '.envelope | has("configVersion")') == "false" ]] || { echo "FAIL line4 configVersion: $line4"; exit 1; }

# UUFI session query omits absent deviceId / deviceRegistryId
[[ $(echo "$line5" | jq -r '.envelope | has("deviceId")') == "false" ]] || { echo "FAIL line5 deviceId: $line5"; exit 1; }
[[ $(echo "$line5" | jq -r '.envelope | has("deviceRegistryId")') == "false" ]] || { echo "FAIL line5 regId: $line5"; exit 1; }
[[ $(echo "$line5" | jq -r '.envelope.plane') == "control" ]] || { echo "FAIL line5 plane: $line5"; exit 1; }

echo "All pull_pubsub tests passed successfully!"
