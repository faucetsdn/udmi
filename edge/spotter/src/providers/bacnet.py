"""BACnet Protocol Family Provider for UDMI Spotter."""

import concurrent.futures
from datetime import datetime, timezone
import functools
import ipaddress
import logging
import re
import threading
import time
from typing import Any, Callable, Dict, Iterable, Iterator, List, Optional, Set, Tuple, Union

try:
  import BAC0
  from BAC0.core.devices.Device import DeviceDisconnected
  from BAC0.core.io.IOExceptions import (
      NoResponseFromController,
      SegmentationNotSupported,
      Timeout as BacnetTimeout,
      UnknownPropertyError,
      UnrecognizedService,
  )
except ImportError:
  BAC0 = None
  DeviceDisconnected = ()
  NoResponseFromController = RuntimeError
  SegmentationNotSupported = ()
  BacnetTimeout = ()
  UnknownPropertyError = ()
  UnrecognizedService = ()

try:
  from providers.ether import get_mac_for_ip
except ImportError:
  from edge.spotter.src.providers.ether import get_mac_for_ip

from udmi.core.managers.providers.family_provider import FamilyProvider
from udmi.schema import (
    DiscoveryEvents,
    Entry,
    FamilyDiscovery,
    RefDiscovery,
    StateSystemHardware,
    System,
)

LOGGER = logging.getLogger(__name__)

BACNET_DEVICE_ID = 4194300
MAX_BACNET_DEVICE_ID = 4194303
MAX_BACNET_NETWORK = 65534
DEFAULT_BACNET_PORT = 47808
RESOLVE_CONCURRENCY = 3
DEFAULT_UNCHANGED_THRESHOLD_SEC = 300
_POSITIVE_INT_REGEX = re.compile(r"^[1-9][0-9]*$")
_COLON_MAC_REGEX = re.compile(r"^(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}$")
_HEX_MAC_REGEX = re.compile(r"^(?:0[xX])?([0-9a-fA-F]{12})$")

if BAC0:
  BAC0.log_level("silence")
  for _logger_name in logging.getLogger().manager.loggerDict:
    if _logger_name.startswith("BAC0"):
      logging.getLogger(_logger_name).setLevel(logging.CRITICAL)


BACNET_ACRONYMS: Dict[str, str] = {
    "analogInput": "AI",
    "analog-input": "AI",
    "analogOutput": "AO",
    "analog-output": "AO",
    "analogValue": "AV",
    "analog-value": "AV",
    "binaryInput": "BI",
    "binary-input": "BI",
    "binaryOutput": "BO",
    "binary-output": "BO",
    "binaryValue": "BV",
    "binary-value": "BV",
    "loop": "LP",
    "multiStateInput": "MSI",
    "multi-state-input": "MSI",
    "multiStateOutput": "MSO",
    "multi-state-output": "MSO",
    "multiStateValue": "MSV",
    "multi-state-value": "MSV",
    "characterstringValue": "CSV",
    "characterstring-value": "CSV",
    "datetimeValue": "DTV",
    "datetime-value": "DTV",
    "largeAnalogValue": "LAV",
    "large-analog-value": "LAV",
    "integerValue": "IV",
    "integer-value": "IV",
    "positiveIntegerValue": "PIV",
    "positive-integer-value": "PIV",
}

BACNET_STANDARD_TYPES: Dict[str, str] = {
    "analogInput": "analog-input",
    "analogOutput": "analog-output",
    "analogValue": "analog-value",
    "binaryInput": "binary-input",
    "binaryOutput": "binary-output",
    "binaryValue": "binary-value",
    "loop": "loop",
    "multiStateInput": "multi-state-input",
    "multiStateOutput": "multi-state-output",
    "multiStateValue": "multi-state-value",
    "characterstringValue": "characterstring-value",
    "datetimeValue": "datetime-value",
    "largeAnalogValue": "large-analog-value",
    "integerValue": "integer-value",
    "positiveIntegerValue": "positive-integer-value",
}

OUTPUT_OBJECT_ACRONYMS = frozenset({"AO", "BO", "MSO"})

VALUE_OBJECT_ACRONYMS = frozenset({
    "AV",
    "BV",
    "MSV",
    "CSV",
    "DTV",
    "LAV",
    "IV",
    "PIV",
})

VALID_BACNET_DEPTHS = frozenset({
    "buckets",
    "entries",
    "system",
    "details",
    "refs",
    "parts",
})

BACNET_ANCILLARY_PROP_MAP: Dict[str, str] = {
    "statusFlags": "status-flags",
    "status-flags": "status-flags",
    "status_flags": "status-flags",
    "eventState": "event-state",
    "event-state": "event-state",
    "event_state": "event-state",
    "outOfService": "out-of-service",
    "out-of-service": "out-of-service",
    "out_of_service": "out-of-service",
    "reliability": "reliability",
    "covIncrement": "cov-increment",
    "cov-increment": "cov-increment",
    "cov_increment": "cov-increment",
    "minPresValue": "min-pres-value",
    "min-pres-value": "min-pres-value",
    "min_pres_value": "min-pres-value",
    "maxPresValue": "max-pres-value",
    "max-pres-value": "max-pres-value",
    "max_pres_value": "max-pres-value",
    "resolution": "resolution",
}

_DEVICE_PROP_NAMES = (
    "objectName",
    "vendorName",
    "firmwareRevision",
    "modelName",
    "serialNumber",
    "description",
    "location",
    "applicationSoftwareVersion",
    "vendorIdentifier",
    "protocolVersion",
    "protocolRevision",
)

IpTarget = Union[ipaddress.IPv4Network, str]


def _now_rfc3339() -> str:
  """Returns the current UTC time formatted as RFC 3339 string."""
  return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _camel_to_kebab(name: str) -> str:
  """Converts a camelCase BACnet identifier into standard hyphenated form."""
  if not name:
    return name
  return re.sub(r"([a-z0-9])([A-Z])", r"\1-\2", name).lower()


def _non_empty_str(val: Any) -> Optional[str]:
  """Converts non-empty values to str, returning None for empty or None."""
  if val is None:
    return None
  text = str(val)
  return text if text != "" else None


