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

### Effective Impact of QoS 1 vs. QoS 0

| Setting | Delivery Guarantee | Broker Persistence & Wire Impact |
| :--- | :--- | :--- |
| **`QoS = 1`, `retain = false`** (`uploads`) | **At-least-once**: sender buffers each chunk until `PUBACK` and retries on drop. | Last chunk is never retained; in-flight chunks are buffered until acknowledged, preventing silent loss on large binaries while requiring receivers to treat identical duplicate chunks as idempotent. |
| **`QoS = 0`, `retain = false`** (`downloads`, pub & sub) | **At-most-once**: no `PUBACK`, no sender retry, and no broker retry. | Broker never queues or persists secret bytes across disconnects; delivery detection, timeouts, and retries are handled at the application layer via `state` readiness signaling and `sha256` verification. |

### Why Separate Top-Level `subType`s

`uploads` and `downloads` are distinct top-level `subType`s rather than subfolders under `events`
or `commands` for three wire-contract reasons:

* **Cloud-initiated, `state`-gated delivery (`downloads`)**: Both `uploads` and `downloads` are
  cloud-initiated via `config` (`config.<subFolder>`). On `downloads`, `state.<subFolder>`
  provides a readiness, retry, and post-reboot re-fetch handshake for an existing `config` entry
  (unconfigured, fire-and-forget cloud pushes belong on `commands`).
* **Strict QoS and non-retention isolation**: `downloads` enforces `QoS = 0` and `retain = false`
  on both publisher and subscriber so secret payloads are never persisted in broker queues, while
  `uploads` requires `QoS = 1` and `retain = false` for reliable bulk delivery.
* **Broker ACL and routing isolation**: Dedicated topic roots allow brokers and clients to apply
  distinct ACLs, packet-size policies, and routing rules separating bulk binary transfers and
  ephemeral secrets from operational telemetry (`events`) and imperative RPCs (`commands`).

### MQTT Topic Contract

All topic paths use UDMI's configurable `{topic_prefix}` (see [Tech Stack](tech_stack.md); commonly
`/devices/{device_id}` or `/r/{registry}/d/{device}`), with a third segment carrying the stream
discriminator mapped to `Envelope.subSetKey` (matching `^[a-z][a-z0-9]*(_[a-z0-9]+)*$`):

* Uplink transfer topic: `{topic_prefix}/uploads/<subFolder>/<subSetKey>`
* Downlink transfer topic: `{topic_prefix}/downloads/<subFolder>/<subSetKey>`
* Device downlink subscription: Devices supporting `downloads` **MUST** subscribe to
  `{topic_prefix}/downloads/#` with `QoS = 0`.
  * If a device is not subscribed, the broker silently drops QoS 0 `downloads` frames and the
    device eventually exhausts its receive timeout retries and reports terminal failure in `state`.
  * Subscribing at `QoS = 1` does not add reliability for QoS 0 publishes (`min(pub, sub) = 0`) and
    weakens defense-in-depth if an incorrectly configured publisher sends QoS 1.
  * Devices that do not implement `downloads` **MUST** fail fast in `state` with an unsupported URL
    scheme error rather than stalling.

Standard MQTT brokers support arbitrary `{topic_prefix}/uploads/<subFolder>/<subSetKey>` and
`{topic_prefix}/downloads/<subFolder>/<subSetKey>` topics. Managed IoT bridges restricted to the
four base topics (`config`, `state`, `events`, `commands`) do not support these transfer
`subType`s.

## Control-Plane Framing, Stream Management & `event_no` Sequence Numbering

Every transfer on `{topic_prefix}/uploads/<subFolder>/<subSetKey>` or
`{topic_prefix}/downloads/<subFolder>/<subSetKey>` is cloud-initiated and framed by its
corresponding `config.<subFolder>` and `state.<subFolder>` subblocks:

* **`config.<subFolder>`** declares the desired transfer keyed by `<subSetKey>`, its `generation`
  timestamp, target parameters, and (for `downloads`) the expected cryptographic hash (`sha256`).
* **`state.<subFolder>`** reports per-`<subSetKey>` execution lifecycle phase, progress, readiness
  (for `downloads`), and terminal `status`.
