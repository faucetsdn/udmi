[**UDMI**](../../) / [**Docs**](../) / [**Specs**](./) / [Gateway](#)

# Device Gateway

The _gateway_ functionality is used for systems that have legacy, heritage,
or traditional devices that do not communicate directly to the cloud using
a MQTT/UDMI connection. For example, an older [BACnet](http://www.bacnet.org/)
based system could use a gateway to translate on-prem communications into UDMI.

Conceptually, there are two types of
entities involved: the _gateway device_, and the _proxied device_. Both of
these are 'devices' in the sense that they have an entry in a cloud registry
and have device-level UDMI data, but they have fundamentally different roles.

## Gateway Operation

There are two modes for gateway operation: _implicit_ and _explicit_.

In the _explicit_ mode, the gateway functionality is configured dynamically through
gateway _config_ messages, which tell it the local devices it should proxy for.

In the _implicit_ gateway configuration, the gateway will be directly
configured to proxy a set of devices, essentially ignoring any gateway
information in the associated _config_ block.

The general sequence of events for gateway operation is:
1. Optional metadata specifies configuration parameters that should be used
at install time to properly (manually) setup the device.
2. (_explicit_ only) On startup, the gateway connects to the cloud and receives
a configuration block that details which _proxy devices_ the gateway should proxy for.
4. Gateway 'attaches' (Cloud IoT terminology) to the proxied devices,
receiving a configuration block for each proxied device. Any attach errors are
indicated in the gateway _status_ block and sent along as a _logentry_ event.
5. (_explicit_ only) The proxied device's _config_ block specifies any local
connection parameters for the proxied device, e.g. the BACnet device id.
6. The gateway proxies communication to/from the device, translating between
native (e.g. BACnet) communications and UDMI-based messages.

### config

[_Gateway Config Full Example_](../../tests/schemas/config/gateway.json)

The [🧬gateway block](../../gencode/docs/config.html#gateway) in the [config](../messages/config.md)
simply specifies the list of target proxy devices (`proxy_ids`). On a config update, the gateway is responsible
for handling any change in this list (added or removed devices). The details of proxied devices are
kept to a minimum here (IDs only) to avoid overflowing the allowed block size in cases where there
are a large number of devices.

When the gateway declares named local networks or domain suffixes in `metadata.localnet.networks`,
those entries (`family`, `addr`, `network`, and `adjunct`) are also delivered to the gateway in the
[🧬`localnet` block](../../gencode/docs/config.html#localnet) under `config.localnet.networks`.

### state

[_Gateway State Full Example_](../../tests/schemas/state/gateway.json)

Any attach errors, e.g. the gateway can not successfully attach to the target
device, should be reported in the [`gateway` _block_](../../gencode/docs/state.html#gateway) of the [state](../messages/state.md) message

A [_🧬logentry_](../../gencode/docs/events_system.html#logentries)) message should be used to detail
the nature of the problem. If the gateway can attach successfully, any other errors, e.g. the
inability to communicate with the device over the local network, should be indicated as part of the
proxy device status block.

#### Localnet Networks (`state.localnet.networks`)

When `config.localnet.networks` is configured on a gateway, the gateway **MUST** report a
corresponding [🧬`localnet.networks`](../../gencode/docs/state.html#localnet) map in `state`
with **strict 1:1 key correspondence** for every key present in `config.localnet.networks`
(and omit `state.localnet.networks` when `config.localnet.networks` is absent). Each entry uses
`state_localnet_family.json` (`addr` and `status`):

| Entry kind (`config.localnet.networks.<key>`) | `state.localnet.networks.<key>.addr` | `state.localnet.networks.<key>.status` |
| :--- | :--- | :--- |
| **Modbus serial bus** (`RTU`/`ASCII`) | Active serial device path (e.g., `"/dev/ttyUSB0"` or `"COM1"`), or omitted if port failed to open | Error `Entry` (`level >= 500`) if serial port open or configuration fails; omitted when operational |
| **Modbus TCP exact-host alias** (e.g., `localhost`) | Active or resolved target host address (e.g., `"127.0.0.1"` or resolved IP for an FQDN alias) | Error `Entry` (`level >= 500`) if target host cannot be resolved or reached; omitted when operational |
| **BACnet IP network** (e.g., `bacnet_1`) | Gateway's active BACnet device instance (e.g., `"19233"`), or omitted if not bound | Error `Entry` (`level >= 500`) if BACnet interface fails to initialize; omitted when operational |
| **BACnet MS/TP serial bus** (e.g., `bacnet_mstp_1`) | Active serial port path (e.g., `"/dev/ttyS0"`), or omitted if port failed to open | Error `Entry` (`level >= 500`) if MS/TP serial port fails to initialize; omitted when operational |
| **DNS suffix zone** (e.g., `.bms.site.local`) | Omitted (`{}` — suffix zones have no single interface address) | Error `Entry` (`level >= 500`) only if suffix configuration is invalid or unsupported; otherwise `{}` |
| **Unknown or unmanaged network key** | Omitted | **Required** error `Entry` (`level >= 500`) reporting that the configured network key is unknown or unmanaged by the gateway |

See [networks_only.json](../../tests/schemas/state_localnet/networks_only.json) for a minimal
`state.localnet.networks` example.

### telemetry

[Telemetry](../messages/event.md) from the gateway would primarily consist of standard messages,
which provide a running commentary about gateway operation. Specifically, if there is an error
attaching, then there should be appropriate logging to help diagnose the problem.

### metadata

[_Gateway Metadata Full Example_](../../tests/schemas/metadata/gateway.json)

The [🧬`gateway` block](../../gencode/docs/metadata.html#gateway) within the [metadata](metadata.md)
specifies any information necessary either for the initial (manual) configuration of the device or
ongoing validation of operation. E.g., if a gateway device has a unique MAC address used for local
communications, it would be indicated here.

Additionally, a gateway's [🧬`localnet.networks`](../../gencode/docs/metadata.html#localnet) map
declares the named local networks and leading-dot domain suffixes available to its proxied child
devices:
* **Single-label keys** (e.g., `modbus_rtu_1` or an exact-host alias such as `localhost`) match lowercase single-label `<addr>` authorities by exact string equality (`addr.equals(key)`). Bare single-label hostnames are not allowed. Each single-label entry is protocol-scoped (owned by one protocol `family`), must declare a known `family`, and must satisfy its network rules (for `modbus`, `adjunct.protocol` is required, and `TCP` entries must specify an explicit `addr`). Empty entries and unknown `family` values are rejected.
* **Leading-dot domain suffix keys** (e.g., `.google.com` or `.local`) match canonical lowercase multi-label FQDN `<addr>` authorities by longest strict suffix match (`addr.endsWith(key)`). If `family` is specified on a leading-dot entry, it must be `fqdn`.
* Each `metadata.localnet.networks` entry (including `family`, `addr`, `network`, and `adjunct`) is delivered to the gateway in `config.localnet.networks`.
* See [Family Providers](family_providers.md) for the complete `<addr>` classification and network-matching rules.

## Proxy Device Operation

Proxy devices are those that have a logical cloud device entry (in a registry),
and are associated (bound) to a particular gateway. On-prem, the device
itself talks a local protocol (e.g. BACnet), but does not have a direct
cloud connection.

### config

[_Proxy Device Full Config Example_](../../tests/schemas/config/proxy.json)

Proxy device [_config_](../messages/config.md) messages contain a
[🧬`gateway.target`](../../gencode/docs/config.html#gateway_target) block specifying
the information required by the gateway to contact the local device (for example, the
target protocol `family` and local device address such as a BACnet device ID). Based
on this, the gateway can communicate with the target device and proxy all other messages.
If `metadata.localnet` is also configured on the proxy device, the corresponding
[🧬`localnet` block](../../gencode/docs/config.html#localnet) is included in `config.localnet`.

Additionally, the gateway is responsible for proxying all other supported operations of the config
bundle. E.g., if a [_pointset_](../messages/pointset.md) has a
[🧬`set_value`](../../gencode/docs/config.html#pointset_points_pattern1_set_value)
parameter specified, the gateway would need to convert that into the local protocol
and trigger the required functionality.

### state

There is no gateway-specific [_state_](../messages/state.md) information, but similar to
[_config_](../messages/config.md) the gateway is responsible for proxying all relevant state from
the local device into the proxied device's state block. E.g., if the device is in an alarm state,
then the gateway would have to transform that from the local format into the appropriate UDMI
message.

### telemetry

[Telemetry](../messages/pointset.md#telemetry) is handled similarly, with the gateway responsible for
proxying data from local devices through to UDMI. In many cases, this would be translating specific
device points into a [_pointset_ message](../../tests/schemas/events_pointset/example.json).

### metadata

[_Proxy Device Full Metadata Example_](../../tests/schemas/metadata/proxy.json)

The [🧬`localnet` block](../../gencode/docs/metadata.html#localnet) within the [metadata](metadata.md)
describes a device's local network topology and parameters—including optional protocol address
`families`, an upstream physical `parent` connection (such as a `hardwired` controller link where
no fieldbus protocol address applies), and/or named local `networks`. This information is used for
initial programming, validation, and config generation (generating `config.localnet` when
`families` or `networks` is specified); the gateway implementation itself does not directly consume
this metadata block.