def _parse_bacnet_networks(networks: Optional[Iterable[Any]]) -> List[int]:
  """Validates and parses BACnet network numbers ('1'..'65534')."""
  if not networks:
    return []
  parsed: List[int] = []
  for raw in networks:
    if not isinstance(raw, str):
      raise ValueError(
          f"Invalid BACnet network number {raw!r}: expected string '1'.."
          f"'{MAX_BACNET_NETWORK}'"
      )
    net_str = raw.strip()
    if not _POSITIVE_INT_REGEX.match(net_str):
      raise ValueError(
          f"Invalid BACnet network number {raw!r}: must be"
          f" 1..{MAX_BACNET_NETWORK} with no leading zeroes"
      )
    net_val = int(net_str)
    if net_val < 1 or net_val > MAX_BACNET_NETWORK:
      raise ValueError(
          f"BACnet network number {net_val} out of range"
          f" (1..{MAX_BACNET_NETWORK})"
      )
    if net_val not in parsed:
      parsed.append(net_val)
  return parsed


def _parse_bacnet_addrs(
    addrs: Optional[Iterable[Any]],
) -> Tuple[List[Tuple[int, int]], List[IpTarget]]:
  """Parses BACnet addrs into (instance_ranges, ipv4_or_cidr_targets).

  Supports either:
  - BACnet Device Object Instance numbers ('291842') or ranges ('1000-1999')
    per docs/specs/discovery_bacnet.md Section 2 (1..4194303, no leading 0s).
  - Targeted IPv4 addresses ('192.168.1.5'), IPv4:port ('192.168.1.5:47808'),
    and IPv4 CIDR netblocks ('192.168.1.0/24') per Discovery Node #1518.

  Mixing instance IDs/ranges and IPv4/CIDR targets in one scan is rejected.
  """
  if not addrs:
    return [], []

  instance_ranges: List[Tuple[int, int]] = []
  ip_targets: List[IpTarget] = []

  for raw in addrs:
    if not isinstance(raw, str):
      raise ValueError(f"Invalid BACnet target address: {raw!r}")
    target = raw.strip()
    if not target or target.startswith("-") or any(c.isspace() for c in target):
      raise ValueError(f"Invalid BACnet target address: {raw!r}")

    if "." in target or "/" in target or ":" in target:
      ip_targets.append(_parse_ip_target(target))
    elif "-" in target:
      parts = target.split("-", 1)
      if len(parts) != 2 or not (
          _POSITIVE_INT_REGEX.match(parts[0])
          and _POSITIVE_INT_REGEX.match(parts[1])
      ):
        raise ValueError(
            f"Invalid BACnet target address range {raw!r}: expected"
            f" '<low>-<high>' (1..{MAX_BACNET_DEVICE_ID})"
        )
      low, high = int(parts[0]), int(parts[1])
      if low < 1 or high > MAX_BACNET_DEVICE_ID or low > high:
        raise ValueError(
            f"Invalid BACnet target address range {raw!r}: must satisfy"
            f" 1 <= low <= high <= {MAX_BACNET_DEVICE_ID}"
        )
      instance_ranges.append((low, high))
    else:
      if not _POSITIVE_INT_REGEX.match(target):
        raise ValueError(
            f"Invalid BACnet target {raw!r}: expected device instance"
            f" (1..{MAX_BACNET_DEVICE_ID}) or IPv4 address/CIDR"
        )
      inst = int(target)
      if inst < 1 or inst > MAX_BACNET_DEVICE_ID:
        raise ValueError(
            f"BACnet device instance {inst} out of range"
            f" (1..{MAX_BACNET_DEVICE_ID})"
        )
      instance_ranges.append((inst, inst))

  if instance_ranges and ip_targets:
    raise ValueError(
        "Cannot mix BACnet device instance IDs/ranges and IPv4/CIDR targets"
        " in addrs"
    )

  return instance_ranges, ip_targets


def _parse_ip_target(target: str) -> IpTarget:
  """Validates an IPv4 address, IPv4:port, or IPv4 CIDR target."""
  if "/" in target:
    try:
      net = ipaddress.ip_network(target, strict=False)
    except ValueError as err:
      raise ValueError(f"Invalid BACnet CIDR target '{target}': {err}") from err
    if net.version != 4:
      raise ValueError(
          f"IPv6 target '{target}' is not supported by BACnet discovery"
      )
    return net

  if ":" in target:
    host_part, port_part = target.split(":", 1)
    try:
      ip_obj = ipaddress.ip_address(host_part)
    except ValueError as err:
      raise ValueError(
          f"Invalid BACnet target address '{target}': {err}"
      ) from err
    if ip_obj.version != 4 or not _POSITIVE_INT_REGEX.match(port_part):
      raise ValueError(f"Invalid BACnet target address '{target}'")
    port_num = int(port_part)
    if port_num < 1 or port_num > 65535:
      raise ValueError(f"Invalid BACnet target port in '{target}'")
    return f"{ip_obj}:{port_num}"

  try:
    ip_obj = ipaddress.ip_address(target)
  except ValueError as err:
    raise ValueError(
        f"Invalid BACnet target address '{target}': {err}"
    ) from err
  if ip_obj.version != 4:
    raise ValueError(
        f"IPv6 target '{target}' is not supported by BACnet discovery"
    )
  return ipaddress.IPv4Network(f"{ip_obj}/32")


def _iter_bacnet_ip_targets(
    ip_targets: Iterable[IpTarget],
    default_port: int = DEFAULT_BACNET_PORT,
) -> Iterator[str]:
  """Lazily yields deduplicated IPv4 host or IPv4:port target strings."""
  seen: Set[Tuple[str, int]] = set()
  for target in ip_targets:
    if isinstance(target, ipaddress.IPv4Network):
      hosts = (
          (target.network_address,)
          if target.prefixlen == target.max_prefixlen
          else target.hosts()
      )
      for host in hosts:
        ip_str = str(host)
        key = (ip_str, default_port)
        if key not in seen:
          seen.add(key)
          yield (
              ip_str
              if default_port == DEFAULT_BACNET_PORT
              else f"{ip_str}:{default_port}"
          )
    else:
      parsed = _parse_ipv4_endpoint(target, default_port=default_port)
      if parsed is not None:
        ip_str, port = parsed
        key = (ip_str, port)
        if key not in seen:
          seen.add(key)
          yield (
              ip_str
              if port == DEFAULT_BACNET_PORT
              else f"{ip_str}:{port}"
          )
      else:
        raw_key = (str(target), default_port)
        if raw_key not in seen:
          seen.add(raw_key)
          yield str(target)


