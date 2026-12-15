#!/bin/bash -e

# Test script for bin/pull_mqtt to verify topic parsing, UUFI envelope unwrapping, and null/empty handling

UDMI_ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$UDMI_ROOT"

TMP_BIN=$(mktemp -d)
trap 'rm -rf "$TMP_BIN"' EXIT

# Create a mock mosquitto_sub in the temporary directory
cat <<'EOF' > "$TMP_BIN/mosquitto_sub"
#!/bin/bash
# Output simulated MQTT JSON lines

# Case 1: Standard UDMI topic with deviceId "test-device"
echo '{"topic": "/r/test-registry/d/test-device/events/update", "payload": "{\"foo\":\"bar\"}", "tst": "2026-07-16T12:00:00Z"}'

# Case 2: UDMI topic with empty deviceId (double slash)
echo '{"topic": "/r/test-registry/d//events/update", "payload": "{\"foo\":\"bar\"}", "tst": "2026-07-16T12:00:00Z"}'

# Case 3: UDMI topic with literal "null" deviceId
echo '{"topic": "/r/test-registry/d/null/events/update", "payload": "{\"foo\":\"bar\"}", "tst": "2026-07-16T12:00:00Z"}'

# Case 4: Wrapped UUFI topic with trailing subSetKey, plane, principal, source, transactionId, updateFrom
echo '{"topic": "/uufi/r/test-registry/d/AHU-1/c/config/pointset/zone_temp", "payload": "{\"plane\":\"data\",\"subType\":\"config\",\"subFolder\":\"pointset\",\"deviceRegistryId\":\"test-registry\",\"deviceId\":\"AHU-1\",\"subSetKey\":\"zone_temp\",\"principal\":\"app@\",\"source\":\"udmis\",\"transactionId\":\"UUFI:1\",\"updateFrom\":\"7\",\"publishTime\":\"2026-07-16T12:00:01Z\",\"content\":{\"set_value\":22.5}}", "tst": "2026-07-16T12:00:00Z"}'

# Case 5: Non-UUFI implicit topic containing /c/ must NOT populate subSetKey
echo '{"topic": "/r/test-registry/d/test-device/c/control/config/update", "payload": "{\"foo\":\"bar\"}", "tst": "2026-07-16T12:00:00Z"}'

# Case 6: Multi-segment prefixed UUFI session topic without deviceId or deviceRegistryId
echo '{"topic": "/org/env/uufi/c/config/udmi", "payload": "{\"plane\":\"control\",\"subType\":\"config\",\"subFolder\":\"udmi\",\"principal\":\"app@\",\"source\":\"app\",\"transactionId\":\"UUFI:sess\",\"publishTime\":\"2026-07-16T12:00:02Z\",\"content\":{\"version\":\"1.5.7\",\"timestamp\":\"2026-07-16T12:00:02Z\",\"control\":{\"action\":\"query\"}}}", "tst": "2026-07-16T12:00:00Z"}'
EOF
chmod +x "$TMP_BIN/mosquitto_sub"

export PATH="$TMP_BIN:$PATH"

echo "Running pull_mqtt tests..."
output=$(bin/pull_mqtt //mqtt/localhost%test-registry 2>/dev/null || true)

line1=$(echo "$output" | sed -n '1p')
line2=$(echo "$output" | sed -n '2p')
line3=$(echo "$output" | sed -n '3p')
line4=$(echo "$output" | sed -n '4p')
line5=$(echo "$output" | sed -n '5p')
line6=$(echo "$output" | sed -n '6p')

# Legacy UDMI cases 1-3
[[ $(echo "$line1" | jq -r '.envelope.deviceId') == "test-device" ]] || { echo "FAIL line1: $line1"; exit 1; }
[[ $(echo "$line2" | jq -r '.envelope.deviceId') == "empty" ]] || { echo "FAIL line2: $line2"; exit 1; }
[[ $(echo "$line3" | jq -r '.envelope.deviceId') == "null" ]] || { echo "FAIL line3: $line3"; exit 1; }
[[ $(echo "$line1" | jq -r '.envelope | has("subSetKey")') == "false" ]] || { echo "FAIL line1 subSetKey: $line1"; exit 1; }
[[ $(echo "$line5" | jq -r '.envelope | has("subSetKey")') == "false" ]] || { echo "FAIL line5 subSetKey: $line5"; exit 1; }

# UUFI envelope unwrapping in case 4
[[ $(echo "$line4" | jq -r '.envelope.plane') == "data" ]] || { echo "FAIL line4 plane: $line4"; exit 1; }
[[ $(echo "$line4" | jq -r '.envelope.subSetKey') == "zone_temp" ]] || { echo "FAIL line4 subSetKey: $line4"; exit 1; }
[[ $(echo "$line4" | jq -r '.envelope.principal') == "app@" ]] || { echo "FAIL line4 principal: $line4"; exit 1; }
[[ $(echo "$line4" | jq -r '.envelope.source') == "udmis" ]] || { echo "FAIL line4 source: $line4"; exit 1; }
[[ $(echo "$line4" | jq -r '.envelope.transactionId') == "UUFI:1" ]] || { echo "FAIL line4 txn: $line4"; exit 1; }
[[ $(echo "$line4" | jq -r '.envelope.updateFrom') == "7" ]] || { echo "FAIL line4 updateFrom: $line4"; exit 1; }
[[ $(echo "$line4" | jq -r '.envelope | has("content")') == "false" ]] || { echo "FAIL line4 leaked content: $line4"; exit 1; }
[[ $(echo "$line4" | jq -r '.payload.set_value') == "22.5" ]] || { echo "FAIL line4 payload: $line4"; exit 1; }

# Prefixed UUFI session query omits absent deviceId / deviceRegistryId
[[ $(echo "$line6" | jq -r '.envelope | has("deviceId")') == "false" ]] || { echo "FAIL line6 deviceId: $line6"; exit 1; }
[[ $(echo "$line6" | jq -r '.envelope | has("deviceRegistryId")') == "false" ]] || { echo "FAIL line6 regId: $line6"; exit 1; }
[[ $(echo "$line6" | jq -r '.envelope.plane') == "control" ]] || { echo "FAIL line6 plane: $line6"; exit 1; }
[[ $(echo "$line6" | jq -r '.payload.control.action') == "query" ]] || { echo "FAIL line6 action: $line6"; exit 1; }

# Verify prefixed subscription filter passed to mosquitto_sub
cat <<'EOF' > "$TMP_BIN/mosquitto_sub"
#!/bin/bash
echo "ARGS:$*" >&2
EOF
chmod +x "$TMP_BIN/mosquitto_sub"
sub_err=$(bin/pull_mqtt //mqtt/localhost:18833/org/env%test-registry 2>&1 >/dev/null || true)
[[ "$sub_err" == *"-t /org/env/uufi/#"* ]] || { echo "FAIL prefixed subscription filter: $sub_err"; exit 1; }

echo "All pull_mqtt tests passed successfully!"
