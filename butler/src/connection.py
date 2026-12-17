"""Connection and messaging module for Butler services."""

from datetime import datetime, timezone
import hashlib
import json
import os
import ssl
import sys
import threading
import time
import uuid
from cryptography.hazmat.primitives import serialization
import jwt
import paho.mqtt.client as mqtt

DEFAULT_REGION = "us-central1"
DEFAULT_BRIDGE_PORT = 8883
HASH_PASSWORD_LENGTH = 8


def parse_project_spec(spec):
    """Parses project spec conforming to: [//provider/]project[/namespace][+user]."""
    if not spec:
        return {
            "provider": "mqtt",
            "project": "localhost",
            "namespace": None,
            "port": None,
            "prefix": "",
            "user": None,
        }
    s = spec.strip()
    provider = None
    if s.startswith("//"):
        s = s[2:]
        if "/" in s:
            provider, s = s.split("/", 1)
        else:
            provider = s
            s = ""
    elif "://" in s:
        proto, s = s.split("://", 1)
        provider = "mqtt" if proto in ("mqtt", "mqtts", "ssl") else proto

    user = None
    if "+" in s:
        s, user = s.split("+", 1)
    elif " " in s:
        s, user = s.split(" ", 1)

    namespace = None
    prefix = ""
    port = None

    if "/" in s:
        project, rest = s.split("/", 1)
        namespace = rest
        prefix = rest
    else:
        project = s

    if ":" in project:
        project, port_str = project.split(":", 1)
        try:
            port = int(port_str)
        except ValueError:
            pass

    if provider in ("ssl", "mqtts"):
        provider = "mqtt"

    return {
        "provider": provider or "mqtt",
        "project": project or "localhost",
        "port": port,
        "namespace": namespace,
        "prefix": prefix,
        "user": user,
    }


def load_site_config(site_model):
    """Loads cloud_iot_config.json from site_model if present."""
    if not site_model:
        return {}
    config_path = os.path.join(site_model, "cloud_iot_config.json")
    if os.path.exists(config_path):
        try:
            with open(config_path, "r", encoding="utf-8") as f:
                return json.load(f)
        except Exception as e:
            print(f"Warning: Failed to load {config_path}: {e}", file=sys.stderr)
    return {}


def find_key_file(site_model, device_id=None):
    """Finds private key in site_model reflector or device directory."""
    if not site_model:
        return None
    candidates = [
        os.path.join(site_model, "reflector", "rsa_private.pkcs8"),
        os.path.join(site_model, "reflector", "rsa_private.pem"),
    ]
    if device_id:
        candidates.extend([
            os.path.join(site_model, "devices", device_id, "rsa_private.pkcs8"),
            os.path.join(site_model, "devices", device_id, "rsa_private.pem"),
            os.path.join(site_model, "devices", device_id, "rsa_private.key"),
        ])
    for cand in candidates:
        if os.path.exists(cand):
            return cand
    return None


def load_private_key(key_path):
    """Loads a private key from file and returns (key_object, key_bytes)."""
    if not key_path or not os.path.exists(key_path):
        return None, None
    try:
        with open(key_path, "rb") as f:
            data = f.read()
    except Exception as e:
        print(f"Warning: Could not read key file {key_path}: {e}", file=sys.stderr)
        return None, None

    try:
        return serialization.load_pem_private_key(data, password=None), data
    except Exception:
        pass
    try:
        return serialization.load_der_private_key(data, password=None), data
    except Exception:
        pass
    return None, data


def create_jwt(project_id, key_obj, lifetime_seconds=3600):
    """Generates RS256 JWT for Cloud IoT authentication."""
    now = int(time.time())
    payload = {
        "iat": now,
        "exp": now + lifetime_seconds,
        "aud": project_id,
    }
    return jwt.encode(payload, key_obj, algorithm="RS256")