def _is_routed_network(client: Any, net_num: int) -> bool:
  """Returns True if client.routing_table advertises net_num as a DNET."""
  routing_table = getattr(client, "routing_table", None)
  if not isinstance(routing_table, dict):
    return False
  for router_obj in routing_table.values():
    dnets = getattr(router_obj, "destination_networks", None) or ()
    if isinstance(dnets, (dict, list, set, tuple)):
      for dnet in dnets:
        try:
          if int(dnet) == net_num:
            return True
        except (ValueError, TypeError):
          continue
  return False


def _is_rpm_or_timeout_error(err: BaseException) -> bool:
  """Walks __cause__/__context__ for RPM-unsupported or timeout errors."""
  rpm_exc_types = (
      SegmentationNotSupported,
      UnrecognizedService,
      NoResponseFromController,
      BacnetTimeout,
  )
  tokens = (
      "segmentation",
      "unrecognized",
      "timeout",
      "no response",
      "noresponse",
      "abort",
  )
  seen: Set[int] = set()
  stack: List[BaseException] = [err]
  while stack:
    cur = stack.pop()
    if id(cur) in seen:
      continue
    seen.add(id(cur))
    if isinstance(cur, rpm_exc_types) or any(
        tok in str(cur).lower() for tok in tokens
    ):
      return True
    if cur.__cause__ is not None:
      stack.append(cur.__cause__)
    if cur.__context__ is not None:
      stack.append(cur.__context__)
  return False


def _parse_ipv4_endpoint(
    raw_endpoint: Any, default_port: int
) -> Optional[Tuple[str, int]]:
  """Parses '<ipv4>' or '<ipv4>:<port>' into (ip_str, port), else None."""
  if raw_endpoint is None:
    return None
  text = str(raw_endpoint).strip()
  if not text:
    return None
  host_part = text.split(":", 1)[0] if ":" in text else text
  suffix = text.split(":", 1)[1] if ":" in text else None
  try:
    ip_obj = ipaddress.ip_address(host_part)
  except ValueError:
    return None
  if ip_obj.version != 4:
    return None
  port = default_port
  if suffix is not None:
    try:
      parsed_port = int(suffix)
      if 1 <= parsed_port <= 65535:
        port = parsed_port
    except ValueError:
      pass
  return str(ip_obj), port


def _extract_network_from_address(device_address: Any) -> Optional[str]:
  """Extracts BACnet DNET from '<net>:<mac>' without ARP I/O."""
  raw_addr = str(device_address).strip()
  if ":" not in raw_addr:
    return None
  host_part = raw_addr.split(":", 1)[0]
  try:
    ipaddress.IPv4Address(host_part)
    return None
  except ValueError:
    pass
  if _POSITIVE_INT_REGEX.match(host_part):
    net_val = int(host_part)
    if 1 <= net_val <= MAX_BACNET_NETWORK:
      return host_part
  return None


def _parse_bacnet_device_address(
    device_address: Any,
    default_port: int = DEFAULT_BACNET_PORT,
    arp_file: str = "/proc/net/arp",
) -> Tuple[Optional[str], Dict[str, FamilyDiscovery]]:
  """Parses BAC0 device address into (network, families_map).

  Distinguishes direct and routed BACnet/IP ('<ipv4>[:<port>]' or
  '<net>:<ipv4>[:<port>]'), routed Ethernet MACs ('<net>:<6-byte-mac>' or
  '<net>:0x<12-hex>'), and MS/TP ('<net>:<mac>'), stripping optional '@route'.
  """
  raw_addr = str(device_address).strip()
  if not raw_addr:
    return None, {}
  if "@" in raw_addr:
    raw_addr = raw_addr.split("@", 1)[0].strip()
    if not raw_addr:
      return None, {}

  endpoint = _parse_ipv4_endpoint(raw_addr, default_port=default_port)
  if endpoint is not None:
    ip_str, port = endpoint
    families_map: Dict[str, FamilyDiscovery] = {
        "ipv4": FamilyDiscovery(addr=ip_str, port=port)
    }
    mac = get_mac_for_ip(ip_str, arp_file=arp_file)
    if mac:
      families_map["ethmac"] = FamilyDiscovery(addr=mac)
    return None, families_map

  if ":" in raw_addr:
    suffix = raw_addr.split(":", 1)[1].strip()
    network = _extract_network_from_address(raw_addr)
    if network is not None and suffix:
      routed_ep = _parse_ipv4_endpoint(suffix, default_port=default_port)
      if routed_ep is not None:
        ip_str, port = routed_ep
        families_map = {"ipv4": FamilyDiscovery(addr=ip_str, port=port)}
        mac = get_mac_for_ip(ip_str, arp_file=arp_file)
        if mac:
          families_map["ethmac"] = FamilyDiscovery(addr=mac)
        return network, families_map
      if _COLON_MAC_REGEX.match(suffix):
        return network, {"ethmac": FamilyDiscovery(addr=suffix.lower())}
      hex_match = _HEX_MAC_REGEX.match(suffix)
      if hex_match:
        mac_hex = hex_match.group(1).lower()
        colon_mac = ":".join(mac_hex[i : i + 2] for i in range(0, 12, 2))
        return network, {"ethmac": FamilyDiscovery(addr=colon_mac)}
      return network, {"mstp": FamilyDiscovery(addr=suffix)}

  return None, {}


