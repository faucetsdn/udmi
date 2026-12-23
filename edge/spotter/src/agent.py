"""UDMI Spotter Core Agent.

Unified single-process edge node implementing network discovery,
remote ephemeral packet capture (PCAP), and automated lifecycle management.
"""

import argparse
import functools
import hashlib
import json
import logging
import os
import pathlib
import signal
import socket
import sys
import time
from typing import Any, Dict, Optional, Sequence, Union

from udmi.core.factory import ClientConfig, create_device
from udmi.core.managers import LocalnetManager
from udmi.core.messaging.mqtt_messaging_client import TlsConfig
from udmi.schema import (
    AuthProvider,
    Basic,
    DataModel,
    EndpointConfiguration,
    Jwt,
    Protocol,
    StateSystemHardware,
    SystemState,
)

try:
  from host_telemetry import (
      get_host_hardware_info,
      get_host_os_info,
  )
  from manager.discovery import SpotterDiscoveryManager
  from manager.system import SpotterSystemManager
  from mqtt import PublicKeyLogger, attach_public_key_logger
  from providers.bacnet import BacnetFamilyProvider
  from providers.ether import EtherFamilyProvider
  from providers.passive import PassiveFamilyProvider
except ImportError:
  from edge.spotter.src.host_telemetry import (
      get_host_hardware_info,
      get_host_os_info,
  )
  from edge.spotter.src.manager.discovery import SpotterDiscoveryManager
  from edge.spotter.src.manager.system import SpotterSystemManager
  from edge.spotter.src.mqtt import PublicKeyLogger, attach_public_key_logger
  from edge.spotter.src.providers.bacnet import BacnetFamilyProvider
  from edge.spotter.src.providers.ether import EtherFamilyProvider
  from edge.spotter.src.providers.passive import PassiveFamilyProvider


LOGGER = logging.getLogger("spotter_agent")
INSTALLED_VERSION_FILE = "installed_version.txt"
MAX_INSTALLED_VERSION_BYTES = 1024


def get_installed_version(
    search_paths: Optional[Sequence[Union[str, os.PathLike[str]]]] = None,
) -> str:
  """Reads the installed Spotter version, returning 'unknown' if unavailable."""
  if search_paths is None:
    agent_dir = pathlib.Path(__file__).resolve().parent
    candidates = (
        agent_dir / INSTALLED_VERSION_FILE,
        agent_dir.parent / INSTALLED_VERSION_FILE,
    )
  else:
    candidates = tuple(pathlib.Path(path) for path in search_paths)

  for path in candidates:
    try:
      with open(path, "rb") as f:
        raw = f.read(MAX_INSTALLED_VERSION_BYTES + 1)
      if len(raw) > MAX_INSTALLED_VERSION_BYTES:
        continue
      content = raw.decode("utf-8", errors="strict").strip()
    except (OSError, UnicodeDecodeError, ValueError):
      continue
    if content:
      return content
  return "unknown"


def merge_dicts(
    base: Dict[str, Any], override: Dict[str, Any]
) -> Dict[str, Any]:
  """Recursively merges two dictionaries.

  Args:
      base: Base configuration dictionary to be updated.
      override: Configuration dictionary with overriding values.

  Returns:
      The recursively merged dictionary.
  """
  for key, value in override.items():
    if isinstance(value, dict) and key in base and isinstance(base[key], dict):
      base[key] = merge_dicts(base[key], value)
    else:
      base[key] = value
  return base


