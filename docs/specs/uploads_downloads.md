[**UDMI**](../../) / [**Docs**](../) / [**Specs**](./) / [Uploads and Downloads](#)

# Uploads and Downloads

UDMI defines two dedicated out-of-band data-plane message types alongside `config`, `state`,
`events`, and `commands`:

1. **`uploads` (Device → Cloud)**: Chunked device-to-cloud binary transfers (`QoS = 1`,
   `retain = false`) for bulk payloads such as packet captures or diagnostic archives.
2. **`downloads` (Cloud → Device)**: Ephemeral cloud-to-device delivery of chunked opaque blobs
   (`QoS = 0`, `retain = false`) for secret-bearing payloads such as credentials or short-lived
   tokens that must remain out of retained `config`.

## Message Matrix & Topic Rationale

Message `subType` values classify directionality, persistence, and routing plane:

| Plane | Device → Cloud (Uplink) | Cloud → Device (Downlink) | Wire Semantics |
| :--- | :--- | :--- | :--- |
| **Sticky (Declarative / Framing)** | `state` (reported reality) | `config` (desired state) | Retained on MQTT broker; rate-limited |
| **Stream (Operational)** | `events` (telemetry) | `commands` (RPC verbs) | Fire-and-forget operational streams |
| **Transfer (Out-of-Band)** | `uploads` (chunked file transfer) | `downloads` (ephemeral blobs) | `uploads`: `QoS = 1`, `retain = false`; `downloads`: `QoS = 0`, `retain = false` |

### Why Separate Top-Level `subType`s

`uploads` and `downloads` are distinct top-level `subType`s rather than subfolders under `events`
or `commands` for three wire-contract reasons:

* **Device-signaled pull (`downloads`)**: `downloads` transfers are signaled by the device's
  `state` (`phase: "fetch"`) rather than issued as imperative cloud RPCs (`commands`).
* **Strict QoS and non-retention isolation**: `downloads` requires `QoS = 0` and `retain = false`
  on both publisher and subscriber so secret payloads are never persisted in broker queues, while
  `uploads` requires `QoS = 1` and `retain = false` for reliable bulk delivery.
* **Broker ACL and routing isolation**: Dedicated topic roots allow brokers and clients to apply
  distinct ACLs, packet-size policies, and routing rules separating bulk binary transfers and
  ephemeral secrets from operational telemetry (`events`) and imperative RPCs (`commands`).

All topic paths use UDMI's configurable `{topic_prefix}` (see [Tech Stack](tech_stack.md); commonly
`/devices/{device_id}` or `/r/{registry}/d/{device}`):

* Uplink transfer topic: `{topic_prefix}/uploads/<subFolder>`
* Downlink transfer topic: `{topic_prefix}/downloads/<subFolder>`

Standard MQTT brokers support arbitrary `{topic_prefix}/uploads/<subFolder>` and
`{topic_prefix}/downloads/<subFolder>` topics. Managed IoT bridges restricted to the four base
topics (`config`, `state`, `events`, `commands`) do not support these transfer `subType`s.

## Control-Plane Framing & `event_no` Sequence Numbering

Every transfer on `{topic_prefix}/uploads/<subFolder>` or `{topic_prefix}/downloads/<subFolder>`
is framed by its corresponding `config.<subFolder>` and `state.<subFolder>` subblocks:

* **`config.<subFolder>`** declares the desired operation, `generation` timestamp, target
  parameters, and (for `downloads`) the expected cryptographic hash (`sha256`).
* **`state.<subFolder>`** reports the device's execution lifecycle phase, progress, and terminal
  `status`.
* **`uploads/<subFolder>`** and **`downloads/<subFolder>`** carry Base64-encoded data chunks and
  a mandatory terminal marker correlated with the active `generation`.

Binary transfers use non-zero `event_no` sequence numbering (`event_no = 0` is invalid):

* **Data chunks**: `event_no = 1 .. N` (1-based sequential chunk index; `data` required; `sha256`
  and `status` omitted). All `data` fields **MUST** use standard RFC 4648 Base64 encoding without
  line breaks or spaces.
* **Mandatory terminal marker (EOF or abort)**: `event_no = -(N + 1)` (`data` omitted; requires
  **exactly one** of `sha256`—the 64-character lowercase SHA-256 hex digest of the complete
  unencoded payload—or `status`—an error `Entry` with `level >= 500` reporting an abort).
