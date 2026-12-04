[**UDMI**](../../) / [**Docs**](../) / [**Specs**](./) / [Upload/Download](#)

# Upload and Download Channels

As UDMI expands into active edge operations—such as remote packet capture (PCAP) streaming,
authenticated vendor discovery, and automated credential rotation—the protocol defines two
dedicated out-of-band data-plane channels alongside `config`, `state`, `events`, and `commands`:

1. **`upload` (Device → Cloud)**: Outbound bulk, chunked binary or file transfers routed directly
   to cloud object storage (e.g. GCS). Bypasses `udmi_target` and operational time-series/state
   databases to avoid message bus fan-out amplification.
2. **`download` (Cloud → Device)**: Inbound ephemeral delivery of whole or chunked opaque blobs
   (e.g. mTLS private keys, BACnet/SC certificates, short-lived discovery tokens, or binary files)
   delivered directly over MQTT (`QoS = 0`, `retain = false` for secrets) without persisting
   secret payloads in Git site models, operational databases, or Pub/Sub fan-out topics.

## Channel Matrix

Message `subType` values classify both directionality and the storage/routing plane:

| Plane | Device → Cloud (Uplink) | Cloud → Device (Downlink) | Storage & Lifecycle Plane |
| :--- | :--- | :--- | :--- |
| **Sticky (Declarative / Framing)** | `state` (reported reality) | `config` (desired state) | Operational state DB / Git site model; retained on MQTT broker |
| **Stream (Operational)** | `events` (telemetry) | `commands` (RPC verbs) | Time-series DB / Pub/Sub fan-out (`udmi_target`); fire-and-forget |
| **Transfer (Out-of-Band)** | `upload` (chunked file transfer) | `download` (whole or chunked blobs / secrets) | Object storage (`upload`, `QoS = 1`, `retain = false`) / direct ephemeral MQTT (`download`, `QoS = 0`, `retain = false`); no operational DB persistence |

## Control-Plane Framing (`config` & `state`)

Neither `upload` nor `download` operates as an unframed standalone stream. Every transfer on
`upload/<subFolder>` or `download/<subFolder>` is strictly framed by its corresponding
`config.<subFolder>` and `state.<subFolder>` subblocks:

* **`config.<subFolder>`** declares the desired operation, `generation` timestamp, target
  parameters, and (for downloads) the expected cryptographic hash (`sha256`).
* **`state.<subFolder>`** reports the device's execution phase (`pending` / `active` / `stopped`
  or `apply` / `final`), progress (`active_count`), and terminal `status`.
* **`upload/<subFolder>`** and **`download/<subFolder>`** carry only the raw data chunks or
  ephemeral payloads correlated with the active `generation`.

---

## The `upload` Channel (Device → Cloud)

**Schema:** [`upload_discovery.json`](../../schema/upload_discovery.json)
([_🧬schema_](../../gencode/docs/upload_discovery.html))

### Framing Flow (`upload/discovery`)

1. **Trigger & Target Framing (`config.discovery`)**:
   * The cloud configures a trace capture as a named scan under `config.discovery.scans.<scan>`
     (or, for legacy family-keyed configs, under `config.discovery.families.<family>`) with
     `depth: "trace"`, a `generation` timestamp, `scan_duration_sec`, and `trace` parameters
     (`interface`, `filter`, `max_bytes`).
   * The cloud control plane derives the target object storage path and MIME content type
     (e.g. `application/vnd.tcpdump.pcap`) from the framing configuration rather than repeating
     metadata in every chunk.
2. **Lifecycle Reporting (`state.discovery`)**:
   * When the device accepts the trace configuration, it updates the matching sub-entry
     `state.discovery.scans.<scan>` (or `state.discovery.families.<family>` for legacy family
     scans) with the matching `generation` and transitions `phase` from `pending` to `active`.
   * As data chunks are emitted, `active_count` tracks the number of data chunks published.
   * On completion (or abort), the device transitions `phase` to `stopped` (with `active_count`
     equal to total data chunks `N`, or an error `Entry` in `status` on failure).
3. **Chunk Transport (`/devices/{deviceId}/upload/discovery`)**:
   * Devices publish chunks with **`QoS = 1` and `retain = false`** so transient packet loss does
     not stall stream assembly (deterministic per-`event_no` staging makes duplicate delivery
     idempotent).
   * Following UDMI's canonical discovery sequence framing:
     * **Start marker**: `event_no = 0` (`data` and `sha256` omitted).
     * **Data chunks**: `event_no = 1 .. N` (1-based sequential chunk index matching
       `active_count`; Base64-encoded `data` required, `sha256` omitted).
     * **Mandatory termination (EOF) marker**: `event_no = -(N + 1)` (`data` omitted; `sha256`
       set to the lowercase SHA-256 hex digest of the complete unencoded payload, or `status` set
       to an error `Entry` if aborted).

### Stateless Multi-Pod Reassembly