def load_config(config_file: str) -> Dict[str, Any]:
  """Reads config file and merges overlay configs from configs_dir if set.

  Args:
      config_file: Path to the primary JSON configuration file.

  Returns:
      The merged configuration dictionary.
  """
  with open(config_file, "r", encoding="utf-8") as f:
    config = json.load(f)

  base_dir = os.path.dirname(os.path.abspath(config_file))
  mqtt_cfg = config.get("mqtt")
  configs_dir = config.get("configs_dir") or (
      mqtt_cfg.get("configs_dir") if isinstance(mqtt_cfg, dict) else None
  )
  if configs_dir:
    if not os.path.isdir(configs_dir):
      candidate = resolve_config_path(base_dir, configs_dir)
      if candidate and os.path.isdir(candidate):
        configs_dir = candidate
      else:
        base_candidate = os.path.join(base_dir, os.path.basename(configs_dir))
        if os.path.isdir(base_candidate):
          configs_dir = base_candidate

  if configs_dir and os.path.isdir(configs_dir):
    for extra_file in sorted(pathlib.Path(configs_dir).glob("*.json")):
      try:
        with open(extra_file, "r", encoding="utf-8") as f:
          overlay = json.load(f)
        config = merge_dicts(config, overlay)
      except (json.JSONDecodeError, OSError) as err:
        LOGGER.warning(
            "Failed to load config overlay from %s: %s", extra_file, err
        )
  return config


# TODO: Remove legacy depth translation once Discovery Node is completely
# replaced.
LEGACY_DEPTH_MAP: Dict[str, str] = {
    "ping": "entries",
    "ports": "details",
    "services": "parts",
}


def normalize_discovery_config(payload: Dict[str, Any]) -> Dict[str, Any]:
  """Normalizes legacy discovery depths from discovery_node configs.

  Maps legacy depth strings ('ping', 'ports', 'services') to canonical
  UDMI depth enums ('entries', 'details', 'parts') for families and
  enumerations.

  Args:
      payload: Raw configuration dictionary from MQTT config channel.

  Returns:
      The normalized dictionary with canonical depth enums.
  """
  if not isinstance(payload, dict):
    return payload
  discovery = payload.get("discovery")
  if isinstance(discovery, dict):
    for section in ("families", "scans"):
      entries = discovery.get(section)
      if isinstance(entries, dict):
        for entry_name, entry_conf in entries.items():
          if isinstance(entry_conf, dict) and "depth" in entry_conf:
            raw_depth = entry_conf["depth"]
            if (
                isinstance(raw_depth, str)
                and raw_depth.lower() in LEGACY_DEPTH_MAP
            ):
              canonical = LEGACY_DEPTH_MAP[raw_depth.lower()]
              LOGGER.info(
                  "Normalizing legacy discovery depth '%s' -> '%s' for %s '%s'",
                  raw_depth,
                  canonical,
                  section,
                  entry_name,
              )
              entry_conf["depth"] = canonical
    enumerations = discovery.get("enumerations")
    if isinstance(enumerations, dict):
      for enum_field, enum_val in enumerations.items():
        if (
            isinstance(enum_val, str)
            and enum_val.lower() in LEGACY_DEPTH_MAP
        ):
          canonical = LEGACY_DEPTH_MAP[enum_val.lower()]
          LOGGER.info(
              "Normalizing legacy discovery depth '%s' -> '%s' for"
              " enumeration '%s'",
              enum_val,
              canonical,
              enum_field,
          )
          enumerations[enum_field] = canonical
  return payload


def resolve_config_path(
    base_dir: Optional[str], path: Optional[str]
) -> Optional[str]:
  """Resolves config path against base directory, handling container mounts.

  Args:
      base_dir: Directory containing the primary config file.
      path: File or directory path specified in configuration.

  Returns:
      Resolved path on the filesystem.
  """
  if not path:
    return path
  if base_dir and not os.path.isabs(path):
    return os.path.normpath(os.path.join(base_dir, path))
  if base_dir and os.path.isabs(path) and not os.path.exists(path):
    # Check if basename or relative sub-path exists under base_dir
    rel_candidate = os.path.normpath(
        os.path.join(base_dir, os.path.basename(path))
    )
    if os.path.exists(rel_candidate):
      LOGGER.info("Remapped missing config path %s -> %s", path, rel_candidate)
      return rel_candidate
    parts = pathlib.Path(path).parts
    for i in range(1, len(parts)):
      sub_candidate = os.path.normpath(os.path.join(base_dir, *parts[i:]))
      if os.path.exists(sub_candidate):
        LOGGER.info(
            "Remapped missing config path %s -> %s", path, sub_candidate
        )
        return sub_candidate
  return path


