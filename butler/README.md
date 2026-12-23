# Butler (UDMI Mapping & Data Ingestion Service)

**Butler** is a unified Python service and CLI tool in the UDMI support ecosystem. It provides three major functions:
1. **Device Discovery & Mapping**: Dispatches discovery scans across BACnet, IPv4, and Vendor networks, correlates discovered device addresses with site models, and publishes model diff updates.
2. **Database Ingestion Service**: Subscribes to UDMI telemetry and state streams (over MQTT / PubSub or stdin JSON streams) and persists structured records into PostgreSQL and InfluxDB.
3. **Decoupled Bulk Upload Worker (`uploads/<subFolder>/<subSetKey>`)**: Receives chunked device-to-cloud transfers (such as `uploads/discovery/<scan>` PCAP traces) via a stateless 1-PUT/chunk GCS ingest stage and an asynchronous or CLI-driven finalization stage, plus bounded local archive mode for standalone deployments.

---

## Architecture Overview

```mermaid
graph TD
    subgraph UDMI Ingestion Pipeline
        SRC["UDMI Stream (MQTT Broker / Stdin)"] --> SVC["ButlerService (service.py)"]
        SVC --> DISP["MessageDispatcher (dispatcher.py)"]
        DISP --> H_RAW["RawFallbackHandler"]
        DISP --> H_PT["PointsetEventsHandler"]
        DISP --> H_ST["PointStateHandler / SystemStateHandler"]
        DISP --> H_OTH["Discovery / Validation / Alarms / Metadata"]
        
        H_RAW --> PG[("PostgreSQL (udmi_messages)")]
        H_PT --> INF[("InfluxDB (point_value)")]
        H_ST --> PG_SPEC[("PostgreSQL (udmi_* state tables)")]
        H_OTH --> PG_SPEC
    end

    subgraph Discovery & Mapping Pipeline
        DISC_CMD["butler discover"] --> DISC["Discovery (discovery.py)"]
        DISC --> MQTT_PUB["MQTT Topic (/uufi/r/.../c/config/discovery)"]
        MAP_CMD["butler map"] --> MAP["Mapping (mapping.py)"]
        PG --> MAP
        MAP --> SITE_MOD["Site Model (metadata.json / extras)"]
        MAP --> MODEL_PUB["MQTT Topic (/uufi/r/.../c/model/system)"]
    end
```

---

## Directory Structure

```
butler/
├── bin/
│   └── butler              # CLI executable wrapper
├── src/
│   ├── connection.py       # MQTT connection & token generation
│   ├── discovery.py        # Discovery config generator & publisher
│   ├── mapping.py          # Discovery event parser & model diff merger
│   ├── service.py          # Butler ingestion service
│   ├── dispatcher.py       # Message router & handler registry
│   ├── topic.py            # Structural MQTT topic parser
│   ├── upload_worker.py    # Lightweight Pub/Sub worker (upload ingest & finalizer)
│   └── handlers/           # Specialized database & upload handlers
│       ├── base.py
│       ├── pointset_events.py
│       ├── point_state.py
│       ├── system_state.py
│       ├── discovery.py
│       ├── validation.py
│       ├── alarms.py
│       ├── metadata.py
│       ├── raw_fallback.py
│       ├── upload_ingest.py    # Stage 1 stateless 1-PUT/chunk ingest & local archive
│       └── upload_finalizer.py # Stage 2 async/CLI GCS finalizer & PCAP adapter
├── tests/                  # Unit and integration test suites
│   ├── test_dispatcher.py
│   └── test_handlers.py
├── SCHEMAS.md              # Database schemas (PostgreSQL & InfluxDB)
└── README.md
```

---

## CLI Usage

### 1. Ingestion Service (Daemon & Stdin)

Run as standalone ingestion daemon connecting to MQTT:
```bash
bin/butler sites/udmi_site_model //mqtt/localhost:46432
```

Start/stop as background daemon via `bin/start_butler`:
```bash
bin/start_butler sites/udmi_site_model //mqtt/localhost:46432
bin/start_butler stop
```

Stream messages from stdin:
```bash
cat messages.jsonl | bin/butler --stdin
bin/pull_files tests/traces/simple | bin/butler --stdin --always-save-raw
```

### 2. Discovery & Mapping

Trigger device discovery for a gateway:
```bash
bin/mapper sites/udmi_site_model //mqtt/localhost:46432 GAT-1 discover bacnet
```

Execute mapping reconciliation against database discovery events:
```bash
bin/mapper sites/udmi_site_model //mqtt/localhost:46432 GAT-1 map
```

### 3. Decoupled Bulk Upload Worker (`uploads/<subFolder>/<subSetKey>`)

Butler implements a lock-free two-stage pipeline for UDMI `uploads`:

