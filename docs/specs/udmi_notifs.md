[**UDMI**](../../) / [**Docs**](../) / [**Specs**](./) / [UDMI Notifications](#)

# UDMI Notifications Client Flow (`udmi_notifs`)

THIS IS A PROVISIONAL SPEC THAT IS SUBJECT TO CHANGE.

This document describes the client-facing protocol and runtime message flow for
implementing UDMI Notifications (`notifs`) on a device or gateway. For the
architectural design rationale, see [notifs.md](notifs.md); for full schema
descriptions, see the [Notifs Message Reference](../messages/notifs.md).

## How UDMI notifications work

Discrete device conditions — such as BACnet alarms, controller faults, manual
overrides, and maintenance lockouts — follow an active lifecycle (raised,
acknowledged, and cleared) rather than periodic scalar telemetry.

UDMI models each active notification as an entry keyed by an opaque 8-character
lowercase hexadecimal identifier (`notif_id`, matching `^[0-9a-f]{8}$`, for
example `42a8a8f1`) across three message channels:

* **Sticky lifecycle (`state.notifs`):** Reports which notifications are
  currently active, keeping entries small so recurring `state` publishes stay
  compact and recover cleanly from dropped packets.
* **Transition detail (`events/notifs`):** Streams rich transition context
  (logical `point`, `previous` state, `transition` category, and optional
  `alarm` metadata) when a notification fires.
* **Server acknowledgments (`config.notifs`):** Delivers three server-to-device
  acknowledgment signals: presence observation, event receipt (`event_ack`),
  and operator acknowledgment (`acknowledged: true`).

In essence, **the device owns active lifecycle entries in `state.notifs`,
streams transition context on `events/notifs` until `event_ack` matches the
transition timestamp, and removes the entry from `state.notifs` once
`config.notifs` sets `acknowledged: true`**.

## Channels, topics, and identifiers

All topic paths use UDMI's deployment `{topic_prefix}` (see
[Tech Stack](tech_stack.md), commonly `/devices/{device_id}` or
`/r/{registry}/d/{device}`).

| Channel | Direction | MQTT topic | Schema | Role in client flow |
| :--- | :--- | :--- | :--- | :--- |
| **`state.notifs`** | Device → Cloud | `{topic_prefix}/state` | [state_notifs.json](../../schema/state_notifs.json) | Sticky map of active notifications (`state.notifs.notif_id`) |
| **`events/notifs`** | Device → Cloud | `{topic_prefix}/events/notifs` | [events_notifs.json](../../schema/events_notifs.json) | Streaming transition details (`notif_id`) |
| **`config.notifs`** | Cloud → Device | `{topic_prefix}/config` | [config_notifs.json](../../schema/config_notifs.json) | Downlink presence, `event_ack`, and `acknowledged` signals (`config.notifs.notif_id`) |

### Notification identifier (`notif_id`)

* Every entry key under `notif_id` must match `^[0-9a-f]{8}$` (exactly 8
  lowercase hexadecimal characters, such as `42a8a8f1` or `8f3a19c2`).
* `notif_id` identifies the notification entry across `state`, `events/notifs`,
  and `config`, and is separate from the logical telemetry `point` name carried
  inside `events/notifs`.
* Multiple notifications can be active simultaneously; each key in `notif_id`
  progresses and closes independently, in any order.

## End-to-end client flow

```mermaid
sequenceDiagram
    autonumber
    participant D as Device Client
    participant S as Cloud Server
    participant O as Operator

    Note over D,S: 1. Raise notification
    D->>S: state: add notif_id (ref, current, T1)
    D-->>S: events/notifs: detail (T1, alarm)

    Note over D,S: 2. Observe & ACK event (60s retry)
    S->>D: config: notif_id = {}
    alt No event_ack == T1 within 60s
        D-->>S: events/notifs: resend detail (T1)
    end
    S->>D: config: event_ack = T1

    Note over D,S: 3. Quiescent (active, event ACKed)

    Note over D,O: 4. Operator ACK & cleanup
    O->>S: Acknowledge notification
    S->>D: config: event_ack = T1, acknowledged = true
    D->>S: state: remove notif_id (omit block if empty)
    S->>D: config: remove notif_id
```

*End-to-end client message flow for a single notification raised at transition
timestamp `T1`. Multiple active notifications run this lifecycle concurrently
per key.*

### Step 1: Raise a notification

When a device condition triggers a notification:

1. **Assign `notif_id` and transition timestamp `T1`:** Record an RFC 3339 UTC
   timestamp ending in `Z` (for example, `2018-08-26T21:39:28.100Z`). Use the
   exact same `T1` in both `state.notifs` and `events/notifs`.
2. **Update `state.notifs.notif_id`:** Insert `<notif_id>` with `ref` (internal
   device or protocol object reference), `current` (condition state string,
   such as `offnormal`), `timestamp` (`T1`), and optional `status`
   ([entry.json](../../schema/entry.json)). Publish `state` respecting UDMI's
   minimum 1-second state update interval (see [State Message](../messages/state.md)).
