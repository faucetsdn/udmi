"""UUFI Data Provider for UDMI MCP Server.

Encapsulates external-facing messaging transport (MQTT/UUFI and PubSub/UUFI), single-channel
session queries, scoped full-replacement configuration mutations, model and state queries, and
broadcast event stream ingress per the UUFI specification (docs/specs/uufi.md).
"""

from collections import deque
from datetime import datetime, timezone
import json
import os
import re
import socket
import ssl
import sys
import threading
import time
from typing import Any, Deque, Dict, List, Optional, Tuple
import urllib.parse
import uuid

script_dir = os.path.dirname(os.path.realpath(__file__))
repo_root = os.path.abspath(os.path.join(script_dir, "../.."))
common_py = os.path.join(repo_root, "common", "src", "main", "python")
if os.path.exists(common_py) and common_py not in sys.path:
    sys.path.insert(0, common_py)

from mcp.uufi.errors import UUFIControlError
import paho.mqtt.client as mqtt
from udmi.common.site_model import find_ca_file, find_cert_file
from udmi.common.uufi_auth import (
    AUDIENCE_ENV,
    CachedUufiJwtProvider,
    DEFAULT_MQTT_AUDIENCE,
    SIGNING_KEY_ENV,
    TokenSigner,
    parse_ttl_env,
    principal_to_slug,
    slug_to_principal,
    validate_principal,
    validate_ttl_sec,
)

SYSTEM_SOURCES = ("udmis",)
DEFAULT_PUBSUB_TOPIC = "udmi_uufi"
DEFAULT_UDMI_VERSION = "1.5.7"
VALID_PLANES = frozenset({"data", "control"})
VALID_CONTROL_RESULTS = frozenset({"deleted", "missing", "conflict", "error"})
SUBSET_KEY_PATTERN = re.compile(r"^_?[a-z][a-z0-9]*(_[a-z0-9]+)*\Z")
SUBSET_KEY_STRICT_PATTERN = re.compile(r"^[a-z][a-z0-9]*(_[a-z0-9]+)*\Z")
SCOPED_FOLDER_PATTERNS = {
    "pointset": SUBSET_KEY_STRICT_PATTERN,
    "discovery": SUBSET_KEY_STRICT_PATTERN,
    "blobset": SUBSET_KEY_PATTERN,
}
CONFIG_SUBBLOCK_FOLDERS = frozenset(
    {"system", "gateway", "discovery", "localnet", "blobset", "pointset"}
)
CONFIG_QUERY_FOLDERS = CONFIG_SUBBLOCK_FOLDERS | frozenset({"update"})
STATE_QUERY_FOLDERS = CONFIG_SUBBLOCK_FOLDERS | frozenset({"update"})
VALID_SUB_FOLDERS = frozenset(
    {
        "udmi",
        "update",
        "cloud",
        "discovery",
        "mapping",
        "system",
        "gateway",
        "swarm",
        "localnet",
        "pointset",
        "validation",
        "blobset",
        "monitoring",
    }
)