* **`uploads/<subFolder>/<subSetKey>`** and **`downloads/<subFolder>/<subSetKey>`** carry
  Base64-encoded data chunks and a mandatory terminal marker correlated with the active
  `generation`.

### Per-Stream Contract & Concurrency

Every `uploads` or `downloads` `<subFolder>` profile **MUST** manage four per-stream elements:

1. **Stream discriminator (`<subSetKey>`)**: Carried in the third MQTT topic segment and mapped to
   `Envelope.subSetKey` so routing metadata is not duplicated inside chunk payloads.
2. **Transfer `generation`**: RFC 3339 UTC timestamp distinguishing successive runs or rotations of
   the same `<subSetKey>`, used to discard stale chunks from superseded transfers.
3. **Chunk sequence (`event_no`)**: Top-level required non-zero integer directly inside each
   transfer payload schema (not in `envelope.json`).
4. **Lifecycle & integrity anchor**: Per-`<subSetKey>` lifecycle phase and terminal `status` in
   `state.<subFolder>`, plus full-payload `sha256` verification.

Multiple parallel in-flight transfers within a single `<subFolder>` are permitted across distinct
`<subSetKey>` values. Receivers **MUST** enforce their bounded in-memory assembly cap across all
concurrent active streams for a device.

### Non-Zero `event_no` Sequence Numbering

Binary transfers use non-zero `event_no` sequence numbering (`event_no = 0` is invalid):

* **Data chunks**: `event_no = 1 .. N` (1-based sequential chunk index; `data` required; `sha256`
  and `status` omitted). All `data` fields **MUST** use standard RFC 4648 Base64 encoding without
  line breaks or spaces.
* **Normal EOF marker**: `event_no = -(N + 1)` (`data` and `status` omitted; `sha256` required—the
  64-character lowercase SHA-256 hex digest of the complete unencoded payload).
* **Terminal abort marker**: Any `event_no < 0` with `status` (`data` and `sha256` omitted;
  `status` required with `level >= 500`). Receivers **MUST** treat any `event_no < 0` carrying
  `status` as an unconditional terminal abort regardless of how many data chunks arrived.
* **Zero-chunk transfer (`N = 0`)**: A valid empty transfer consists of a single terminal message
  with `event_no = -1` and `sha256` equal to the empty-byte SHA-256 digest
  (`e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`).

### Wire Bounds & Sequence Integrity

* **Chunk size and buffer limits**: Senders **MUST** size chunks so each serialized MQTT message
  fits within the broker's maximum packet size (keeping decoded chunk payloads well under 64 KiB,
  typically 16–32 KiB). Receivers **MUST** enforce a bounded in-memory assembly limit across active
  streams: on `downloads`, the device discards buffered chunks and reports an error `status` in
  `state`; on `uploads`, the cloud receiver discards the transfer and records the rejection (there
  is no cloud-to-device error status return path on `uploads`).
* **Idempotent duplicates & post-termination drops**: Identical duplicate data chunks
  (`event_no > 0` with the same `data`) and identical duplicate terminal markers (`event_no < 0`)
  for the active `(subSetKey, generation)` are idempotent. Late or stray chunks arriving after
  EOF or abort for the same `(subSetKey, generation)` **MUST** be dropped rather than starting a
  new buffer.
* **Corrupt or conflicting frames**: Conflicting duplicate chunks (differing `data` for the same
  `event_no`), out-of-range chunks (`event_no > N` relative to EOF), or conflicting terminal
  markers for the same `(subSetKey, generation)` invalidate the transfer; the receiver **MUST**
  discard buffered chunks and fail the transfer.

---

## `uploads` (Device → Cloud)

`uploads` carries chunked device-to-cloud transfers on
`{topic_prefix}/uploads/<subFolder>/<subSetKey>`, framed by `config.<subFolder>` and
`state.<subFolder>`.

### Framing Flow

1. **Transfer Setup (`config.<subFolder>`)**: The cloud establishes a named `uploads` transfer
   keyed by `<subSetKey>`, its target parameters, and a `generation` timestamp.
