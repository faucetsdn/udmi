[**UDMI**](../../) / [**Docs**](../) / [**Guides**](./) / [Bridgehead and Device Cadre Testing](#)

# Bridgehead and Device Cadre Testing

## 1. Context and Test Scopes

Qualifying a UDMI building IoT device traditionally required cloud registries and manual installation of Java, Python, and system packages on each lab workstation, while testing only against the latest UDMI revision and evaluating a single device in isolation.

The **Device Cadre Test Architecture** replaces that workflow with version-tagged Docker containers (**Bridgehead**) running on an isolated test bench network. Lab operators and device vendors select a target UDMI release tag at runtime (or build directly from a local checkout) and obtain a reproducible local pass/fail qualification report without cloud dependencies.

Device verification is organized into two progressive scopes:

| Scope | Priority | Topology | Verification Coverage | Primary Users |
| :--- | :--- | :--- | :--- | :--- |
| **Single-device baseline** | `P0` | Workstation + 1 `DUT` (no `ATN`) | Schema conformance (`validator`), config/state sync, MQTT QoS 1 acknowledgments, telemetry intervals (`sequencer`) | Lab operators, device vendors |
| **Multi-device cadre** | `P1` | Workstation + 1 `DUT` + 1 or more `ATN` nodes | Local fieldbus discovery (`DUT` enumerates `ATN` points) and closed-loop writeback verification | Lab operators, device vendors |

### Key Terms and Scope Boundaries

- **DUT (Device Under Test):** The single candidate controller, sensor, or gateway undergoing UDMI compliance evaluation.
- **ATN (Ancillary Test Node):** A secondary node connected to Bridgehead over UDMI/MQTT for test stimulus and verification telemetry while interacting with the DUT over BACnet, Modbus, RS-485, or physical I/O. An ATN can be a standalone hardware device or a software node running on a laptop, single-board computer, or co-hosted container.
- **Out of scope:** Multi-DUT building-wide integration testing, automated root-cause diagnostics, vendor firmware remediation, and custom web interfaces beyond the built-in Management UI.

## 2. High-Level Architecture

All test traffic remains inside an isolated lab network. Candidate DUTs (and optional ATNs) connect to host port `8883` on the test workstation, where `MqttJwtProxy` terminates 1-way Server TLS, validates RS256/ES256 device JWTs against `etcd`, and forwards rewritten per-registry topics (`/r/<registry_id>/d/<device_id>/...`) to Mosquitto over internal mTLS on the Docker bridge network `udminet` (`192.168.99.0/24`).

```mermaid
flowchart TD
    subgraph ROW1["Tier 1: Lab Test Bench, Host Ingress (:8883) & Broker"]
        direction LR
        DUT(["Candidate DUT<br/>Device Under Test"])
        ATN(["Optional ATN (P1)<br/>Ancillary Test Node"])
        Proxy{{"MqttJwtProxy<br/>1-Way TLS :8883 + JWT"}}
        Mosq[["Mosquitto Broker<br/>dynsec ACLs (mTLS)"]]
        wpM_src((("MQTT<br/>Bus")))
        wpK_src((("Auth<br/>Keys")))

        DUT <-->|"BACnet / Modbus"| ATN
        DUT ==>|"TLS 8883 + JWT"| Proxy
        ATN -.->|"TLS 8883 + JWT"| Proxy
        Proxy ==>|"Internal mTLS + Rewrite"| Mosq
        Proxy -->|"Verify"| wpK_src
        Mosq ==> wpM_src
    end

    ROW1 ~~~ ROW2

    subgraph ROW2["Tier 2: Bridgehead Core (udminet 192.168.99.0/24) & Observability"]
        direction LR
        wpM_dst((("MQTT<br/>Bus")))
        wpK_dst((("Auth<br/>Keys")))
        Val[["Validator & Sequencer<br/>Schema & Compliance"]]
        UDMIS[["UDMIS + Management UI<br/>Controller (:8080)"]]
        Etcd[("etcd<br/>Auth Keys & State")]
        PG[("Postgres<br/>Records (:5432)")]
        Influx[("InfluxDB<br/>Metrics (:8086)")]
        Grafana(["Grafana<br/>Dashboards (:3000)"])

        wpM_dst <-->|"Test Traffic"| Val
        wpM_dst <==>|"Events & Config"| UDMIS
        wpK_dst --> Etcd
        UDMIS <-->|"Metadata"| Etcd
        UDMIS -->|"Records"| PG
        UDMIS -.->|"Metrics"| Influx
        Influx -.->|"Query"| Grafana
    end
```

Physical wiring depends on the fieldbus transport layer:

- **IP fieldbus protocols** (`BACnet/IP`, `Modbus TCP`) run across the shared isolated Ethernet switch alongside the workstation, DUT, and ATN.
- **Serial or hardware I/O** (`BACnet MS/TP` over RS-485, `Modbus RTU`, analog/binary I/O) uses a dedicated point-to-point connection directly between the DUT and the ATN.

### Container Stack Reference

All eight services are defined in [`bridgehead/docker-compose.yml`](../../bridgehead/docker-compose.yml):

| Container | Host Port | Image or Build Context | Role in Bridgehead | Persistent Host State |
| :--- | :--- | :--- | :--- | :--- |
| `proxy` | `8883` | `ghcr.io/faucetsdn/udmi/udmis` (`MqttJwtProxy`) | Terminates 1-way Server TLS; validates RS256/ES256 JWTs against `etcd`; forwards to `mosquitto:8883` over internal mTLS | Reads `bridgehead/var/mosquitto/certs/` or `PROXY_TLS_DIR` |
| `mosquitto` | Internal `8883` | `bridgehead/mosquitto` | Local MQTT broker enforcing `dynsec` ACLs; initializes persistent reflector CA via `bin/setup_ca` | `bridgehead/var/mosquitto/` |
| `etcd` | `2379` | `quay.io/coreos/etcd:v3.5.13` | Stores device registrations, public keys, gateway bindings, last config, and last state | `bridgehead/var/etcd/` |
| `udmis` | `8080` | `bridgehead/udmis` | Core UDMI service router and Management UI (`/bridgeheadManager/`) | Mounts site model and `bridgehead/var/tmp/` |
| `validator` | None | `bridgehead/validator` | Runs `bin/registrar`, real-time schema `validator`, and compliance `sequencer` | Writes reports to `<site_model>/out/` |
| `postgres` | Internal `5432` | `postgres:16-alpine` | Relational store backing `udmis` and `validator` tooling | Ephemeral container storage |
| `influxdb` | `8086` | `influxdb:2` | Time-series metrics store (`org: bridgehead`, `bucket: home`) | `bridgehead/var/influxdb-storage/` |
| `grafana` | `3000` | `grafana/grafana:12.3` | Bundled Bridgehead health dashboard and container alerting | Provisioned from `bridgehead/grafana/` |

### Authentication and TLS Architecture

- **1-way Server TLS + JWT ingress:** Devices authenticate with short-lived `RS256` or `ES256` JWTs in the MQTT `CONNECT` password rather than mutual-TLS client certificates. Hardware DUTs with non-exportable private keys only need their public key (`*_public.pem` or `*_cert.pem`) placed in the site model.
- **Persistent private CA (default, offline-ready):** On startup, `bin/setup_ca` creates `reflector/ca.crt` if missing and preserves any valid existing CA across container restarts, warm/cold resets, and `HOST_IP` changes. Only the server leaf certificate (`rsa_private.crt`) is re-signed when host IP SAN entries change, so DUTs only import `reflector/ca.crt` once. Explicit CA rotation requires `bin/setup_ca --force-ca`.
- **Optional bring-your-own (`BYO`) public TLS:** For devices with read-only public CA trust stores (such as standard Java `cacerts` or locked-down embedded firmware), Bridgehead can serve a publicly trusted certificate chain (`fullchain.pem` + `privkey.pem`, e.g. from Let's Encrypt via ACME `DNS-01`) on host port `8883` while keeping internal `udminet` communication isolated on the private reflector CA. `MqttJwtProxy` automatically hot-reloads renewed certificates from disk without a container restart.

## 3. End-to-End Test Execution Flows

The sequence below covers device registration, `P0` single-device baseline qualification, `P1` local fieldbus discovery, and `P1` closed-loop writeback verification.

```mermaid
sequenceDiagram
    autonumber
    participant Op as Lab Operator
    participant BH as Bridgehead Stack
    participant DUT as Candidate DUT
    participant ATN as ATN Node (P1)

    Note over Op,DUT: Phase 1: Registration & P0 Single-Device Baseline
    Op->>BH: bridgehead/bin/setup_device (seed etcd + dynsec)
    DUT->>BH: CONNECT (TLS 8883 + RS256/ES256 JWT)
    BH-->>DUT: CONNACK 0 (OK)
    Op->>BH: bridgehead/bin/sequencer (publish QoS 1 config)
    BH->>DUT: Deliver /devices/<DUT>/config
    DUT-->>BH: PUBACK + state & pointset telemetry
    BH-->>Op: Score schema conformance & P0 sequences

    Note over Op,ATN: Phase 2: P1 Local Device Discovery
    Op->>BH: Send discovery scan config
    BH->>DUT: Deliver scan schedule
    DUT->>ATN: Fieldbus scan (BACnet / Modbus)
    ATN-->>DUT: Return device ID & points
    DUT->>BH: Publish discovery events
    BH-->>Op: Verify ATN points listed

    Note over Op,ATN: Phase 3: P1 Closed-Loop Writeback
    Op->>BH: Send writeback config (target set_value)
    BH->>DUT: Deliver set_value
    DUT->>ATN: Drive physical I/O or fieldbus write
    ATN->>BH: Publish observed telemetry
    DUT->>BH: Publish updated pointset
    BH-->>Op: Write results.md, RESULT.log & JSON report
```

## 4. Test Bench Operational Guide

Run all commands from the root of the `udmi` repository as a standard non-root user.

### Prerequisites

- Docker Engine with the Docker Compose plugin (`docker compose`), with the current user added to the `docker` group so `docker info` succeeds without `sudo`.
- Host CLI utilities: `jq`, `openssl`, and `sponge` (from the `moreutils` package).
- A local UDMI site model directory (cloned via `bin/clone_model` into `sites/udmi_site_model`, or your own site model checkout).

### Step 1: Start Bridgehead Services

```bash
# Default: pulls latest public ghcr.io/faucetsdn/udmi/* images
bin/start_bridgehead sites/udmi_site_model

# Pin to a specific UDMI release tag (cold-reset before switching tags;
# requires a release tag that includes MqttJwtProxy support)
bin/start_bridgehead --version <release_tag> sites/udmi_site_model

# Build base images directly from the local udmi checkout
bin/start_bridgehead --local sites/udmi_site_model
```

On dual-interface workstations (external network plus isolated test bench switch), `bin/start_bridgehead` defaults `HOST_IP` to the first address returned by `hostname -I`. Verify `HOST_IP` in `bridgehead/.env` matches the test bench switch IP before onboarding devices (or override explicitly via `HOST_IP=<test_bench_ip> bin/start_bridgehead ...`).

If your DUT has a read-only public CA trust store and cannot import `reflector/ca.crt`, follow the [optional bring-your-own (`BYO`) public TLS steps in `bridgehead/README.md`](../../bridgehead/README.md) to configure the four `PROXY_*` variables (`PROXY_HOSTNAME`, `PROXY_TLS_DIR`, `PROXY_TLS_CERT_FILE`, and `PROXY_TLS_KEY_FILE`) before onboarding. When testing with `bin/pubber` against a `BYO` public-TLS Bridgehead, set `UDMI_PUBLIC_CA=1`.

### Step 2: Onboard and Configure the Candidate DUT

```bash
bridgehead/bin/setup_device <DEVICE_ID>
```

`setup_device` preserves existing hardware `*_public.pem`/`*_cert.pem` files (auto-generating a key pair from `cloud.auth_type` only if no keys exist), registers the device and any parent gateway in `etcd` and Mosquitto `dynsec`, writes `<site_model>/out/devices/<DEVICE_ID>/endpoint.json`, and prints the broker hostname/IP, port `8883`, client ID, JWT audience, and `reflector/ca.crt` path (omitted in `BYO` public TLS mode). Re-running `setup_device` after editing `metadata.json` is idempotent.

Configure the DUT with the printed broker settings, then verify clean JWT authentication:

```bash
docker logs proxy 2>&1 | grep "JWT authentication succeeded"
```

### Step 3: Run Compliance Tests with Sequencer

```bash
# Run the full applicable qualification suite (DEBUG logging & traces enabled by default)
bridgehead/bin/sequencer <DEVICE_ID>

# Run specific sequence tests with an explicit serial number check
bridgehead/bin/sequencer -s <SERIAL_NO> <DEVICE_ID> system_last_update valid_serial_no

# Include ALPHA stage sequences (-a) or run only ALPHA sequences (-x) with TRACE logging (-vv)
bridgehead/bin/sequencer -vv -a <DEVICE_ID> writeback
```

### Step 4: Inspect and Archive Reports

Sequencer writes reports directly into the host site model under `out/` with host file ownership restored automatically:

| Output Path (Under Site Model) | Contents |
| :--- | :--- |
| `out/devices/<DEVICE_ID>/results.md` | Human-readable Markdown qualification report |
| `out/devices/<DEVICE_ID>/RESULT.log` | Line-oriented pass/fail/skip summary per check |
| `out/sequencer_<DEVICE_ID>.json` | Machine-readable JSON summary of the full run |
| `out/devices/<DEVICE_ID>/tests/<TEST>/` | Per-test `sequence.log`, `sequence.md`, and MQTT `trace/` captures |

Re-running `sequencer` for the same device overwrites `results.md` and `sequencer_<DEVICE_ID>.json`. Archive those files to a separate directory before starting a follow-up run if you need run-by-run history.

### Step 5: Reset Between Runs or Shut Down

```bash
# Warm reset: clears etcd device state, retained MQTT /config messages, extras/, and out/
# Keeps containers running and preserves device keys, reflector CA, metadata.json, and .env
bridgehead/bin/reset

# Stop containers (non-destructive)
bin/stop_bridgehead

# Cold reset: stops containers, removes volumes/orphans, and wipes bridgehead/var/ without sudo
# Preserves bridgehead/.env and site model credentials
bin/stop_bridgehead --clean
```

After a warm reset, re-run `bridgehead/bin/setup_device <DEVICE_ID>` before testing the next device.

## 5. Diagnostics, Observability, and Troubleshooting

### Built-In Local Dashboards

- **Bridgehead Management UI:** `http://localhost:8080/bridgeheadManager/` (monitor broker connections, validator status, registration status, and trigger registrar/validator runs).
- **InfluxDB Data Explorer:** `http://localhost:8086` (org `bridgehead`, bucket `home`; credentials in `bridgehead/.env`).
- **Grafana:** `http://localhost:3000` (bundled `bridgehead` container health dashboard; credentials in `bridgehead/.env`).

### Common Issues and Fixes

| Symptom | Root Cause | Fix |
| :--- | :--- | :--- |
| `ghcr.io` image pull returns `denied` | Expired cached token in `~/.docker/config.json` (images are public) | Run `docker logout ghcr.io` once and retry |
| DUT fails TLS handshake or JWT auth | Wrong `HOST_IP` on dual-interface workstation, missing `reflector/ca.crt`, wrong public key, or DUT clock skew | Verify `HOST_IP` in `bridgehead/.env`, confirm DUT `NTP` clock time, and inspect `docker logs proxy` |
| Public `DNS` lookup returns empty on lab network (`BYO` TLS) | Router DNS rebinding protection blocks RFC 1918 LAN IP addresses from public DNS | Add a local DNS `A` record on the lab router mapping `PROXY_HOSTNAME` to `HOST_IP` |
| Port `8883` address already in use | Host `mosquitto` service is already listening on port `8883` | Stop the host broker before running `bin/start_bridgehead` |
| Permission denied on `docker.sock` | Current user is not a member of the `docker` group | Add user to `docker` group (`usermod -aG docker "$USER"`), log out, and log back in |
| `BYO` TLS startup validation fails | Only a subset of the four `PROXY_*` variables is set, or the leaf cert fails SAN, expiry, or private-key match | Set all four `PROXY_*` variables with a valid matching chain/key, or remove all four from `bridgehead/.env` |

## 6. Related Documentation

- [Bridgehead Container Environment Setup](../../bridgehead/README.md)
- [Device Testing with Sequencer](device_testing.md)
- [Sequencer Tool Reference](../tools/sequencer.md)
- [Validator Tool Reference](../tools/validator.md)
- [Registrar Tool Reference](../tools/registrar.md)
- [Discovery Specification](../specs/discovery.md)
- [Writeback Sequences](../specs/sequences/writeback.md)
- [Site Model Specification](../specs/site_model.md)