def calculate_local_password(key_file: str) -> str:
  """Calculates password for udmi_local authentication mechanism."""
  base_path, _, _ = key_file.rpartition(".")
  pkcs_file = f"{base_path}.pkcs8"
  if not os.path.exists(pkcs_file):
    pkcs_file = key_file
  with open(pkcs_file, "rb") as f:
    key_bytes = f.read()
    h = hashlib.sha256(key_bytes).hexdigest()
    return h[:8]


def build_endpoint_config(
    config: Dict[str, Any], base_dir: Optional[str] = None
) -> EndpointConfiguration:
  """Builds a single UDMI EndpointConfiguration."""
  mqtt_config = config.get("mqtt", {})
  device_id = mqtt_config.get("device_id")
  registry_id = mqtt_config.get("registry_id")
  host = mqtt_config.get("host", "localhost")
  port = int(mqtt_config.get("port", 8883))
  algorithm = mqtt_config.get("algorithm", "RS256")
  auth_mechanism = mqtt_config.get("authentication_mechanism", "jwt_gcp")
  key_file = resolve_config_path(base_dir, mqtt_config.get("key_file"))
  cert_file = resolve_config_path(base_dir, mqtt_config.get("cert_file"))
  ca_file = resolve_config_path(base_dir, mqtt_config.get("ca_file"))

  if auth_mechanism == "jwt_gcp":
    topic_prefix = "/devices/"
    proj_id = mqtt_config.get("project_id")
    region = mqtt_config.get("region")
    client_id = (
        f"projects/{proj_id}/locations/{region}/registries/{registry_id}/"
        f"devices/{device_id}"
    )
  else:
    topic_prefix = f"/r/{registry_id}/d/"
    client_id = f"/r/{registry_id}/d/{device_id}"

  if "client_id" in mqtt_config:
    client_id = mqtt_config["client_id"]

  auth_provider = None
  if auth_mechanism == "udmi_local":
    username = f"/r/{registry_id}/d/{device_id}"
    password = calculate_local_password(key_file)
    auth_provider = AuthProvider(
        basic=Basic(
            username=username,
            password=password,
        )
    )
  elif auth_mechanism in ("jwt_gcp", "jwt"):
    auth_provider = AuthProvider(
        jwt=Jwt(audience=mqtt_config.get("project_id"))
    )

  return EndpointConfiguration(
      client_id=client_id,
      hostname=host,
      port=port,
      topic_prefix=topic_prefix,
      algorithm=algorithm,
      auth_provider=auth_provider,
      ca_file=ca_file,
      cert_file=cert_file,
      key_file=key_file,
      protocol=Protocol.mqtt,
  )


def wait_for_broker_readiness(
    host: str, port: int, timeout_sec: int = 30
) -> bool:
  """Probes broker host and port with retry backoff for network readiness."""
  start_time = time.time()
  LOGGER.info(
      "Verifying connectivity to MQTT broker at %s:%d (timeout: %ds)...",
      host,
      port,
      timeout_sec,
  )
  while time.time() - start_time < timeout_sec:
    try:
      with socket.create_connection((host, port), timeout=2.0):
        LOGGER.info("MQTT broker is reachable at %s:%d.", host, port)
        return True
    except (ConnectionRefusedError, OSError, socket.error) as e:
      LOGGER.debug(
          "Broker at %s:%d not yet ready: %s. Retrying in 1s...", host, port, e
      )
      time.sleep(1)

  LOGGER.warning(
      "Broker at %s:%d could not be reached within %ds timeout.",
      host,
      port,
      timeout_sec,
  )
  return False


