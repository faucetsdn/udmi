[**UDMI**](../../) / [**Docs**](../) / [Messages](#)

# Messages

Messages are organized by _type_ and _folder_, which correspond to the transport aspect of the device
(_type_) and semantic meaning (_folder_).

## Message Folders

Each message has an associated sub block (sometimes called a _subFolder_) that indicates a semantic
scoping of the message or block:

- [pointset](pointset.md) messages deal with data point telemetry (e.g. temperature reading)
- [notifs](notifs.md) messages deal with notification and state transition events
- [system](system.md) messages handle system events such as rebooting, config processing, firmware, etc...

## Message Types

Message _types_ are divided into six high-level categories across three transport planes, which
define both the direction of message flow and the storage/routing treatment of the message:

* __Directionality__: Which direction the messages flow with respect to the device
  * __Uplink__: From the device to cloud, used to collect data from/about devices.
  * __Downlink__: From cloud to the device, used to control or provision devices.
* __Treatment__: How the message flows through the system and is stored by the transport layers
  * __Sticky__: Rate-limited, and persist in the system. If multiple messages are sent, only
  the last one is meaningful or maintained (intermediate messages may be proactively dropped by the system).
  There is only one 'sticky' blob of data for each device, shared by all blocks/folders.
  * __Stream__: Passed through the system with minimal on-the-way handling. If multiple messages are sent, all
  of them should make it through although any individual message may be lost in transit. Each 'stream'
  message has its own folder/block associated with it (not shared).
  * __Transfer__: Out-of-band bulk or ephemeral data-plane transfers framed by `config` and `state`,
  bypassing operational databases and fan-out topics (see [Uploads and Downloads](../specs/uploads_downloads.md)).

|         | __Uplink__  | __Downlink__  |
|---------|---------|-----------|
| __Sticky__  | _state_ | _config_  |
| __Stream__  | _events_ | _commands_ |
| __Transfer__ | _uploads_ | _downloads_ |

The properties and uses of the six types fall out from this accordingly:
* _state_: Sticky to the cloud information from the device, including information such as the overall
status of the device, and any errors or conditions from, e.g., writing points.
* _events_: The canonical streaming telemetry messages from the device, usually containing things
like temperature readings or system memory utilization.
* _config_: Ability to control the behavior of a device, e.g. for key rotation, writeback, etc...
* _commands_: Direct but transitory messages to a device, e.g. to perform diagnostic operations.
* _uploads_: Chunked device-to-cloud bulk transfers (e.g. packet capture traces) framed by
`config`/`state`.
* _downloads_: Ephemeral cloud-to-device delivery of secret-bearing blobs or credentials over
non-retained QoS 0 MQTT, framed by `config`/`state`.

Individual blocks (folders), such as _system_ or _pointset_ will have their own semantic uses for the various types.
See the individual block folder documentation to learn more about those aspects.

## Message Schemas

- [config](config.md) ([_🧬schema_](../../gencode/docs/config.html))
- [state](state.md) ([_🧬schema_](../../gencode/docs/config.html))
- [event](event.md)
  - [Pointset (telemetry)](pointset.md#telemetry) ([_🧬schema_](../../gencode/docs/events_pointset.html))
  - [Notifs (notifications)](notifs.md#telemetry) ([_🧬schema_](../../gencode/docs/events_notifs.html))
  - [System (logging, etc)](system.md) ([_🧬schema_](../../gencode/docs/events_system.html))
  - [Discovery](../specs/discovery.md) ([_🧬schema_](../../gencode/docs/events_discovery.html))
- [Uploads and Downloads](../specs/uploads_downloads.md)
  - Discovery Uploads ([_🧬schema_](../../gencode/docs/uploads_discovery.html))
  - Blobset Downloads ([_🧬schema_](../../gencode/docs/downloads_blobset.html))
- [envelope](envelope.md)

## MQTT Topics

MQTT topics described in [tech stack](../specs/tech_stack.md)