class UUFIProvider:
    """Provider encapsulating UUFI messaging, session queries, scoped CRUD, and event streams."""

    def __init__(
        self,
        project_spec: Optional[str] = None,
        site_model: Optional[str] = None,
        registry_id: Optional[str] = None,
        client_id: Optional[str] = None,
        prefix: Optional[str] = None,
        auto_connect: bool = False,
        offline_capture: bool = False,
        audience: Optional[str] = None,
        signing_key: Optional[str] = None,
        token_ttl_sec: Optional[int] = None,
        token_signer: Optional[TokenSigner] = None,
    ):
        self.project_spec = project_spec or os.environ.get(
            "TARGET_PROJECT", "mqtt://localhost:1883"
        )
        self.site_model = site_model or os.environ.get("SITE_MODEL", "sites/udmi_site_model")
        self.configured_registry = registry_id
        self.active_registry = registry_id or "default"
        self.handshake_status = "UNINITIALIZED"
        self.version: Optional[str] = None
        self.functions_min: Optional[int] = None
        self.functions_max: Optional[int] = None
        self.offline_capture = offline_capture

        self.transport = "mqtt"
        self.use_tls = False
        self.host = "localhost"
        self.port = 1883
        self.mqtt_username: Optional[str] = None
        self.mqtt_password: Optional[str] = None
        self.project_id: Optional[str] = None
        self.pubsub_topic = DEFAULT_PUBSUB_TOPIC
        self.pubsub_subscription: Optional[str] = None

        self._parse_transport_config(client_id=client_id, prefix=prefix)

        default_audience = (
            f"uufi://{self.project_id}/{self.pubsub_topic}"
            if self.transport == "pubsub"
            else DEFAULT_MQTT_AUDIENCE
        )
        self.audience = (audience or os.environ.get(AUDIENCE_ENV) or default_audience).strip()
        self._signing_key = (
            signing_key if signing_key is not None else (os.environ.get(SIGNING_KEY_ENV) or None)
        )
        self._token_ttl_sec = (
            validate_ttl_sec(token_ttl_sec) if token_ttl_sec is not None else parse_ttl_env()
        )
        self._token_signer = token_signer
        self._jwt_provider: Optional[CachedUufiJwtProvider] = None
        if self._token_signer is not None or self._signing_key is not None:
            self._jwt_provider = self._ensure_jwt_provider()

        # Inbound broadcast/uncorrelated event ring buffer
        self._lock = threading.RLock()
        self._event_condition = threading.Condition(self._lock)
        self._event_counter = 0
        self._event_buffer: Deque[Dict[str, Any]] = deque(maxlen=2000)

        # Correlation waiters for request-reply queries, session checks, and mutation acks
        self._pending_responses: Dict[str, Dict[str, Any]] = {}

        # Bounded outgoing publication history
        self._published_messages: Deque[Dict[str, Any]] = deque(maxlen=2000)

        # Background MQTT / PubSub state
        self._mqtt_client: Optional[Any] = None
        self._pubsub_publisher: Optional[Any] = None
        self._pubsub_subscriber: Optional[Any] = None
        self._pubsub_topic_path: Optional[str] = None
        self._pubsub_sub_path: Optional[str] = None
        self._streaming_pull_future: Optional[Any] = None
        self.is_connected = False
        self._running = False

        if auto_connect:
            self.connect()

    def _parse_transport_config(
        self,
        client_id: Optional[str],
        prefix: Optional[str],
    ) -> None:
        spec = self.project_spec.strip()
        if spec.startswith("//"):
            raise ValueError(
                f"Non-canonical '//' project spec is not supported by UUFI; "
                f"use mqtt://, mqtts://, or pubsub:// URI: {spec}"
            )
        parsed = urllib.parse.urlparse(spec)
        scheme = parsed.scheme.lower()
        if scheme == "pubsub":
            host_part = parsed.netloc.split("@")[-1]
            if parsed.port is not None or ":" in host_part:
                raise ValueError(
                    f"Port specification is prohibited for pubsub:// transport: {spec}"
                )
            if not parsed.hostname:
                raise ValueError(f"Missing GCP project ID in pubsub:// URI: {spec}")
            path_segs = [seg for seg in parsed.path.split("/") if seg]
            if len(path_segs) > 1:
                raise ValueError(f"Unexpected extra path segments in pubsub:// URI: {spec}")
            self.transport = "pubsub"
            self.project_id = parsed.hostname
            self.prefix = prefix.strip("/") if prefix is not None else ""
            user = urllib.parse.unquote(parsed.username) if parsed.username else client_id
            if not user:
                raise ValueError(
                    f"Missing GCP service account principal in pubsub:// URI: {spec}"
                )
            self.principal = validate_principal(user, pubsub_only=True)
            self.principal_slug = principal_to_slug(self.principal)
            self.pubsub_topic = path_segs[0] if path_segs else DEFAULT_PUBSUB_TOPIC
            self.pubsub_subscription = f"{self.pubsub_topic}+{self.principal_slug}"
            self.client_id = self.principal_slug
            return

        if scheme not in ("mqtt", "mqtts"):
            raise ValueError(
                f"Unsupported UUFI transport URI scheme {parsed.scheme!r}; "
                f"expected mqtt://, mqtts://, or pubsub://: {spec}"
            )
        if not parsed.hostname:
            raise ValueError(f"Missing broker hostname in {scheme}:// URI: {spec}")

        self.transport = "mqtt"
        self.use_tls = scheme == "mqtts"
        self.project_id = None
        self.host = os.environ.get("MQTT_HOST") or parsed.hostname
        env_port = os.environ.get("MQTT_PORT")
        default_port = 8883 if self.use_tls else 1883
        self.port = int(parsed.port or env_port or default_port)
        self.mqtt_username = (
            urllib.parse.unquote(parsed.username)
            if parsed.username is not None
            else os.environ.get("MQTT_USER", "rocket")
        )
        self.mqtt_password = (
            urllib.parse.unquote(parsed.password)
            if parsed.password is not None
            else os.environ.get("MQTT_PASS", "monkey")
        )
        raw_prefix = prefix if prefix is not None else parsed.path
        self.prefix = raw_prefix.strip("/")

        nonce = uuid.uuid4().hex[:6]
        if client_id:
            raw_principal = client_id
        elif parsed.username:
            raw_principal = slug_to_principal(urllib.parse.unquote(parsed.username))
        else:
            raw_principal = f"uufi_mcp_{nonce}"
        self.principal = validate_principal(raw_principal)
        self.principal_slug = principal_to_slug(self.principal)
        prefix_part = f"/{self.prefix}" if self.prefix else ""
        reg_part = f"/{self.active_registry}" if self.active_registry else ""
        self.client_id = f"{prefix_part}{reg_part}/{self.principal_slug}"

    @staticmethod
    def _is_system_source(source: Optional[str]) -> bool:
        return source in SYSTEM_SOURCES

    # --------------------------------------------------------------------------
    # Topic & Envelope Helpers
    # --------------------------------------------------------------------------

    @staticmethod
    def _validate_sub_set_key(
        sub_set_key: Optional[str],
        sub_folder: Optional[str] = None,
        sub_type: Optional[str] = None,
    ) -> Optional[str]:
        """Validates optional subSetKey against schema/envelope.json and per-folder rules."""
        if sub_set_key is None:
            return None
        if not isinstance(sub_set_key, str):
            raise ValueError(f"Invalid sub_set_key: {sub_set_key!r}")
        if sub_type in ("config", "state") and sub_folder is not None:
            pattern = SCOPED_FOLDER_PATTERNS.get(sub_folder)
            if pattern is None:
                raise ValueError(
                    f"Scoped sub_set_key {sub_type} operations are not supported for "
                    f"sub_folder={sub_folder!r}"
                )
            if not pattern.fullmatch(sub_set_key):
                raise ValueError(
                    f"Invalid sub_set_key {sub_set_key!r} for {sub_type}/{sub_folder}"
                )
            return sub_set_key
        if not SUBSET_KEY_PATTERN.fullmatch(sub_set_key):
            raise ValueError(f"Invalid sub_set_key: {sub_set_key!r}")
        return sub_set_key

    @staticmethod
    def _validate_update_from(update_from: Optional[str]) -> Optional[str]:
        """Validates optional opaque optimistic-concurrency updateFrom token."""
        if update_from is None:
            return None
        if not isinstance(update_from, str) or not update_from:
            raise ValueError(f"Invalid update_from token: {update_from!r}")
        return update_from

    @staticmethod
    def _validate_sub_folder(sub_folder: str) -> str:
        if not isinstance(sub_folder, str) or sub_folder not in VALID_SUB_FOLDERS:
            raise ValueError(f"Unsupported UUFI sub_folder: {sub_folder!r}")
        return sub_folder

    @staticmethod
    def _validate_topic_segment(field_name: str, value: Optional[str]) -> Optional[str]:
        """Validates a single MQTT topic segment against UDMIS safe-segment rules."""
        if value is None:
            return None
        if not isinstance(value, str) or not value:
            raise ValueError(f"Invalid {field_name}: must be a non-empty string, got {value!r}")
        for ch in value:
            if ch in ("/", "\\", "+", "#", "\x00") or ch.isspace():
                raise ValueError(f"Invalid character in {field_name}: {value!r}")
        return value

    @classmethod
    def _validate_target_ids(
        cls,
        registry_id: Optional[str],
        device_id: Optional[str],
    ) -> Tuple[Optional[str], Optional[str]]:
        """Validates registry_id and device_id and rejects device_id without registry_id."""
        reg = cls._validate_topic_segment("registry_id", registry_id)
        dev = cls._validate_topic_segment("device_id", device_id)
        if dev is not None and reg is None:
            raise ValueError("device_id requires registry_id")
        return reg, dev

    @staticmethod
    def _parse_uufi_topic_segments(
        topic: str,
    ) -> Tuple[Optional[str], Optional[str], Optional[str], Optional[str], Optional[str]]:
        """Structurally extracts (reg_id, dev_id, sub_type, sub_folder, sub_set_key) after 'uufi'."""
        if not topic or not topic.startswith("/"):
            return None, None, None, None, None
        parts = topic.split("/")
        if len(parts) < 2 or parts[1] in ("", "r", "devices"):
            return None, None, None, None, None
        uufi_idx = -1
        for idx in range(1, len(parts)):
            if not parts[idx]:
                return None, None, None, None, None
            if parts[idx] == "uufi":
                uufi_idx = idx
                break
        if uufi_idx < 0:
            return None, None, None, None, None

        base = uufi_idx + 1
        if base + 1 < len(parts) and parts[base] == "p":
            if not parts[base + 1]:
                return None, None, None, None, None
            base += 2
        reg_id: Optional[str] = None
        dev_id: Optional[str] = None
        if base + 1 < len(parts) and parts[base] == "r":
            if not parts[base + 1]:
                return None, None, None, None, None
            reg_id = parts[base + 1]
            base += 2
            if base + 1 < len(parts) and parts[base] == "d":
                if not parts[base + 1]:
                    return None, None, None, None, None
                dev_id = parts[base + 1]
                base += 2
        if base + 2 < len(parts) and parts[base] == "c":
            if len(parts) > base + 4 or not parts[base + 1] or not parts[base + 2]:
                return reg_id, dev_id, None, None, None
            sub_type = parts[base + 1]
            sub_folder = parts[base + 2]
            sub_set_key = parts[base + 3] if len(parts) == base + 4 else None
            if sub_set_key == "":
                return reg_id, dev_id, None, None, None
            return reg_id, dev_id, sub_type, sub_folder, sub_set_key
        return reg_id, dev_id, None, None, None

    def _format_topic_unchecked(
        self,
        sub_type: str,
        sub_folder: str,
        registry_id: Optional[str] = None,
        device_id: Optional[str] = None,
        sub_set_key: Optional[str] = None,
        private: bool = False,
    ) -> str:
        """Formats a UUFI topic label without rejecting invalid inbound segments."""
        prefix_seg = f"/{self.prefix}" if self.prefix else ""
        priv_seg = f"/p/{self.principal_slug}" if private else ""
        suffix = f"/{sub_set_key}" if sub_set_key else ""
        if registry_id and device_id:
            return (
                f"{prefix_seg}/uufi{priv_seg}/r/{registry_id}/d/{device_id}"
                f"/c/{sub_type}/{sub_folder}{suffix}"
            )
        if registry_id:
            return f"{prefix_seg}/uufi{priv_seg}/r/{registry_id}/c/{sub_type}/{sub_folder}{suffix}"
        return f"{prefix_seg}/uufi{priv_seg}/c/{sub_type}/{sub_folder}{suffix}"

    def get_topic(
        self,
        sub_type: str,
        sub_folder: str,
        registry_id: Optional[str] = None,
        device_id: Optional[str] = None,
        sub_set_key: Optional[str] = None,
        private: bool = True,
    ) -> str:
        """Constructs a canonical leading-slash UUFI topic path."""
        self._validate_sub_folder(sub_folder)
        registry_id, device_id = self._validate_target_ids(registry_id, device_id)
        sub_set_key = self._validate_sub_set_key(
            sub_set_key, sub_folder=sub_folder, sub_type=sub_type
        )
        return self._format_topic_unchecked(
            sub_type,
            sub_folder,
            registry_id=registry_id,
            device_id=device_id,
            sub_set_key=sub_set_key,
            private=private,
        )

    def create_envelope(
        self,
        sub_type: str,
        sub_folder: str,
        registry_id: Optional[str] = None,
        device_id: Optional[str] = None,
        transaction_id: Optional[str] = None,
        inner_payload: Optional[Dict[str, Any]] = None,
        sub_set_key: Optional[str] = None,
        update_from: Optional[str] = None,
        plane: str = "data",
    ) -> Dict[str, Any]:
        """Creates a canonical UUFI message envelope with mandatory headers and `content` dict.

        - `plane` must be `"data"` or `"control"`.
        - `inner_payload` must be a dict (non-dict/None fails fast with TypeError).
        - Whole-block data payloads and control payloads receive default `version` and UTC `Z`
          `timestamp`; scoped `config/<subFolder>/<subSetKey>` data payloads remain bare
          value-only entry fragments without `version` or `timestamp`.
        """
        if plane not in VALID_PLANES:
            raise ValueError(f"Invalid UUFI plane {plane!r}; expected 'data' or 'control'")
        if not isinstance(inner_payload, dict):
            raise TypeError("UUFI content must be a dict")
        self._validate_sub_folder(sub_folder)
        registry_id, device_id = self._validate_target_ids(registry_id, device_id)
        sub_set_key = self._validate_sub_set_key(
            sub_set_key, sub_folder=sub_folder, sub_type=sub_type
        )
        update_from = self._validate_update_from(update_from)

        now_iso = datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")
        tx_id = transaction_id or f"UUFI:{uuid.uuid4().hex[:12]}"

        content: Dict[str, Any] = dict(inner_payload)
        is_value_only_subset = bool(plane == "data" and sub_set_key and sub_type == "config")
        if not is_value_only_subset:
            if "version" not in content:
                content["version"] = DEFAULT_UDMI_VERSION
            if "timestamp" not in content:
                content["timestamp"] = now_iso

        envelope: Dict[str, Any] = {
            "plane": plane,
            "subType": sub_type,
            "subFolder": sub_folder,
            "transactionId": tx_id,
            "publishTime": now_iso,
            "source": self.client_id,
            "principal": self.principal,
            "content": content,
        }
        if self.project_id:
            envelope["projectId"] = self.project_id
        if registry_id:
            envelope["deviceRegistryId"] = registry_id
        if device_id:
            envelope["deviceId"] = device_id
        if sub_set_key:
            envelope["subSetKey"] = sub_set_key
        if update_from is not None:
            envelope["updateFrom"] = update_from
        if self._jwt_provider is not None:
            envelope["authToken"] = self._jwt_provider.get_token()
        elif not self.offline_capture:
            envelope["authToken"] = self._ensure_jwt_provider().get_token()

        return envelope

    def _ensure_jwt_provider(self) -> CachedUufiJwtProvider:
        """Lazily initializes and returns the cached RS256 JWT provider."""
        if self._jwt_provider is None:
            self._jwt_provider = CachedUufiJwtProvider(
                self.principal,
                self.audience,
                signing_key=self._signing_key,
                ttl_sec=self._token_ttl_sec,
                signer=self._token_signer,
            )
        return self._jwt_provider

    def needs_token_renewal(self, now: Optional[float] = None) -> bool:
        """Returns True when no token is cached or the proactive refresh threshold has passed."""
        if self._jwt_provider is None:
            return True
        return self._jwt_provider.needs_refresh(now=now)

    # --------------------------------------------------------------------------
    # Connection Lifecycle
    # --------------------------------------------------------------------------

    def connect(self) -> bool:
        """Establishes connection to the configured MQTT or PubSub transport."""
        self._ensure_jwt_provider()
        if self.transport == "pubsub":
            return self._connect_pubsub()
        return self._connect_mqtt()

    def _connect_pubsub(self) -> bool:
        if self.is_connected and self._pubsub_publisher:
            return True

        try:
            from google.cloud import pubsub_v1
        except ImportError as e:
            print(f"Warning: google-cloud-pubsub not available: {e}", file=sys.stderr)
            return False

        self._running = True
        try:
            publisher = pubsub_v1.PublisherClient()
            subscriber = pubsub_v1.SubscriberClient()
            topic_path = publisher.topic_path(self.project_id, self.pubsub_topic)
            sub_path = subscriber.subscription_path(self.project_id, self.pubsub_subscription)

            def _callback(message: Any) -> None:
                try:
                    message.ack()
                    self._handle_inbound_pubsub(dict(message.attributes), message.data)
                except Exception as ex:
                    print(f"Error handling inbound PubSub UUFI message: {ex}", file=sys.stderr)

            self._pubsub_publisher = publisher
            self._pubsub_subscriber = subscriber
            self._pubsub_topic_path = topic_path
            self._pubsub_sub_path = sub_path
            self._streaming_pull_future = subscriber.subscribe(sub_path, callback=_callback)
            self.is_connected = True
            return True
        except Exception as e:
            print(f"Failed to connect to PubSub transport: {e}", file=sys.stderr)
            self.is_connected = False
            return False

    def _configure_mqtt_tls(self, client: Any) -> None:
        """Configures strict TLS certificate verification against ca.crt or system CAs."""
        needs_tls = self.use_tls or self.port == 8883
        if not needs_tls:
            return
        ca_cert = find_ca_file(self.site_model)
        cert_pair = find_cert_file(self.site_model)
        has_ca = bool(ca_cert and os.path.exists(ca_cert))
        if has_ca:
            if cert_pair:
                client.tls_set(
                    ca_certs=ca_cert,
                    certfile=cert_pair[0],
                    keyfile=cert_pair[1],
                    cert_reqs=ssl.CERT_REQUIRED,
                )
            else:
                client.tls_set(ca_certs=ca_cert, cert_reqs=ssl.CERT_REQUIRED)
        else:
            client.tls_set(cert_reqs=ssl.CERT_REQUIRED)

    def _connect_mqtt(self) -> bool:
        if self.is_connected and self._mqtt_client:
            return True

        if not mqtt:
            print("Warning: paho-mqtt not available in environment", file=sys.stderr)
            return False

        self._running = True
        try:
            with socket.create_connection((self.host, self.port), timeout=1.0):
                pass
        except Exception as e:
            print(
                f"Warning: MQTT broker unreachable at {self.host}:{self.port}: {e}",
                file=sys.stderr,
            )
            return False

        try:
            client = mqtt.Client(client_id=self.client_id)
            if self.mqtt_username:
                client.username_pw_set(self.mqtt_username, self.mqtt_password)

            self._configure_mqtt_tls(client)

            def _on_connect(c, userdata, flags, rc):
                if rc == 0:
                    self.is_connected = True
                    root = f"/{self.prefix}/uufi" if self.prefix else "/uufi"
                    c.subscribe(f"{root}/p/{self.principal_slug}/#", qos=1)
                    c.subscribe(f"{root}/r/#", qos=1)
                    c.subscribe(f"{root}/c/#", qos=1)
                else:
                    self.is_connected = False

            def _on_disconnect(c, userdata, rc):
                self.is_connected = False

            def _on_message(c, userdata, msg):
                try:
                    self._handle_inbound_raw(msg.topic, msg.payload)
                except Exception as ex:
                    print(f"Error handling inbound UUFI message: {ex}", file=sys.stderr)

            client.on_connect = _on_connect
            client.on_disconnect = _on_disconnect
            client.on_message = _on_message

            client.connect(self.host, self.port, keepalive=60)
            client.loop_start()
            self._mqtt_client = client

            t0 = time.time()
            while time.time() - t0 < 3.0 and not self.is_connected:
                time.sleep(0.05)

            return self.is_connected
        except Exception as e:
            print(f"Failed to connect to MQTT broker: {e}", file=sys.stderr)
            self.is_connected = False
            return False

    def disconnect(self) -> None:
        """Disconnects and terminates active MQTT or PubSub loops."""
        self._running = False
        if self._mqtt_client:
            try:
                self._mqtt_client.loop_stop()
                self._mqtt_client.disconnect()
            except Exception:
                pass
            self._mqtt_client = None
        if self._streaming_pull_future:
            try:
                self._streaming_pull_future.cancel()
            except Exception:
                pass
            self._streaming_pull_future = None
        if self._pubsub_subscriber:
            try:
                self._pubsub_subscriber.close()
            except Exception:
                pass
            self._pubsub_subscriber = None
        self._pubsub_publisher = None
        self.is_connected = False

    def health(self) -> Dict[str, Any]:
        """Probes the transport connection and reports UUFI session status."""
        if self.transport == "pubsub":
            return {
                "status": "UP" if self.is_connected else "DISCONNECTED",
                "transport": "pubsub",
                "broker": f"pubsub://{self.project_id}/{self.pubsub_topic}",
                "subscription": self.pubsub_subscription,
                "latency_ms": 0.0,
                "prefix": self.prefix,
                "client_id": self.client_id,
                "principal": self.principal,
                "handshake_status": self.handshake_status,
                "active_registry": self.active_registry,
                "version": self.version,
                "functions_min": self.functions_min,
                "functions_max": self.functions_max,
                "buffered_events_count": len(self._event_buffer),
            }

        latency = 0.0
        status = "DISCONNECTED"
        try:
            t0 = time.perf_counter()
            with socket.create_connection((self.host, self.port), timeout=1.0):
                latency = round((time.perf_counter() - t0) * 1000, 2)
            status = "UP" if self.is_connected else "REACHABLE"
        except Exception:
            status = "DOWN"

        return {
            "status": status,
            "transport": "mqtt",
            "broker": f"{self.host}:{self.port}",
            "latency_ms": latency,
            "prefix": self.prefix,
            "client_id": self.client_id,
            "principal": self.principal,
            "handshake_status": self.handshake_status,
            "active_registry": self.active_registry,
            "version": self.version,
            "functions_min": self.functions_min,
            "functions_max": self.functions_max,
            "buffered_events_count": len(self._event_buffer),
        }

    # --------------------------------------------------------------------------
    # Inbound Message Ingress & Correlation
    # --------------------------------------------------------------------------

    def _handle_inbound_pubsub(self, attributes: Dict[str, str], payload_bytes: bytes) -> None:
        """Processes unwrapped PubSub attributes + JSON data bytes."""
        msg_principal = attributes.get("principal")
        if msg_principal and msg_principal != self.principal:
            return
        if attributes.get("plane") not in VALID_PLANES:
            return
        if "payload" in attributes:
            return

        try:
            raw_text = payload_bytes.decode("utf-8").strip() if payload_bytes else ""
            inner_content: Any = json.loads(raw_text) if raw_text else None
        except Exception:
            return

        envelope: Dict[str, Any] = dict(attributes)
        sub_type = envelope.get("subType")
        sub_folder = envelope.get("subFolder")
        if not sub_type or not sub_folder:
            return
        topic = self._format_topic_unchecked(
            sub_type,
            sub_folder,
            registry_id=envelope.get("deviceRegistryId"),
            device_id=envelope.get("deviceId"),
            sub_set_key=envelope.get("subSetKey"),
        )
        self._process_inbound_message(topic, envelope, inner_content)

    def _handle_inbound_raw(self, topic: str, payload_bytes: bytes) -> None:
        """Processes raw MQTT topic and bytes, notifying pending waiters and buffering broadcasts."""
        try:
            raw_text = payload_bytes.decode("utf-8")
            data = json.loads(raw_text) if raw_text.strip() else None
        except Exception:
            return

        if not isinstance(data, dict):
            return
        msg_principal = data.get("principal")
        if msg_principal and msg_principal != self.principal:
            return
        if data.get("plane") not in VALID_PLANES:
            return
        if "content" not in data or "payload" in data:
            return
        inner_content = data["content"]

        sub_type = data.get("subType")
        sub_folder = data.get("subFolder")
        if not sub_type or not sub_folder:
            return

        expected_prefix = f"/{self.prefix}/uufi/" if self.prefix else "/uufi/"
        if not isinstance(topic, str) or not topic.startswith(expected_prefix):
            return
        rel = topic[len(expected_prefix):]
        if rel.startswith("p/"):
            rel_parts = rel.split("/", 2)
            if len(rel_parts) < 3 or rel_parts[1] != self.principal_slug:
                return
        (
            topic_reg,
            topic_dev,
            topic_sub_type,
            topic_sub_folder,
            topic_sub_set_key,
        ) = self._parse_uufi_topic_segments(topic)
        if (
            not topic_sub_type
            or not topic_sub_folder
            or (topic_reg, topic_dev, topic_sub_type, topic_sub_folder, topic_sub_set_key)
            != (
                data.get("deviceRegistryId"),
                data.get("deviceId"),
                sub_type,
                sub_folder,
                data.get("subSetKey"),
            )
        ):
            return

        self._process_inbound_message(topic, data, inner_content)

    def _process_inbound_message(
        self,
        topic: str,
        envelope: Dict[str, Any],
        inner_content: Any,
    ) -> None:
        if not isinstance(inner_content, dict):
            return

        plane = envelope.get("plane")
        sub_type = envelope.get("subType")
        sub_folder = envelope.get("subFolder")
        sub_set_key = envelope.get("subSetKey")
        reg_id = envelope.get("deviceRegistryId")
        dev_id = envelope.get("deviceId")
        tx_id = envelope.get("transactionId")
        update_from = envelope.get("updateFrom")
        source = envelope.get("source")
        msg_principal = envelope.get("principal")

        # Never buffer or correlate self-echoes published by this client.
        if source == self.client_id:
            return

        with self._lock:
            correlated = False
            if tx_id and tx_id in self._pending_responses:
                slot = self._pending_responses[tx_id]
                expected_type = slot.get("expected_sub_type")
                expected_folder = slot.get("expected_sub_folder")
                subset_matches = (
                    True
                    if "expected_sub_set_key" not in slot
                    else slot.get("expected_sub_set_key") == sub_set_key
                )
                reg_matches = (
                    True
                    if "expected_registry_id" not in slot
                    else slot.get("expected_registry_id") == reg_id
                )
                dev_matches = (
                    True
                    if "expected_device_id" not in slot
                    else slot.get("expected_device_id") == dev_id
                )
                principal_matches = (
                    not slot.get("require_principal_match")
                    or msg_principal == self.principal
                )
                channel_matches = (
                    (expected_type is None or sub_type == expected_type)
                    and (expected_folder is None or sub_folder == expected_folder)
                    and subset_matches
                    and reg_matches
                    and dev_matches
                    and principal_matches
                )
                if channel_matches and (
                    not slot.get("require_system_source") or self._is_system_source(source)
                ):
                    correlated = True
                    if plane == "control":
                        control_block = inner_content.get("control")
                        result_val = (
                            control_block.get("result")
                            if isinstance(control_block, dict)
                            else None
                        )
                        status = (
                            control_block.get("status")
                            if isinstance(control_block, dict)
                            else None
                        )
                        if result_val is None:
                            level = status.get("level") if isinstance(status, dict) else None
                            if (
                                isinstance(control_block, dict)
                                and "action" not in control_block
                                and isinstance(status, dict)
                                and isinstance(level, int)
                                and not isinstance(level, bool)
                                and level <= 499
                            ):
                                slot.setdefault("progress", []).append(inner_content)
                        elif isinstance(result_val, str) and result_val in VALID_CONTROL_RESULTS:
                            if result_val in ("error", "conflict"):
                                slot["control_error"] = {
                                    "result": result_val,
                                    "status": status if isinstance(status, dict) else {},
                                    "update_from": update_from,
                                }
                            slot["response"] = {
                                "envelope": envelope,
                                "content": inner_content,
                                "topic": topic,
                            }
                            event_obj = slot.get("event")
                            if event_obj:
                                event_obj.set()
                        else:
                            slot["control_error"] = {
                                "result": "error",
                                "status": {
                                    "level": 500,
                                    "category": "validation.device.schema",
                                    "message": f"Unexpected control.result: {result_val!r}",
                                },
                                "update_from": update_from,
                            }
                            slot["response"] = {
                                "envelope": envelope,
                                "content": inner_content,
                                "topic": topic,
                            }
                            event_obj = slot.get("event")
                            if event_obj:
                                event_obj.set()
                    else:
                        slot["response"] = {
                            "envelope": envelope,
                            "content": inner_content,
                            "topic": topic,
                        }
                        event_obj = slot.get("event")
                        if event_obj:
                            event_obj.set()

            if correlated:
                return

            self._event_counter += 1
            event_record = {
                "id": self._event_counter,
                "timestamp": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
                "topic": topic,
                "plane": plane,
                "sub_type": sub_type,
                "sub_folder": sub_folder,
                "sub_set_key": sub_set_key,
                "registry_id": reg_id,
                "device_id": dev_id,
                "transaction_id": tx_id,
                "update_from": update_from,
                "source": source,
                "principal": msg_principal,
                "envelope": envelope,
                "content": inner_content,
            }
            self._event_buffer.append(event_record)
            self._event_condition.notify_all()

    def inject_inbound_message(self, topic: str, data: Dict[str, Any]) -> None:
        """In-process MQTT injection for testing without a live broker."""
        raw_bytes = json.dumps(data).encode("utf-8")
        self._handle_inbound_raw(topic, raw_bytes)

    def inject_inbound_pubsub_message(self, attributes: Dict[str, str], content: Any) -> None:
        """In-process PubSub injection for testing without live GCP PubSub."""
        raw_bytes = json.dumps(content).encode("utf-8")
        self._handle_inbound_pubsub(attributes, raw_bytes)

    @staticmethod
    def _raise_control_error(operation: str, err_info: Dict[str, Any]) -> None:
        result = err_info.get("result", "error")
        status = err_info.get("status") or {}
        raw_level = status.get("level")
        default_level = 400 if result == "conflict" else 500
        level = default_level if raw_level is None else int(raw_level)
        category = status.get("category", "unknown")
        message = status.get("message", f"UUFI control {result}")
        detail = status.get("detail")
        update_from = err_info.get("update_from")
        raise UUFIControlError(
            operation=operation,
            result=result,
            category=category,
            level=level,
            message=message,
            detail=detail,
            update_from=update_from,
        )

    # --------------------------------------------------------------------------
    # Single-Channel Session / Liveness Query (/uufi/c/config/udmi)
    # --------------------------------------------------------------------------

    def handshake(self, timeout_sec: float = 10.0) -> Dict[str, Any]:
        """Executes single-channel UUFI session/liveness query on /uufi/c/config/udmi."""
        tx_id = f"UUFI:sess:{uuid.uuid4().hex[:8]}"
        topic = self.get_topic("config", "udmi")
        envelope = self.create_envelope(
            sub_type="config",
            sub_folder="udmi",
            transaction_id=tx_id,
            inner_payload={"control": {"action": "query"}},
            plane="control",
        )

        response_event = threading.Event()
        with self._lock:
            self._pending_responses[tx_id] = {
                "event": response_event,
                "response": None,
                "require_system_source": True,
                "require_principal_match": True,
                "expected_registry_id": None,
                "expected_device_id": None,
                "expected_sub_type": "config",
                "expected_sub_folder": "udmi",
                "expected_sub_set_key": None,
                "progress": [],
            }

        start_time = time.time()
        last_publish = 0.0
        try:
            while time.time() - start_time < timeout_sec:
                if time.time() - last_publish >= 5.0:
                    self._publish_raw(topic, envelope)
                    last_publish = time.time()
                if response_event.wait(timeout=0.5):
                    break

            with self._lock:
                slot = self._pending_responses.pop(tx_id, None)
                if slot and slot.get("control_error") is not None:
                    self._raise_control_error("session query", slot["control_error"])
                if slot and slot.get("response"):
                    resp_content = slot["response"]["content"]
                    version = resp_content.get("version")
                    setup = resp_content.get("setup")
                    functions_min = setup.get("functions_min") if isinstance(setup, dict) else None
                    functions_max = setup.get("functions_max") if isinstance(setup, dict) else None
                    if (
                        not isinstance(version, str)
                        or not version
                        or not isinstance(setup, dict)
                        or not isinstance(functions_min, int)
                        or isinstance(functions_min, bool)
                        or not isinstance(functions_max, int)
                        or isinstance(functions_max, bool)
                        or functions_min < 1
                        or functions_max < functions_min
                    ):
                        raise RuntimeError(
                            f"Invalid UUFI session reply payload: {resp_content!r}"
                        )
                    self.version = version
                    self.functions_min = functions_min
                    self.functions_max = functions_max
                    self.handshake_status = "ACTIVE"
                    return {
                        "status": "ACTIVE",
                        "version": version,
                        "functions_min": functions_min,
                        "functions_max": functions_max,
                        "transaction_id": tx_id,
                        "reply_topic": topic,
                    }
        finally:
            with self._lock:
                self._pending_responses.pop(tx_id, None)

        raise TimeoutError(
            f"UUFI session query timed out after {timeout_sec}s awaiting reply on {topic} "
            f"for {tx_id}"
        )

    # --------------------------------------------------------------------------
    # Scoped Full-Replacement Configuration Mutations
    # --------------------------------------------------------------------------

    def publish_config(
        self,
        registry_id: str,
        device_id: str,
        sub_folder: str,
        payload: Dict[str, Any],
        wait_for_ack: bool = True,
        timeout_sec: float = 15.0,
        sub_set_key: Optional[str] = None,
        update_from: Optional[str] = None,
    ) -> Dict[str, Any]:
        """Publishes a scoped full-replacement config update (full, sub-block, or subSetKey)."""
        if not isinstance(payload, dict):
            raise TypeError("UUFI config content must be a dict")
        if "control" in payload:
            raise ValueError(
                "Control payloads are not permitted in publish_config; "
                "use query_config or delete_config"
            )
        if sub_folder not in CONFIG_QUERY_FOLDERS:
            raise ValueError(f"Unsupported config write sub_folder: {sub_folder!r}")
        topic = self.get_topic(
            "config",
            sub_folder,
            registry_id=registry_id,
            device_id=device_id,
            sub_set_key=sub_set_key,
        )
        envelope = self.create_envelope(
            sub_type="config",
            sub_folder=sub_folder,
            registry_id=registry_id,
            device_id=device_id,
            inner_payload=payload,
            sub_set_key=sub_set_key,
            update_from=update_from,
            plane="data",
        )
        tx_id = envelope["transactionId"]

        if not wait_for_ack:
            self._publish_raw(topic, envelope)
            result: Dict[str, Any] = {
                "status": "DISPATCHED",
                "topic": topic,
                "transaction_id": tx_id,
                "publish_time": envelope["publishTime"],
                "registry_id": registry_id,
                "device_id": device_id,
                "sub_folder": sub_folder,
            }
            if sub_set_key is not None:
                result["sub_set_key"] = sub_set_key
            return result

        response_event = threading.Event()
        with self._lock:
            self._pending_responses[tx_id] = {
                "event": response_event,
                "response": None,
                "require_system_source": True,
                "require_principal_match": True,
                "expected_registry_id": registry_id,
                "expected_device_id": device_id,
                "expected_sub_type": "config",
                "expected_sub_folder": sub_folder,
                "expected_sub_set_key": sub_set_key,
                "progress": [],
            }

        channel_label = (
            f"config/{sub_folder}/{sub_set_key}" if sub_set_key else f"config/{sub_folder}"
        )
        try:
            self._publish_raw(topic, envelope)
            if response_event.wait(timeout=timeout_sec):
                with self._lock:
                    slot = self._pending_responses.pop(tx_id, None)
                    if slot and slot.get("control_error") is not None:
                        self._raise_control_error(channel_label, slot["control_error"])
                    if slot and slot.get("response"):
                        resp_env = slot["response"].get("envelope") or {}
                        resp_content = slot["response"]["content"]
                        if resp_env.get("plane") != "data":
                            control_block = (
                                resp_content.get("control")
                                if isinstance(resp_content, dict)
                                else None
                            )
                            result_val = (
                                control_block.get("result")
                                if isinstance(control_block, dict)
                                else None
                            )
                            raise UUFIControlError(
                                operation=channel_label,
                                result=result_val if isinstance(result_val, str) else "error",
                                category="validation.device.schema",
                                level=500,
                                message=(
                                    f"Unexpected {resp_env.get('plane')!r} plane reply "
                                    f"(control.result={result_val!r})"
                                ),
                                update_from=resp_env.get("updateFrom"),
                            )
                        ack_result: Dict[str, Any] = {
                            "status": "ACKNOWLEDGED",
                            "topic": topic,
                            "transaction_id": tx_id,
                            "publish_time": envelope["publishTime"],
                            "registry_id": registry_id,
                            "device_id": device_id,
                            "sub_folder": sub_folder,
                            "ack": resp_content,
                            "progress": list(slot.get("progress", [])),
                        }
                        if sub_set_key is not None:
                            ack_result["sub_set_key"] = sub_set_key
                        if resp_env.get("updateFrom") is not None:
                            ack_result["update_from"] = resp_env["updateFrom"]
                        return ack_result
        finally:
            with self._lock:
                self._pending_responses.pop(tx_id, None)

        raise TimeoutError(
            f"Config ack timed out after {timeout_sec}s for {registry_id}/{device_id} "
            f"{channel_label} ({tx_id})"
        )

    def delete_config(
        self,
        registry_id: str,
        device_id: str,
        sub_folder: str,
        sub_set_key: Optional[str] = None,
        wait_for_ack: bool = True,
        timeout_sec: float = 15.0,
        update_from: Optional[str] = None,
    ) -> Dict[str, Any]:
        """Deletes a scoped subSetKey entry or an entire config sub-block via action='delete'."""
        if sub_set_key is None:
            if sub_folder not in CONFIG_SUBBLOCK_FOLDERS:
                raise ValueError(
                    f"Whole-block config delete is not supported for sub_folder={sub_folder!r}"
                )
        topic = self.get_topic(
            "config",
            sub_folder,
            registry_id=registry_id,
            device_id=device_id,
            sub_set_key=sub_set_key,
        )
        envelope = self.create_envelope(
            sub_type="config",
            sub_folder=sub_folder,
            registry_id=registry_id,
            device_id=device_id,
            inner_payload={"control": {"action": "delete"}},
            sub_set_key=sub_set_key,
            update_from=update_from,
            plane="control",
        )
        tx_id = envelope["transactionId"]

        if not wait_for_ack:
            self._publish_raw(topic, envelope)
            dispatched: Dict[str, Any] = {
                "status": "DISPATCHED",
                "topic": topic,
                "transaction_id": tx_id,
                "publish_time": envelope["publishTime"],
                "registry_id": registry_id,
                "device_id": device_id,
                "sub_folder": sub_folder,
            }
            if sub_set_key is not None:
                dispatched["sub_set_key"] = sub_set_key
            return dispatched

        response_event = threading.Event()
        with self._lock:
            self._pending_responses[tx_id] = {
                "event": response_event,
                "response": None,
                "require_system_source": True,
                "require_principal_match": True,
                "expected_registry_id": registry_id,
                "expected_device_id": device_id,
                "expected_sub_type": "config",
                "expected_sub_folder": sub_folder,
                "expected_sub_set_key": sub_set_key,
                "progress": [],
            }

        channel_label = (
            f"config/{sub_folder}/{sub_set_key}" if sub_set_key else f"config/{sub_folder}"
        )
        try:
            self._publish_raw(topic, envelope)
            if response_event.wait(timeout=timeout_sec):
                with self._lock:
                    slot = self._pending_responses.pop(tx_id, None)
                    if slot and slot.get("control_error") is not None:
                        self._raise_control_error(f"{channel_label} delete", slot["control_error"])
                    if slot and slot.get("response"):
                        resp_content = slot["response"]["content"]
                        resp_env = slot["response"].get("envelope") or {}
                        if resp_env.get("plane") != "control":
                            raise UUFIControlError(
                                operation=f"{channel_label} delete",
                                result="error",
                                category="validation.device.schema",
                                level=500,
                                message=(
                                    f"Unexpected {resp_env.get('plane')!r} plane reply "
                                    f"for {channel_label} delete"
                                ),
                                update_from=resp_env.get("updateFrom"),
                            )
                        control_block = (
                            resp_content.get("control")
                            if isinstance(resp_content, dict)
                            else None
                        )
                        result_val = (
                            control_block.get("result")
                            if isinstance(control_block, dict)
                            else None
                        )
                        if result_val not in ("deleted", "missing"):
                            raise UUFIControlError(
                                operation=f"{channel_label} delete",
                                result=result_val if isinstance(result_val, str) else "error",
                                category="validation.device.schema",
                                level=500,
                                message=(
                                    f"Unexpected delete_config result for {channel_label}: "
                                    f"{result_val!r}"
                                ),
                                update_from=resp_env.get("updateFrom"),
                            )
                        del_result: Dict[str, Any] = {
                            "status": "ACKNOWLEDGED",
                            "result": result_val,
                            "topic": topic,
                            "transaction_id": tx_id,
                            "publish_time": envelope["publishTime"],
                            "registry_id": registry_id,
                            "device_id": device_id,
                            "sub_folder": sub_folder,
                            "progress": list(slot.get("progress", [])),
                        }
                        if sub_set_key is not None:
                            del_result["sub_set_key"] = sub_set_key
                        if resp_env.get("updateFrom") is not None:
                            del_result["update_from"] = resp_env["updateFrom"]
                        return del_result
        finally:
            with self._lock:
                self._pending_responses.pop(tx_id, None)

        raise TimeoutError(
            f"Config delete ack timed out after {timeout_sec}s for {registry_id}/{device_id} "
            f"{channel_label} ({tx_id})"
        )

    # --------------------------------------------------------------------------
    # Single-Channel Queries
    # --------------------------------------------------------------------------

    def _execute_query(
        self,
        sub_type: str,
        sub_folder: str,
        registry_id: str,
        device_id: str,
        tx_prefix: str,
        timeout_sec: float,
        sub_set_key: Optional[str] = None,
    ) -> Dict[str, Any]:
        tx_id = f"UUFI:{tx_prefix}:{uuid.uuid4().hex[:8]}"
        req_topic = self.get_topic(
            sub_type,
            sub_folder,
            registry_id=registry_id,
            device_id=device_id,
            sub_set_key=sub_set_key,
        )
        envelope = self.create_envelope(
            sub_type=sub_type,
            sub_folder=sub_folder,
            registry_id=registry_id,
            device_id=device_id,
            transaction_id=tx_id,
            inner_payload={"control": {"action": "query"}},
            sub_set_key=sub_set_key,
            plane="control",
        )

        response_event = threading.Event()
        with self._lock:
            self._pending_responses[tx_id] = {
                "event": response_event,
                "response": None,
                "require_system_source": True,
                "require_principal_match": True,
                "expected_registry_id": registry_id,
                "expected_device_id": device_id,
                "expected_sub_type": sub_type,
                "expected_sub_folder": sub_folder,
                "expected_sub_set_key": sub_set_key,
                "progress": [],
            }

        channel_label = (
            f"{sub_type}/{sub_folder}/{sub_set_key}"
            if sub_set_key
            else f"{sub_type}/{sub_folder}"
        )
        try:
            self._publish_raw(req_topic, envelope)
            if response_event.wait(timeout=timeout_sec):
                with self._lock:
                    slot = self._pending_responses.pop(tx_id, None)
                    if slot and slot.get("control_error") is not None:
                        self._raise_control_error(f"{channel_label} query", slot["control_error"])
                    if slot and slot.get("response"):
                        resp_content = slot["response"]["content"]
                        resp_env = slot["response"].get("envelope") or {}
                        if resp_env.get("plane") == "control":
                            control_block = (
                                resp_content.get("control")
                                if isinstance(resp_content, dict)
                                else None
                            )
                            result_val = (
                                control_block.get("result")
                                if isinstance(control_block, dict)
                                else None
                            )
                            if result_val == "missing":
                                missing_res: Dict[str, Any] = {"found": False, "data": None}
                                if resp_env.get("updateFrom") is not None:
                                    missing_res["update_from"] = resp_env["updateFrom"]
                                return missing_res
                            raise RuntimeError(
                                f"Unexpected control reply for {channel_label} query: "
                                f"{result_val!r}"
                            )
                        query_result: Dict[str, Any] = {"found": True, "data": resp_content}
                        if resp_env.get("updateFrom") is not None:
                            query_result["update_from"] = resp_env["updateFrom"]
                        return query_result
        finally:
            with self._lock:
                self._pending_responses.pop(tx_id, None)

        raise TimeoutError(
            f"{channel_label} query timed out after {timeout_sec}s for device {device_id}"
        )

    def query_config(
        self,
        registry_id: str,
        device_id: str,
        sub_folder: str,
        sub_set_key: Optional[str] = None,
        timeout_sec: float = 15.0,
    ) -> Dict[str, Any]:
        """Queries device config via action='query' on config/<subFolder>[/<subSetKey>]."""
        if sub_folder not in CONFIG_QUERY_FOLDERS:
            raise ValueError(f"Unsupported config query sub_folder: {sub_folder!r}")
        return self._execute_query(
            sub_type="config",
            sub_folder=sub_folder,
            registry_id=registry_id,
            device_id=device_id,
            tx_prefix="config",
            timeout_sec=timeout_sec,
            sub_set_key=sub_set_key,
        )

    def query_system_model(
        self,
        registry_id: str,
        device_id: str,
        timeout_sec: float = 15.0,
    ) -> Dict[str, Any]:
        """Queries device system model via action='query' on model/system."""
        return self._execute_query(
            sub_type="model",
            sub_folder="system",
            registry_id=registry_id,
            device_id=device_id,
            tx_prefix="model",
            timeout_sec=timeout_sec,
        )

    def query_cloud_model(
        self,
        registry_id: str,
        device_id: str,
        timeout_sec: float = 15.0,
    ) -> Dict[str, Any]:
        """Queries device cloud model via action='query' on model/cloud."""
        return self._execute_query(
            sub_type="model",
            sub_folder="cloud",
            registry_id=registry_id,
            device_id=device_id,
            tx_prefix="cloud",
            timeout_sec=timeout_sec,
        )

    def query_state(
        self,
        registry_id: str,
        device_id: str,
        sub_folder: str,
        sub_set_key: Optional[str] = None,
        timeout_sec: float = 15.0,
    ) -> Dict[str, Any]:
        """Queries cached device state via action='query' on state/<subFolder>[/<subSetKey>]."""
        if sub_folder not in STATE_QUERY_FOLDERS:
            raise ValueError(f"Unsupported state query sub_folder: {sub_folder!r}")
        return self._execute_query(
            sub_type="state",
            sub_folder=sub_folder,
            registry_id=registry_id,
            device_id=device_id,
            tx_prefix="state",
            timeout_sec=timeout_sec,
            sub_set_key=sub_set_key,
        )

    # --------------------------------------------------------------------------
    # Event Stream Polling
    # --------------------------------------------------------------------------

    def poll_events(
        self,
        cursor: int = 0,
        timeout_sec: float = 0.0,
        sub_types: Optional[List[str]] = None,
        sub_folders: Optional[List[str]] = None,
        registry_id: Optional[str] = None,
        device_id: Optional[str] = None,
        sub_set_keys: Optional[List[str]] = None,
    ) -> Dict[str, Any]:
        """Retrieves uncorrelated inbound messages from the ring buffer since cursor."""
        type_filter = set(sub_types) if sub_types else None
        folder_filter = set(sub_folders) if sub_folders else None
        subset_filter = set(sub_set_keys) if sub_set_keys else None

        def _gather_matching() -> Tuple[List[Dict[str, Any]], int]:
            matched: List[Dict[str, Any]] = []
            max_id = cursor
            for item in self._event_buffer:
                item_id = item["id"]
                if item_id <= cursor:
                    continue
                max_id = max(max_id, item_id)

                if type_filter and item.get("sub_type") not in type_filter:
                    continue
                if folder_filter and item.get("sub_folder") not in folder_filter:
                    continue
                if subset_filter and item.get("sub_set_key") not in subset_filter:
                    continue
                if registry_id and item.get("registry_id") != registry_id:
                    continue
                if device_id and item.get("device_id") != device_id:
                    continue

                matched.append(item)
            return matched, max_id

        with self._lock:
            events, next_cursor = _gather_matching()
            if events or timeout_sec <= 0:
                return {"cursor": next_cursor, "events": events}

            deadline = time.time() + timeout_sec
            while not events and time.time() < deadline:
                remaining = max(0.01, deadline - time.time())
                self._event_condition.wait(timeout=remaining)
                events, next_cursor = _gather_matching()

            return {"cursor": next_cursor, "events": events}

    # --------------------------------------------------------------------------
    # Publication Mechanics
    # --------------------------------------------------------------------------

    def _publish_raw(self, topic: str, envelope: Dict[str, Any]) -> None:
        """Publishes envelope via MQTT (`content` wrapper) or PubSub (attributes + JSON data)."""
        record: Dict[str, Any] = {
            "topic": topic,
            "envelope": envelope,
            "transport": self.transport,
            "timestamp": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
        }
        if self.transport == "pubsub":
            attributes = {
                k: str(v) for k, v in envelope.items() if k != "content" and v is not None
            }
            data_bytes = json.dumps(envelope.get("content")).encode("utf-8")
            record["attributes"] = attributes
            record["data"] = data_bytes

        if self.transport == "pubsub":
            if self._pubsub_publisher and self.is_connected and self._pubsub_topic_path:
                future = self._pubsub_publisher.publish(
                    self._pubsub_topic_path,
                    record["data"],
                    **record["attributes"],
                )
                future.result(timeout=5.0)
            elif not self.offline_capture:
                raise ConnectionError("UUFI PubSub transport is not connected")
        elif self._mqtt_client and self.is_connected:
            raw_data = json.dumps(envelope)
            inf = self._mqtt_client.publish(topic, raw_data, qos=1, retain=False)
            inf.wait_for_publish(timeout=5.0)
        elif not self.offline_capture:
            raise ConnectionError(
                f"UUFI MQTT transport is not connected to {self.host}:{self.port}"
            )

        with self._lock:
            self._published_messages.append(record)

    def get_published_messages(self) -> List[Dict[str, Any]]:
        """Returns log of published messages for inspection or testing."""
        with self._lock:
            return list(self._published_messages)