class ButlerConnection:
    """Manages MQTT/UUFI connections for publishing discovery and model events."""

    def __init__(self, conn_spec, registry_id=None, site_model=None, device_id=None):
        self.conn_spec = conn_spec
        self.site_model = site_model
        self.device_id = device_id
        self.spec_info = parse_project_spec(conn_spec)
        self.provider = (self.spec_info["provider"] or "mqtt").lower()
        self.project = self.spec_info["project"]
        self.namespace = self.spec_info["namespace"]
        self.prefix = self.spec_info["prefix"]
        self.port_override = self.spec_info["port"]

        self.site_config = load_site_config(site_model)
        self.cloud_region = self.site_config.get("cloud_region", DEFAULT_REGION)
        base_registry = registry_id or self.site_config.get("registry_id", "default")
        self.actual_registry = f"{self.namespace}~{base_registry}" if self.namespace else base_registry

        self.key_file = find_key_file(site_model, device_id)
        self.key_obj, self.key_bytes = load_private_key(self.key_file)

        self._resolve_endpoint()

    def _resolve_endpoint(self):
        client_uuid = uuid.uuid4().hex[:8]
        self.is_tls = False
        self.username = None
        self.password = None

        if self.provider == "jwt":
            self.host = self.project
            self.port = self.port_override or DEFAULT_BRIDGE_PORT
            self.is_tls = True
            self.username = "unused"
            if self.key_obj:
                self.password = create_jwt(self.project, self.key_obj)
            self.client_id = f"butler_{client_uuid}"

        elif self.provider in ("mqtt", "ssl", "mqtts", "local", "zanzara", "implicit"):
            self.host = self.project or "localhost"
            env_port = os.environ.get("MQTT_PORT")
            self.port = self.port_override or (int(env_port) if env_port else DEFAULT_BRIDGE_PORT)
            self.client_id = (
                f"/{self.prefix}/{self.actual_registry}/butler_{client_uuid}"
                if self.prefix
                else f"/{self.actual_registry}/butler_{client_uuid}"
            )

            if self.site_model:
                ca_cert = os.path.join(self.site_model, "reflector", "ca.crt")
                if os.path.exists(ca_cert):
                    self.is_tls = True

            env_user = os.environ.get("MQTT_USER")
            env_pass = os.environ.get("MQTT_PASS")
            if env_user:
                self.username = env_user
                self.password = env_pass or "monkey"
            elif self.key_bytes:
                derived_pass = hashlib.sha256(self.key_bytes).hexdigest()[:HASH_PASSWORD_LENGTH]
                ns_prefix = f"{self.prefix}~" if self.prefix else ""
                self.username = f"/r/{ns_prefix}UDMI-REFLECT/d/{self.actual_registry}"
                self.password = derived_pass

        else:
            raise ValueError(f"Unsupported iot_provider: {self.provider}")

    def get_discovery_topics(self, device_id, principal="butler"):
        """Returns list of topics to publish discovery config for target device."""
        slug = principal.replace("@", "~")
        if self.provider == "jwt":
            return [
                f"/uufi/p/{slug}/r/{self.actual_registry}/d/{device_id}/c/config/discovery",
                f"/devices/{device_id}/config",
            ]
        uufi_topic = f"/uufi/p/{slug}/r/{self.actual_registry}/d/{device_id}/c/config/discovery"
        if self.prefix:
            uufi_topic = f"/{self.prefix}{uufi_topic}"
        return [uufi_topic]

    def get_model_topics(self, device_id, principal="butler"):
        """Returns list of topics to publish model update for target device."""
        slug = principal.replace("@", "~")
        if self.provider == "jwt":
            return [
                f"/uufi/p/{slug}/r/{self.actual_registry}/d/{device_id}/c/model/system",
                f"/devices/{device_id}/model",
            ]
        uufi_topic = f"/uufi/p/{slug}/r/{self.actual_registry}/d/{device_id}/c/model/system"
        if self.prefix:
            uufi_topic = f"/{self.prefix}{uufi_topic}"
        return [uufi_topic]

    def get_propose_topics(self, device_id, sub_folder="system", principal="butler"):
        """Returns list of topics to publish propose update for target device."""
        slug = principal.replace("@", "~")
        if self.provider == "jwt":
            return [
                f"/uufi/p/{slug}/r/{self.actual_registry}/d/{device_id}/c/propose/{sub_folder}",
                f"/devices/{device_id}/propose",
            ]
        uufi_topic = f"/uufi/p/{slug}/r/{self.actual_registry}/d/{device_id}/c/propose/{sub_folder}"
        if self.prefix:
            uufi_topic = f"/{self.prefix}{uufi_topic}"
        return [uufi_topic]

    def _acquire_uufi_token(self, client, principal, timeout=15.0):
        """Performs a UUFI config/udmi session query to obtain a short-lived authToken."""
        slug = principal.replace("@", "~")
        prefix_seg = f"/{self.prefix}" if self.prefix else ""
        hs_topic = f"{prefix_seg}/uufi/p/{slug}/c/config/udmi"
        hs_txn = f"TXN-HS-{uuid.uuid4().hex[:8]}"
        now = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        done = threading.Event()
        holder = {}

        def _on_msg(_client, _userdata, message):
            try:
                frame = json.loads(message.payload.decode("utf-8"))
            except Exception:
                return
            if (
                isinstance(frame, dict)
                and frame.get("source") == "udmis"
                and frame.get("transactionId") == hs_txn
                and frame.get("principal") == principal
            ):
                tok = (frame.get("content") or {}).get("auth", {}).get("token")
                if tok:
                    holder["token"] = tok
                    done.set()

        client.message_callback_add(hs_topic, _on_msg)
        try:
            client.subscribe(hs_topic, qos=1)
            time.sleep(0.2)
            req = {
                "plane": "control",
                "subType": "config",
                "subFolder": "udmi",
                "transactionId": hs_txn,
                "publishTime": now,
                "source": principal,
                "principal": principal,
                "content": {
                    "version": "1.5.7",
                    "timestamp": now,
                    "control": {"action": "query"},
                },
            }
            inf = client.publish(hs_topic, json.dumps(req), qos=1)
            inf.wait_for_publish(timeout=10)
            if not done.wait(timeout=timeout) or "token" not in holder:
                raise TimeoutError(
                    f"Timed out acquiring UUFI authToken for principal '{principal}' on {hs_topic}"
                )
            return holder["token"]
        finally:
            client.message_callback_remove(hs_topic)
            client.unsubscribe(hs_topic)

    def publish_messages(self, topic_message_pairs):
        """Connects once and publishes multiple (topic, message_dict) pairs."""
        if not topic_message_pairs:
            return

        client = mqtt.Client(client_id=self.client_id)
        if self.username:
            client.username_pw_set(self.username, self.password)

        if self.is_tls:
            ca_cert = os.path.join(self.site_model, "reflector", "ca.crt") if self.site_model else None
            cert_candidates = []
            if self.site_model:
                if self.device_id:
                    cert_candidates.append((
                        os.path.join(self.site_model, "devices", self.device_id, "rsa_private.crt"),
                        os.path.join(self.site_model, "devices", self.device_id, "rsa_private.pem"),
                    ))
                cert_candidates.extend([
                    (os.path.join(self.site_model, "reflector", "rsa_private.crt"), os.path.join(self.site_model, "reflector", "rsa_private.pem")),
                    (os.path.join(self.site_model, "reflector", "server.crt"), os.path.join(self.site_model, "reflector", "server.key")),
                ])

            client_cert = None
            client_key = None
            for c_cert, c_key in cert_candidates:
                if os.path.exists(c_cert) and os.path.exists(c_key):
                    client_cert = c_cert
                    client_key = c_key
                    break

            if ca_cert and os.path.exists(ca_cert):
                if client_cert and client_key:
                    client.tls_set(
                        ca_certs=ca_cert,
                        certfile=client_cert,
                        keyfile=client_key,
                        cert_reqs=ssl.CERT_NONE,
                    )
                else:
                    client.tls_set(ca_certs=ca_cert, cert_reqs=ssl.CERT_NONE)
            else:
                client.tls_set(cert_reqs=ssl.CERT_NONE)
            client.tls_insecure_set(True)

        print(
            f"Connecting to provider '{self.provider}' at {self.host}:{self.port} with client_id '{self.client_id}'...",
            file=sys.stderr,
        )
        client.connect(self.host, self.port, 60)
        client.loop_start()
        tokens = {}
        try:
            for topic, msg in topic_message_pairs:
                out_msg = msg
                if (
                    isinstance(msg, dict)
                    and "/uufi/p/" in topic
                    and not topic.startswith("/devices/")
                    and msg.get("principal")
                    and "authToken" not in msg
                    and not (
                        msg.get("subType") == "config"
                        and msg.get("subFolder") == "udmi"
                        and msg.get("plane") == "control"
                    )
                ):
                    principal = msg["principal"]
                    if principal not in tokens:
                        tokens[principal] = self._acquire_uufi_token(client, principal)
                    out_msg = dict(msg)
                    out_msg["authToken"] = tokens[principal]
                log_msg = (
                    {**out_msg, "authToken": "<redacted>"}
                    if isinstance(out_msg, dict) and "authToken" in out_msg
                    else out_msg
                )
                print(f"Publishing message to {topic}: {log_msg}", file=sys.stderr)
                inf = client.publish(topic, json.dumps(out_msg), qos=1)
                inf.wait_for_publish(timeout=10)
        finally:
            client.loop_stop()
            client.disconnect()
