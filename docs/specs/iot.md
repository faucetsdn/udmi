[**UDMI**](../../) / [**Docs**](../) / [**Specs**](./) / [IoT](#)

THIS IS A PROVISIONAL SPEC THAT IS SUBJECT TO CHANGE.

# IoT Family Specification

The `iot` family is the address family for a device's cloud-native UDMI identity. Unlike a
fieldbus family such as [BACnet](bacnet.md) or [Modbus](modbus.md), it does not describe a wire
protocol: an `iot` address names a device as it is known to the site model and the cloud
registry. It is the family used when a device describes itself
([self enumeration](#self-enumeration)), when a scan result is linked to a known device
([cross-family links](#cross-family-links)), and when backend services export registry and site
model contents ([backend discovery](#backend-discovery)).

For the rules shared by all families see the
[Family Providers Specification](family_providers.md). For the general discovery flow see
[Discovery](discovery.md).

Whether a device may also be asked to run an _active scan_ of the `iot` family is **not yet
decided**. See [Open Decision: Active `iot` Scans](#open-decision-active-iot-scans) before
implementing or testing that behavior.

## URI Schema

`iot://<device_id>`

*   **`device_id`**: The UDMI device ID, exactly as used for the device's directory in the
    [site model](site_model.md) and for its entry in the cloud registry (e.g. `AHU-1`).
    *   Device IDs should follow the site model convention `^[A-Z]{2,6}-[1-9][0-9]*$`.
    *   The ID is case-sensitive and is not transformed in any way.
*   There is **no network designator**. A device ID is already unique within its registry.
*   There is **no point reference**. Points of an `iot` device are identified by their UDMI
    point name in a `points` map (see [`points` and `refs`](#points-and-refs)), never by a
    protocol reference appended to the URL. `iot://AHU-1` is valid, while `iot://AHU-1/` and
    `iot://AHU-1/some_point` are not.

### Field Rules

These rules apply wherever an `iot` address is used, including `localnet.families.iot` in
metadata and discovery events with `family` set to `iot`.

| Field | Rule |
| :--- | :--- |
| `addr` | The UDMI device ID. Present on a result that describes a specific device, omitted on a [self enumeration](#self-enumeration) event (the sender is the subject). |
| `network` | Not allowed. Must be omitted. |
| `refs` | Not allowed. Must be omitted. |
| `points` | Allowed. A map keyed by UDMI point name, used in place of `refs`. |

Validation tooling currently accepts any `addr` value for this family and does not yet check
that it resolves to a device in the site model. Producers must still only emit real device IDs,
because that check is expected to be added.

## `points` and `refs`

Discovery events have two different maps for describing the data points of a device. They are
not interchangeable, and the scan family determines which one is used:

| | `refs` | `points` |
| :--- | :--- | :--- |
| **Keyed by** | The protocol-specific point reference, in the syntax of the event's `family` (e.g. `AV/12` for `bacnet`). | The UDMI point name (e.g. `filter_differential_pressure_sensor`), matching `^[a-z][a-z0-9]*(_[a-z0-9]+)*$`. |
| **Describes** | What was observed on the wire for that reference. | The logical point as the device (or model) defines it. |
| **Used by** | Families that define a point reference syntax, such as `bacnet` and `modbus`. | The `iot` family, which has no point reference syntax. |
| **Link to the other** | An entry may carry a `point` field naming the UDMI point it corresponds to. | An entry may carry a `ref` field holding the underlying protocol reference. |

Because the `iot` family forbids `refs`, an `iot` event that lists data points always does so
with `points`. A consumer must not expect `refs` on an `iot` event at any depth, and must not
treat the absence of `refs` on an `iot` event as a missing enumeration.

## Where the `iot` Family Is Used

### Self Enumeration

_Self enumeration_ is a device describing itself. It is requested through the top level of the
`discovery` config block, not through a family scan entry:

*   `config.discovery.generation` triggers the enumeration (see
    [Discovery Generation](discovery/generation.md)).
*   `config.discovery.enumerations` selects what to report. Each of `families`, `points`, and
    `features` is a discovery depth. A category is reported when its depth is `entries` or
    `details`. It is left out of the event when its depth is not set, or is `buckets`.

The device answers with a **single** discovery event:

*   `family` is `iot`.
*   `generation` matches the config trigger.
*   `addr` is omitted. The subject is the sending device, identified by the message envelope.
*   `event_no` is omitted. There are no start or end marker events.
*   `families` (when requested) has one entry for each address family the device has on its
    local networks, giving the device's own `addr` on that family. This is the set modeled in
    the device's `localnet.families` metadata.
*   `points` (when requested) lists every point the device has to offer, keyed by point name.
    This is the set modeled in the device's `pointset.points` metadata.
*   `features` (when requested) lists the feature buckets the device supports.

```json
{
  "version": "1.5.7",
  "timestamp": "2026-09-22T14:50:05Z",
  "generation": "2026-09-22T14:50:00Z",
  "family": "iot",
  "families": {
    "bacnet": {
      "addr": "217321"
    },
    "ipv4": {
      "addr": "192.168.10.45"
    }
  },
  "points": {
    "filter_alarm_pressure_status": {
      "units": "No-units"
    },
    "filter_differential_pressure_sensor": {
      "units": "Degrees-Celsius"
    }
  }
}
```

Self enumeration is how a device reports its own addresses through discovery. An active scan
is not a substitute for it, because a scanning node may leave itself out of its own scan
results (see [Scan Results and the Scanning Node](discovery.md#scan-results-and-the-scanning-node)).

### Cross-Family Links

A scan of another family may link a discovered device to its UDMI identity by adding an `iot`
entry to the event's `families` map. The event's own `family` and `addr` stay in the scanned
family:

```json
{
  "version": "1.5.7",
  "timestamp": "2026-09-22T14:50:05Z",
  "generation": "2026-09-22T14:50:00Z",
  "family": "bacnet",
  "addr": "291842",
  "event_no": 2,
  "families": {
    "iot": {
      "addr": "AHU-1"
    }
  }
}
```

A discovery node should only add this link when it actually knows the device ID. It must not
invent one.

### Backend Discovery

Backend services use the `iot` family to export what the cloud already knows. These events are
produced by the backend, not by an on-premise device:

*   **Cloud queries** report `registries`, `devices`, or a single device's `cloud_model`.
*   **Site model discovery** reports one event per device, with `addr` set to the device ID and
    `model` set to its metadata, framed by start and end marker events. This is the only `iot`
    scan stream that is fully specified today. See
    [Site Model Discovery](discovery.md#site-model-discovery).

## Discovery Depth

The table shows what each [discovery depth](discovery.md#discovery-depth) means for the `iot`
family in the flows that are specified today.

| `depth` | Meaning for `iot` | Carried in |
| :--- | :--- | :--- |
| `buckets` | Cloud registries or site groups. There is no `network` designator for this family, so there are no device-side network buckets. | `registries` (backend) |
| `entries` | Device IDs and their bindings. | `devices`, or `addr` with `model` (backend), `families` (self enumeration) |
| `system` | Reported system hardware and software. | `system` |
| `details` | Configured or self-enumerated points. | `points` (never `refs`) |

## Open Decision: Active `iot` Scans

**Status: undecided.** This section records a question that the specification has not yet
answered. It is listed here so that implementations and tests do not settle it by accident.

**The question.** A discovery node can be asked to actively scan a family, either with
`config.discovery.families.<family>` or with a [named scan](discovery.md#named-scans). Is that a
valid request when the family is `iot`? If it is, does the node report each device's `points`
at `details` depth? Or is the point inventory of an `iot` device only ever available through
self enumeration?

**What is true today.**

*   The reference device implementation uses the `iot` family only for self enumeration. It
    has no scan provider for `iot`.
*   No device in the reference site model lists `iot` as a discovery scan family.
*   The only specified `iot` scan stream is backend
    [Site Model Discovery](discovery.md#site-model-discovery).
*   Validation tooling rejects `refs` and `network` on `iot` events, while the generic active
    scan checks expect `refs` on every result at `details` depth. An active `iot` scan
    therefore cannot satisfy both without a family-specific rule.

**Option 1: self enumeration only.** An active scan of the `iot` family is not a valid device
operation. A device that receives one reports it as an unsupported scan, in the same way as
any other family it cannot scan. The points of a device are obtained from that device's own
self enumeration, or from the site model.

*   _For_: matches every implementation that exists today, needs no family-specific rule in
    qualification tooling, and keeps a clean split between a node describing itself and a
    node scanning for others.
*   _Against_: there is no single request that asks a gateway which UDMI devices it serves and
    what points they offer.

**Option 2: active `iot` scans are valid.** A discovery node may scan the `iot` family and
report the UDMI devices it knows about. Choosing this option means the specification must
also define:

*   Which devices are in scope (for example, only the devices proxied by the scanning gateway).
*   The result at each depth: `addr` as the device ID at `entries`, the `system` block at
    `system`, and `points` (not `refs`) at `details`. The `buckets` depth does not apply,
    because the family has no `network`.
*   That the [scanning node rule](discovery.md#scan-results-and-the-scanning-node) applies
    unchanged, so the node may include or omit its own device ID.
*   How qualification tooling learns that this family reports `points` rather than `refs` at
    `details`. This should be a declared property of the family that validation and sequence
    tests both read, not a special case written for `iot`.

**Until this is decided:**

*   A device should not list `iot` as a discovery scan family in its metadata, and tooling
    must not require a device to support an active `iot` scan.
*   Any `iot` discovery event must still follow the [field rules](#field-rules) above.
*   Qualification tooling should not add `iot`-specific scan expectations. Once the decision is
    made, the chosen behavior is written here first, and tooling follows this document.