def strip_none_fields(obj: Any) -> Any:
  """Recursively removes None entries from dicts while preserving list items."""
  if isinstance(obj, dict):
    return {
        k: strip_none_fields(v)
        for k, v in obj.items()
        if v is not None
    }
  if isinstance(obj, list):
    return [strip_none_fields(v) for v in obj]
  return obj


def build_bacnet_provider(config: Dict[str, Any]) -> BacnetFamilyProvider:
  """Instantiates BacnetFamilyProvider from runtime bacnet configuration."""
  bacnet_cfg = config.get("bacnet") or {}
  kwargs: Dict[str, Any] = {
      "bacnet_ip": bacnet_cfg.get("ip"),
      "bacnet_port": bacnet_cfg.get("port"),
  }
  raw_device_id = bacnet_cfg.get("device_id")
  raw_device_id_str = (
      str(raw_device_id) if raw_device_id is not None else ""
  )
  if (
      raw_device_id is not None
      and not isinstance(raw_device_id, bool)
      and raw_device_id_str.isascii()
      and raw_device_id_str.isdigit()
  ):
    dev_id = int(raw_device_id_str)
    if 0 <= dev_id < 4194303:
      kwargs["bacnet_device_id"] = dev_id
    else:
      LOGGER.warning(
          "Ignoring out-of-range bacnet.device_id %r (expected 0..4194302)",
          raw_device_id,
      )
  elif raw_device_id is not None:
    LOGGER.warning("Ignoring invalid bacnet.device_id %r", raw_device_id)
  return BacnetFamilyProvider(**kwargs)


def enable_non_null_serialization() -> None:
  """Configures UDMI DataModel JSON serialization to omit null fields."""
  if getattr(DataModel, "_spotter_non_null_patched", False):
    return
  orig_to_json = DataModel.to_json

  def _non_null_to_json(self: DataModel, *args: Any, **kwargs: Any) -> str:
    raw_json = orig_to_json(self, *args, **kwargs)
    cleaned = strip_none_fields(json.loads(raw_json))
    dump_kwargs = {
        k: kwargs[k]
        for k in ("indent", "separators", "ensure_ascii", "sort_keys")
        if k in kwargs
    }
    return json.dumps(cleaned, **dump_kwargs)

  DataModel.to_json = _non_null_to_json  # type: ignore[method-assign]
  setattr(DataModel, "_spotter_non_null_patched", True)