* **Stage 1 — Stateless Upload Ingest (`--upload-only`)**: Consumes chunk messages from Cloud Pub/Sub and performs a single conditional GCS write (`if_generation_match=0`) per chunk or terminal marker (`staging/<subFolder>/<site>/<device>/<subSetKey>/<generation>/chunks/<seq>.bin`, `_eof.json`, or `_abort.json`) with zero reads and zero locks on the happy path. Identical redeliveries (HTTP 412 with matching bytes) are ACKed idempotently; corrupt or conflicting frames raise `UploadIntegrityError` and are ACKed and logged instead of poison-looping.
* **Stage 2 — Decoupled Finalizer (`--upload-finalizer` or `--finalize-uploads`)**: Triggered asynchronously by GCS `OBJECT_FINALIZE` Pub/Sub notifications on `_eof.json`/`_abort.json` (or via a one-shot CLI sweep). Verifies contiguous chunks `1..N`, composes up to 1,024 chunks hierarchically (32-way `Blob.compose()`) or streams with inline SHA-256 above 1,024 chunks, checks the full SHA-256 digest, promotes atomically via `Blob.rewrite(..., if_generation_match=0)` (`.pcap` for `discovery`, `.bin` generic fallback), optionally records `udmi_pcap_captures` in PostgreSQL (`--enable-postgres`), and batch-deletes staging objects. If `_eof.json` arrives ahead of an in-flight chunk, the finalizer raises retryable `IncompleteUploadError` until `--incomplete-grace-sec` (default `300`, or `BUTLER_UPLOAD_INCOMPLETE_GRACE_SEC`) elapses, after which it records `FAILED`, cleans staging, and ACKs cleanly.

Run Stage 1 ingest worker (no PostgreSQL or InfluxDB drivers required):
```bash
butler/bin/butler --upload-only \
  --subscription projects/my-project/subscriptions/udmi-uploads-ingest \
  --gcs-bucket my-udmi-uploads-bucket
```

Run Stage 2 Pub/Sub finalizer subscribed to GCS `OBJECT_FINALIZE` notifications:
```bash
butler/bin/butler --upload-finalizer \
  --subscription projects/my-project/subscriptions/udmi-uploads-finalize \
  --gcs-bucket my-udmi-uploads-bucket \
  --incomplete-grace-sec 300 \
  --enable-postgres
```

Configure the GCS bucket notification with an `OBJECT_FINALIZE` event filter scoped to `staging/`, and attach exponential retry backoff plus a Dead Letter Topic (DLT) on the finalizer Pub/Sub subscription:
```bash
gcloud storage buckets notifications create gs://my-udmi-uploads-bucket \
  --topic=udmi-uploads-finalize \
  --event-types=OBJECT_FINALIZE \
  --object-prefix=staging/

gcloud pubsub subscriptions create udmi-uploads-finalize \
  --topic=udmi-uploads-finalize \
  --min-retry-delay=10s \
  --max-retry-delay=600s \
  --dead-letter-topic=udmi-uploads-finalize-dlt \
  --max-delivery-attempts=10
```

Run Stage 2 one-shot CLI sweep (for cron/batch finalization or manual recovery):
```bash
butler/bin/butler --finalize-uploads \
  --gcs-bucket my-udmi-uploads-bucket \
  --enable-postgres
```

Run local `ButlerService` with bounded local archive reassembly (no GCS required):
```bash
butler/bin/butler sites/udmi_site_model //mqtt/localhost:18833 --archive-dir /var/lib/udmi/uploads
```

#### GCS Object Lifecycle Rule (Abandoned Upload Cleanup)

Abandoned transfers that never emit `_eof.json` or `_abort.json` (or stray late chunks arriving after finalization) are reaped declaratively by a 1-day GCS Object Lifecycle rule scoped strictly to `staging/`.

With `gcloud` (`lifecycle.json`):
```json
{
  "lifecycle": {
    "rule": [
      {
        "action": { "type": "Delete" },
        "condition": {
          "age": 1,
          "matchesPrefix": ["staging/"]
        }
      }
    ]
  }
}
```
```bash
gcloud storage buckets update gs://my-udmi-uploads-bucket --lifecycle-file=lifecycle.json
```

With Terraform:
```hcl
resource "google_storage_bucket" "udmi_uploads" {
  name     = "my-udmi-uploads-bucket"
  location = "US"

  lifecycle_rule {
    action {
      type = "Delete"
    }
    condition {
      age            = 1
      matches_prefix = ["staging/"]
    }
  }
}
```

*(If `--gcs-prefix <prefix>` is configured, scope `matchesPrefix` / `matches_prefix` to `["<prefix>/staging/"]`.)*

#### Zanzara `bridge/uploads/` Rollout Ordering

When enabling chunked uploads on a Zanzara MQTT-to-Pub/Sub bridge deployment, apply changes in this order so no upload messages accumulate without an active consumer:

1. Provision the GCS bucket with the 1-day `staging/` lifecycle rule and configure a GCS `OBJECT_FINALIZE` notification to the finalizer Pub/Sub topic.
2. Deploy Butler Stage 1 (`--upload-only`) and Stage 2 (`--upload-finalizer`) workers and verify health and IAM permissions (`roles/storage.objectUser` on the bucket, `roles/pubsub.subscriber` on their subscriptions).
3. Enable the Zanzara `bridge/uploads/` Pub/Sub forwarding route last so live device `uploads/#` traffic flows immediately into an active ingest and finalization pipeline.

---

## Testing

Run unit and integration tests:
```bash
bin/test_butler
```