* **Zero-chunk transfer (`N = 0`)**: A valid empty transfer consists of a single terminal message
  with `event_no = -1` and `sha256` equal to the empty-byte SHA-256 digest
  (`e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`).

### Wire Bounds & Sequence Integrity

* **Chunk size and buffer limits**: Senders **MUST** size chunks so each serialized MQTT message
  fits within the broker's maximum packet size (keeping decoded chunk payloads well under 64 KiB,
  typically 16–32 KiB). Receivers **MUST** enforce a bounded in-memory assembly limit and reject
  transfers exceeding that limit with an error `status`.
* **Duplicate and out-of-range chunks**: Identical duplicate chunks (`event_no > 0` with the same
  `data` for the active `generation`) are idempotent. Conflicting duplicate chunks (differing
  `data` for the same `event_no`), out-of-range chunks (`event_no > N` relative to EOF), or
  conflicting terminal markers for the same `generation` invalidate the transfer; the receiver
  **MUST** discard buffered chunks and treat the transfer as failed.

---

## `uploads` (Device → Cloud)

`uploads` carries chunked device-to-cloud transfers on `{topic_prefix}/uploads/<subFolder>`, framed
by `config.<subFolder>` and `state.<subFolder>`.

### Framing Flow

1. **Transfer Setup (`config.<subFolder>`)**: The framing control flow establishes a named `uploads`
   transfer, its target parameters, and a `generation` timestamp.
2. **Lifecycle Reporting (`state.<subFolder>`)**: When the device accepts the `uploads` framing, it
   reports the active `generation` and transitions its lifecycle phase to active, tracking progress
   as chunks are published, and transitions to its stopped/terminal phase on completion or failure.
3. **Chunk Transport (`{topic_prefix}/uploads/<subFolder>`)**:
   * Devices publish chunks and the terminal marker with **`QoS = 1` and `retain = false`**.
   * Chunks are emitted as `event_no = 1 .. N`, followed by `event_no = -(N + 1)` with either
     `sha256` (normal EOF) or `status` (`level >= 500`, abort).
   * Receivers assemble chunks `1 .. N` by `event_no`, verify the reassembled payload digest against
     the EOF `sha256`, and discard the transfer on SHA-256 mismatch or receipt of an abort marker.

### `uploads/discovery` Profile

**Schema:** [`uploads_discovery.json`](../../schema/uploads_discovery.json)
([_🧬schema_](../../gencode/docs/uploads_discovery.html))

For discovery trace captures, the [discovery](discovery.md) setup flow establishes the named
`uploads` transfer under `config.discovery.scans.<scan>` and reports lifecycle state under
`state.discovery.scans.<scan>`:

* Every `uploads/discovery` message **MUST** set `scan` matching the named scan key and `family`
  matching the scan's protocol family.
* `generation` **MUST** match `state.discovery.scans.<scan>.generation` for the active capture run
  (equal to `config.discovery.scans.<scan>.generation` for one-shot scans, or
  `>= config.generation` for periodic scans per [Discovery Generation](discovery/generation.md)).
* `state.discovery.scans.<scan>.active_count` tracks the number of data chunks (`1 .. N`) emitted.

#### Data Chunk (`event_no > 0`)

<!--example:uploads_discovery/chunk.json-->
```json
{
  "timestamp": "2026-09-22T08:00:02Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
  "family": "bacnet",
  "scan": "bacnet_trace",
  "event_no": 1,
  "data": "1MOyoQIABAAAAAAAAAAAAP//AAABAAAA"
}
```

#### Termination Marker (`event_no = -(N + 1)`)

<!--example:uploads_discovery/eof.json-->
```json
{
  "timestamp": "2026-09-22T08:00:30Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
  "family": "bacnet",
  "scan": "bacnet_trace",
  "event_no": -17,
  "sha256": "4b227777d4dd1fc61c6f884f48641d02b4d121d3fd328cb08b5531fcacdabf8a"
}
```

#### Abort Marker (`event_no < 0` with `status`)

