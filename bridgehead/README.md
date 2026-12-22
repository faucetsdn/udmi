# Core UDMI Services Environment Set Up

This guide provides instructions for deploying the core UDMI services bundle. This bundle includes:
- MQTT JWT ingress proxy (`proxy`, host port `8883`: 1-way Server TLS + RS256/ES256 JWT, backed by `etcd` and Mosquitto `dynsec`)
- Mosquitto broker (`mosquitto`, internal `udminet` port `8883`: `dynsec` ACL enforcement)
- etcd server 
- udmis service 
- validator service (includes registrar tool)
- InfluxDB timeseries database
- Grafana visualisation tool
- Graphical UI

*Note: docker logs display file paths as seen inside the container. These are internal paths and do not match your local machine's file system. Files with local access exist via volume mapping; check your docker-compose.yml for the corresponding host path. Example: The common container path /root/site_model/ exists locally under bridgehead/udmi_site_model*

## Setting up the Docker environment

### Quick Start: Automated Setup using `bin/start_bridgehead` (Recommended)

The repository provides the `bin/start_bridgehead` helper script to automate prerequisite setup (creating host directories, generating missing X.509 reflector certificates, and creating `.env` configuration) before launching Docker Compose.

1. **Install docker engine:** Ensure Docker is installed and running on your system: `https://docs.docker.com/engine/install/`

2. **Install host CLI prerequisites:** `bin/start_bridgehead` requires `jq`, `openssl`, and `sponge` (from the `moreutils` package):
    ```bash
    # Debian / Ubuntu:
    sudo apt-get install -y jq openssl moreutils

    # macOS (Homebrew):
    brew install jq openssl moreutils

    # Alternatively, install all UDMI base dependencies on Debian/Ubuntu:
    sudo bin/setup_base
    ```

3. **Clone the default site model:**
    ```bash
    bin/clone_model
    
    # Alternatively, use `git clone https://github.com/faucetsdn/udmi_site_model.git` directly.
    ```

4. **Start Bridgehead Services:**
    ```bash
    # Standard start (using pre-built ghcr.io latest images):
    bin/start_bridgehead

    # Pin to a specific UDMI release tag (e.g., 1.5.6):
    bin/start_bridgehead --version 1.5.6 path/to/udmi_site_model

    # Local workspace build (builds images directly from local source code):
    bin/start_bridgehead --local

    # Specify a custom site model path:
    bin/start_bridgehead --local path/to/udmi_site_model
    ```

    *Note: When switching `--version` tags, run `bin/stop_bridgehead --clean` first to clear runtime state from the previous version.*

#### What `bin/start_bridgehead` Automates:
- Creates required host data directories under `bridgehead/var/`.
- Verifies site model availability. On Mosquitto startup, `bin/setup_ca` initializes missing reflector certificates (`ca.crt`, `rsa_private.crt`) and preserves any valid existing `reflector/ca.crt` across restarts, warm/cold resets, other UDMI tools, and `HOST_IP` changes (re-signing only `rsa_private.crt` under the existing CA when SANs change, and failing fast on an invalid existing CA unless rotated explicitly with `bin/setup_ca --force-ca`). To apply a new host IP, update `HOST_IP` in `bridgehead/.env` (or pass `HOST_IP=<new_ip> bin/start_bridgehead ...`) and restart Bridgehead so hardware DUTs only need to import `ca.crt` once.
- Generates a default `.env` configuration file with host IP detection and random tokens if `.env` does not already exist.
- Pulls missing base images (or validates/pulls the pinned `--version <tag>` images from `ghcr.io/faucetsdn/udmi/`), builds container images (including packaging `bridgeheadManager.war` inside the `udmis` image), launches all services via `docker compose`, and waits until the `udmis` service is initialized and ready.

---

### Manual Setup (Step-by-Step)

If you prefer to configure `.env` or build and run containers manually:

1. **Install docker engine:** Ensure Docker is installed and running on your system: `https://docs.docker.com/engine/install/`

