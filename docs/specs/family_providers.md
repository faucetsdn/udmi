[**UDMI**](../../) / [**Docs**](../) / [**Specs**](./) / [Family Providers](#)

# Family Provider URL Generation Specification

UDMI abstracts various fieldbus protocols (such as BACnet, Modbus, IP, etc.) through its `FamilyProvider` interface. A `FamilyProvider` is responsible for translating local protocol-specific addressing and metadata into standardized, globally unique Uniform Resource Locators (URLs) and vice-versa. 

These URLs provide a protocol-agnostic, structured path for identifying devices and data points:
`<family>://<addr>[/<unitid>]/<ref>`

This document details how a complete `FamilyProvider` URL is generated and resolved based on a device's metadata specification and how validation constraints enforce these rules.

---

## Core URL Structure

Every generated URL consists of three primary logical components (plus an optional `unitid` segment for protocols such as Modbus):

| Component | Description | Mapping to Metadata | Example |
| :--- | :--- | :--- | :--- |
| **`family`** | The protocol/address family. | `gateway.target.family` | `bacnet` or `modbus` |
| **`addr`** | The physical device address, host, or named `localnet.networks` key on that family (without `/` or `:port`). | `gateway.target.addr` or `localnet.families.<family>.addr` | `1234` or `modbus_rtu_1` |
| **`unitid`** | (Optional) The slave unit ID for protocols like Modbus. | `gateway.target.unitid` or `localnet.families.<family>.unitid` | `2` |
| **`ref`** | The relative reference identifier of the data point. | `pointset.points.<point_name>.ref` | `AV/1` or `1/101?type=BOOLEAN` |

---

## URL Assembly Mechanics

The configuration manager uses a dynamic fallback strategy to resolve these components.

### 1. Device Address (`device`) and Unit ID (`unitid`) Selection
The local device address `device` can be defined in one of two places, but **not both** (defining both raises a validation error):
- **Localnet Override**: `metadata.localnet.families.<family>.addr`
- **Gateway Target**: `metadata.gateway.target.addr`

The effective device address is resolved as:
`device_address = metadata.localnet.families.<family>.addr != null ? localnet.families.<family>.addr : gateway.target.addr`

Both `localnet.families.<family>.addr` and `gateway.target.addr` are validated standalone via the family provider's `validateAddr` rule (no `/` path separators and no `:port` suffixes).

Similarly, when a protocol uses a slave `unitid` (such as Modbus), it can be defined in `metadata.localnet.families.<family>.unitid` or `metadata.gateway.target.unitid`, but **not both**, and is delivered to the gateway in `config.gateway.target.unitid`:
`unit_id = metadata.localnet.families.<family>.unitid != null ? localnet.families.<family>.unitid : gateway.target.unitid`

#### Address Authority Classification & Gateway `localnet.networks` Matching
Port stripping is delegated to the URL scheme's `FamilyProvider.validatePort` (for example, `ether` does not support ports, so colons in a MAC address such as `ether://12:72:9f:28:0a:9b` are preserved as part of the address; `ipv6` only treats `:` immediately following `]` as a port). Families that do not participate in gateway network lookup (`vendor` and `iot`) bypass `localnet.networks` matching. For participating families, the non-port `<addr>` authority component is validated under one of three mutually exclusive syntactic forms:

1. **Self-Routed Literal** (e.g., IPv4 `192.168.1.1`, canonical bracketed IPv6 `[2001:db8::1]`, Ethernet MAC `12:72:9f:28:0a:9b`, or BACnet device instance `1234`):
   * Validated directly against the protocol family's address format.
   * Does not require an entry in the parent gateway's `localnet.networks` map.
2. **Single-Label Identifier** (no `.`, matching `^[a-z][a-z0-9]*(?:[_-][a-z0-9]+)*$`, e.g., `modbus_rtu_1`, `localhost`):
   * Represents a named `localnet.networks` key (such as a serial/fieldbus network or an explicit exact-host alias). Bare, unqualified single-label hostnames and mDNS short names are **not** allowed; hostnames must be multi-label FQDNs (for example `panel-a.local`). If an alias such as `localhost` is needed, its `localnet.networks` entry must specify the exact target host in `addr` (such as `127.0.0.1`).
   * Single-label entries are **protocol-scoped**: each key is owned by the single protocol `family` declared in its entry and is not shared across protocol families. If two protocols must reach the same host, use an IP literal, a multi-label FQDN under a shared leading-dot suffix, or distinct single-label alias keys (one per protocol family).
   * When validated in a site model under a parent gateway (`gateway.gateway_id`), requires an **exact key match** in the gateway's `metadata.localnet.networks` map (`addr.equals(key)`). The matched entry must declare a known `family` and satisfy that family's network model rules; empty entries and unknown `family` values are rejected.
3. **Canonical Multi-Label FQDN** (contains `.`, lowercase RFC 1123 labels ending in a valid public or private TLD such as `.com`, `.goog`, `.local`, `.lan`, with **no trailing dot**, e.g., `foo.google.com` or `sensor-1.local`):
   * Validated via `FqdnFamilyProvider` (trailing root dots such as `foo.google.com.` are rejected to enforce a single canonical representation).
   * When validated in a site model under a parent gateway, requires a **strict suffix match** against a leading-dot domain key in the gateway's `metadata.localnet.networks` map (e.g., `".google.com"` or `".local"`).

Across all non-literal `<addr>` authorities, gateway network resolution evaluates the following predicate over the keys `key` of the parent gateway's `localnet.networks` map:

```java
key.startsWith(".") ? addr.endsWith(key) : addr.equals(key)
```

When multiple keys match (for example, both `.local` and `.bms.local` match `plc.bms.local`), the **longest matching key** is selected deterministically. Because every domain suffix key starts with `.` and valid `<addr>` values never start or end with `.`, `addr.endsWith(key)` inherently enforces DNS label boundaries (`foo.google.com` and `a.b.google.com` match `.google.com`, whereas `badgoogle.com` and apex `google.com` do not). Leading-dot suffix entries allow `family` to be omitted, or set to `"fqdn"` (any other or unknown `family` is rejected), so a single domain suffix entry covers all FQDN-addressed protocols on that gateway. Single-label entries always require a known `family` and are validated against the matched entry's provider rules.

#### `localnet.networks` Entry Kinds

| Entry Kind | Key Form | `family` | `addr` | `network` | `adjunct` |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **DNS suffix zone** | Leading-dot suffix (e.g., `.bms.local`) | Optional; must be `fqdn` if set | Unused | Unused | Disallowed |
| **Modbus serial bus** | Single-label key (e.g., `modbus_rtu_1`) | Required: `modbus` | Unused | Unused | Required: `protocol` (`RTU` or `ASCII`), `device`, `baud`, `parity`, `data_bits`, `stop_bits` |
| **Modbus TCP exact-host alias** | Single-label key (e.g., `localhost`) | Required: `modbus` | Required: IPv4, canonical IPv6, or lowercase FQDN | Unused | Required: `protocol` (`TCP`); serial keys disallowed |
| **BACnet network (default / IP)** | Single-label key (e.g., `bacnet_1`) | Required: `bacnet` | Optional: gateway device instance (`1`–`4194303`) | Optional: BACnet network number (`1`–`65534`) | Optional; if set, `protocol: "IP"` (serial keys and `mac` disallowed) |
| **BACnet MS/TP serial bus** | Single-label key (e.g., `bacnet_mstp_1`) | Required: `bacnet` | Optional: gateway device instance (`1`–`4194303`) | Optional: BACnet network number (`1`–`65534`) | Required: `protocol` (`MSTP`), `device`, `baud`, `parity`, `data_bits`, `stop_bits`; optional `mac` (`0`–`127`) |

### 2. URL Combination Logic
If `point_ref` already contains `://`, it is treated as a complete absolute URL and used directly. Otherwise, `gateway.target` (with optional `localnet.families.<family>` for `addr` and `unitid`) supplies a **contiguous prefix** of `<family>://<addr>[/<unitid>]/<point_ref>`, and `point_ref` supplies the remaining suffix:

| Factored prefix in `gateway.target` (or `localnet.families.<family>`) | `point_ref` format | Resulting URL |
| :--- | :--- | :--- |
| **None** (Multi-Family) | `<family>://<addr>[/<unitid>]/<ref>` | `point_ref` (absolute) |
| **`family` only** (Multi-Address, single protocol) | `<addr>[/<unitid>]/<ref>` | `family + "://" + point_ref` |
| **`family` + `addr`** | `[<unitid>/]<ref>` | `family + "://" + device_address + "/" + point_ref` |
| **`family` + `addr` + `unitid`** | `<ref>` | `family + "://" + device_address + "/" + unit_id + "/" + point_ref` |

Specifying `unitid` without `addr` is invalid (unless `"vendor_ref": true` is set), because prefix levels cannot be skipped. Gateways consuming `config.gateway.target` and `config.pointset.points.<point_name>.ref` apply the same prefix-combination rule.

### 3. Normalized URL Output (`url`)
During normalization, the `registrar` tool compiles the fully resolved URL for each data point and writes it to the generated `metadata_norm.json` file inside the `pointset.points.<point_name>.url` field. If there is doubt about how the configuration resolves (including fallback behaviors or relative-to-absolute expansions), the generated `metadata_norm.json` file can be checked to see the exact URLs that were generated.

#### Example Generated Point Snippet
```json
{
  "pointset": {
    "points": {
      "fan_run_status": {
        "ref": "BI/1",
        "url": "bacnet://1234/BI/1"
      }
    }
  }
}
```

---

## Validation Constraints & Patterns

Because the validator assembles relative point references by prepending the configured `gateway.target` prefix (`family`, optional `addr`, optional `unitid`), the structure of the metadata determines which components each point's `ref` must supply.

### Pattern A: Combined Style (Target + Relative Reference)
In this pattern, a shared device/gateway target definition provides the default protocol family and target address (plus optional `unitid`) for the device. The individual point definitions specify only their relative references.

When `gateway.target.family` is set without `addr`, each point supplies `<addr>[/<unitid>]/<ref>` (see *Multi-Address Devices* below).

#### Example JSON Metadata
```json
{
  "gateway": {
    "target": {
      "family": "bacnet",
      "addr": "1234"
    }
  },
  "pointset": {
    "points": {
      "fan_run_status": {
        "ref": "BI/1"
      },
      "supply_air_temp": {
        "ref": "AV/2"
      }
    }
  }
}
```
**Generated & Validated URLs:**
* `fan_run_status`: `bacnet://1234/BI/1`
* `supply_air_temp`: `bacnet://1234/AV/2`

---

### Pattern B: Ref-Only Style (Absolute / Self-Contained)
In this pattern, each individual point defines its full, absolute URL directly within its `ref` field. 

Because the point references contain a protocol scheme (i.e., they contain `://`), they bypass the default fallback combination logic. Instead of prepending the default gateway target family and target address, the system preserves the absolute reference as the fully qualified URL.

Each absolute reference is validated under the concrete protocol family provider matching its prefix (e.g., `bacnet://` is strictly validated under the `bacnet` family provider, and `modbus://` is validated under the `modbus` family provider). Therefore, omitting the `gateway.target.family` does not prevent or bypass validation for absolute URLs; they are always validated against the protocol scheme specified in their `ref` field.

> **Note:** Strict protocol validation for absolute URLs can be completely disabled by setting `"vendor_ref": true` under `gateway.target` in your metadata. When active, this flag tells the system to bypass all protocol-level validation checks.

#### Example JSON Metadata (Ref-Only Style)
```json
{
  "gateway": {
    "gateway_id": "LTGW-123"
  },
  "pointset": {
    "points": {
      "fan_run_status": {
        "ref": "bacnet://1234/BI/1"
      },
      "supply_air_temp": {
        "ref": "bacnet://1234/AV/2"
      }
    }
  }
}
```
**Generated & Validated URLs:**
* `fan_run_status`: `bacnet://1234/BI/1` (Validated under `"bacnet"` due to the `bacnet://` prefix)
* `supply_air_temp`: `bacnet://1234/AV/2` (Validated under `"bacnet"` due to the `bacnet://` prefix)

---

## Protocol-Specific Concrete Examples

The URL syntax for different address families is defined by their respective `FamilyProvider` implementations. Please refer to protocol-specific documentation (such as [bacnet.md](bacnet.md) and [modbus.md](modbus.md)) for detailed, exhaustive specifications of their reference formats and parameters.

### 1. BACnet Family (`bacnet`)
An address family representing BACnet devices and objects.
* **Combined Example:**
  * **Gateway Target Family**: `bacnet`
  * **Gateway Target Addr**: `1234`
  * **Point Ref**: `AV/100#present_value`
  * **Resulting URL**: `bacnet://1234/AV/100#present_value`

---

### 2. Modbus Family (`modbus`)
An address family representing Modbus registers.
* **Combined Example:**
  * **Gateway Target Family**: `modbus`
  * **Gateway Target Addr**: `modbus_rtu_1`
  * **Gateway Target Unit ID**: `2`
  * **Point Ref**: `3/40005?type=UINT32&worder=LWF&scale=0.01`
  * **Resulting URL**: `modbus://modbus_rtu_1/2/3/40005?type=UINT32&worder=LWF&scale=0.01`

---

## Advanced Deployment Topologies

Prefix factoring and absolute references enable advanced topologies where one logical UDMI "device" maps to multiple physical fieldbus targets or multiple protocols:

* **Multi-Address Devices (Single Protocol):** Set `gateway.target.family` and omit `addr` (and `unitid`) so the shared protocol family is not repeated on every point; each point's `ref` supplies `<addr>[/<unitid>]/<ref>`.
* **Multi-Family Devices (Mixed Protocols):** Omit `gateway.target.family` (or leave it empty); every point specifies its full, absolute URL (`<family>://...`) explicitly in its `ref` field.

### A. Multi-Address Devices (Single Protocol)
A multi-address device represents a single logical UDMI device whose points physically reside on different physical devices on the same local fieldbus network (e.g. multiple distinct BACnet devices).

#### Multi-Address Device Metadata Example
In the example below, `point_a` resides on BACnet device `1234`, while `point_b` physically resides on BACnet device `5678`. Factoring `"family": "bacnet"` into `gateway.target` avoids repeating `bacnet://` on every point.

```json
{
  "gateway": {
    "gateway_id": "LTGW-123",
    "target": {
      "family": "bacnet"
    }
  },
  "pointset": {
    "points": {
      "point_a": {
        "ref": "1234/AV/1"
      },
      "point_b": {
        "ref": "5678/AV/1"
      }
    }
  }
}
```
**Generated & Validated URLs:**
* `point_a`: `bacnet://1234/AV/1`
* `point_b`: `bacnet://5678/AV/1`

---

### B. Multi-Family Devices (Mixed Protocols)
A multi-family device represents a single logical UDMI device composed of points spanning different physical networks and entirely different protocol families (e.g., a combined Modbus and BACnet device).

#### Multi-Family Device Metadata Example
In the example below, the device collects data from a BACnet device (`1234`) and a Modbus device connected to the serial network `modbus_rtu_1`.

```json
{
  "gateway": {
    "gateway_id": "LTGW-123"
  },
  "pointset": {
    "points": {
      "room_temperature": {
        "ref": "bacnet://1234/AI/1"
      },
      "fan_power": {
        "ref": "modbus://modbus_rtu_1/2/3/40001/1?type=INT16"
      }
    }
  }
}
```
**Generated & Validated URLs:**
* `room_temperature`: `bacnet://1234/AI/1` (Validated under `"bacnet"` due to the `bacnet://` prefix)
* `fan_power`: `modbus://modbus_rtu_1/2/3/40001/1?type=INT16` (Validated under `"modbus"` due to the `modbus://` prefix)