2. **Lifecycle Reporting (`state.<subFolder>`)**: When the device accepts the `uploads` framing, it
   reports the active `generation` and transitions its lifecycle phase to active, tracking progress
   as chunks are published, and transitions to its stopped/terminal phase on completion or failure.
3. **Chunk Transport (`{topic_prefix}/uploads/<subFolder>/<subSetKey>`)**:
   * Devices publish chunks and the terminal marker with **`QoS = 1` and `retain = false`**.
   * Chunks are emitted as `event_no = 1 .. N`, followed by `event_no = -(N + 1)` with either
     `sha256` (normal EOF) or `status` (`level >= 500`, abort).
   * Receivers assemble chunks `1 .. N` by `event_no` (allowing brief out-of-order assembly across
     parallel workers before failing on missing chunks), verify the reassembled payload digest
     against the EOF `sha256`, and discard the transfer on SHA-256 mismatch or receipt of an abort
     marker.

### `uploads/discovery` Profile

**Schema:** [`uploads_discovery.json`](../../schema/uploads_discovery.json)
([_🧬schema_](../../gencode/docs/uploads_discovery.html))

For discovery trace captures, the [discovery](discovery.md) setup flow establishes a named scan
under `config.discovery.scans.<subSetKey>` and reports lifecycle state under
`state.discovery.scans.<subSetKey>`:

* The topic **MUST** be `{topic_prefix}/uploads/discovery/<subSetKey>`, where `<subSetKey>` matches
  the named scan key in `config.discovery.scans.<subSetKey>`.
* Every `uploads/discovery` message **MUST** set `family` matching the scan's protocol family
  (carried per chunk so stateless receivers can route or tag traces without looking up
  `config.discovery`).
* `generation` **MUST** match `state.discovery.scans.<subSetKey>.generation` for the active capture
  run (equal to `config.discovery.scans.<subSetKey>.generation` for one-shot scans, or
  `>= config.generation` for periodic scans per [Discovery Generation](discovery/generation.md)).
* `state.discovery.scans.<subSetKey>.active_count` tracks the number of data chunks (`1 .. N`)
  emitted.

#### Data Chunk (`{topic_prefix}/uploads/discovery/bacnet_trace`, `event_no > 0`)

<!--example:uploads_discovery/chunk.json-->
```json
{
  "timestamp": "2026-09-22T08:00:02Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
  "family": "bacnet",
  "event_no": 1,
  "data": "1MOyoQIABAAAAAAAAAAAAP//AAABAAAA"
}
```

#### Termination Marker (`{topic_prefix}/uploads/discovery/bacnet_trace`, `event_no = -(N + 1)`)

<!--example:uploads_discovery/eof.json-->
```json
{
  "timestamp": "2026-09-22T08:00:30Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
  "family": "bacnet",
  "event_no": -17,
  "sha256": "4b227777d4dd1fc61c6f884f48641d02b4d121d3fd328cb08b5531fcacdabf8a"
}
```

#### Abort Marker (`{topic_prefix}/uploads/discovery/bacnet_trace`, `event_no < 0` with `status`)

<!--example:uploads_discovery/abort.json-->
```json
{
  "timestamp": "2026-09-22T08:00:12Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
  "family": "bacnet",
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

`downloads` carries ephemeral cloud-to-device transfers on
`{topic_prefix}/downloads/<subFolder>/<subSetKey>`, framed by `config.<subFolder>` and
`state.<subFolder>`.

### Framing Flow

1. **Config Notification (`config.<subFolder>`)**: The cloud declares the desired transfer keyed by
   `<subSetKey>` with non-secret metadata, a `generation` timestamp, a `downloads://` reference,
   and the expected `sha256` digest of the complete decoded payload.
2. **Device Readiness Signal (`state.<subFolder>`)**:
   * When the device observes a `downloads` reference whose `generation` is not yet loaded in memory
     (including after a reboot or crash), it publishes its profile-defined readiness state for
     `<subSetKey>` and `generation`.
   * Because `state` is sticky and shared across subblocks, unrelated `state` updates will
     republish the readiness state while a transfer is active. Cloud publishers **SHOULD** apply a
     per-`(device, subSetKey, generation)` delivery hold-off window (for example, 5–10 seconds) to
     suppress duplicate sends from unrelated `state` publishes, while redelivering when the
     readiness state persists past that window after a dropped QoS 0 frame.