2. **Navigate to bridgehead directory:** Open your terminal and change the directory to the `bridgehead/` directory:
    ```bash
    cd bridgehead
    ```

3. **Get default site model:** In your terminal, run `git clone https://github.com/faucetsdn/udmi_site_model.git`.

4. **Edit Environment Variables:** Copy the template `env.txt` to `.env` and open it in your chosen editor:
    ```bash
    cp env.txt .env
    ```
   1. AUTH_USER & AUTH_PASS: This client is configured to allow you to administer the dynamic security plugin only. It does not have access to publish messages to normal topics.
   2. SERV_USER & SERV_PASS: Service User.
   3. HOST_IP: This is required in order to allow connections to the broker externally from the docker compose environment. You can get your host ip address using: `hostname -I`.
   4. SITE_MODEL_PATH: Absolute or relative path to your cloned site model directory (e.g., `./udmi_site_model`).
   5. PROJECT_ID & CLOUD_REGION: Match your site model's `cloud_iot_config.json` (`project_id` defaults to `bridgehead` if unset; `cloud_region` is required, e.g. `us-central1`).
   6. PROXY_PASS: Shared internal password for UDMIS `use_password` / Mosquitto `dynsec` provisioning. Generate a random token using: `openssl rand -hex 16`.
   7. INFLUXDB_TOKEN: You can generate a random token using: `openssl rand -hex 32`.
   8. INFLUX_USER & INFLUX_PASSWORD: Credentials for accessing InfluxDB.
   9. GRAFANA_USER & GRAFANA_PASSWORD: Credentials for accessing Grafana.
   
5. **Deploy the service:** Execute the following command to build the custom images (if needed) and start the containers in detached mode.
    * **First time/after changes:** Run `docker compose up -d --build`
    * **Standard run:** Run `docker compose up -d`
    
    
6. **Confirm all containers are running:** Run `docker ps` in the terminal, you should see the following containers in any order:
   - validator
   - udmis
   - proxy
   - mosquitto
   - etcd
   - grafana
   - influxdb

## Tools

The UDMI tools should only be run after the udmis service has completed setup. You can confirm this by comparing your udmis output to the [sample udmis output](sample_outputs/udmis_output.md).

### Registrar

The following commands should be run in the same directory as the Docker Compose (`bridgehead/`).

In your terminal, execute `docker exec validator bin/registrar site_model/ //mqtt/mosquitto`. To confirm a successful execution, look at the [sample registrar output](sample_outputs/registrar_output.md)

### Pubber

The pubber tool will only have a successful output after the registrar tool has been executed. This is done by default in compose setup. 

#### Setup if running pubber on separate machine

Pubber requires access to the site model. There are 2 ways to get pubber setup with a working site model.

1. The quickest setup is to copy across the site model from the `bridgehead/` directory after setup as this will already have all the necessary keys. (alternatively, push the changes to your own repository and pull this on the external computer)

2. Manually create the necessary keys:  *Note: these instructions are assuming you are using the default udmi_site_model*
    - On your external computer, clone the udmi site model and udmi: `git clone https://github.com/faucetsdn/udmi_site_model.git`, `git clone https://github.com/faucetsdn/udmi.git`.
    - Export your docker compose host ip (the same one we set in the docker compose): `export HOST_IP=<YOUR_HOST_IP>`
    - Generate keys: `udmi/bin/keygen CA/<YOUR_HOST_IP> udmi_site_model/reflector` and `udmi/bin/keygen CERT/<YOUR_HOST_IP> udmi_site_model/reflector`.

#### Run tool

Start pubber container: `docker run -d --rm --name pubber -v $(realpath udmi_site_model):/root/site_model ghcr.io/faucetsdn/udmi/pubber:latest /bin/bash -c "tail -f /dev/null"`

Run pubber: `docker exec pubber bin/pubber site_model/ //jwt/<PROJECT_ID>@<YOUR_HOST_IP> AHU-22 123456`

