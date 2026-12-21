[**UDMI**](../../) / [**Docs**](../) / [**Messages**](./) / [Envelope](#)

# UDMI Envelope

**Schema Definition:** [envelope.json](../../schema/envelope.json)

The UDMI `envelope` is not a message itself, but the attributes and other information that
is delivered along with a message. There is no direct awareness of it at the device level: it is
added and manipulated in the back-end only, primarily based on the message attributes.

From the device side, the `subFolder` property of the MQTT topic is passed along to the message
envelope, which allows the back-end to properly categorize and process data. A device does not need
to do anything other than specify the correct `subFolder` postfix of the MQTT topic.

## Provider Messages, Planes, and Subset Keys

* **`deviceId` vs. `providerId`**: Standard device telemetry and state messages identify their
  origin with `deviceId`. Back-end services emitting registry-scoped messages set `providerId`
  instead and omit `deviceId`. The envelope schema enforces mutual exclusion so an envelope
  cannot set both fields.
* **`payload` vs. `content`**: Reflector and internal envelopes carry Base64-encoded message bytes
  in `payload` (`string`). Embedded-JSON transports (such as UUFI over MQTT) carry the parsed JSON
  object directly in `content` (`object`). The envelope schema enforces mutual exclusion so an
  envelope cannot set both `payload` and `content`.
* **`plane`**: Optional string matching `^(data|control)$` separating domain payloads from
  control-plane directives (`schema/control_uufi.json`). Required on all UUFI frames and absent on
  Reflector and Device UDMI messages.
* **`principal`**: Caller or endpoint principal identifier matching
  `^/?[a-zA-Z0-9][a-zA-Z0-9._/@:~-]{0,127}$` (supporting bare IDs, `user@`, `user@domain`, IAM
  prefixes, and `/`-delimited MQTT client paths).
* **`subSetKey`**: An optional snake-case identifier matching `^_?[a-z][a-z0-9]*(_[a-z0-9]+)*$`
  that scopes a logical subset of messages within a `subFolder`.
  * For registry-scoped provider streams (`deviceId` omitted), site model discovery sets
    `subFolder` to `discovery` and `subSetKey` to `model` so consumers can distinguish model
    discovery streams from standard network discovery scans.
  * For device-scoped configuration and state operations (`deviceId` set, `subType` set to `config`
    or `state`), `subSetKey` addresses an individual entry within `pointset.points`,
    `discovery.scans`, or `blobset.blobs` using bare value-only entry objects
    (`config_pointset_point.json`, `config_discovery_family.json`, `config_blobset_blob.json`, or
    the corresponding `state_*` entry schemas) on `plane: "data"`, or `control_uufi.json` directives
    (`control.action: "query" | "delete"` and
    `control.result: "deleted" | "missing" | "conflict" | "error"`) on `plane: "control"`. The
    optional leading underscore accommodates system blob keys (such as `_iot_endpoint_config`);
    `pointset` and `discovery` keys must start with a lowercase letter
    (`^[a-z][a-z0-9]*(_[a-z0-9]+)*$`).
* **`authToken`**: Optional short-lived compact `RS256` JWT string (at most 1024 ASCII bytes)
  authenticating `principal` on all inbound UUFI messages (including `config/udmi` readiness
  queries). Signed by the client (see [UUFI Server Authentication](../specs/uufi_auth.md)),
  stripped on ingress, and never emitted on outbound envelopes.
* **`transactionParts`**: Optional positive decimal integer string matching `^[1-9][0-9]*$` (for
  example, `"2"`) declaring the total number of distinct parts grouped under the same immutable
  `transactionId` as a single atomic unit (shared across multi-part discovery scans and UUFI
  transactions). Encoded as a string for parity with Pub/Sub message attributes. When omitted,
  `transactionParts` defaults to `1`.
* **`updateFrom`**: Optional string used as the base model timestamp for `propose` messages, or as
  an opaque optimistic-concurrency (compare-and-swap) version token exchanged bidirectionally on
  UUFI `config` messages.
* **`uploads` and `downloads` `subType`s**: Out-of-band transfers framed by `config` and `state`
  (see [Uploads and Downloads](../specs/uploads_downloads.md)). Transfer MQTT topics carry a third
  segment mapped to `subSetKey` (`{topic_prefix}/uploads/<subFolder>/<subSetKey>` and
  `{topic_prefix}/downloads/<subFolder>/<subSetKey>`): `uploads` carries chunked device-to-cloud
  transfers (such as `uploads/discovery/<scan>`); `downloads` carries ephemeral cloud-to-device
  payloads (such as `downloads/blobset/<blob>`) over non-retained QoS 0 MQTT.