Because cloud ingestion services may run multiple horizontally scaled instances consuming from a
shared `upload` subscription, chunks from a single stream can arrive out of order across different
workers:

1. **Per-Chunk Staging**: Each worker receiving a data chunk (`event_no > 0`) decodes `data` and
   writes it to a deterministic staging object keyed by registry, device, subfolder, family/scan,
   generation, and zero-padded `event_no`.
2. **Shared Session Coordination**: Each worker records receipt of `event_no` in the shared
   session store; the worker receiving `event_no = -(N + 1)` with `sha256` records
   `expected_chunks = N` and `expected_sha256 = sha256`.
3. **Atomic Assembly**: Once chunks `1 .. N` and the terminal marker are all recorded, a single
   worker claims assembly via compare-and-swap, invokes server-side object composition to produce
   the final artifact, verifies its SHA-256 digest against `expected_sha256`, and cleans up staged
   chunks.
4. **Abort Handling**: If a terminal marker (`event_no < 0`) carries an error `status` without
   `sha256`, the receiving worker marks the session aborted in the shared store and deletes any
   already-staged chunks rather than waiting for `1 .. N` or verifying a digest.
5. **Incomplete-Session Cleanup**: Staged chunks and session records must be subject to an
   object-storage lifecycle TTL (or periodic GC sweep) so orphaned sessions are reclaimed if a
   device disconnects permanently before emitting its terminal marker.

### `upload/discovery` Examples

#### Data Chunk (`event_no > 0`)

<!--example:upload_discovery/chunk.json-->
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

<!--example:upload_discovery/eof.json-->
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

---

## The `download` Channel (Cloud → Device)

**Schema:** [`download_blobset.json`](../../schema/download_blobset.json)
([_🧬schema_](../../gencode/docs/download_blobset.html))

`download/blobset` delivers arbitrary opaque blobs—endpoint configurations, certificates, bearer
tokens, or binary files—as Base64-encoded bytes (either in a single whole-blob message or chunked
using `event_no`), matching how [`config.blobset`](blob_updates.md) treats all blobs as opaque
byte streams verified by `sha256`.

### Framing, Chunking & Crash Recovery Flow (`download/blobset`)

To keep secret material out of retained `config` messages and operational databases while still
supporting reliable delivery and crash recovery over non-retained QoS 0 MQTT, `download/blobset`
is framed by `config.blobset` and `state.blobset`:

1. **Config Notification (`config.blobset`)**:
   * The cloud publishes `config.blobset.blobs.<key>` containing only non-secret metadata:
     * `phase`: `"final"`
     * `generation`: RFC 3339 UTC timestamp uniquely identifying this blob version
     * `sha256`: 64-character lowercase hex SHA-256 digest of the complete decoded blob bytes
       (identical to `https://` and `data:` blob updates)
     * `url`: `"download://blobset/<key>"`
2. **Device Request & Crash Recovery (`state.blobset`)**:
   * When the device sees a `download://` URL whose `generation` is not yet applied (or needs to be
     re-acquired in memory after a reboot/crash or credential `expiry`), it publishes
     `state.blobset.blobs.<key> = { "phase": "apply", "generation": "<T>" }`.
3. **Direct Ephemeral Delivery (`/devices/{deviceId}/download/blobset`)**:
   * Upon observing `state.blobset.blobs.<key>.phase == "apply"`, the cloud service fetches the
     blob bytes from its vault, PKI, or object store and publishes directly to
     `/devices/{deviceId}/download/blobset` with `blob: "<key>"` and `generation: "<T>"`.
   * **Whole (single-message) blobs** (tokens, small credentials, `_iot_endpoint_config`): omit
     `event_no` and include both Base64-encoded `data` and full-payload `sha256` (`status`
     omitted).
   * **Chunked blobs** (files or certificate bundles exceeding MQTT message size limits): use the
     same `event_no` framing as `upload/discovery`:
     * **Start marker**: `event_no = 0` (`data`, `sha256`, and `status` omitted).
     * **Data chunks**: `event_no = 1 .. N` (Base64-encoded `data` required; `sha256` and `status`
       omitted).
     * **Mandatory termination (EOF) marker**: `event_no = -(N + 1)` (`data` omitted; `sha256` set
       to the lowercase SHA-256 hex digest of the complete concatenated decoded bytes, or `status`
       set to an error `Entry` if aborted).
   * For secret-bearing payloads, delivery **MUST** use **`QoS = 0` and `retain = false`**. If a
     QoS 0 message is dropped in flight or the device restarts, the device's `phase: "apply"`
     state report triggers redelivery.
4. **Verification & Completion (`state.blobset`)**:
   * The device verifies that `generation` matches `config.blobset.blobs.<key>.generation` and
     that the SHA-256 digest of the decoded bytes (from `data` for whole blobs, or concatenated
     chunks `1 .. N` for chunked blobs) matches both the download payload's `sha256` and
     `config.blobset.blobs.<key>.sha256`, applies the blob to the handler for `<key>`, and reports
     `state.blobset.blobs.<key> = { "phase": "final", "generation": "<T>" }`.