3. **Publish `events/notifs`:** In parallel, publish an `events/notifs` message
   containing top-level `timestamp` (message generation time), `version`, and
   `notif_id.<notif_id>` with `point`, `current`, `previous`, `timestamp`
   (`T1`), `transition` (for example, `to_offnormal`), and the optional `alarm`
   sub-object.
4. **Start the 60-second event retry timer:** Track `<notif_id>` as pending
   event acknowledgment for timestamp `T1`.

### Step 2: Process server presence and event acknowledgments

When new `config` messages arrive from the cloud server, inspect
`config.notifs.notif_id.<notif_id>`:

* **Presence acknowledgment (`<notif_id>: {}`):** Indicates the server observed
  `<notif_id>` in `state.notifs.notif_id`. The device keeps `<notif_id>` active
  in `state` and keeps the event retry timer running until `event_ack` arrives.
* **Event acknowledgment (`event_ack == T1`):** When `event_ack` equals the
  pending event's transition `timestamp` (`T1`), mark the event acknowledged
  and cancel its 60-second retry timer.

### Step 3: Retry unacknowledged events after 60 seconds

There is no explicit negative acknowledgment from the server:

* If the client does not receive `config.notifs.notif_id.<notif_id>.event_ack`
  matching `T1` within **60 seconds** of sending `events/notifs`, the client
  must re-send the `events/notifs` message with the **same `<notif_id>` and
  same transition `timestamp` (`T1`)** and reschedule the 60-second check.
* Events are idempotent on the pair `(<notif_id>, timestamp)`, so delayed or
  re-sent events do not create duplicate side effects on the server.
* Always compare timestamps by instant equality (accounting for RFC 3339
  fractional-second formatting).

### Step 4: Quiescent active state

Once `event_ack == T1` is received and `acknowledged` is absent or `false`:

* Keep `<notif_id>` in `state.notifs.notif_id` (so the notification remains
  visible as active in cloud state).
* Do not re-send `events/notifs` for `T1`.

### Step 5: Handle operator acknowledgment and cleanup

When `config.notifs.notif_id.<notif_id>.acknowledged` becomes `true`:

1. Remove `<notif_id>` from `state.notifs.notif_id`.
2. Clear any pending retry timer and local acknowledgment tracking for
   `<notif_id>`.
3. Publish the updated `state` message. When `state.notifs.notif_id` becomes
   empty, **omit the entire `state.notifs` block** from `state` rather than
   publishing an empty map.
4. After the server observes `<notif_id>` removed from `state`, the server
   removes `<notif_id>` from `config.notifs.notif_id`.

> **Note:** The server may combine `event_ack` and `acknowledged: true` in the
> same `config` message (for example, in automated test sequences). Process
> `event_ack` and `acknowledged: true` within the same `config` handler pass so
> the entry is cleanly acknowledged and removed without leaking timers.

### Step 6: Handle empty config reset

If a received `config` omits `config.notifs` (and no active test trigger is
set), clear any locally tracked active notifications, cancel pending retry
timers, and publish an updated `state` omitting `state.notifs`.

## Wire payload reference and worked examples

The payloads below show one complete notification lifecycle for `notif_id`
`42a8a8f1` raised at `2018-08-26T21:39:28.100Z`.

### 1. Active lifecycle entry (`state.notifs`)

Schema: [state_notifs.json](../../schema/state_notifs.json) and
[state_notifs_notif.json](../../schema/state_notifs_notif.json).

| Field | Type | Description |
| :--- | :--- | :--- |
| `ref` | `string` | Underlying device or protocol object reference (for example, `BV/11#present_value`) |
| `current` | `string` | Current notification condition or state string (for example, `offnormal`) |
| `timestamp` | `string` (`date-time`) | RFC 3339 UTC time when the notification entered its current state (`T1`) |
| `status` | `object` ([entry.json](../../schema/entry.json)) | Optional diagnostic status entry |

```json
{
  "notifs": {
    "notif_id": {
      "42a8a8f1": {
        "ref": "BV/11#present_value",
        "current": "offnormal",
        "timestamp": "2018-08-26T21:39:28.100Z"
      }
    }
  }
}
```

### 2. Transition detail event (`events/notifs`)

Schema: [events_notifs.json](../../schema/events_notifs.json),
[events_notifs_notif.json](../../schema/events_notifs_notif.json), and
[events_notifs_alarm.json](../../schema/events_notifs_alarm.json).

Top-level required fields: `timestamp`, `version`, and `notif_id`.

| Field | Type / constraint | Description |
| :--- | :--- | :--- |
| `point` | `string` | Associated logical point or entity name (distinct from `notif_id`) |
| `current` | `string` | State entered by the transition |
| `previous` | `string` | State immediately prior to the transition |
| `timestamp` | `string` (`date-time`) | RFC 3339 UTC transition time (`T1`, echoed back in `event_ack`) |
| `transition` | `string` | Transition category or trigger (for example, `to_offnormal`) |
| `alarm` | `object` *(optional)* | Alarm attributes: `priority` (`0`–`255`), `notification_class` (`>= 0`), `event_type`, `ack_required` (`boolean`), `message` |