Pubber is running successfully if there are no obvious error messages or retries. An **unsuccessful** run will retry multiple times, will see messages like `Attempt #10 failed`. 

A successful run will not end on its own, you can press `Ctrl` + `C` on your keyboard to exit. 

You can stop the pubber container by running `docker stop pubber`


## Discovery

Run the following commands to complete a discovery sequence: 

*Note: Make sure to update <YOUR_HOST_IP> with the ip we set in the compose file.*
```
docker exec validator /bin/bash -c "bin/registrar site_model/ //mqtt/mosquitto -x -d && bin/registrar site_model/ //mqtt/mosquitto GAT-123"

docker run -d --rm --name pubber -v $(realpath udmi_site_model):/root/site_model ghcr.io/faucetsdn/udmi/pubber:latest /bin/bash -c "tail -f /dev/null"

docker exec -d pubber /bin/bash -c "bin/pubber site_model/ //jwt/<PROJECT_ID>@<YOUR_HOST_IP> GAT-123 852649" 

docker exec validator /root/discovery.sh GAT-123

docker exec validator bin/registrar site_model/ //mqtt/mosquitto

docker stop pubber
```

A successful run using the default udmi_site_model should produce the following on the final registry output:
```
Summary:
  Device envelope: 1
  Device extra: 6
  Device proxy: 2
  Device status: 4
  Device validation: 1
Out of 4 total.
```

## Validator

To run the validator service in the background to validate telemetry in real-time, execute:
```bash
docker exec -d validator bin/validator site_model/ //mqtt/mosquitto
```

## Sequencer

The Sequencer tool executes automated UDMI sequence compliance tests against a target Device Under Test (DUT) over MQTT. Ensure the target device (or the `pubber` container if testing with a simulated device) is actively running and connected before executing the sequencer.

### Recommended: Using Host Wrapper (`bridgehead/bin/sequencer`)

From the repository root, run `bridgehead/bin/sequencer` to execute `bin/sequencer` inside the Bridgehead `validator` container with trace logging (`-v`), restore host ownership of generated reports, and print the resulting host report paths:
```bash
# Run full sequencer suite for device GAT-123
bridgehead/bin/sequencer GAT-123

# Run a specific sequence (e.g. system_last_update)
bridgehead/bin/sequencer GAT-123 system_last_update
```

#### Optional: Onboarding / Refreshing a Device (`bridgehead/bin/setup_device`)

If onboarding a physical device (or refreshing device registration after editing `metadata.json` while Bridgehead is running), run:
```bash
# 1-way Server TLS + RS256/ES256 JWT via proxy (port 8883)
# Works for both hardware-only public-key DUTs and generated-key devices:
bridgehead/bin/setup_device AHU-1
```
This preserves existing hardware `*_public.pem`/`*_cert.pem` files without requiring a local private key or client certificate (auto-generating keys from `cloud.auth_type` only if no keys exist), registers the device in `etcd` and Mosquitto `dynsec` via `registrar`, writes a JWT `site_model/out/devices/<DEVICE_ID>/endpoint.json`, and prints the CA cert (`reflector/ca.crt`), client ID, and JWT audience.

#### Optional: Bring-Your-Own Publicly Trusted TLS Certificate (Eliminates `ca.crt` / `cacerts` Imports)

By default, Bridgehead serves port `8883` using its persistent private CA (`reflector/ca.crt`), which works offline with zero DNS setup. Devices like Mango in GBOS mode rely on Java's default `cacerts` truststore and require a one-time `keytool` import of `reflector/ca.crt` unless Bridgehead presents a publicly trusted certificate.