def main():
  """Main agent launcher."""
  enable_non_null_serialization()
  parser = argparse.ArgumentParser(
      description="Start Spotter Unified Edge Node"
  )
  parser.add_argument(
      "--config_file", type=str, help="path to config file", required=True
  )
  parser.add_argument(
      "--serial_no", type=str, help="optional serial number", default="NA"
  )
  args = parser.parse_args()

  # Read config (and merge overlays if configs_dir is set)
  config = load_config(args.config_file)

  # Normalize relative certificate and key paths against the config directory
  base_dir = os.path.dirname(os.path.abspath(args.config_file))
  mqtt_config = config.setdefault("mqtt", {})
  for path_key in ("key_file", "cert_file", "ca_file", "public_key_file"):
    raw_path = mqtt_config.get(path_key)
    if isinstance(raw_path, str):
      raw_path = raw_path.strip()
      if raw_path and "\x00" not in raw_path:
        mqtt_config[path_key] = resolve_config_path(base_dir, raw_path)

  # Setup logging
  log_level_str = str(config.get("log_level", "INFO")).upper()
  log_level = getattr(logging, log_level_str, logging.INFO)

  handlers = [logging.StreamHandler(sys.stdout)]
  log_file = None
  if os.path.exists("/var/log/spotter") and os.access(
      "/var/log/spotter", os.W_OK
  ):
    log_file = "/var/log/spotter/agent.log"
  elif os.path.exists("out/spotter") and os.access("out/spotter", os.W_OK):
    log_file = "out/spotter/agent.log"
  elif os.path.exists("out") and os.access("out", os.W_OK):
    os.makedirs("out/spotter", exist_ok=True)
    log_file = "out/spotter/agent.log"

  if log_file:
    handlers.append(logging.FileHandler(log_file))

  logging.basicConfig(
      format="%(asctime)s|%(levelname)s|%(module)s:%(funcName)s %(message)s",
      handlers=handlers,
      level=log_level,
  )
  LOGGER.setLevel(log_level)

  # Register OS signal handlers before emitting the startup log line
  device = None

  def handle_signal(signum, frame):
    del frame
    LOGGER.info("Signal %s received. Shutting down Spotter...", signum)
    if device:
      device.stop()
    sys.exit(0)

  signal.signal(signal.SIGINT, handle_signal)
  signal.signal(signal.SIGTERM, handle_signal)

  serial_no = (args.serial_no or "").strip() or "NA"
  LOGGER.info(
      "Starting UDMI Spotter Unified Agent (Serial: %s)...", serial_no
  )

  endpoint_config = build_endpoint_config(config)
  LOGGER.info("Endpoint Config: %s", endpoint_config)

  # Verify broker readiness with retry backoff before launching client
  if endpoint_config.hostname and endpoint_config.port:
    connect_timeout = int(
        config.get("mqtt", {}).get("connect_timeout_sec", 30)
    )
    wait_for_broker_readiness(
        endpoint_config.hostname,
        int(endpoint_config.port),
        timeout_sec=connect_timeout,
    )

  key_file = config.get("mqtt", {}).get("key_file")
  ca_file = config.get("mqtt", {}).get("ca_file")
  cert_file = config.get("mqtt", {}).get("cert_file")
  insecure_tls = (
      config.get("mqtt", {}).get("authentication_mechanism") == "udmi_local"
  )
  tls_config = TlsConfig(
      ca_certs=ca_file,
      cert_file=cert_file,
      key_file=key_file,
      insecure=insecure_tls,
  )
  client_config = ClientConfig(tls_config=tls_config)

  # Initialize Managers with cleanly constructed SystemState
  metrics_rate_sec = int(
      config.get("system", {}).get("metrics_rate_sec", 300)
  )
  circuit_breaker_mem_pct = float(
      config.get("system", {}).get("circuit_breaker_mem_pct", 85.0)
  )

  os_info = get_host_os_info()
  os_name = (
      os_info.get("PRETTY_NAME") or os_info.get("NAME") or "Linux"
      if os_info
      else "Linux"
  )
  os_version = (
      os_info.get("VERSION_ID")
      or os_info.get("VERSION")
      or os_info.get("VERSION_CODENAME")
      or "unknown"
  ) if os_info else "unknown"

  hw_config = config.get("system", {}).get("hardware", {})
  hw_probed = get_host_hardware_info()
  make = hw_config.get("make") or hw_probed.get("make") or "UDMI"
  model = hw_config.get("model") or hw_probed.get("model") or "Spotter"

  initial_system_state = SystemState(
      serial_no=serial_no,
      hardware=StateSystemHardware(make=make, model=model),
      software={
          "os": os_name,
          "os_version": os_version,
          "version": get_installed_version(),
      },
  )

  system_manager = SpotterSystemManager(
      system_state=initial_system_state,
      max_mem_pct=circuit_breaker_mem_pct,
      metrics_rate_sec=metrics_rate_sec,
  )

  def is_truthy(val: Any) -> bool:
    if val is None:
      return True
    if isinstance(val, bool):
      return val
    if isinstance(val, str):
      return val.lower() not in ("false", "0", "no", "off")
    return bool(val)

  udmi_cfg = config.get("udmi")
  raw_disc_cfg = (
      udmi_cfg.get("discovery") if isinstance(udmi_cfg, dict) else None
  )
  discovery_cfg = raw_disc_cfg if isinstance(raw_disc_cfg, dict) else {}
  raw_mode = discovery_cfg.get("mode")
  discovery_mode = "full" if raw_mode is None else raw_mode
  is_capture_only = (
      isinstance(discovery_mode, str)
      and discovery_mode.strip().lower() == "capture_only"
  )
  bacnet_enabled = (
      False if is_capture_only else is_truthy(discovery_cfg.get("bacnet", True))
  )
  ether_enabled = (
      False if is_capture_only else is_truthy(discovery_cfg.get("ether", True))
  )
  ipv4_enabled = (
      False if is_capture_only else is_truthy(discovery_cfg.get("ipv4", True))
  )

  localnet_manager = LocalnetManager()
  provider_factories: Dict[str, Any] = {}

  if bacnet_enabled:
    localnet_manager.register_provider(
        "bacnet",
        build_bacnet_provider(config),
    )

  if ether_enabled:
    ether_cfg = config.get("ether", {})
    try:
      ping_concurrency = int(ether_cfg.get("ping_concurrency", 4))
    except (ValueError, TypeError):
      ping_concurrency = 4
    ether_factory = functools.partial(
        EtherFamilyProvider, ping_concurrency=ping_concurrency
    )
    provider_factories["ether"] = ether_factory
    localnet_manager.register_provider("ether", ether_factory())

  if ipv4_enabled:
    ip_cfg = config.get("ip", {})
    ipv4_factory = functools.partial(
        PassiveFamilyProvider,
        interface=ip_cfg.get("interface"),
        subnet_filter=ip_cfg.get("subnet_filter"),
    )
    provider_factories["ipv4"] = ipv4_factory
    localnet_manager.register_provider("ipv4", ipv4_factory())

  discovery_manager = SpotterDiscoveryManager(
      max_mem_pct=circuit_breaker_mem_pct,
      provider_factories=provider_factories,
      discovery_mode=discovery_mode,
  )

  # Create Unified Device
  device = create_device(
      endpoint_config,
      managers=[system_manager, localnet_manager, discovery_manager],
      client_config=client_config,
      key_file=key_file,
  )

  # Intercept and normalize legacy discovery depths from legacy
  # discovery_node configs.
  raw_handle_config = device.handle_config

  def spotter_handle_config(
      device_id: str, channel: str, payload: Dict[str, Any]
  ) -> None:
    normalize_discovery_config(payload)
    raw_handle_config(device_id, channel, payload)

  device.handle_config = spotter_handle_config
  if device.dispatcher:
    device.dispatcher.register_handler("config", spotter_handle_config)

  public_key_file = mqtt_config.get("public_key_file")
  if isinstance(public_key_file, str) and public_key_file.strip():
    attach_public_key_logger(
        device,
        PublicKeyLogger(
            public_key_file=public_key_file.strip(),
            registry_id=mqtt_config.get("registry_id") or "unknown",
            device_id=mqtt_config.get("device_id") or "unknown",
        ),
    )
  elif public_key_file is not None and not isinstance(public_key_file, str):
    LOGGER.warning(
        "Ignoring non-string mqtt.public_key_file (type=%s).",
        type(public_key_file).__name__,
    )

  LOGGER.info("Spotter Agent running...")

  max_retries = int(config.get("mqtt", {}).get("connect_retries", 3))
  retry_delay_sec = int(
      config.get("mqtt", {}).get("connect_retry_delay_sec", 2)
  )

  for attempt in range(1, max_retries + 1):
    try:
      device.run()
      break
    except Exception as err:  # pylint: disable=broad-exception-caught
      LOGGER.warning(
          "Spotter device run loop encountered error (attempt %d/%d): %s",
          attempt,
          max_retries,
          err,
      )
      if attempt < max_retries:
        time.sleep(retry_delay_sec)
      else:
        LOGGER.error(
            "Spotter device exceeded connection retry attempts (%d).",
            max_retries,
        )
        raise


if __name__ == "__main__":
  main()