<!--example:uploads_discovery/abort.json-->
```json
{
  "timestamp": "2026-09-22T08:00:12Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
  "family": "bacnet",
  "scan": "bacnet_trace",
  "event_no": -4,
  "status": {
    "message": "Capture interface eth0 link down",
    "category": "discovery.family.scan",
    "timestamp": "2026-09-22T08:00:12Z",
    "level": 500
  }
}
```

---

## `downloads` (Cloud → Device)

`downloads` carries ephemeral cloud-to-device transfers on `{topic_prefix}/downloads/<subFolder>`,
framed by `config.<subFolder>` and `state.<subFolder>`.

### Framing Flow

1. **Config Notification (`config.<subFolder>`)**: The cloud declares the desired transfer with
   non-secret metadata, a `generation` timestamp, and the expected `sha256` digest of the complete
   decoded payload.
2. **Device Fetch Signal (`state.<subFolder>`, `phase: "fetch"`)**:
   * When the device observes a `downloads` reference whose `generation` is not yet loaded in memory
     (including after a reboot or crash), it publishes `state` with `phase: "fetch"` and the target
     `generation`.
   * Because `state` is sticky and shared across subblocks, unrelated `state` updates will
     republish `phase: "fetch"` while a transfer is active. Cloud publishers **SHOULD** apply a
     per-`(device, target, generation)` delivery hold-off window (e.g. 5–10 seconds) to suppress
     duplicate sends from unrelated `state` publishes, while redelivering when `phase: "fetch"`
     persists past that window after a dropped QoS 0 frame.
3. **Ephemeral Delivery (`{topic_prefix}/downloads/<subFolder>`)**:
   * Upon observing `phase == "fetch"`, the cloud publishes chunks `event_no = 1 .. N` followed by
     `event_no = -(N + 1)` with **`QoS = 0` and `retain = false`**.
   * The device **MUST** subscribe to `{topic_prefix}/downloads/#` with **`QoS = 0`**.
4. **Verification, Apply & Deterministic Failure Handling (`state.<subFolder>`)**:
   * **Unsolicited message guard**: The device **MUST** ignore any `downloads` message unless the
     corresponding `config` entry declares a matching `downloads://` reference and `generation`, and
     the device is currently in `phase: "fetch"` for that `generation`.
   * **Happy path**: Once chunks `1 .. N` and `event_no = -(N + 1)` with `sha256` arrive, the
     device verifies that the SHA-256 digest of the concatenated decoded bytes matches both the EOF
     `sha256` and the `config` `sha256`. It then transitions to `phase: "apply"` while loading the
     payload into its handler, and reports `phase: "final"` on completion.
   * **Terminal abort (deterministic)**: On receiving an abort marker (`event_no < 0` with
     `status`, `level >= 500`), the device **MUST** discard buffered chunks and transition
     **terminally** to `phase: "final"` with that `status` (it does not retry until
     `config` `generation` changes).
   * **Transient failure & retry (deterministic)**: On missing chunks at EOF, a `sha256` mismatch,
     sequence integrity error, or bounded receive timeout, the device **MUST** discard buffered
     chunks and actively republish `state` in `phase: "fetch"` with an error `status` so the cloud
     can redeliver. The device's retry timeout **MUST** exceed the cloud's delivery hold-off window
     (for example, at least 15 seconds vs. a 5–10 second hold-off) so retries are neither
     suppressed by the hold-off window nor stalled waiting for an unrelated `state` update. Once
     the device's bounded retry limit is exhausted, it transitions terminally to `phase: "final"`
     with an error `status`.

### `downloads/blobset` Profile

**Schema:** [`downloads_blobset.json`](../../schema/downloads_blobset.json)
([_🧬schema_](../../gencode/docs/downloads_blobset.html))

`downloads/blobset` delivers ephemeral opaque blobs as RFC 4648 Base64-encoded chunks using
`event_no` framing (`1..N`, `-(N+1)`), aligned with how [`blob_updates.md`](blob_updates.md) treats
blobs as opaque byte streams verified by `sha256`. A single-chunk blob uses two messages
(`event_no = 1` and `event_no = -2`); an empty blob (`N = 0`) uses a single message
(`event_no = -1` with the empty-byte `sha256`).

