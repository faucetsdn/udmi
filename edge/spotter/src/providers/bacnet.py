"""BACnet Protocol Family Provider for UDMI Spotter."""

import concurrent.futures
from datetime import datetime, timezone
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
  )
except ImportError:
  BAC0 = None
  DeviceDisconnected = ()
  NoResponseFromController = RuntimeError
  SegmentationNotSupported = RuntimeError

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

  Supports:
  - BACnet Device Object Instance numbers ('291842') or ranges ('1000-1999')
    per docs/specs/discovery_bacnet.md Section 2 (1..4194303, no leading 0s).
  - Targeted IPv4 addresses ('192.168.1.5'), IPv4:port ('192.168.1.5:47808'),
    and IPv4 CIDR netblocks ('192.168.1.0/24') per Discovery Node #1518.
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


def _iter_bacnet_ip_targets(ip_targets: Iterable[IpTarget]) -> Iterator[str]:
  """Lazily yields individual IPv4 host or IPv4:port target strings."""
  for target in ip_targets:
    if isinstance(target, ipaddress.IPv4Network):
      if target.prefixlen == target.max_prefixlen:
        yield str(target.network_address)
      else:
        for host in target.hosts():
          yield str(host)
    else:
      yield target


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

  Distinguishes BACnet/IP ('<ipv4>' or '<ipv4>:<port>') from routed BACnet
  MS/TP or subnetwork addresses ('<net>:<mac>', e.g. '6100:10').
  """
  raw_addr = str(device_address).strip()
  if not raw_addr:
    return None, {}

  host_part = raw_addr.split(":", 1)[0] if ":" in raw_addr else raw_addr
  suffix = raw_addr.split(":", 1)[1] if ":" in raw_addr else None

  try:
    ipaddress.IPv4Address(host_part)
    port = default_port
    if suffix is not None:
      try:
        port = int(suffix)
      except ValueError:
        port = default_port
    families_map: Dict[str, FamilyDiscovery] = {
        "ipv4": FamilyDiscovery(addr=host_part, port=port)
    }
    mac = get_mac_for_ip(host_part, arp_file=arp_file)
    if mac:
      families_map["ethmac"] = FamilyDiscovery(addr=mac)
    return None, families_map
  except ValueError:
    pass

  if suffix is not None:
    network = _extract_network_from_address(raw_addr)
    families_map = {"mstp": FamilyDiscovery(addr=suffix)}
    return network, families_map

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
    self._targeted_lock = threading.Lock()

    self._devices_published: Set[Tuple[str, Any]] = set()
    self._targeted_devices_found: Set[Tuple[str, Any]] = set()
    self._cancelled = threading.Event()
    self._scan_thread: Optional[threading.Thread] = None
    self._resolver_thread: Optional[threading.Thread] = None
    self._event_count = 0
    self._active_instance_ranges: List[Tuple[int, int]] = []
    self._active_networks: List[int] = []

  def _ensure_bacnet_client(self) -> Any:
    """Returns cached or new BAC0 client instance in a thread-safe manner."""
    with self._lock:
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

  def start_scan(
      self,
      discovery_config: Any,
      publish_func: Callable[[str, DiscoveryEvents], None],
  ) -> None:
    """Starts a discovery scan for the BACnet protocol family."""
    self._cancelled.clear()
    self._devices_published.clear()
    with self._targeted_lock:
      self._targeted_devices_found.clear()
    self._event_count = 0

    generation = getattr(discovery_config, "generation", None)
    depth_val = self._resolve_depth(discovery_config)
    addrs = getattr(discovery_config, "addrs", None)
    networks = getattr(discovery_config, "networks", None)
    scan_duration_sec = getattr(discovery_config, "scan_duration_sec", None)

    self._active_networks = _parse_bacnet_networks(networks)
    instance_ranges, ip_targets = _parse_bacnet_addrs(addrs)
    self._active_instance_ranges = instance_ranges

    client = self._ensure_bacnet_client()

    LOGGER.info(
        "Starting BACnet discovery scan (generation: %s, depth: %s,"
        " networks: %s, addrs: %s)...",
        generation,
        depth_val,
        self._active_networks,
        addrs,
    )

    scan_start_mono = time.monotonic()

    # Emit start event (event_no: 0)
    publish_func(
        "self",
        DiscoveryEvents(
            generation=generation,
            family="bacnet",
            event_no=0,
        ),
    )

    try:
      if depth_val == "buckets":
        self._discover_buckets(client, generation, publish_func)
      else:
        if ip_targets:
          self._resolver_thread = threading.Thread(
              target=self._resolve_targeted_ips,
              args=(ip_targets,),
              name="BACnet-Resolver",
              daemon=True,
          )
          self._resolver_thread.start()
          device_producer = self._targeted_device_producer
        else:
          self._issue_who_is(client)
          device_producer = self._global_device_producer

        self._scan_thread = threading.Thread(
            target=self._devices_consumer,
            args=(device_producer, discovery_config, publish_func),
            name="BACnet-Consumer",
            daemon=True,
        )
        self._scan_thread.start()

        if scan_duration_sec and float(scan_duration_sec) > 0:
          elapsed = time.monotonic() - scan_start_mono
          remaining = max(0.01, float(scan_duration_sec) - elapsed)
          self._scan_thread.join(timeout=remaining)
        else:
          self._scan_thread.join()
    finally:
      self.stop_scan()

    # Emit finish event (event_no: -(event_count + 1))
    publish_func(
        "self",
        DiscoveryEvents(
            generation=generation,
            family="bacnet",
            event_no=-(self._event_count + 1),
        ),
    )

  def _issue_who_is(self, client: Any) -> None:
    """Issues global or network/range-filtered Who-Is discovery broadcasts."""
    if not self._active_instance_ranges:
      if self._active_networks:
        client.discover(
            networks=self._active_networks,
            global_broadcast=True,
            reset=True,
        )
      else:
        client.discover(global_broadcast=True, reset=True)
      return

    target_nets: Any = (
        self._active_networks if self._active_networks else "known"
    )
    for idx, (low, high) in enumerate(self._active_instance_ranges):
      client.discover(
          networks=target_nets,
          limits=(low, high),
          global_broadcast=True,
          reset=(idx == 0),
      )

  def _discover_buckets(
      self,
      client: Any,
      generation: Optional[str],
      publish_func: Callable[[str, DiscoveryEvents], None],
  ) -> None:
    """Discovers available BACnet network buckets and correlated UDP ports."""
    for probe_fn in ("what_is_network_number", "whois_router_to_network"):
      fn = getattr(client, probe_fn, None)
      if callable(fn):
        try:
          fn()
        except Exception as err:  # pylint: disable=broad-exception-caught
          LOGGER.debug("BACnet bucket probe %s failed: %s", probe_fn, err)

    discovered_nets: List[int] = []
    candidates: List[Any] = []
    known = getattr(client, "known_network_numbers", None)
    if isinstance(known, (list, set, tuple)):
      candidates.extend(known)
    routing_table = getattr(client, "routing_table", None)
    if isinstance(routing_table, dict):
      candidates.extend(routing_table.keys())

    for net in candidates:
      try:
        net_int = int(net)
        if (
            1 <= net_int <= MAX_BACNET_NETWORK
            and net_int not in discovered_nets
        ):
          discovered_nets.append(net_int)
      except (ValueError, TypeError):
        continue

    if self._active_networks:
      discovered_nets = [
          n for n in discovered_nets if n in self._active_networks
      ]

    default_port = int(self.bacnet_port or DEFAULT_BACNET_PORT)
    for net_num in sorted(discovered_nets):
      if self._cancelled.is_set():
        break
      self._event_count += 1
      event = DiscoveryEvents(
          generation=generation,
          family="bacnet",
          network=str(net_num),
          event_no=self._event_count,
          families={"ipv4": FamilyDiscovery(port=default_port)},
      )
      publish_func(f"network-{net_num}", event)

  def stop_scan(self) -> None:
    """Stops active BACnet threads and releases the BAC0 UDP socket."""
    LOGGER.info("Stopping BACnet discovery scan...")
    self._cancelled.set()
    if self._resolver_thread and self._resolver_thread.is_alive():
      self._resolver_thread.join(timeout=2.0)
    self._resolver_thread = None
    if self._scan_thread and self._scan_thread.is_alive():
      self._scan_thread.join(timeout=2.0)
    self._scan_thread = None
    self.close()

  def _resolve_targeted_ips(self, ip_targets: List[IpTarget]) -> None:
    """Lazily resolves BACnet device IDs over IPv4/CIDR targets."""
    targets_iter = _iter_bacnet_ip_targets(ip_targets)
    max_in_flight = RESOLVE_CONCURRENCY * 2
    with concurrent.futures.ThreadPoolExecutor(
        max_workers=RESOLVE_CONCURRENCY
    ) as executor:
      in_flight: Set[concurrent.futures.Future] = set()
      exhausted = False

      while not exhausted or in_flight:
        while not exhausted and len(in_flight) < max_in_flight:
          if self._cancelled.is_set():
            break
          try:
            ip = next(targets_iter)
          except StopIteration:
            exhausted = True
            break
          in_flight.add(executor.submit(self._resolve_single_ip, ip))

        if self._cancelled.is_set():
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

  def _resolve_single_ip(self, target_ip: str) -> None:
    """Queries single IP/IP:port address for BACnet device object identifier."""
    if self._cancelled.is_set():
      return
    client = self._ensure_bacnet_client()
    try:
      res = client.read(
          f"{target_ip} device 4194303 objectIdentifier", None, 0, None, 3
      )
      dev_id = (
          res[1] if isinstance(res, (tuple, list)) and len(res) >= 2 else res
      )
      if dev_id and self._matches_active_filters(target_ip, dev_id):
        LOGGER.debug("Resolved BACnet device %s at %s", dev_id, target_ip)
        with self._targeted_lock:
          self._targeted_devices_found.add((target_ip, dev_id))
    except Exception:  # pylint: disable=broad-exception-caught
      pass

  def _matches_active_filters(self, address: Any, device_id: Any) -> bool:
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
      if net_str is not None and int(net_str) not in self._active_networks:
        return False

    return True

  def _global_device_producer(self) -> Set[Tuple[str, Any]]:
    """Returns newly discovered devices from global broadcast."""
    client = self._ensure_bacnet_client()
    if client.discoveredDevices is not None:
      candidates = (
          set(client.discoveredDevices.keys()) - self._devices_published
      )
      return {
          (str(addr), dev_id)
          for addr, dev_id in candidates
          if self._matches_active_filters(addr, dev_id)
      }
    return set()

  def _targeted_device_producer(self) -> Set[Tuple[str, Any]]:
    """Returns newly resolved targeted devices."""
    with self._targeted_lock:
      return set(self._targeted_devices_found) - self._devices_published

  def _devices_consumer(
      self,
      producer: Callable[[], Set[Tuple[str, Any]]],
      discovery_config: Any,
      publish_func: Callable[[str, DiscoveryEvents], None],
  ) -> None:
    """Consumes new devices, polls properties, and publishes events."""
    unchanged_seconds = 0
    try:
      while not self._cancelled.is_set():
        try:
          # Check resolver liveness before polling producer so the last
          # resolved device is never missed.
          resolving = (
              self._resolver_thread is not None
              and self._resolver_thread.is_alive()
          )
          new_devices = producer() - self._devices_published
          if not new_devices:
            if not resolving:
              unchanged_seconds += 1
              if unchanged_seconds >= self.unchanged_threshold_sec:
                LOGGER.info(
                    "No new BACnet devices found for %d seconds."
                    " Scan complete.",
                    self.unchanged_threshold_sec,
                )
                return
            self._cancelled.wait(timeout=1.0)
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
            if self._cancelled.is_set():
              return
            address, device_id = device
            self._event_count += 1
            event = self.discover_device(address, device_id, discovery_config)
            event.event_no = self._event_count
            publish_func(str(device_id), event)
            self._devices_published.add(device)

        except Exception as err:  # pylint: disable=broad-exception-caught
          LOGGER.error(
              "Error during BACnet device consumption: %s", err, exc_info=True
          )
          return

        if self._cancelled.is_set():
          return
        self._cancelled.wait(timeout=1.0)
    finally:
      if self._resolver_thread and self._resolver_thread.is_alive():
        self._cancelled.set()
        self._resolver_thread.join(timeout=2.0)

  def _read_device_properties(
      self, client: Any, device_address: str, device_id: Any
  ) -> List[Any]:
    """Reads Device Object properties via ReadPropertyMultiple or RP."""
    try:
      props = client.readMultiple(
          f"{device_address} device {device_id} "
          + " ".join(_DEVICE_PROP_NAMES)
      )
      if not isinstance(props, (list, tuple)):
        props = [props]
      padded = list(props) + [None] * max(
          0, len(_DEVICE_PROP_NAMES) - len(props)
      )
      return [
          None if isinstance(x, Exception) else x
          for x in padded[: len(_DEVICE_PROP_NAMES)]
      ]
    except Exception as err:  # pylint: disable=broad-exception-caught
      is_seg_err = isinstance(err, SegmentationNotSupported) or (
          "segmentation" in str(err).lower()
      )
      if not is_seg_err:
        raise
      LOGGER.info(
          "ReadPropertyMultiple unsupported/segmented on %s/%s; falling back"
          " to individual ReadProperty requests.",
          device_address,
          device_id,
      )
      results: List[Any] = []
      any_success = False
      last_err: Optional[Exception] = None
      for prop in _DEVICE_PROP_NAMES:
        try:
          val = client.read(f"{device_address} device {device_id} {prop}")
          results.append(val)
          any_success = True
        except Exception as rp_err:  # pylint: disable=broad-exception-caught
          last_err = rp_err
          results.append(None)
      if not any_success and last_err is not None:
        raise last_err from err
      return results

  def discover_device(
      self, device_address: str, device_id: Any, discovery_config: Any
  ) -> DiscoveryEvents:
    """Discovers and inspects a single BACnet device across scan depth."""
    client = self._ensure_bacnet_client()
    generation = getattr(discovery_config, "generation", None)
    depth_val = self._resolve_depth(discovery_config)

    default_port = int(self.bacnet_port or DEFAULT_BACNET_PORT)
    network, families_map = _parse_bacnet_device_address(
        device_address, default_port=default_port
    )
    if network is None and len(self._active_networks) == 1:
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

    if depth_val in ("system", "details", "refs", "parts"):
      try:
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
        ) = self._read_device_properties(client, device_address, device_id)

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
            StateSystemHardware(make=make_str, model=model_str)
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
        refs = self.enumerate_refs(f"{device_address} {device_id}")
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

  def enumerate_refs(self, addr: str) -> Dict[str, RefDiscovery]:
    """Enumerates point references for a target BACnet device address."""
    client = self._ensure_bacnet_client()
    refs: Dict[str, RefDiscovery] = {}
    parts = addr.split()
    if len(parts) < 2:
      return refs

    device_address, device_id = parts[0], parts[1]
    try:
      dev = BAC0.device(device_address, int(device_id), client, poll=0)
      # BAC0.device swallows APDU timeouts into DeviceDisconnected or empty
      # objects_list instead of raising.
      if isinstance(dev, DeviceDisconnected) or not dev.properties.objects_list:
        raise NoResponseFromController(
            "Failed to connect or read objectList for"
            f" {device_address}/{device_id}"
        )
      for point in dev.points:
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
        if isinstance(bacnet_props, dict):
          for raw_k, canonical_k in BACNET_ANCILLARY_PROP_MAP.items():
            if raw_k in bacnet_props and bacnet_props[raw_k] is not None:
              val = bacnet_props[raw_k]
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
          elif point_acronym in ("BI", "BO", "BV"):
            ref.possible_values = ["inactive", "active"]
        elif isinstance(units_state, str) and units_state:
          ref.units = units_state
        elif point_acronym in ("BI", "BO", "BV"):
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
    return True
  return False