3. **Ephemeral Delivery (`{topic_prefix}/downloads/<subFolder>/<subSetKey>`)**:
   * Upon observing the device's readiness state, the cloud publishes chunks `event_no = 1 .. N`
     followed by `event_no = -(N + 1)` with **`QoS = 0` and `retain = false`**.
   * Retries for the same `(subSetKey, generation)` **MUST** use deterministic chunk boundaries
     (identical `event_no` → identical `data`) so delayed chunks from an earlier attempt remain
     idempotent and do not trigger conflicting-duplicate failures.
   * The device **MUST** subscribe to `{topic_prefix}/downloads/#` with **`QoS = 0`**.
4. **Verification, Apply & Deterministic Failure Handling (`state.<subFolder>`)**:
   * **Unsolicited message guard**: The device **MUST** ignore any `downloads` message unless the
     corresponding `config` entry for `<subSetKey>` declares a matching `downloads://` reference
     and `generation`, and the device is currently in its readiness state for that
     `(subSetKey, generation)`.
   * **Happy path**: Once chunks `1 .. N` and `event_no = -(N + 1)` with `sha256` arrive, the
     device verifies that the SHA-256 digest of the concatenated decoded bytes matches both the EOF
     `sha256` and the `config` `sha256`. It then loads the payload into its handler and reports
     completion in `state.<subFolder>`.
   * **Terminal abort (deterministic)**: On receiving any abort marker (`event_no < 0` with
     `status`, `level >= 500`), the device **MUST** discard buffered chunks and transition
     **terminally** with that `status` (it does not retry until `config` `generation` changes, or
     until a reboot clears RAM-only state).
   * **Transient failure & retry (deterministic)**: On missing chunks at EOF, a `sha256` mismatch,
     sequence integrity error, or bounded receive timeout, the device **MUST** discard buffered
     chunks and actively republish its readiness state with an error `status` so the cloud can
     redeliver. The device's retry timeout **MUST** exceed the cloud's delivery hold-off window
     (for example, at least 15 seconds vs. a 5–10 second hold-off) so retries are neither
     suppressed by the hold-off window nor stalled waiting for an unrelated `state` update. Once
     the device's bounded retry limit is exhausted, it transitions terminally with an error
     `status`.

### `downloads/blobset` Profile

**Schema:** [`downloads_blobset.json`](../../schema/downloads_blobset.json)
([_🧬schema_](../../gencode/docs/downloads_blobset.html))

`downloads/blobset` delivers ephemeral opaque blobs as RFC 4648 Base64-encoded chunks using
uniform `event_no` framing (`1..N`, `-(N+1)`), aligned with how [`blob_updates.md`](blob_updates.md)
treats blobs as opaque byte streams verified by `sha256`. A single-chunk blob uses two messages
(`event_no = 1` and `event_no = -2`); an empty blob (`N = 0`) uses a single message
(`event_no = -1` with the empty-byte `sha256`).

* **Scope & persistence model**: `downloads://blobset/<subSetKey>` is intended for **ephemeral,
  RAM-only blobs** (such as `tls_client_key` or short-lived API tokens) that are never written to
  durable storage and are re-fetched after any reboot or crash (including after a prior terminal
  failure, providing self-healing on restart). Durable system blobs with persisted reconfiguration
  semantics—such as `_iot_endpoint_config` (see
  [Endpoint Reconfiguration](sequences/endpoint_reconfiguration.md))—use standard `https://` or
  `data:` URLs rather than `downloads://`.
* **Config framing & key matching**: The cloud sets `config.blobset.blobs.<subSetKey>` with
  `phase: "final"`, `generation`, `sha256`, and `url: "downloads://blobset/<subSetKey>"`. Custom
  ephemeral blobs use non-underscore snake-case keys matching `^[a-z][a-z0-9]*(_[a-z0-9]+)*$`
  (matching `Envelope.subSetKey`). If the map key in `config.blobset.blobs` differs from the key in
  `downloads://blobset/<key>`, the device **MUST** reject the entry terminally in `phase: "final"`
  with a `blobset.blob.fetch` error (`level >= 500`).