```json
{
  "version": "1.5.7",
  "timestamp": "2018-08-26T21:39:29.364Z",
  "notif_id": {
    "42a8a8f1": {
      "point": "filter_alarm_pressure_status",
      "current": "offnormal",
      "previous": "normal",
      "timestamp": "2018-08-26T21:39:28.100Z",
      "transition": "to_offnormal",
      "alarm": {
        "priority": 100,
        "notification_class": 5,
        "event_type": "change_of_state",
        "ack_required": true,
        "message": "Filter differential pressure high limit exceeded"
      }
    }
  }
}
```

### 3. Downlink acknowledgments (`config.notifs`)

Schema: [config_notifs.json](../../schema/config_notifs.json) and
[config_notifs_notif.json](../../schema/config_notifs_notif.json).

| Field | Type | Meaning to client |
| :--- | :--- | :--- |
| `<notif_id>: {}` | empty `object` | Server observed `<notif_id>` in `state`; keep active and await `event_ack` |
| `event_ack` | `string` (`date-time`) | Server received `events/notifs` for this transition timestamp; stop retrying `T1` |
| `acknowledged` | `boolean` | When `true`, operator acknowledged the notification; remove `<notif_id>` from `state` |

Quiescent `config.notifs` (event acknowledged, awaiting operator action):

```json
{
  "notifs": {
    "notif_id": {
      "42a8a8f1": {
        "event_ack": "2018-08-26T21:39:28.100Z",
        "acknowledged": false
      }
    }
  }
}
```

Operator acknowledgment `config.notifs` (triggers removal from `state.notifs`):

```json
{
  "notifs": {
    "notif_id": {
      "42a8a8f1": {
        "event_ack": "2018-08-26T21:39:28.100Z",
        "acknowledged": true
      }
    }
  }
}
```

## Compliance test trigger (`basic_notification`)

UDMI's `ALPHA` sequencer test (`notifs` feature bucket, `basic_notification`)
verifies a client's notification flow using an out-of-band test trigger in
`config.system.testing.trigger`:

1. **Initial state:** Before the trigger is set, `state.notifs` is omitted (or
   `state.notifs.notif_id` is empty).
2. **Trigger fired:** The sequencer sets
   `config.system.testing.trigger = "notifs_alarm"`. Treat this as
   edge-triggered (raise once when the trigger value changes to
   `"notifs_alarm"`).
3. **Expected device output:** Publish active state under
   `state.notifs.notif_id["8f3a19c2"]` (`current: "offnormal"`, non-null
   `timestamp: T1`) and a matching `events/notifs` entry with the same
   `timestamp: T1`, `current: "offnormal"`, `previous: "normal"`,
   `transition: "to_offnormal"`, and `alarm.ack_required: true`.
4. **Expected cleanup:** The sequencer clears `system.testing.trigger` and sets
   `config.notifs.notif_id["8f3a19c2"]` to `{ "event_ack": T1, "acknowledged": true }`.
   The device removes `"8f3a19c2"` from `state.notifs.notif_id`, and once empty
   omits `state.notifs` from `state`.

## Client implementation checklist

* Use strictly lowercase 8-character hex keys (`^[0-9a-f]{8}$`) for every
  `notif_id` map entry.
* Use the identical RFC 3339 UTC `Z` transition timestamp (`T1`) in both
  `state.notifs.notif_id.<id>.timestamp` and `events/notifs`
  `notif_id.<id>.timestamp`.
* Re-send unacknowledged `events/notifs` messages every **60 seconds** with the
  original `T1` until `config.notifs.notif_id.<id>.event_ack` matches `T1` or
  the entry is closed.
* Handle independent notifications out of order; never couple retry timers or
  cleanup of one `notif_id` to another.
* Omit the `state.notifs` block from `state` when no active notifications
  remain, and honor UDMI's 1-second minimum interval between `state` publishes.
* Treat `config` updates that set `event_ack` and `acknowledged: true` in the
  same message cleanly without leaving orphaned timers.

## Provisional items open for review

This specification is provisional while the `notifs` schemas are in draft
review. The following edge cases are intentionally tracked for alignment before
freezing the contract:

* Representing an operator-acknowledged condition that remains `offnormal` on
  the physical controller, return-to-`normal` before operator acknowledgment,
  and transitions with `ack_required: false`.
* Behavior when a second transition (`T2`) occurs for the same `notif_id`
  before `T1` receives `event_ack`, and whether event retries should add
  backoff or a retry cap.
* Canonical state and transition string vocabularies (currently open-ended
  strings for protocol neutrality) and whether `ack_required` applies to
  non-alarm notifications.
* Whether `notif_id` is stable per device rule/object across incidents or
  unique per incident occurrence.

## Related documentation

* [Notifications Architecture & Rationale](notifs.md)
* [Notifs Message & Schema Reference](../messages/notifs.md)
* [State Message](../messages/state.md)
* [Status Objects](../messages/status.md)