To serve a publicly trusted certificate chain (e.g., Let's Encrypt or Google Trust Services via **ACME DNS-01**) on host port `8883` while keeping internal Mosquitto mTLS on the private CA:

1. Point a DNS `A` record for a hostname you control (e.g., `bridgehead-lab1.example.com`) at Bridgehead's LAN IP (`HOST_IP`).
2. Issue a per-host certificate via ACME DNS-01 (no inbound internet ports needed on Bridgehead) and publish only `fullchain.pem` and `privkey.pem` into a dedicated directory readable by the non-root user running `bin/start_bridgehead` (avoid mounting `/etc/letsencrypt` or Certbot's `accounts/`/`work/`/`logs/` directories into the `proxy` container). Using a Certbot `--deploy-hook` copies only the active cert chain and private key on each renewal, and `proxy` automatically hot-reloads them from disk:
   ```bash
   mkdir -p "$HOME/bridgehead-tls"
   certbot certonly --dns-<provider> -d bridgehead-lab1.example.com \
     --deploy-hook 'install -o <user> -m 644 "$RENEWED_LINEAGE/fullchain.pem" /home/<user>/bridgehead-tls/fullchain.pem && install -o <user> -m 600 "$RENEWED_LINEAGE/privkey.pem" /home/<user>/bridgehead-tls/privkey.pem'
   ```
3. Set all four BYO TLS variables in `bridgehead/.env` (or pass them in the environment to `bin/start_bridgehead`, which validates and persists them into `bridgehead/.env`):
   ```dotenv
   PROXY_HOSTNAME=bridgehead-lab1.example.com
   PROXY_TLS_DIR=/home/<user>/bridgehead-tls
   PROXY_TLS_CERT_FILE=fullchain.pem
   PROXY_TLS_KEY_FILE=privkey.pem
   ```
4. Run `bin/start_bridgehead` and `bridgehead/bin/setup_device <DEVICE_ID>`. `endpoint.json` will use `PROXY_HOSTNAME` and omit `"transport": "ssl"` so Java/commercial clients verify against their default public truststore (`cacerts`). When running `bin/pubber` against a BYO public-cert Bridgehead, set `UDMI_PUBLIC_CA=1` so `pubber` uses Java's default `cacerts` instead of `reflector/ca.crt`. To switch back to default private-CA mode later, remove the four `PROXY_*` lines from `bridgehead/.env` (passing empty env vars will not clear saved `.env` entries), re-run `bin/start_bridgehead`, and re-run `bridgehead/bin/setup_device <DEVICE_ID>`.

*Note: Never commit or bundle shared public private keys in the repository or container images. `bin/start_bridgehead` fails fast before starting containers if any of the four `PROXY_*` variables is set partially or if the leaf cert fails SAN, expiry, or key-match preflight; `proxy` independently enforces certificate validity (`notBefore`/`notAfter`) and leaf-to-key match on load and hot-reload without falling back to the private CA.*

#### Optional: Fast Warm Reset Between Runs (`bridgehead/bin/reset`)

To clear `etcd` device state/registrations, retained MQTT `/config` messages, discovery `extras/`, and generated `site_model/out/` outputs without restarting containers (preserving all device/reflector keys, certificates, `metadata.json`, and `bridgehead/.env`):
```bash
bridgehead/bin/reset
```
Follow with `bridgehead/bin/setup_device <DEVICE_ID>` before testing the next device.

### Direct Container Execution

Alternatively, run `bin/sequencer` directly inside the `validator` container:
```bash
# Run full sequencer suite for device GAT-123
docker exec validator bin/sequencer -v site_model/ //mqtt/mosquitto GAT-123

# Run a specific sequence (e.g. system_last_update)
docker exec validator bin/sequencer -v site_model/ //mqtt/mosquitto GAT-123 system_last_update
```

Test results and summaries are written to `site_model/out/devices/<DEVICE_ID>/RESULT.log`, `site_model/out/devices/<DEVICE_ID>/results.md`, and `site_model/out/sequencer_<DEVICE_ID>.json`.

## Diagnostics

### UI

Access the web-based Management UI by navigating to: `http://localhost:8080/bridgeheadManager/`.

The UI allows you to:

#### 1. Monitor
- View MQTT broker status (including real-time connection counts).
- Check if the validator service is currently running.
- See last time the registrar tool was run.
- View the validation status of devices.
- View the registration status of devices.

#### 2. Interact
 - Start/restart the validator Service
 - Execute the registrar tool
 - Edit device metadata

### InfluxDB

1. **Access:** Navigate to the InfluxDB endpoint at `http://localhost:8086`.
2. **Login:** Use the credentials specified in the `.env` file.
3. **Query:** Go to the Data Explorer (left panel). Locate the bridgehead bucket at the bottom to begin querying data.

### Grafana 

1. **Access:** Navigate to the Grafana endpoint at `http://localhost:3000`.
2. **Login:** Use the credentials specified in the `.env` file.
3. **View Dashboard:** Select Dashboards from the left-hand menu. The pre-configured `bridgehead` dashboard includes a basic overview of the running services.

#### Alerts

The following instructions will setup an alert in Grafana for when a container goes down.

1. **Create new contact point:** 
    1. In the left-hand pane go to `Alerting -> Contact points`
    2. Navigate to `https://webhook.site` and copy the URL under "Your unique URL".
    3. In Grafana, click "Create contact point", name it Webhook, set the type to webhook and paste in the URL you just copied. Test your webhook with the test button, you should see a test webhook appear in `https://webhook.site`. Save the new contact point.
2. **Create new alert rule:** 
    1. In the left-hand pane go to `Alerting -> Alert rules`. 
    2. Click on "New alert rule" and name the rule `Container Down`.
    3. Set query data source to be InfluxDB, then paste the following flux query:
    ```
    from(bucket: "home")
    |> range(start: -5m) 
    |> filter(fn: (r) => r["_measurement"] == "docker_container_status")
    |> filter(fn: (r) => r["_field"] == "uptime_ns") 
    |> filter(fn: (r) => r["com.docker.compose.project"] == "bridgehead")
    |> group(columns: ["container_name"]) 
    |> last()
    |> map(fn: (r) => ({
        r with
        alert_value: if r.container_status == "exited" or r.container_status == "dead" then 1.0 else 0.0
    }))
    |> keep(columns: ["container_name", "alert_value"]) 
    |> group()
    ```

    This query summarizes the status of Docker containers. It finds the most recent status for each container and outputs a value of 1.0 if the container is currently 'exited' or 'dead', and 0.0 otherwise. This binary output is then used to trigger the alert.

    4. Set the `Alert condition` to be `WHEN Last OF QUERY IS EQUAL TO 1`. When you click `Preview alert rule condition` you should see each container in a "Normal" state.
    5. In section 3, `Add folder and labels`, create a new folder "Alerts" and select this folder.
    6. in section 4, `Set evaluation behaviour`, create an evaluation group "Bridgehead Alerts" and set the evaluation interval to 30s. Set the pending period to 30s, Keep firing for to 0s.
    7. In section 5, select "Webhook" as the contact point and then save.
   
3. **Edit default notification policy:** By default a notification won’t be sent for 5 min. Update this by going to `Alerting -> Notification policies` edit the default policy so that the Group interval is set to 30s, and update.

4. **Test:** Go back to the bridgehead dashboard and confirm all containers are running. In your terminal, run `docker stop validator`. Keep an eye on the validator container, it should go red and show an uptime of 0s. Navigate to `https://webhook.site`, you should have received a notification with the line `"title": "[FIRING:1] Container Down Alerts (validator)",` (This could take a minute or two).
7. Run validator container again with `docker start validator`

Use the same method to setup any number of alerts, you can find useful information here: https://grafana.com/docs/grafana/latest/alerting/
    

## Shutting down the docker environment

To gracefully stop and remove the containers:

```bash
# Recommended: Using helper script
bin/stop_bridgehead

# Stop services and remove Docker compose named volumes:
bin/stop_bridgehead -v

# Cold clean-state reset (stops services, removes volumes/orphans, and wipes
# bridgehead/var/ runtime state without sudo; preserves .env and site_model credentials):
bin/stop_bridgehead --clean

# Alternative: Direct Docker Compose command (from bridgehead/ directory)
docker compose down
```