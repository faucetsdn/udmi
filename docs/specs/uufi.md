[**UDMI**](../../) / [**Docs**](../) / [**Specs**](./) / [UUFI](#)

# Unified UDMI Functional Interface (UUFI)

The **Unified UDMI Functional Interface (UUFI)** defines a standardized messaging contract for external applications (the **Client**) to integrate with a UDMI-managed system (the **System**). UUFI serves exclusively as an **external-facing, application-side interface** to UDMI for querying system state and models, receiving live broadcasts, and updating device configurations.

As an external interface specification, this document covers only the public-facing contract: message schemas, envelope framing, transport mappings, and test-environment setup utilities. Underlying system internals (such as process IDs, databases, or broker internals) are private implementation details.

## System Interfaces

UUFI is one of three interfaces into the UDMIS ecosystem:
*   **[Devices (UDMI proper)](compliance.md):** Edge-side device-to-system interface used by physical or simulated hardware to report telemetry (`events`) and `state`, and to receive operational `config`.
*   **[Internal Tools (Reflector)](tech_stack.md):** Administrative interface used by registration and synchronization tooling (such as `registrar`) to manage site models, provision cryptographic keys, and reconcile device records.
*   **[Applications (UUFI)](uufi.md):** Application-to-system messaging interface used by external applications, dashboards, and operators to query models, state, and configuration, receive broadcasts, and apply scoped configuration updates.

## 1. Architecture

Clients and the System exchange JSON object frames over dedicated UUFI topics and subscriptions. Every UUFI frame carries an explicit `plane` envelope field (`"data"` or `"control"`).

### 1.1. Message-Role Truth Table

Every UUFI body is a **JSON object**, and the tuple `{ source, principal, plane, control }` deterministically classifies every frame:

| Direction | `principal` | `plane` | `control` | Body Schema | Role & Receiver Behavior |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Client → System** (`source != "udmis"`) | absent or invalid | *any* | *any* | *N/A* | **Invalid (Missing/Invalid Principal):** Dropped and logged without reply. |
| **Client → System** (`source != "udmis"`) | valid | `"data"` | *forbidden* | `<subType>_<subFolder>.json` *(or entry schema)* | **Scoped Write:** Authorize, strictly validate, apply scoped full replacement, and reply on the **exact same channel**. |
| **Client → System** (`source != "udmis"`) | valid | `"control"` | `action` | `control_uufi.json` | **Control Action:** Authorize and execute `"query"` or `"delete"`, replying on the **exact same channel**. |
| **Client → System** (`source != "udmis"`) | valid | `"control"` | `result` / `status` *(no `action`)* | *N/A* | **Invalid (Client Control Reply):** Dropped and logged **without reply** (prevents control loops). |
| **System → Client** (`source == "udmis"`) | absent | `"data"` | *N/A* | `<subType>_<subFolder>.json` | **Stream (Broadcast):** Unsolicited `events/*`, split `state/*` (excluding `error`), or split `model/system` update. |
| **System → Client** (`source == "udmis"`) | absent | `"control"` | `status` / `result` | `control_uufi.json` | **Control Stream (Broadcast):** Unsolicited broadcast control notice. |
| **System → Client** (`source == "udmis"`) | matches caller | `"data"` | *N/A* | `<subType>_<subFolder>.json` *(or entry schema)* | **Success Ack / Query Hit:** Applied or queried domain object; closes pending `transactionId`. |
| **System → Client** (`source == "udmis"`) | matches caller | `"control"` | `status` *(no `result`, `level <= 499`)* | `control_uufi.json` | **Control Progress:** Non-terminal advisory update; **keeps `transactionId` open**. |
| **System → Client** (`source == "udmis"`) | matches caller | `"control"` | `result` *(optional `status`)* | `control_uufi.json` | **Terminal Control Ack:** Closes pending `transactionId` with `"deleted"`, `"missing"`, `"conflict"`, or `"error"`. |

### 1.2. Control Plane & Error Channel Exclusion

- **Uniform JSON Object Framing:** Every UUFI body on both MQTT and PubSub MUST be a strict JSON object (no `null`, bare strings, numbers, arrays, `NaN`/`Infinity`, or trailing tokens). Non-object bodies fail fast with `plane: "control"` and `control.result: "error"` when a valid `principal` and channel coordinates are present, or are dropped otherwise.
- **Explicit Plane Separation:** Domain payloads MUST set `plane: "data"` and MUST NOT carry a top-level `"control"` field. Control directives and control replies MUST set `plane: "control"` and conform strictly to `schema/control_uufi.json`. All control requests and replies travel on the **exact same resource channel** (`subType`, `subFolder`, `deviceRegistryId`, `deviceId`, and optional `subSetKey`) echoing the caller's `principal` and `transactionId`:
  - **`control.action` *(Client → System)*:** Must not be combined with `control.result` or `control.status`.
    - **`"query"`:** Reads the resource at `(subType, subFolder[, subSetKey])` — `config/<subFolder>[/<subSetKey>]`, `state/<subFolder>[/<subSetKey>]`, `model/system`, `model/cloud`, or the registry-less session endpoint `config/udmi`. Returns a `plane: "data"` reply on hit, or `plane: "control"` with `control.result: "missing"` when absent.
    - **`"delete"`:** Removes an addressed configuration scope — either a single entry (`config/<subFolder>/<subSetKey>` for `pointset`, `discovery`, `blobset`) or an entire sub-block (`config/<subFolder>` for `system`, `gateway`, `discovery`, `localnet`, `blobset`, `pointset`). Replies on `plane: "control"` with `control.result: "deleted"` or `"missing"` plus the current `envelope.updateFrom`.
  - **`control.result` *(System → Client, Transaction Closure Gate)*:** Presence of `control.result` closes the pending `transactionId`; omission of `control.result` denotes non-terminal progress (with `status.level <= 499`).
    - **`"deleted"`:** Terminal non-error outcome confirming removal of an existing entry or sub-block (`status.level <= 499` if `status` is present).
    - **`"missing"`:** Terminal non-error outcome indicating the targeted resource did not exist (`status.level <= 499` if `status` is present).
    - **`"conflict"`:** Terminal optimistic-concurrency failure when the client's `envelope.updateFrom` did not match the stored config version. `control.status` is REQUIRED with `level <= 499` (emitted at `400`, `category: "system.config.apply"`), and `envelope.updateFrom` carries the current stored version token.
    - **`"error"`:** Terminal failure outcome. `control.status` is REQUIRED with `level >= 500` and structured `Entry` diagnostics (`message`, `category`, `detail`, `timestamp`).
- **Exclusion of Error Channels:** Internal error channels (`subFolder: error` and `subType: errors`) are excluded from both inbound and outbound UUFI traffic.

### 1.3. Authorization Policy

Inbound operations are governed by a modular principal-based authorization policy evaluated against `(principal, subType, subFolder, deviceRegistryId, deviceId, subSetKey, action)`. Under the default policy:
- `config` scoped writes, `config` scoped deletes, and supported `query` actions are permitted.
- Inbound client data-plane writes to `events/*`, `model/*`, and `state/*` are denied with `plane: "control"`, `control.result: "error"` (`level: 500`, `category: "validation.device.receive"`).

The wire contract is uniform: any future authorized data-plane write (for example, granting a specific principal write access to `events/*`) follows strict schema validation and returns a same-channel `plane: "data"` Success Ack.

## 2. Connectivity

### 2.1. Connection URI

UUFI clients use RFC 3986 URIs with scheme `mqtt://`, `mqtts://`, or `pubsub://`:

`scheme://[user[:password]@]host[:port][/path]`

- Non-canonical `//mqtt/` and `//pubsub/` specs are rejected by UUFI clients (those remain internal UDMI CLI project specs).
- `:port` is prohibited for `pubsub://`.

### 2.2. Protocol Mapping

#### PubSub (`pubsub://`)
- **Host:** GCP Project ID.
- **User:** Canonical GCP service account email ending in `.gserviceaccount.com` (lowercase, at most 128 characters; `snake_case` identifiers are rejected on PubSub). Its transport slug `{slug}` replaces `@` with `~`.
- **Path:** Optional single segment naming the inbound root topic (default: `udmi_uufi`, client publish-only). Outbound System replies and broadcasts are published exclusively to `{topic}_out` (default: `udmi_uufi_out`, no direct client IAM).
- **Subscription:** `{topic}+{slug}` attached to `{topic}_out`, filtered with `attributes.principal = "<principal>" OR NOT attributes:principal`.
- **Verbatim Attributes:** The UUFI PubSub ingress pipe does not rewrite `source` (no `pubsub+` prefix) and does not synthesize missing `publishTime` or `transactionId` attributes. Required envelope fields are identical to MQTT.
- **Authentication:** Topic publish and subscription access are provisioned out-of-band via Cloud IAM and Application Default Credentials (ADC) (see `bin/uufi_principal`). Every inbound message carries a cached, client-signed `RS256` JWT in `authToken` signed via the GCP IAM Credentials API `signJwt` (Section 3 and [UUFI Authentication](uufi_auth.md)).

#### MQTT and MQTTS (`mqtt://`, `mqtts://`)
- **TLS:** `mqtts://` (and TLS-enabled ports such as `8883`) MUST enforce server certificate verification (`CERT_REQUIRED`) against the configured CA certificate (`ca.crt` or system trust store), with mutual TLS client certificates where provisioned. Disabling certificate or hostname verification is prohibited.
- **Topic Structure:**
  - **Principal-private (bidirectional):** `[/{prefix}]/uufi/p/{slug}/[r/{deviceRegistryId}/[d/{deviceId}/]]c/{subType}/{subFolder}[/{subSetKey}]` for all client requests (readiness queries, resource queries, and writes/deletes) and unicast System replies (`principal` set). Each client's broker ACL grants publish and subscribe only to its own `{slug}` topic hierarchy; `{slug}` MUST match `envelope.principal` with `@` replaced by `~`.
  - **Shared broadcast (outbound only):** `[/{prefix}]/uufi/[r/{deviceRegistryId}/[d/{deviceId}/]]c/{subType}/{subFolder}[/{subSetKey}]` for unsolicited System broadcasts (`principal` absent). Client broadcast ACLs MUST subscribe to `[/{prefix}]/uufi/r/#` and `[/{prefix}]/uufi/c/#` (never blanket `/uufi/#`).
  - Every topic MUST begin with `/` and include both a valid `subType` and a valid `subFolder` enum value, with an optional non-empty trailing `subSetKey`.
  - Unrecognized `subType` or `subFolder` segments (and malformed topic paths) are dropped at ingress without reply.
- **Prefix Isolation:** When a prefix is configured (single or multi-segment), all subscriptions and publications MUST stay strictly inside `/{prefix}/uufi/#`. Messages outside the configured prefix are dropped.
- **Client ID Format:** `[/{prefix}]/{registry_id}/{client_id}` (or `[/{prefix}]/{client_id}` when registry-less). Clients MAY append a random alphanumeric suffix to ensure broker-level uniqueness.
- **Retention Prohibition:** UUFI `config/*` requests, Success Acks, and Control Acks MUST NOT set the MQTT `retain` flag.

### 2.3. Resource Identifier Constraints

All identifiers MUST satisfy `schema/envelope.json` and exclude `/`, `\`, `+`, `#`, and white space:
- **`deviceId`:** `^[A-Z]{2,6}-[1-9][0-9]*$` (e.g., `AHU-1`, `GAT-12`).
- **`deviceRegistryId`:** `^[a-zA-Z][-a-zA-Z0-9._+~%]*[a-zA-Z0-9]$` (with `+` disallowed on UUFI segments; e.g., `ZZ-TRI-FECTA`).
- **`subSetKey`:** `^[a-z][a-z0-9]*(_[a-z0-9]+)*$` for `pointset` and `discovery`; `^_?[a-z][a-z0-9]*(_[a-z0-9]+)*$` for `blobset` (permitting system keys such as `_iot_endpoint_config`).
- **`principal`:** On UUFI, MUST be a canonical lowercase GCP service account email ending in `.gserviceaccount.com` (required on PubSub; supported on MQTT) or a lowercase `snake_case` identifier (`^[a-z][a-z0-9]*(_[a-z0-9]+)*$`, local or offline MQTT only), at most 128 characters. Its transport slug `{slug}` replaces `@` with `~`. (`schema/envelope.json` retains the broader pattern `^/?[a-zA-Z0-9][a-zA-Z0-9._/@:~-]{0,127}$` for non-UUFI reflector envelopes.)

## 3. Session & Readiness Query

UUFI uses an authenticated single-channel control query on `[/{prefix}]/uufi/p/{slug}/c/config/udmi` (or `udmi_uufi` on PubSub) to verify readiness and function-version compatibility:

```
 [ Client ]                                                   [ System (udmis) ]
     │                                                                │
     │─── (1) plane: "control", control.action: "query" ─────────────►│
     │    Channel: [/{prefix}]/uufi/p/{slug}/c/config/udmi            │
     │    Required: plane, subType, subFolder, principal, authToken,  │
     │              transactionId, source, publishTime                │
     │                                                                │
     │◄── (2) plane: "data", schema/config_udmi.json ─────────────────│
     │    Channel: [/{prefix}]/uufi/p/{slug}/c/config/udmi            │
     │    Envelope: source="udmis", matching principal & transactionId│
     │    Body: { timestamp, version, setup: { functions_min, max } } │
     ▼                                                                ▼
```

- Session queries MUST omit `deviceRegistryId`, `deviceId`, and `subSetKey`.
- `principal`, `authToken`, and `transactionId` are mandatory; there is no fallback from `principal` to `source`.
- Only the central System responds to session queries. Clients correlate replies strictly by `source == "udmis"`, `principal`, and `transactionId`, and verify compatibility against `[setup.functions_min, setup.functions_max]`.
- **Principal Authentication (`authToken`):** Enforcement is always on when UUFI is enabled (see [UUFI Authentication](uufi_auth.md)). Every inbound UUFI message — including `config/udmi` — MUST carry a cached, client-signed compact `RS256` JWT (at most 1024 ASCII bytes) in `envelope.authToken` with header `alg: "RS256"`, `typ: "JWT"`, and `kid`, and claims `iss` (matching `envelope.principal`), `aud` (deployment-scoped audience, e.g., `uufi://{project}/{prefix}{topic}` on PubSub or `uufi://{deployment}` on MQTT), `iat`, and `exp` (`0 < exp - iat <= max_ttl`, strictly under 1 hour; recommended client default 300s, server default `max_ttl` 900s). GCP service accounts sign via `iamcredentials.signJwt`; local/offline MQTT `snake_case` principals sign with an RSA-2048 private key whose public key is provisioned in UDMIS. Clients cache the JWT in memory, never log it, and refresh proactively at 50% of its lifetime plus small random jitter.
  - Missing, oversized, malformed, forged, wrong-audience, disallowed-principal, or mismatched-`principal`/topic tokens (and MQTT client messages on shared broadcast topics) are **silently dropped** without reply.
  - Authentic tokens past `exp + 30s` (with all other claims and lifetime bounds valid) are rejected with `plane: "control"`, `control.result: "error"`, `status.level: 500`, and `status.category: "system.auth.fail"`.
  - Use `bin/uufi_principal <project_spec> <create|get|list|update|delete|verify> [principal] [options]` to manage principals and verify live `authToken` enforcement on `//mqtt/...` and `//pubsub/...` (see [UUFI Server](uufi_server.md)).

## 4. Message Encapsulation & Scoped Semantics

### 4.1. Transport Parity & Envelope Fields

| Transport | Envelope Location | Body Location |
| :--- | :--- | :--- |
| **PubSub** | `PubsubMessage.attributes` | `PubsubMessage.data` (`UTF-8` JSON object) |
| **MQTT** | Root JSON wrapper object | `content` key (JSON object; mutually exclusive with Base64 `payload`) |

- **Identical Required Client Envelope Fields (MQTT and PubSub):** `plane`, `subType`, `subFolder`, `principal`, `authToken`, `transactionId`, `source`, and `publishTime` (strict RFC 3339 UTC ending with `Z`), plus `deviceRegistryId` on all channels except `subFolder: "udmi"`, and `deviceId` / `subSetKey` whenever addressing a device or scoped entry. `projectId` is optional on MQTT (no default value is required or injected). `transactionParts` is optional on both transports (see [Section 7](#7-reliability--delivery-semantics)).
- **MQTT Header Duplication:** On MQTT, `subType`, `subFolder`, `deviceRegistryId`, `deviceId`, and `subSetKey` in the JSON wrapper MUST match the MQTT topic path exactly (neither omitted nor extra). Using `payload` instead of `content` on MQTT is rejected.
- **Outbound System Envelopes:** Always set `plane` (`"data"` or `"control"`), `source: "udmis"`, and UTC `Z` `publishTime`, and never include `authToken`. Request replies copy the caller's `principal` and `transactionId`; unsolicited broadcasts omit `principal`.

### 4.2. Scoped Full-Replacement Configuration Semantics

UUFI configuration updates perform **scoped full replacement** — there are no field-by-field patch updates (field-level patching is outside the current specification). Every write replaces the entire addressed scope while leaving everything outside that scope untouched:

| Scope | Channel | Body Schema | Replacement Behavior |
| :--- | :--- | :--- | :--- |
| **Full config** | `config/update` | `schema/config.json` | Replaces the entire device configuration document. Requires root `version` and UTC `Z` `timestamp`. |
| **Sub-block** | `config/<subFolder>` (`system`, `gateway`, `discovery`, `localnet`, `blobset`, `pointset`) | `schema/config_<subFolder>.json` | Replaces the entire `<subFolder>` block; sibling sub-blocks remain untouched. Requires root `version` and UTC `Z` `timestamp`. |
| **Entry (`subSetKey`)** | `config/<subFolder>/<subSetKey>` (`pointset`, `discovery`, `blobset`) | `config_pointset_point.json`, `config_discovery_family.json`, `config_blobset_blob.json` | Replaces the entire entry at `pointset.points.<key>`, `discovery.scans.<key>`, or `blobset.blobs.<key>`; sibling entries and block-level fields remain untouched. Bare value-only object with **no** `version` and **no** `timestamp`. |

- For `config/pointset/<point>`, callers MUST supply the full desired `PointPointsetConfig` object (including provisioning fields such as `ref`, `units`, or `cov_increment` alongside `set_value`). Writeback updates touching block-level `state_etag` or `set_value_expiry` MUST use whole-block `config/pointset` with `updateFrom` optimistic concurrency (see [writeback.md](sequences/writeback.md)).
- `config_discovery_family.json` is validated as a raw entry fragment (`family` remains optional on ingress).
- Internal test fields (`extra_field`) are rejected anywhere in a UUFI configuration write.
- **Scoped Deletes:** `plane: "control"` with `control.action: "delete"` removes either `<container>.<subSetKey>` (on `pointset`, `discovery`, `blobset`) or the entire `<subFolder>` sub-block (on `system`, `gateway`, `discovery`, `localnet`, `blobset`, `pointset`). Deleting `config/update` is rejected.

### 4.3. Optimistic Concurrency (`updateFrom`) & Sticky Provider Requirement

- All UUFI `config` reads, writes, deletes, and compare-and-swap checks require an IoT access provider that supports sticky configuration storage; non-sticky providers fail fast with `control.result: "error"`.
- The System exchanges an opaque version token in `envelope.updateFrom` (defaulting to `"0"` when no config has been stored yet) on **every** `config` Query hit, `config` Query `"missing"`, Write Ack, Delete `"deleted"`, Delete `"missing"`, and `"conflict"` reply.
- Clients MAY supply `envelope.updateFrom` on any `config` write or delete as a compare-and-swap precondition. On mismatch, the System fails fast without modifying stored configuration and replies on `plane: "control"` with `control.result: "conflict"`, `control.status.level: 400`, `category: "system.config.apply"`, and the current stored `envelope.updateFrom`. Clients MUST treat `updateFrom` as an opaque string.

### 4.4. Strict Validation & JSON `null` Handling

- Explicit JSON `null` object properties are stripped recursively and treated as absent before schema validation (preserving array elements). Setting a field to `null` inside a scoped replacement therefore omits that field in the replaced scope.
- UUFI ingress bypasses typed object coercion and validates the cleaned JSON tree strictly against the authoritative JSON schemas with no string-to-number ignore rules and strict UTC `Z`-only RFC 3339 timestamps.

## 5. System & Cloud Model Operations

- **Addressing:** `[/{prefix}]/uufi/r/{deviceRegistryId}/d/{deviceId}/c/model/system` or `.../c/model/cloud` (PubSub: matching `deviceRegistryId`, `deviceId`, `subType: "model"`, `subFolder: "system" | "cloud"`). Nested registry/device wrapper hierarchies inside the body are prohibited.
- **Queries (`plane: "control"`, `control.action: "query"`):**
  - `model/system`: returns flat `schema/model_system.json` (populating `deviceGuid` when available) or `control.result: "missing"`.
  - `model/cloud`: returns `schema/model_cloud.json` with secret fields (`password`, `credentials`) removed, or `control.result: "missing"`. Request-reply only (never broadcast).
- **Outbound Broadcasts:** Device model updates from the registrar/reflector pipeline are split and broadcast on `model/system` (`plane: "data"`, `source: "udmis"`, `principal` omitted) whenever a device `system` block is present.
- **Inbound Writes:** Denied under the default authorization policy with `control.result: "error"` (`level: 500`).
- **Expected vs. Actual Software Versions:** Expected software versions reside at `software.<subsystem>` in `model/system` (`schema/model_system.json`); actual running versions reside at `software.<subsystem>` in `state/system` (`schema/state_system.json`).

## 6. Channel & Operation Matrix

| Operation | `subType` | Allowed `subFolder` | `subSetKey` | Direction | `plane` & Payload |
| :--- | :--- | :--- | :--- | :--- | :--- |
| Session Query | `config` | `udmi` | forbidden | Request / Reply | Request: `control` (`action: "query"`). Reply: `data` (`config_udmi.json`). |
| Full / Sub-block Config Write | `config` | `update`, `system`, `gateway`, `discovery`, `localnet`, `blobset`, `pointset` | omitted | Request / Reply | Request: `data` (`config.json` / `config_<subFolder>.json`). Reply: `data` Ack with `updateFrom`, or `control` (`conflict` / `error`). |
| Scoped Entry Config Write | `config` | `pointset`, `discovery`, `blobset` | required | Request / Reply | Request: `data` (bare value-only entry). Reply: `data` entry Ack with `updateFrom`, or `control` (`conflict` / `error`). |
| Scoped Config Delete | `config` | `system`, `gateway`, `discovery`, `localnet`, `blobset`, `pointset` *(entry delete: `pointset`, `discovery`, `blobset`)* | optional | Request / Reply | Request: `control` (`action: "delete"`). Reply: `control` (`deleted` / `missing` / `conflict` / `error`) with `updateFrom`. |
| Config Query | `config` | `update`, `system`, `gateway`, `discovery`, `localnet`, `blobset`, `pointset` *(entry query: `pointset`, `discovery`, `blobset`)* | optional | Request / Reply | Request: `control` (`action: "query"`). Reply: `data` or `control` (`missing`), both with `updateFrom`. |
| State Query | `state` | `update`, `system`, `gateway`, `discovery`, `localnet`, `blobset`, `pointset` *(entry query: `pointset`, `discovery`, `blobset`)* | optional | Request / Reply | Request: `control` (`action: "query"`). Reply: `data` (block or bare entry) or `control` (`missing`). |
| State Broadcast | `state` | `system`, `gateway`, `discovery`, `localnet`, `blobset`, `pointset`, `validation`, `mapping`, `monitoring` *(never `error`)* | omitted | Broadcast | `data` (`source: "udmis"`, `principal` omitted). |
| Events Broadcast | `events` | `system`, `pointset`, `discovery`, `validation`, `monitoring`, `mapping`, `gateway`, `localnet`, `blobset` *(never `error`)* | optional | Broadcast | `data` (`source: "udmis"`, `principal` omitted). |
| System Model Query | `model` | `system` | forbidden | Request / Reply | Request: `control` (`action: "query"`). Reply: `data` (`model_system.json`) or `control` (`missing`). |
| System Model Broadcast | `model` | `system` | omitted | Broadcast | `data` (`model_system.json`, `source: "udmis"`, `principal` omitted). |
| Cloud Model Query | `model` | `cloud` | forbidden | Request / Reply | Request: `control` (`action: "query"`). Reply: `data` (scrubbed `model_cloud.json`) or `control` (`missing`). |

## 7. Reliability & Delivery Semantics

- **MQTT QoS:** Use QoS 1 (At Least Once) for UUFI traffic.
- **Correlation:** Clients MUST generate a unique `transactionId` per distinct logical transaction (one message for a standard single-part request, or shared across all parts of a multi-part transaction).
- **Multi-Part Transactions (`transactionParts`):** Optional envelope attribute matching `^[1-9][0-9]*$` (positive decimal integer encoded as a string, e.g. `"2"`; shared with [envelope.md](../messages/envelope.md) and multi-part discovery transactions). It declares the total number of distinct parts sharing the same immutable `transactionId` that are grouped as a single atomic unit. Omitting `transactionParts` is equivalent to `"1"` (a single-part transaction).
  - **Current Support:** Multi-part UUFI transactions (`transactionParts` greater than `1`) are **not yet implemented**. UUFI ingress currently accepts only omitted or `"1"` and rejects any other valid value with `plane: "control"`, `control.result: "error"` (`level: 500`, message starting with `"Not yet implemented"`). Values that do not match `^[1-9][0-9]*$` (such as `""`, `"0"`, or non-numeric strings) fail strict `envelope` schema validation.
- **Duplicate Delivery & Concurrency:** The System does not maintain a server-side mutation replay cache across duplicate deliveries. Clients performing retry-sensitive configuration mutations SHOULD pass the last observed `envelope.updateFrom` token so a duplicate delivery or concurrent write resolves deterministically with `control.result: "conflict"` and the latest `updateFrom`.

## 8. Payload Formatting Rules

- **Blobset Nesting:** Whole-block `config/blobset` and `state/blobset` nest entries under `blobs.<blob_key>`. Blob `url` values follow `schema/config_blobset_blob.json` (standard URIs such as `https://` or inline `data:` URIs).
- **Hardware Metadata:** Device `make` and `model` reside in `model/system` and `state/system` (`hardware.make`, `hardware.model`), not inside `blobset`.
- **Timestamps:** Strict RFC 3339 UTC ending with `Z` (for example, `2026-05-01T22:32:17Z`). Non-UTC numeric offsets (such as `+02:00` or `+00:00`) are rejected on UUFI ingress. System-originated timestamps omit fractional seconds; clients MAY include fractional seconds.
- **Leading Slash (MQTT):** Every UUFI MQTT topic MUST start with `/`.

## 9. Test Setup for External Clients

### 9.1. Local System Infrastructure (`bin/udmi start`)

```bash
bin/udmi start sites/udmi_site_model //mqtt/localhost:46432
```

- Specifying an explicit port (e.g., `//mqtt/localhost:46432`) enables non-privileged user-space execution automatically (`UDMI_NO_SUDO` is deprecated).
- Exposed broker endpoint for UUFI clients: `mqtts://rocket:monkey@localhost:46432` with CA certificate `sites/udmi_site_model/reflector/ca.crt` and optional mTLS client pair `rsa_private.crt` / `rsa_private.pem`.
- Stop local services with `bin/udmi stop`.

### 9.2. Provisioning a Device Under Test (`bin/start_dut`)

```bash
bin/start_dut sites/udmi_site_model //mqtt/localhost:46432 AHU-1 uufi-serial
```

- Stop an emulated device with `bin/start_dut stop uufi-serial`.

### 9.3. Site Model Registration (`bin/registrar`)

```bash
bin/registrar sites/udmi_site_model //mqtt/localhost:46432
```

### 9.4. Utility & Environment Restrictions

- External test harnesses MUST use only the lifecycle utilities documented in this section (`bin/udmi`, `bin/start_dut`, `bin/registrar`, `bin/test_setup`, `bin/test_infra_mcp`) and MUST NOT rely on undocumented environment variables to alter system behavior.

### 9.5. Agentic Test Infrastructure Management (`bin/test_infra_mcp` & `bin/test_setup`)

- **MCP Tools:** `ensure_test_setup`, `terminate_test_setup`, `list_test_setups`, `list_test_windows`, `get_test_logs` (semantic window tags such as `main` and `dut` are required; numerical indices are rejected).
- **CLI Usage:**
  ```bash
  bin/test_setup ensure my_test_id sites/udmi_site_model --json
  bin/test_setup windows my_test_id
  bin/test_setup logs my_test_id main -n 50
  bin/test_setup terminate my_test_id
  ```

---

# Appendix A: Examples & Authoritative Schemas

## A.1. Wire Examples

### A.1.1. Session Query & Reply (MQTT)

**Topic:** `/uufi/c/config/udmi`

Request:
```json
{
  "plane": "control",
  "subType": "config",
  "subFolder": "udmi",
  "transactionId": "UUFI:sess:001",
  "publishTime": "2026-12-05T10:00:00Z",
  "source": "client-id",
  "principal": "client-id",
  "content": {
    "version": "1.5.7",
    "timestamp": "2026-12-05T10:00:00Z",
    "control": {
      "action": "query"
    }
  }
}
```

Reply:
```json
{
  "plane": "data",
  "subType": "config",
  "subFolder": "udmi",
  "transactionId": "UUFI:sess:001",
  "publishTime": "2026-12-05T10:00:01Z",
  "source": "udmis",
  "principal": "client-id",
  "content": {
    "timestamp": "2026-12-05T10:00:01Z",
    "version": "1.5.7",
    "setup": {
      "functions_min": 9,
      "functions_max": 12
    }
  }
}
```

### A.1.2. Scoped Entry Config Write with Compare-and-Swap (MQTT)

**Topic:** `/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/config/pointset/zone_temp`

```json
{
  "plane": "data",
  "subType": "config",
  "subFolder": "pointset",
  "subSetKey": "zone_temp",
  "updateFrom": "4",
  "deviceRegistryId": "ZZ-TRI-FECTA",
  "deviceId": "AHU-1",
  "transactionId": "UUFI:cfg:002",
  "publishTime": "2026-12-05T10:05:00Z",
  "source": "client-id",
  "principal": "client-id",
  "content": {
    "ref": "AI1106",
    "units": "Degrees-Celsius",
    "set_value": 22.5
  }
}
```

On conflict (e.g., stored version is `"6"`):
```json
{
  "plane": "control",
  "subType": "config",
  "subFolder": "pointset",
  "subSetKey": "zone_temp",
  "updateFrom": "6",
  "deviceRegistryId": "ZZ-TRI-FECTA",
  "deviceId": "AHU-1",
  "transactionId": "UUFI:cfg:002",
  "publishTime": "2026-12-05T10:05:01Z",
  "source": "udmis",
  "principal": "client-id",
  "content": {
    "version": "1.5.7",
    "timestamp": "2026-12-05T10:05:01Z",
    "control": {
      "result": "conflict",
      "status": {
        "message": "Config updateFrom conflict for ZZ-TRI-FECTA/AHU-1: expected 4, actual 6",
        "category": "system.config.apply",
        "level": 400,
        "timestamp": "2026-12-05T10:05:01Z"
      }
    }
  }
}
```

### A.1.3. Scoped Entry or Sub-Block Delete (PubSub)

**Attributes** (`projects/<proj>/topics/udmi_uufi`):
```json
{
  "plane": "control",
  "subType": "config",
  "subFolder": "pointset",
  "subSetKey": "zone_temp",
  "updateFrom": "6",
  "deviceRegistryId": "ZZ-TRI-FECTA",
  "deviceId": "AHU-1",
  "transactionId": "UUFI:del:003",
  "publishTime": "2026-12-05T10:06:00Z",
  "source": "client-id",
  "principal": "client-id@"
}
```

**Data:**
```json
{
  "version": "1.5.7",
  "timestamp": "2026-12-05T10:06:00Z",
  "control": {
    "action": "delete"
  }
}
```

Omit `subSetKey` to delete the entire `pointset` sub-block. The System replies on `plane: "control"` with `control.result: "deleted"` or `"missing"` and the current `updateFrom` attribute.

### A.1.4. Scoped State Query (PubSub)

**Attributes:**
```json
{
  "plane": "control",
  "subType": "state",
  "subFolder": "pointset",
  "subSetKey": "zone_temp",
  "deviceRegistryId": "ZZ-TRI-FECTA",
  "deviceId": "AHU-1",
  "transactionId": "UUFI:qry:004",
  "publishTime": "2026-12-05T10:07:00Z",
  "source": "client-id",
  "principal": "client-id@"
}
```

**Data:**
```json
{
  "version": "1.5.7",
  "timestamp": "2026-12-05T10:07:00Z",
  "control": {
    "action": "query"
  }
}
```

### A.1.5. System Model Broadcast (MQTT)

**Topic:** `/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/model/system`

```json
{
  "plane": "data",
  "subType": "model",
  "subFolder": "system",
  "deviceRegistryId": "ZZ-TRI-FECTA",
  "deviceId": "AHU-1",
  "transactionId": "UUFI:mdl:005",
  "publishTime": "2026-12-05T10:15:00Z",
  "source": "udmis",
  "content": {
    "version": "1.5.7",
    "timestamp": "2026-12-05T10:15:00Z",
    "software": {
      "system": "2.1.0"
    }
  }
}
```

## A.2. Authoritative Schemas

| UUFI Component | Authoritative UDMI Schema |
| :--- | :--- |
| **Message Envelope** | `schema/envelope.json` |
| **Control-Plane Directive / Reply** | `schema/control_uufi.json` |
| **Session Query Reply** | `schema/config_udmi.json` |
| **System / Cloud Model** | `schema/model_system.json`, `schema/model_cloud.json` |
| **Full & Sub-block Config** | `schema/config.json`, `schema/config_<subFolder>.json` |
| **Scoped Config Entries (`subSetKey`)** | `schema/config_pointset_point.json`, `schema/config_discovery_family.json`, `schema/config_blobset_blob.json` |
| **Scoped State Entries (`subSetKey`)** | `schema/state_pointset_point.json`, `schema/state_discovery_family.json`, `schema/state_blobset_blob.json` |