* **Scope & persistence model**: `downloads://blobset/<key>` is intended for **ephemeral, RAM-only
  blobs** (such as `tls_client_key` or short-lived API tokens) that are never written to durable
  storage and are re-fetched after a reboot or crash. Durable system blobs with persisted
  reconfiguration semantics—such as `_iot_endpoint_config` (see
  [Endpoint Reconfiguration](sequences/endpoint_reconfiguration.md))—use standard `https://` or
  `data:` URLs rather than `downloads://`.
* **Config framing**: The cloud sets `config.blobset.blobs.<key>` with `phase: "final"`,
  `generation`, `sha256`, and `url: "downloads://blobset/<key>"`.
* **Blob keys**: Custom ephemeral blobs use non-underscore snake-case keys matching
  `^[a-z][a-z0-9]*(_[a-z0-9]+)*$` (e.g. `tls_client_key`). Every `downloads/blobset` message
  **MUST** carry `blob: "<key>"` matching `config.blobset.blobs.<key>`.
* **Updates**: When rotating a blob, the cloud updates `config.blobset.blobs.<key>` with a new
  `generation` and `sha256` first, and waits for `state.blobset.blobs.<key>` with `phase: "fetch"`
  and the new `generation` before publishing the new `downloads/blobset` transfer.
* **Revocation**: When `config.blobset.blobs.<key>` is removed, the device **MUST** immediately
  purge any in-memory secret and buffered chunks and remove `<key>` from `state.blobset.blobs`.
* **Superseded `generation`**: If `config.blobset.blobs.<key>.generation` changes while a transfer
  is in progress, the device **MUST** discard partial chunks for the superseded `generation` and
  report `phase: "fetch"` for the new `generation`.

#### Config Notification (`config.blobset`)

<!--example:config_blobset/downloads_uri.json-->
```json
{
  "version": "1.5.7",
  "timestamp": "2026-09-22T08:00:00Z",
  "blobs": {
    "tls_client_key": {
      "phase": "final",
      "url": "downloads://blobset/tls_client_key",
      "sha256": "a20242e4638c4141b367c195a7aa09cb53d2a9e63a7c61a73d6ab371da302608",
      "generation": "2026-09-22T08:00:00Z"
    }
  }
}
```

#### Fetch Signal (`state.blobset`, `phase: "fetch"`)

<!--example:state_blobset/downloads_fetch.json-->
```json
{
  "version": "1.5.7",
  "timestamp": "2026-09-22T08:00:01Z",
  "blobs": {
    "tls_client_key": {
      "phase": "fetch",
      "generation": "2026-09-22T08:00:00Z"
    }
  }
}
```

#### Data Chunk (`event_no = 1`, `tls_client_key`)

<!--example:downloads_blobset/chunk.json-->
```json
{
  "timestamp": "2026-09-22T08:00:01Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
  "blob": "tls_client_key",
  "event_no": 1,
  "data": "eyJrZXlfdHlwZSI6ImVjLXAyNTYiLCJ1c2FnZSI6Im10bHNfY2xpZW50In0="
}
```

#### Termination Marker (`event_no = -2`, 1-chunk blob EOF)

<!--example:downloads_blobset/eof.json-->
```json
{
  "timestamp": "2026-09-22T08:00:02Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
  "blob": "tls_client_key",
  "event_no": -2,
  "sha256": "a20242e4638c4141b367c195a7aa09cb53d2a9e63a7c61a73d6ab371da302608"
}
```

#### Abort Marker (`event_no = -1` with `status`)

<!--example:downloads_blobset/abort.json-->
```json
{
  "timestamp": "2026-09-22T08:00:02Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
  "blob": "discovery_auth",
  "event_no": -1,
  "status": {
    "message": "Blob source unavailable",
    "category": "blobset.blob.fetch",
    "timestamp": "2026-09-22T08:00:02Z",
    "level": 500
  }
}
```

---

## Gateway & Proxy Semantics

* **Secret-bearing `downloads`**: `downloads/blobset` is scoped to direct MQTT devices. Secret
  payloads are not proxied through gateways unless explicitly authorized by deployment security
  policy under the [Gateway](gateway.md) trust model.
* **Proxied `uploads`**: Gateways performing non-secret `uploads` on behalf of bound proxy devices
  follow standard gateway attach and `{topic_prefix}` routing rules in [Gateway](gateway.md).