### Transport Security Guarantees

* **No Site Model or Database Persistence**: Secret material never appears in `config` (which
  holds only the `download://blobset/<key>` reference) and is never written to Git, Postgres, Etcd,
  or InfluxDB.
* **No MQTT Broker Disk Persistence (`QoS = 0`, `retain = false`)**: Both the cloud publisher and
  the device subscriber **MUST** use **MQTT QoS 0** and **`retain = false`** on
  `/devices/{deviceId}/download/#` for secret-bearing payloads so the broker never persists
  unacknowledged secrets to durable session storage.
* **No Pub/Sub Fan-Out**: Cloud services publish `download/blobset` directly to the MQTT broker
  rather than routing secrets through durable fan-out topics.

### Blob Keys, Expiry & `EndpointConfiguration`

* Universal system-level targets use UDMI's leading-underscore convention in
  `schema/common.json#/definitions/blobsets` (such as `_iot_endpoint_config`).
* Device- or workflow-specific targets (such as `discovery_auth`, `bacnet_sc_config`, or
  `firmware_patch`) use non-underscore snake-case blob keys matching
  `^[a-z][a-z0-9]*(_[a-z0-9]+)*$`.
* **Ephemeral `expiry`**: Optional RFC 3339 UTC timestamp on `download/blobset` (or inside an
  `EndpointConfiguration` payload) after which the device must purge the credential from memory
  and, if still required by `config.blobset`, transition `state.blobset.blobs.<key>.phase` back
  to `"apply"`. When refreshing an expired credential (either proactively before `expiry` or in
  response to `phase: "apply"`), the cloud **MUST** update `config.blobset.blobs.<key>` with a
  new `generation` and `sha256` before or alongside publishing the refreshed `download/blobset`
  payload so step 4 hash verification succeeds.
* **Endpoint payloads (`_iot_endpoint_config`)**: When `blob` is `_iot_endpoint_config`, the
  decoded bytes are a UTF-8 JSON document conforming to
  [`configuration_endpoint.json`](../../schema/configuration_endpoint.json)
  (`EndpointConfiguration`), which includes optional `expiry`, `auth_provider.jwt.token`, and
  `auth_provider.mtls` (`private_key`, `certificate`, `ca_certificate`).

### Backward Compatibility (`data:` vs. `download://`)

* **Inline `data:` URLs**: Non-secret endpoint redirections (such as changing `hostname`, `port`,
  or `client_id` while retaining the existing on-device key) continue to work unchanged using
  `data:application/json;base64,...` in `config.blobset.blobs.<key>.url`.
* **Ephemeral `download://` URLs**: Secret-bearing deliveries use `download://blobset/<key>` so
  secrets are never stored in `config`. All new fields on `EndpointConfiguration` are strictly
  optional.

### `download/blobset` Examples

#### Whole Blob (`_iot_endpoint_config` JSON bytes)

<!--example:download_blobset/whole_endpoint.json-->
```json
{
  "timestamp": "2026-09-22T08:00:00Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
  "blob": "_iot_endpoint_config",
  "data": "eyJwcm90b2NvbCI6Im1xdHQiLCJob3N0bmFtZSI6Im1xdHQuZXhhbXBsZS5jb20iLCJjbGllbnRfaWQiOiIvci9aWi1UUkktRkVDVEEvZC9BSFUtMSJ9",
  "sha256": "87a5305bf7beabbd5bfc6abed9d8eb4edecde24666828594a1cafafdf8e5f0ed"
}
```

#### Ephemeral Token Blob (`discovery_auth` with `expiry`)

<!--example:download_blobset/whole_token.json-->
```json
{
  "timestamp": "2026-09-22T08:00:00Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
  "blob": "discovery_auth",
  "data": "ZXlKaGJHY2lPaUpGVXpJMU5pSXNJblI1Y0NJNklrcFhWQ0o5LmV5SmhkV1FpT2lKbGVHRnRjR3hsSW4wLnNpZw==",
  "sha256": "548e82aa699d37205f16c57a867eb1d2d5010a781bf21a54d7c2e62f8a271478",
  "expiry": "2026-09-22T08:10:00Z"
}
```

#### Chunked File Blob (`firmware_patch`, Chunk `event_no = 1` & EOF `event_no = -2`)

<!--example:download_blobset/chunk.json-->
```json
{
  "timestamp": "2026-09-22T08:00:01Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
  "blob": "firmware_patch",
  "event_no": 1,
  "data": "H4sIAAAAAAAA/wMAAAAAAAAAAAA="
}
```

<!--example:download_blobset/eof.json-->
```json
{
  "timestamp": "2026-09-22T08:00:02Z",
  "version": "1.5.7",
  "generation": "2026-09-22T08:00:00Z",
  "blob": "firmware_patch",
  "event_no": -2,
  "sha256": "ac73670af3abed54ac6fb4695131f4099be9fbe39d6076c5d0264a6bbdae9d83"
}
```