class BacnetFamilyProvider(FamilyProvider):
  """Pluggable BACnet protocol discovery provider for Spotter."""

  def __init__(
      self,
      bacnet_ip: Optional[str] = None,
      bacnet_port: Optional[int] = None,
      bacnet_device_id: int = BACNET_DEVICE_ID,
      unchanged_threshold_sec: int = DEFAULT_UNCHANGED_THRESHOLD_SEC,
  ) -> None:
    """Initializes BacnetFamilyProvider.

    Args:
        bacnet_ip: Local IP address to bind BAC0 client.
        bacnet_port: Port to bind BAC0 client.
        bacnet_device_id: BACnet device object instance ID for local client.
        unchanged_threshold_sec: Inactivity duration before terminating scan.
    """
    self.bacnet_ip = bacnet_ip
    self.bacnet_port = bacnet_port
    self.bacnet_device_id = bacnet_device_id
    self.unchanged_threshold_sec = unchanged_threshold_sec
    self._bacnet = None
    self._lock = threading.Lock()
    self._publish_lock = threading.Lock()
    self._targeted_lock = threading.Lock()

    self._devices_published: Set[Tuple[str, Any]] = set()
    self._targeted_devices_found: Set[Tuple[str, Any]] = set()
    self._cancelled = threading.Event()
    self._scan_token = 0
    self._scan_finished = False
    self._scan_thread: Optional[threading.Thread] = None
    self._resolver_thread: Optional[threading.Thread] = None
    self._event_count = 0
    self._active_instance_ranges: List[Tuple[int, int]] = []
    self._active_networks: List[int] = []
    self._active_is_ip_targeted = False

  def _ensure_bacnet_client(
      self, *, cancel_event: Optional[threading.Event] = None
  ) -> Any:
    """Returns cached or new BAC0 client instance in a thread-safe manner."""
    with self._lock:
      active_cancel = cancel_event or self._cancelled
      if active_cancel.is_set():
        raise RuntimeError("BACnet scan has been cancelled.")
      if self._bacnet is None:
        if BAC0 is None:
          raise RuntimeError("BAC0 library is not installed or available.")
        LOGGER.info(
            "Initializing BAC0 client (IP: %s, Port: %s, DeviceId: %d)...",
            self.bacnet_ip,
            self.bacnet_port,
            self.bacnet_device_id,
        )
        self._bacnet = BAC0.lite(
            ip=self.bacnet_ip,
            port=self.bacnet_port,
            deviceId=self.bacnet_device_id,
        )
      return self._bacnet

  @staticmethod
  def _resolve_depth(discovery_config: Any) -> str:
    """Resolves and validates the canonical BACnet scan depth."""
    raw_depth = getattr(discovery_config, "depth", None)
    depth_val = getattr(raw_depth, "value", raw_depth)
    if not depth_val:
      return "entries"
    depth_str = str(depth_val).strip().lower()
    if depth_str not in VALID_BACNET_DEPTHS:
      raise ValueError(
          f"Unsupported BACnet discovery depth {depth_val!r}; expected one of"
          f" {sorted(VALID_BACNET_DEPTHS)}"
      )
    return depth_str

  def _publish_discovery_item(
      self,
      key: str,
      event: DiscoveryEvents,
      publish_func: Callable[[str, DiscoveryEvents], None],
      *,
      cancel_event: Optional[threading.Event] = None,
      scan_token: Optional[int] = None,
  ) -> bool:
    """Publishes an item event atomically unless cancelled or finished."""
    with self._publish_lock:
      active_cancel = cancel_event or self._cancelled
      if active_cancel.is_set() or self._scan_finished:
        return False
      if scan_token is not None and scan_token != self._scan_token:
        return False
      self._event_count += 1
      event.event_no = self._event_count
      publish_func(key, event)
      return True

  def start_scan(
      self,
      discovery_config: Any,
      publish_func: Callable[[str, DiscoveryEvents], None],
  ) -> None:
    """Starts a discovery scan for the BACnet protocol family."""
    generation = getattr(discovery_config, "generation", None)
    depth_val = self._resolve_depth(discovery_config)
    addrs = getattr(discovery_config, "addrs", None)
    networks = getattr(discovery_config, "networks", None)
    scan_duration_sec = getattr(discovery_config, "scan_duration_sec", None)

    parsed_networks = _parse_bacnet_networks(networks)
    instance_ranges, ip_targets = _parse_bacnet_addrs(addrs)

    cancel_event = threading.Event()
    with self._lock:
      self._cancelled = cancel_event
    with self._publish_lock:
      self._scan_token += 1
      scan_token = self._scan_token
      self._scan_finished = False
      self._event_count = 0
    self._devices_published.clear()
    with self._targeted_lock:
      self._targeted_devices_found.clear()

    start_emitted = False
    try:
      self._active_networks = parsed_networks
      self._active_instance_ranges = instance_ranges
      self._active_is_ip_targeted = bool(ip_targets)

      client = self._ensure_bacnet_client(cancel_event=cancel_event)

      LOGGER.info(
          "Starting BACnet discovery scan (generation: %s, depth: %s,"
          " networks: %s, addrs: %s)...",
          generation,
          depth_val,
          self._active_networks,
          addrs,
      )

      scan_start_mono = time.monotonic()
      deadline = (
          scan_start_mono + float(scan_duration_sec)
          if scan_duration_sec and float(scan_duration_sec) > 0
          else None
      )

      # Emit start event (event_no: 0)
      publish_func(
          "self",
          DiscoveryEvents(
              generation=generation,
              family="bacnet",
              event_no=0,
          ),
      )
      start_emitted = True

      if depth_val == "buckets":
        self._discover_buckets(
            client,
            generation,
            publish_func,
            cancel_event=cancel_event,
            scan_token=scan_token,
        )
      else:
        resolver_thread: Optional[threading.Thread] = None
        if ip_targets:
          resolver_thread = threading.Thread(
              target=self._resolve_targeted_ips,
              args=(client, ip_targets, cancel_event),
              name="BACnet-Resolver",
              daemon=True,
          )
          with self._lock:
            self._resolver_thread = resolver_thread
          resolver_thread.start()
          device_producer = self._targeted_device_producer
        else:
          self._issue_who_is(
              client, deadline=deadline, cancel_event=cancel_event
          )
          device_producer = functools.partial(
              self._global_device_producer, client
          )

        scan_thread = threading.Thread(
            target=self._devices_consumer,
            args=(
                client,
                device_producer,
                discovery_config,
                publish_func,
            ),
            kwargs={
                "cancel_event": cancel_event,
                "scan_token": scan_token,
                "resolver_thread": resolver_thread,
            },
            name="BACnet-Consumer",
            daemon=True,
        )
        with self._lock:
          self._scan_thread = scan_thread
        scan_thread.start()

        if deadline is not None:
          remaining = max(0.01, deadline - time.monotonic())
          scan_thread.join(timeout=remaining)
        else:
          scan_thread.join()
    finally:
      self.stop_scan()
      with self._publish_lock:
        if self._scan_token == scan_token:
          self._scan_finished = True
        end_event_no = -(self._event_count + 1)
      if start_emitted:
        try:
          publish_func(
              "self",
              DiscoveryEvents(
                  generation=generation,
                  family="bacnet",
                  event_no=end_event_no,
              ),
          )
        except Exception as pub_err:  # pylint: disable=broad-exception-caught
          LOGGER.warning("Failed publishing BACnet end marker: %s", pub_err)
      self._active_networks = []
      self._active_instance_ranges = []
      self._active_is_ip_targeted = False
      with self._lock:
        if self._cancelled is cancel_event:
          self._cancelled = threading.Event()

  def _issue_who_is(
      self,
      client: Any,
      deadline: Optional[float] = None,
      *,
      cancel_event: Optional[threading.Event] = None,
  ) -> None:
    """Issues global or network/range-filtered Who-Is discovery broadcasts."""
    active_cancel = cancel_event or self._cancelled
    global_bcast = not bool(self._active_networks)
    if not self._active_instance_ranges:
      if self._active_networks:
        client.discover(
            networks=self._active_networks,
            global_broadcast=global_bcast,
            reset=True,
        )
      else:
        client.discover(global_broadcast=True, reset=True)
      return

    target_nets: Any = (
        self._active_networks if self._active_networks else "known"
    )
    has_whois = callable(getattr(client, "whois", None))
    for idx, (low, high) in enumerate(self._active_instance_ranges):
      if active_cancel.is_set() or (
          deadline is not None and time.monotonic() >= deadline
      ):
        return
      if idx == 0 or not has_whois:
        client.discover(
            networks=target_nets,
            limits=(low, high),
            global_broadcast=global_bcast,
            reset=(idx == 0),
        )
        continue

      effective_nets: List[int] = []
      if self._active_networks:
        effective_nets = [
            n for n in self._active_networks if n < MAX_BACNET_NETWORK + 1
        ]
      else:
        known = getattr(client, "known_network_numbers", None)
        if isinstance(known, (list, set, tuple)):
          effective_nets = [
              int(n) for n in known if int(n) < MAX_BACNET_NETWORK + 1
          ]
      if effective_nets:
        for net in effective_nets:
          if active_cancel.is_set() or (
              deadline is not None and time.monotonic() >= deadline
          ):
            return
          client.whois(f"{net}:* {low} {high}", global_broadcast=global_bcast)
      else:
        client.whois(f"{low} {high}", global_broadcast=global_bcast)

  def _discover_buckets(
      self,
      client: Any,
      generation: Optional[str],
      publish_func: Callable[[str, DiscoveryEvents], None],
      *,
      cancel_event: Optional[threading.Event] = None,
      scan_token: Optional[int] = None,
  ) -> None:
    """Discovers available BACnet network buckets and correlated UDP ports."""
    active_cancel = cancel_event or self._cancelled
    for probe_fn in ("what_is_network_number", "whois_router_to_network"):
      if active_cancel.is_set():
        return
      fn = getattr(client, probe_fn, None)
      if callable(fn):
        try:
          fn()
        except Exception as err:  # pylint: disable=broad-exception-caught
          LOGGER.debug("BACnet bucket probe %s failed: %s", probe_fn, err)
    if active_cancel.is_set():
      return

    local_port = int(self.bacnet_port or DEFAULT_BACNET_PORT)
    network_endpoints: Dict[int, Optional[Tuple[str, int]]] = {}

    def _record_net(net: Any, endpoint: Optional[Tuple[str, int]]) -> None:
      try:
        net_int = int(net)
      except (ValueError, TypeError):
        return
      if not 1 <= net_int <= MAX_BACNET_NETWORK:
        return
      if net_int not in network_endpoints or (
          network_endpoints[net_int] is None and endpoint is not None
      ):
        network_endpoints[net_int] = endpoint

    known = getattr(client, "known_network_numbers", None)
    if isinstance(known, (list, set, tuple)):
      for net in known:
        _record_net(net, None)

    routing_table = getattr(client, "routing_table", None)
    if isinstance(routing_table, dict):
      for router_key, router_obj in routing_table.items():
        endpoint = _parse_ipv4_endpoint(
            getattr(router_obj, "address", None),
            default_port=DEFAULT_BACNET_PORT,
        ) or _parse_ipv4_endpoint(
            router_key, default_port=DEFAULT_BACNET_PORT
        )
        src_net = getattr(router_obj, "source_network", None)
        if src_net is not None:
          _record_net(src_net, None)
        dnets = getattr(router_obj, "destination_networks", None) or ()
        if isinstance(dnets, (dict, list, set, tuple)):
          for dnet in dnets:
            _record_net(dnet, endpoint)

    target_nets = sorted(network_endpoints)
    if self._active_networks:
      target_nets = [n for n in target_nets if n in self._active_networks]

    for net_num in target_nets:
      endpoint = network_endpoints[net_num]
      ipv4_family = (
          FamilyDiscovery(addr=endpoint[0], port=endpoint[1])
          if endpoint is not None
          else FamilyDiscovery(port=local_port)
      )
      event = DiscoveryEvents(
          generation=generation,
          family="bacnet",
          network=str(net_num),
          families={"ipv4": ipv4_family},
      )
      if not self._publish_discovery_item(
          f"network-{net_num}",
          event,
          publish_func,
          cancel_event=active_cancel,
          scan_token=scan_token,
      ):
        break

  def stop_scan(self) -> None:
    """Stops active BACnet threads and releases the BAC0 UDP socket."""
    LOGGER.info("Stopping BACnet discovery scan...")
    with self._lock:
      self._cancelled.set()
      resolver_thread = self._resolver_thread
      scan_thread = self._scan_thread
      self._resolver_thread = None
      self._scan_thread = None
    cur = threading.current_thread()
    if (
        resolver_thread
        and resolver_thread is not cur
        and resolver_thread.is_alive()
    ):
      resolver_thread.join(timeout=2.0)
    if scan_thread and scan_thread is not cur and scan_thread.is_alive():
      scan_thread.join(timeout=2.0)
    self.close()

  def _resolve_targeted_ips(
      self,
      client: Any,
      ip_targets: List[IpTarget],
      cancel_event: Optional[threading.Event] = None,
  ) -> None:
    """Lazily resolves BACnet device IDs over IPv4/CIDR targets."""
    active_cancel = cancel_event or self._cancelled
    default_port = int(self.bacnet_port or DEFAULT_BACNET_PORT)
    targets_iter = _iter_bacnet_ip_targets(
        ip_targets, default_port=default_port
    )
    max_in_flight = RESOLVE_CONCURRENCY * 2
    with concurrent.futures.ThreadPoolExecutor(
        max_workers=RESOLVE_CONCURRENCY
    ) as executor:
      in_flight: Set[concurrent.futures.Future] = set()
      exhausted = False

      while not exhausted or in_flight:
        while not exhausted and len(in_flight) < max_in_flight:
          if active_cancel.is_set():
            break
          try:
            ip = next(targets_iter)
          except StopIteration:
            exhausted = True
            break
          in_flight.add(
              executor.submit(
                  self._resolve_single_ip, client, ip, active_cancel
              )
          )

        if active_cancel.is_set():
          executor.shutdown(wait=True, cancel_futures=True)
          break

        if not in_flight:
          break

        return_when = (
            concurrent.futures.ALL_COMPLETED
            if exhausted
            else concurrent.futures.FIRST_COMPLETED
        )
        _, in_flight = concurrent.futures.wait(
            in_flight, timeout=1.0, return_when=return_when
        )

  def _resolve_single_ip(
      self,
      client: Any,
      target_ip: str,
      cancel_event: Optional[threading.Event] = None,
  ) -> None:
    """Queries single IP/IP:port address for BACnet device object identifier."""
    active_cancel = cancel_event or self._cancelled
    if active_cancel.is_set():
      return
    try:
      res = client.read(
          f"{target_ip} device 4194303 objectIdentifier", None, 0, None, 3
      )
      if active_cancel.is_set():
        return
      dev_id = (
          res[1] if isinstance(res, (tuple, list)) and len(res) >= 2 else res
      )
      if dev_id and self._matches_active_filters(
          target_ip, dev_id, client=client
      ):
        LOGGER.debug("Resolved BACnet device %s at %s", dev_id, target_ip)
        with self._targeted_lock:
          if not active_cancel.is_set():
            self._targeted_devices_found.add((target_ip, dev_id))
    except Exception:  # pylint: disable=broad-exception-caught
      pass

  def _matches_active_filters(
      self, address: Any, device_id: Any, *, client: Any = None
  ) -> bool:
    """Checks if a discovered BACnet device matches configured scope filters."""
    try:
      dev_id_int = int(device_id)
    except (ValueError, TypeError):
      return False

    if dev_id_int == int(self.bacnet_device_id):
      return False

    if dev_id_int < 1 or dev_id_int > MAX_BACNET_DEVICE_ID:
      return False

    if self._active_instance_ranges:
      if not any(
          low <= dev_id_int <= high
          for low, high in self._active_instance_ranges
      ):
        return False

    if self._active_networks:
      net_str = _extract_network_from_address(address)
      if net_str is not None:
        if int(net_str) not in self._active_networks:
          return False
      elif (
          not self._active_is_ip_targeted
          and client is not None
          and all(_is_routed_network(client, n) for n in self._active_networks)
      ):
        return False

    return True

  def _global_device_producer(self, client: Any) -> Set[Tuple[str, Any]]:
    """Returns newly discovered devices from global broadcast."""
    discovered = getattr(client, "discoveredDevices", None)
    if discovered is None:
      return set()
    keys_snapshot: List[Any] = []
    for _ in range(3):
      try:
        keys_snapshot = list(discovered.keys())
        break
      except RuntimeError:
        continue
    candidates = {(str(addr), dev_id) for addr, dev_id in keys_snapshot} - (
        self._devices_published
    )
    return {
        (addr, dev_id)
        for addr, dev_id in candidates
        if self._matches_active_filters(addr, dev_id, client=client)
    }

  def _targeted_device_producer(self) -> Set[Tuple[str, Any]]:
    """Returns newly resolved targeted devices."""
    with self._targeted_lock:
      return set(self._targeted_devices_found) - self._devices_published

  def _devices_consumer(
      self,
      client: Any,
      producer: Callable[[], Set[Tuple[str, Any]]],
      discovery_config: Any,
      publish_func: Callable[[str, DiscoveryEvents], None],
      *,
      cancel_event: Optional[threading.Event] = None,
      scan_token: Optional[int] = None,
      resolver_thread: Optional[threading.Thread] = None,
  ) -> None:
    """Consumes new devices, polls properties, and publishes events."""
    active_cancel = cancel_event or self._cancelled
    unchanged_seconds = 0
    try:
      while not active_cancel.is_set():
        try:
          # Check resolver liveness before polling producer so the last
          # resolved device is never missed.
          resolving = resolver_thread is not None and resolver_thread.is_alive()
          new_devices = producer() - self._devices_published
          if not new_devices:
            if not resolving:
              if self._active_is_ip_targeted:
                LOGGER.info(
                    "Targeted BACnet IP resolution finished. Scan complete."
                )
                return
              unchanged_seconds += 1
              if unchanged_seconds >= self.unchanged_threshold_sec:
                LOGGER.info(
                    "No new BACnet devices found for %d seconds."
                    " Scan complete.",
                    self.unchanged_threshold_sec,
                )
                return
            active_cancel.wait(timeout=1.0)
            continue

          unchanged_seconds = 0
          for device in sorted(
              new_devices,
              key=lambda d: (
                  (0, int(str(d[1])))
                  if str(d[1]).isdigit()
                  else (1, str(d[1]))
              ),
          ):
            if active_cancel.is_set():
              return
            address, device_id = device
            event = self.discover_device(
                address,
                device_id,
                discovery_config,
                client=client,
                cancel_event=active_cancel,
            )
            if not self._publish_discovery_item(
                str(device_id),
                event,
                publish_func,
                cancel_event=active_cancel,
                scan_token=scan_token,
            ):
              return
            self._devices_published.add(device)

        except Exception as err:  # pylint: disable=broad-exception-caught
          LOGGER.error(
              "Error during BACnet device consumption: %s", err, exc_info=True
          )
          return

        if active_cancel.is_set():
          return
        active_cancel.wait(timeout=1.0)
    finally:
      if resolver_thread and resolver_thread.is_alive():
        active_cancel.set()
        resolver_thread.join(timeout=2.0)

  def _read_properties_individually(
      self,
      client: Any,
      device_address: str,
      device_id: Any,
      cause: Optional[Exception] = None,
      *,
      cancel_event: Optional[threading.Event] = None,
  ) -> List[Any]:
    """Falls back to individual ReadProperty calls for Device Object props."""
    active_cancel = cancel_event or self._cancelled
    LOGGER.info(
        "Falling back to individual ReadProperty requests on %s/%s (%s).",
        device_address,
        device_id,
        cause,
    )
    results: List[Any] = []
    any_success = False
    last_err: Optional[Exception] = None
    for prop in _DEVICE_PROP_NAMES:
      if active_cancel.is_set():
        break
      try:
        val = client.read(
            f"{device_address} device {device_id} {prop}", timeout=3
        )
        if val == "Property Not Implemented":
          val = None
        results.append(val)
        if val is not None:
          any_success = True
      except UnknownPropertyError as rp_err:
        last_err = rp_err
        results.append(None)
      except Exception as rp_err:  # pylint: disable=broad-exception-caught
        last_err = rp_err
        results.append(None)
        is_timeout = (
            isinstance(rp_err, (NoResponseFromController, BacnetTimeout))
            or "timeout" in str(rp_err).lower()
        )
        if is_timeout:
          break
    if not any_success:
      if last_err is not None:
        raise last_err from cause
      raise NoResponseFromController(
          f"No Device Object properties returned for {device_address}/"
          f"{device_id}"
      ) from cause
    results.extend([None] * max(0, len(_DEVICE_PROP_NAMES) - len(results)))
    return results[: len(_DEVICE_PROP_NAMES)]

  def _read_device_properties(
      self,
      client: Any,
      device_address: str,
      device_id: Any,
      *,
      cancel_event: Optional[threading.Event] = None,
  ) -> Tuple[List[Any], bool]:
    """Reads Device Object properties; returns (values, rpm_supported)."""
    try:
      props = client.readMultiple(
          f"{device_address} device {device_id} "
          + " ".join(_DEVICE_PROP_NAMES)
      )
    except Exception as err:  # pylint: disable=broad-exception-caught
      err_lower = str(err).lower()
      is_rpm_err = (
          isinstance(err, (SegmentationNotSupported, UnrecognizedService))
          or "segmentation" in err_lower
          or "unrecognizedservice" in err_lower
          or "unrecognized service" in err_lower
      )
      if not is_rpm_err:
        raise
      return (
          self._read_properties_individually(
              client,
              device_address,
              device_id,
              err,
              cancel_event=cancel_event,
          ),
          False,
      )

    if (
        props is None
        or props == ""
        or (
            isinstance(props, (list, tuple))
            and (not props or (len(props) == 1 and props[0] in (None, "")))
        )
    ):
      return (
          self._read_properties_individually(
              client,
              device_address,
              device_id,
              NoResponseFromController("Empty ReadPropertyMultiple response"),
              cancel_event=cancel_event,
          ),
          False,
      )

    if not isinstance(props, (list, tuple)):
      props = [props]
    padded = list(props) + [None] * max(
        0, len(_DEVICE_PROP_NAMES) - len(props)
    )
    return (
        [
            None if isinstance(x, Exception) else x
            for x in padded[: len(_DEVICE_PROP_NAMES)]
        ],
        True,
    )

  def discover_device(
      self,
      device_address: str,
      device_id: Any,
      discovery_config: Any,
      *,
      client: Any = None,
      cancel_event: Optional[threading.Event] = None,
  ) -> DiscoveryEvents:
    """Discovers and inspects a single BACnet device across scan depth."""
    active_client = (
        client
        if client is not None
        else self._ensure_bacnet_client(cancel_event=cancel_event)
    )
    generation = getattr(discovery_config, "generation", None)
    depth_val = self._resolve_depth(discovery_config)

    network, families_map = _parse_bacnet_device_address(
        device_address, default_port=DEFAULT_BACNET_PORT
    )
    if (
        network is None
        and len(self._active_networks) == 1
        and not self._active_is_ip_targeted
        and not _is_routed_network(active_client, self._active_networks[0])
    ):
      network = str(self._active_networks[0])

    event = DiscoveryEvents(
        generation=generation,
        family="bacnet",
        addr=str(device_id),
        network=network,
        families=families_map if families_map else None,
    )

    if depth_val == "entries":
      return event

    rpm_supported = True
    if depth_val in ("system", "details", "refs", "parts"):
      try:
        (
            prop_values,
            rpm_supported,
        ) = self._read_device_properties(
            active_client,
            device_address,
            device_id,
            cancel_event=cancel_event,
        )
        (
            object_name,
            vendor_name,
            firmware_version,
            model_name,
            serial_number,
            description,
            location,
            application_version,
            vendor_identifier,
            protocol_version,
            protocol_revision,
        ) = prop_values

        ancillary_dict: Dict[str, Any] = {}
        for key, raw_val in (
            ("firmware-revision", firmware_version),
            ("application-software-version", application_version),
            ("location", location),
        ):
          text = _non_empty_str(raw_val)
          if text is not None:
            ancillary_dict[key] = text

        for key, raw_val in (
            ("vendor-identifier", vendor_identifier),
            ("protocol-version", protocol_version),
            ("protocol-revision", protocol_revision),
        ):
          if raw_val is not None and str(raw_val) != "":
            ancillary_dict[key] = (
                raw_val
                if isinstance(raw_val, (int, float, bool))
                else str(raw_val)
            )

        make_str = _non_empty_str(vendor_name)
        model_str = _non_empty_str(model_name)
        hw_block = (
            StateSystemHardware(
                make=make_str or "unknown",
                model=model_str or "unknown",
            )
            if (make_str is not None or model_str is not None)
            else None
        )

        event.system = System(
            name=_non_empty_str(object_name),
            description=_non_empty_str(description),
            serial_no=_non_empty_str(serial_number),
            hardware=hw_block,
            ancillary=ancillary_dict if ancillary_dict else None,
        )
      except Exception as err:  # pylint: disable=broad-exception-caught
        LOGGER.warning(
            "Error reading BACnet device properties (%s/%s): %s",
            device_address,
            device_id,
            err,
        )
        err_msg = str(err).strip() or type(err).__name__
        event.status = Entry(
            category="discovery.device.enumerate",
            level=500,
            message=f"Property read failed: {err_msg}",
            timestamp=_now_rfc3339(),
        )
        return event

    if depth_val in ("details", "refs", "parts"):
      try:
        refs = self.enumerate_refs(
            f"{device_address} {device_id}",
            client=active_client,
            cancel_event=cancel_event,
            rpm_supported=rpm_supported,
        )
        if refs:
          event.refs = refs
      except Exception as err:  # pylint: disable=broad-exception-caught
        LOGGER.warning(
            "Error enumerating points for BACnet device (%s/%s): %s",
            device_address,
            device_id,
            err,
        )
        err_msg = str(err).strip() or type(err).__name__
        event.status = Entry(
            category="discovery.device.enumerate",
            level=500,
            message=f"Point enumeration failed: {err_msg}",
            timestamp=_now_rfc3339(),
        )
        return event

    return event

  def enumerate_refs(
      self,
      addr: str,
      *,
      client: Any = None,
      cancel_event: Optional[threading.Event] = None,
      rpm_supported: bool = True,
  ) -> Dict[str, RefDiscovery]:
    """Enumerates point references for a target BACnet device address."""
    active_cancel = cancel_event or self._cancelled
    active_client = (
        client
        if client is not None
        else self._ensure_bacnet_client(cancel_event=active_cancel)
    )
    refs: Dict[str, RefDiscovery] = {}
    parts = addr.split()
    if len(parts) < 2:
      return refs

    device_address, device_id = parts[0], parts[1]
    point_rpm_enabled = rpm_supported
    try:
      dev = BAC0.device(device_address, int(device_id), active_client, poll=0)
      # BAC0.device swallows APDU timeouts into DeviceDisconnected or empty
      # objects_list instead of raising.
      if isinstance(dev, DeviceDisconnected) or not dev.properties.objects_list:
        raise NoResponseFromController(
            "Failed to connect or read objectList for"
            f" {device_address}/{device_id}"
        )
      for point in dev.points:
        if active_cancel.is_set():
          break
        raw_type = str(point.properties.type or "")
        point_acronym = BACNET_ACRONYMS.get(raw_type, raw_type.upper())
        std_type = BACNET_STANDARD_TYPES.get(raw_type) or _camel_to_kebab(
            raw_type
        )

        present_val = getattr(point, "lastValue", None)
        ancillary: Dict[str, Any] = {}
        if present_val is not None:
          ancillary["present-value"] = (
              present_val
              if isinstance(present_val, (int, float, bool, str))
              else str(present_val)
          )

        bacnet_props = getattr(point.properties, "bacnet_properties", None)
        if point_rpm_enabled and (
            not isinstance(bacnet_props, dict) or not bacnet_props
        ):
          try:
            fetched_props = point.bacnet_properties
            if isinstance(fetched_props, dict):
              if fetched_props:
                bacnet_props = fetched_props
              else:
                point_rpm_enabled = False
          except Exception as prop_err:  # pylint: disable=broad-exception-caught
            if _is_rpm_or_timeout_error(prop_err):
              point_rpm_enabled = False
            LOGGER.debug(
                "Failed reading bacnet_properties for %s/%s: %s",
                device_address,
                device_id,
                prop_err,
            )
        if isinstance(bacnet_props, dict):
          for raw_k, canonical_k in BACNET_ANCILLARY_PROP_MAP.items():
            if raw_k in bacnet_props and bacnet_props[raw_k] is not None:
              val = bacnet_props[raw_k]
              if canonical_k == "status-flags" and isinstance(
                  val, (list, tuple)
              ):
                ancillary[canonical_k] = [bool(b) for b in val]
              else:
                ancillary[canonical_k] = (
                    val
                    if isinstance(val, (int, float, bool, str, list, dict))
                    else str(val)
                )

        writable = _is_point_writable(
            point.properties, point_acronym, bacnet_props
        )
        ref = RefDiscovery(
            name=_non_empty_str(point.properties.name),
            description=_non_empty_str(point.properties.description),
            type=std_type if std_type else None,
            writable=writable,
            ancillary=ancillary if ancillary else None,
        )

        units_state = point.properties.units_state
        if isinstance(units_state, (list, tuple)):
          possible_vals = [
              str(v) for v in units_state if v is not None and str(v) != ""
          ]
          if possible_vals:
            ref.possible_values = possible_vals
        elif isinstance(units_state, str) and units_state:
          ref.units = units_state

        if (
            ref.possible_values is None
            and ref.units is None
            and point_acronym in ("BI", "BO", "BV")
        ):
          ref.possible_values = ["inactive", "active"]

        point_id = f"{point_acronym}/{point.properties.address}"
        refs[point_id] = ref
    except Exception as err:
      LOGGER.warning(
          "Error enumerating points for BACnet device (%s): %s", addr, err
      )
      raise

    return refs

  def close(self) -> None:
    """Closes the active BAC0 client connection."""
    with self._lock:
      if self._bacnet:
        try:
          self._bacnet.disconnect()
        except Exception:  # pylint: disable=broad-exception-caught
          pass
        self._bacnet = None

  def __del__(self) -> None:
    self.close()


def _is_point_writable(
    point_props: Any,
    point_acronym: str,
    bacnet_props: Any,
) -> bool:
  """Determines UDMI RefDiscovery.writable from BACnet object type/props."""
  explicit_writable = getattr(point_props, "writable", None)
  if isinstance(explicit_writable, bool):
    return explicit_writable
  if point_acronym in OUTPUT_OBJECT_ACRONYMS:
    return True
  if point_acronym in VALUE_OBJECT_ACRONYMS:
    if isinstance(bacnet_props, dict):
      for key in ("priorityArray", "priority-array", "priority_array"):
        if key in bacnet_props:
          return bacnet_props[key] is not None
    return False
  return False