* **State lifecycle (`BlobPhase`)**: `downloads/blobset` uses `state.blobset.blobs.<subSetKey>`
  with `phase: "fetch"` as its readiness signal, transitions to `phase: "apply"` after SHA-256
  verification while loading the blob into memory, and reports `phase: "final"` on completion or
  terminal failure.
* **Updates**: When rotating a blob, the cloud updates `config.blobset.blobs.<subSetKey>` with a
  new `generation` and `sha256` first, and waits for `state.blobset.blobs.<subSetKey>` with
  `phase: "fetch"` and the new `generation` before publishing the new `downloads/blobset` transfer.
* **Revocation**: When `config.blobset.blobs.<subSetKey>` is removed, the device **MUST**
  immediately purge any in-memory secret and buffered chunks and remove `<subSetKey>` from
  `state.blobset.blobs`.
* **Superseded `generation`**: If `config.blobset.blobs.<subSetKey>.generation` changes while a
  transfer is in progress, the device **MUST** discard partial chunks for the superseded
  `generation` and report `phase: "fetch"` for the new `generation`.

#### Config Notification (`{topic_prefix}/config`)

<!--example:config/blobset_downloads.json-->
```json
{
  "version": "1.5.7",
  "timestamp": "2026-09-22T08:00:00Z",
  "blobset": {
    "blobs": {
      "tls_client_key": {
        "phase": "final",
        "url": "downloads://blobset/tls_client_key",
        "sha256": "a20242e4638c4141b367c195a7aa09cb53d2a9e63a7c61a73d6ab371da302608",
        "generation": "2026-09-22T08:00:00Z"
      }
    }
  }
}
```

#### Fetch Signal (`{topic_prefix}/state`, `phase: "fetch"`)

<!--example:state/blobset_fetch.json-->
```json
{
  "version": "1.5.7",
  "timestamp": "2026-09-22T08:00:01Z",
  "system": {
    "hardware": {
      "make": "ACME",
      "model": "Bird Trap"
    },
    "software": {
      "firmware": "1.2"
    },
    "serial_no": "000000",
    "last_config": "2026-09-22T08:00:00Z",
    "operation": {
      "operational": true
    }
  },
  "blobset": {
    "blobs": {
      "tls_client_key": {
        "phase": "fetch",
        "generation": "2026-09-22T08:00:00Z"
      }
    }
  }
}
```

#### Data Chunk (`{topic_prefix}/downloads/blobset/tls_client_key`, `event_no = 1`)

<!--example:downloads_blobset/chunk.json-->
```json
{
  "timestamp": "2026-09-22T08:00:01Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
  "event_no": 1,
  "data": "eyJrZXlfdHlwZSI6ImVjLXAyNTYiLCJ1c2FnZSI6Im10bHNfY2xpZW50In0="
}
```

#### Termination Marker (`{topic_prefix}/downloads/blobset/tls_client_key`, `event_no = -2`)

<!--example:downloads_blobset/eof.json-->
```json
{
  "timestamp": "2026-09-22T08:00:02Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
  "event_no": -2,
  "sha256": "a20242e4638c4141b367c195a7aa09cb53d2a9e63a7c61a73d6ab371da302608"
}
```

#### Abort Marker (`{topic_prefix}/downloads/blobset/tls_client_key`, `event_no = -1` with `status`)

<!--example:downloads_blobset/abort.json-->
```json
{
  "timestamp": "2026-09-22T08:00:02Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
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

In UDMI's communication model (see [Gateway](gateway.md)), MQTT connections exist only between the
cloud and `{ direct, gateway }` devices; `{ proxy }` devices never speak MQTT or receive UDMI
messages directly.

* **Endpoint scope**: `uploads` and `downloads` always flow directly between the cloud and an
  MQTT-connected `{ direct, gateway }` device.
* **Proxy device IDs**: `{ proxy }` device IDs are not valid targets for `downloads/blobset`. A
  gateway performing network trace captures publishes `uploads/discovery/<subSetKey>` under the
  gateway's own device ID.
