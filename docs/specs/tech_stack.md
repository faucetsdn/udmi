[**UDMI**](../../) / [**Docs**](../) / [**Specs**](./) / [Tech Stack](#)

# UDMI Technology Stack

The complete UDMI specification (super set of the base schema), specifies a complete
technology stack for compliant IoT devices.

# Core Requirements

* MQTT broker or bridge
  * Available with a local setup using the standard `mosquitto`
  * Cloud-based solutions such as [ClearBlade IoT Core](https://www.clearblade.com/iot-core/)
  * Anything else that works... (it's OSS so go crazy!)
* Utilizes the MQTT Topic table listed below (can be customized)
* JSON encoding following the core schema definition, specifying the semantic structure of the data.

# MQTT Topic Suffix Table

| Type      | Category  | subFolder | MQTT Topic Suffix                                | Schema File            |
| --------- | --------- | --------- | ------------------------------------------------ | ---------------------- |
| state     | state     | _n/a_     | `{topic_prefix}/state`                           | state.json             |
| config    | config    | _n/a_     | `{topic_prefix}/config`                          | config.json            |
| pointset  | event     | pointset  | `{topic_prefix}/events/pointset`                 | pointset.json          |
| system    | event     | system    | `{topic_prefix}/events/system`                   | system.json            |
| discovery | uploads   | discovery | `{topic_prefix}/uploads/discovery/<subSetKey>`   | uploads_discovery.json |
| blobset   | downloads | blobset   | `{topic_prefix}/downloads/blobset/<subSetKey>`   | downloads_blobset.json |

For many implementations the full topic would be `/devices/{device_id}/{suffix}`

# Backend Systems

Any backend system should adhere to the following guidelines:
* All messages to/from the devices should conform to the UDMI schema payloads (pass validation).
* All exchanges with the devices should go through a PubSub topic:
  * The _state_ and _events_ messages are published to a topic configured through the IoT Core registry.
  * If necessary, any _config_ or _command_ messages should go through a PubSub topic, and then converted to the requisite Cloud IoT
  config write using a simple cloud function.

A config push can be tested with something like:

```
gcloud pubsub topics publish target \
    --attribute subFolder=config,deviceId=AHU-1,projectId=bos-daq-testing,cloudRegion=us-central1,deviceRegistryId=registrar_test \
    --message '{"version": 1, "timestamp": "2019-01-17T14:02:29.364Z"}'
```

The reason for the redirection of any data through a PubSub topic is so that the Cloud IoT registry, if necessary,
can be housed in a different cloud project from the backend applications.

### System Interfaces

This document details the administrative-facing **[Internal Tools (Reflector)](tech_stack.md)** interface, which represents one of three core system interfaces into the UDMIS ecosystem:
*   **[Devices (UDMI proper)](compliance.md):** Edge-side device-to-system interface used by physical or simulated on-premise hardware to report telemetry streams (`events`) and dynamically receive or acknowledge operational `config`.
*   **[Internal Tools (Reflector)](tech_stack.md):** Administrative database-to-system interface used by backend registration and synchronization tooling (such as `registrar`) to manage site models, provision cryptographic keys, and reconcile device records.
*   **[Applications (UUFI)](uufi.md):** App-to-system messaging interface used by external applications, dashboards, and operators to query system state, update model specifications, and command devices.

### Internal Control Channels vs Device Topics

When running a local broker setup or utilizing the UDMI Server (UDMIS) infrastructure, you may observe two distinct but related MQTT configuration topics. It is important to distinguish between communication bound for the edge device, and communication intended for internal backend orchestration.

*   **`{topic_prefix}/config`:** This is the standard, actual device configuration topic (Downlink). The physical or simulated IoT device subscribes to this topic. Once a configuration update is finalized, it is published here. The device receives the payload, parses it according to the schema, and updates its operational behavior.
*   **`{topic_prefix}/c/control/config/update`:** This is an internal control channel used by the UDMIS microservices. The `/c/` designator indicates a send channel, specifically for `control` flow. This topic is completely hidden from the edge device. When an operator or an automated service (such as a sequencer test) initiates a configuration change, the update is first sent to this internal channel. The UDMIS backend services intercept this message, validate and process the update, and subsequently publish the final, resolved configuration out to the actual device `config` topic.
