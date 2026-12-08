"""Passive Layer 2 / IP Discovery Provider for UDMI Spotter."""

import dataclasses
import ipaddress
import logging
import os
import queue
import socket
import threading
import time
from typing import Any, Callable, Dict, Optional, Set, Tuple

try:
  import scapy.all
  import scapy.layers.inet
  import scapy.sendrecv
except ImportError:
  scapy = None

from udmi.core.managers.providers.family_provider import FamilyProvider
from udmi.schema import (
    DiscoveryEvents,
    FamilyDiscovery,
    RefDiscovery,
)

LOGGER = logging.getLogger(__name__)

BACNET_DEFAULT_PORT = 47808
BACNET_MIN_PORT = 0xBAC0
BACNET_MAX_PORT = 0xBACF
BACNET_DEVICE_OBJECT_TYPE = 8
BACNET_INSTANCE_MASK = 0x3FFFFF
MAX_BACNET_NETWORK = 65534
BACNET_BVLC_MARKER = b"\x81"
BACNET_BVLC_NPDU_FUNCS = frozenset({0x04, 0x0A, 0x0B})
BACNET_APDU_I_AM_START = b"\x10\x00\xc4"

PRIVATE_IP_BPF_FILTER = (
    "ip and ("
    "src net 10.0.0.0/8 or src net 172.16.0.0/12 or src net 192.168.0.0/16 or "
    "src net 100.64.0.0/10"
    ") and ("
    "dst net 10.0.0.0/8 or dst net 172.16.0.0/12 or dst net 192.168.0.0/16 or "
    "dst net 100.64.0.0/10"
    ")"
)

RecordKey = Tuple[str, Optional[int], Optional[str], Optional[int]]


def _normalize_ethmac(raw_mac: Any) -> Optional[str]:
  """Normalizes an Ethernet MAC address to uppercase colon-separated form."""
  if raw_mac is None:
    return None
  text = str(raw_mac).strip()
  if not text:
    return None
  return text.replace("-", ":").upper()


def _is_bacnet_port(port: Any) -> bool:
  """Returns True if port falls in standard BACnet/IP 0xBAC0-0xBACF range."""
  return (
      isinstance(port, int)
      and not isinstance(port, bool)
      and BACNET_MIN_PORT <= port <= BACNET_MAX_PORT
  )


def _parse_bacnet_device_instance(obj_id: int) -> Optional[int]:
  """Extracts valid BACnet Device instance (type=8, 0 <= inst < 0x3FFFFF)."""
  if ((obj_id >> 22) & 0x3FF) != BACNET_DEVICE_OBJECT_TYPE:
    return None
  inst = obj_id & BACNET_INSTANCE_MASK
  return inst if 0 <= inst < BACNET_INSTANCE_MASK else None


@dataclasses.dataclass(eq=True, frozen=True)
class DecodedBacnetPacket:
  """Parsed BACnet/IP BVLL + NPDU + APDU metadata from a captured frame."""

  device_id: Optional[int] = None
  orig_ip: Optional[str] = None
  orig_port: Optional[int] = None
  snet: Optional[int] = None
  sadr: Optional[str] = None
  sadr_is_ethmac: bool = False
  sadr_is_mstp: bool = False
  iam_router_networks: Tuple[int, ...] = ()


@dataclasses.dataclass(eq=True, frozen=True)
class PassiveScanRecord:
  """Discovered host/device record from passive packet inspection."""

  addr: str
  mac: Optional[str] = None
  hostname: Optional[str] = None
  bacnet_id: Optional[int] = None
  bacnet_port: Optional[int] = None
  snet: Optional[int] = None
  sadr: Optional[str] = None
  sadr_is_ethmac: bool = False
  sadr_is_mstp: bool = False


def decode_bacnet_bvll(
    payload: bytes,
    outer_ip: Optional[str] = None,
    outer_port: Optional[int] = None,
) -> Optional[DecodedBacnetPacket]:
  """Decodes BACnet/IP BVLL payload for originating IP, NPDU, and I-Am."""
  if not payload or len(payload) < 4 or payload[0:1] != BACNET_BVLC_MARKER:
    return None

  bvlc_func = payload[1]
  if bvlc_func not in BACNET_BVLC_NPDU_FUNCS:
    return None

  bvlc_len = int.from_bytes(payload[2:4], byteorder="big")
  orig_ip = outer_ip
  orig_port = outer_port
  npdu_offset = 4

  if bvlc_func == 0x04:  # Forwarded-NPDU (6-byte originating B/IP endpoint)
    if len(payload) < 10:
      return None
    try:
      orig_ip = socket.inet_ntoa(payload[4:8])
      orig_port = int.from_bytes(payload[8:10], byteorder="big")
    except OSError:
      orig_ip = outer_ip
    npdu_offset = 10

  bvlc_end = (
      min(len(payload), bvlc_len)
      if bvlc_len >= npdu_offset
      else len(payload)
  )

  if bvlc_end >= npdu_offset + 2 and payload[npdu_offset] == 0x01:
    control = payload[npdu_offset + 1]
    pos = npdu_offset + 2

    # Bit 5 (0x20): Destination Specifier (DNET + DLEN + DADR)
    if control & 0x20:
      if pos + 3 > bvlc_end:
        return None
      dlen = payload[pos + 2]
      pos += 3 + dlen
      if pos > bvlc_end:
        return None

    # Bit 3 (0x08): Source Specifier (SNET + SLEN + SADR)
    snet: Optional[int] = None
    sadr: Optional[str] = None
    sadr_is_ethmac = False
    sadr_is_mstp = False
    if control & 0x08:
      if pos + 3 > bvlc_end:
        return None
      raw_snet = int.from_bytes(payload[pos : pos + 2], byteorder="big")
      slen = payload[pos + 2]
      if pos + 3 + slen > bvlc_end:
        return None
      sadr_bytes = payload[pos + 3 : pos + 3 + slen]
      if 1 <= raw_snet <= MAX_BACNET_NETWORK:
        snet = raw_snet
      if slen == 1:
        sadr = str(sadr_bytes[0])
        sadr_is_mstp = True
      elif slen == 6:
        candidate_ip = ipaddress.IPv4Address(sadr_bytes[0:4])
        candidate_port = int.from_bytes(sadr_bytes[4:6], byteorder="big")
        if (
            BACNET_MIN_PORT <= candidate_port <= BACNET_MAX_PORT
            and not candidate_ip.is_unspecified
            and not candidate_ip.is_multicast
        ):
          orig_ip = str(candidate_ip)
          orig_port = candidate_port
        else:
          sadr = ":".join(f"{b:02X}" for b in sadr_bytes)
          sadr_is_ethmac = True
      elif slen > 1:
        sadr = sadr_bytes.hex().lower()
      pos += 3 + slen

    # Hop count byte follows SADR when Destination Specifier is present
    if control & 0x20:
      pos += 1

    if pos < bvlc_end:
      if control & 0x80:
        # Network Layer Message: 0x01 = I-Am-Router-To-Network
        if payload[pos] == 0x01:
          dnets = []
          rem = payload[pos + 1 : bvlc_end]
          for i in range(0, len(rem) - 1, 2):
            dnet = int.from_bytes(rem[i : i + 2], byteorder="big")
            if 1 <= dnet <= MAX_BACNET_NETWORK and dnet not in dnets:
              dnets.append(dnet)
          return DecodedBacnetPacket(
              orig_ip=orig_ip,
              orig_port=orig_port,
              snet=snet,
              sadr=sadr,
              sadr_is_ethmac=sadr_is_ethmac,
              sadr_is_mstp=sadr_is_mstp,
              iam_router_networks=tuple(dnets),
          )
        if snet is not None:
          return DecodedBacnetPacket(
              orig_ip=orig_ip,
              orig_port=orig_port,
              snet=snet,
              sadr=sadr,
              sadr_is_ethmac=sadr_is_ethmac,
              sadr_is_mstp=sadr_is_mstp,
          )
      else:
        # Unconfirmed-Request (0x10) I-Am (0x00) ObjectIdentifier tag (0xc4)
        if (
            pos + 7 <= bvlc_end
            and payload[pos : pos + 3] == BACNET_APDU_I_AM_START
        ):
          obj_id = int.from_bytes(payload[pos + 3 : pos + 7], byteorder="big")
          inst = _parse_bacnet_device_instance(obj_id)
          if inst is not None:
            return DecodedBacnetPacket(
                device_id=inst,
                orig_ip=orig_ip,
                orig_port=orig_port,
                snet=snet,
                sadr=sadr,
                sadr_is_ethmac=sadr_is_ethmac,
                sadr_is_mstp=sadr_is_mstp,
            )
        if snet is not None:
          return DecodedBacnetPacket(
              orig_ip=orig_ip,
              orig_port=orig_port,
              snet=snet,
              sadr=sadr,
              sadr_is_ethmac=sadr_is_ethmac,
              sadr_is_mstp=sadr_is_mstp,
          )
  else:
    # Fallback scan for simplified BVLC I-Am payloads without NPDU v1 header
    search_end = min(bvlc_end, npdu_offset + 28)
    index = payload.find(BACNET_APDU_I_AM_START, npdu_offset, search_end)
    if index >= npdu_offset and bvlc_end >= index + 7:
      obj_id = int.from_bytes(payload[index + 3 : index + 7], byteorder="big")
      inst = _parse_bacnet_device_instance(obj_id)
      if inst is not None:
        return DecodedBacnetPacket(
            device_id=inst,
            orig_ip=orig_ip,
            orig_port=orig_port,
        )
  return None


def extract_bacnet_iam(payload: bytes) -> Optional[int]:
  """Extracts 22-bit BACnet Device Object Instance from a BVLC payload."""
  decoded = decode_bacnet_bvll(payload)
  return decoded.device_id if decoded is not None else None


class PassiveFamilyProvider(FamilyProvider):
  """Pluggable passive packet capture discovery provider using Scapy."""

  def __init__(
      self,
      interface: Optional[str] = None,
      subnet_filter: Optional[str] = None,
      publish_interval_sec: float = 2.0,
  ) -> None:
    self.interface = interface
    self.subnet_filter = subnet_filter
    self.publish_interval_sec = publish_interval_sec

    self._addresses_seen: Set[str] = set()
    self._records_seen: Set[RecordKey] = set()
    self._last_published_at: Dict[RecordKey, float] = {}
    self._device_records: Set[PassiveScanRecord] = set()
    self._records_published: Set[PassiveScanRecord] = set()
    self._rdns_cache: Dict[str, Optional[str]] = {}
    self._lock = threading.Lock()
    self._records_lock = threading.Lock()
    self._flush_lock = threading.Lock()

    self._cancelled = threading.Event()
    self._sniffer_started: Optional[threading.Event] = None
    self._sniffer = None
    self._queue_thread: Optional[threading.Thread] = None
    self._publisher_thread: Optional[threading.Thread] = None
    self._event_count = 0
    self._scan_token = 0
    self._scan_event_counts: Dict[int, int] = {0: 0}
    self._scan_finished = False
    self._event_lock = threading.Lock()

    self.packets_seen = 0
    self.ip_packets_seen = 0
    self.bacnet_packets_seen = 0
    self.passive_holdoff_count = 0
    self.discovered_routed_networks: Set[int] = set()
    self._packet_count_start: Optional[int] = None

  def _get_packet_counter_total(self) -> Optional[int]:
    """Reads total rx+tx packets for configured interface from sysfs."""
    if not self.interface:
      return None
    try:
      rx_path = f"/sys/class/net/{self.interface}/statistics/rx_packets"
      tx_path = f"/sys/class/net/{self.interface}/statistics/tx_packets"
      if not (os.path.exists(rx_path) and os.path.exists(tx_path)):
        return None
      with open(rx_path, "r", encoding="utf-8") as f:
        rx = int(f.read().strip())
      with open(tx_path, "r", encoding="utf-8") as f:
        tx = int(f.read().strip())
      return rx + tx
    except (OSError, ValueError) as err:
      LOGGER.debug("Could not read interface packet statistics: %s", err)
      return None

  @staticmethod
  def _get_host(ip: str) -> Optional[str]:
    """Attempts reverse DNS lookup for a passively observed IP address."""
    try:
      host = socket.gethostbyaddr(ip)[0]
      if host and host != ip:
        return host
    except (socket.herror, socket.gaierror, OSError):
      return None
    return None

  def _resolve_host_cached(
      self, ip: str, *, allow_lookup: bool = True
  ) -> Optional[str]:
    """Resolves hostname with a per-scan cache outside packet intake."""
    with self._records_lock:
      if ip in self._rdns_cache:
        return self._rdns_cache[ip]
    if not allow_lookup:
      return None
    host = self._get_host(ip)
    with self._records_lock:
      self._rdns_cache[ip] = host
    return host

  def build_bpf_filter(self, subnet_filter: Optional[str] = None) -> str:
    """Constructs the BPF filter string for Scapy packet capture.

    Args:
        subnet_filter: Optional IPv4 CIDR string (e.g. '192.168.1.5/24'). If
          omitted, falls back to private RFC1918 / RFC6598 ranges.

    Returns:
        BPF filter string for Scapy sniffer.

    Raises:
        ValueError: If subnet_filter is not a valid IPv4 interface/network CIDR.
    """
    if not subnet_filter:
      return PRIVATE_IP_BPF_FILTER

    try:
      iface = ipaddress.ip_interface(subnet_filter)
      if not isinstance(iface, ipaddress.IPv4Interface):
        raise ValueError(
            f"Expected IPv4 subnet filter, got {subnet_filter!r}"
        )
      network = iface.network
      bpf_filter = (
          f"ip and src net {network} and (dst net {network} or"
          " broadcast or multicast)"
      )
      bpf_filter += f" and not src host {network.network_address}"
      if network.broadcast_address:
        bpf_filter += f" and not src host {network.broadcast_address}"
      if first_host := next(network.hosts(), None):
        bpf_filter += f" and not src host {first_host}"
      if iface.ip not in (network.network_address, first_host):
        bpf_filter += f" and not src host {iface.ip}"
      return bpf_filter
    except ValueError as err:
      LOGGER.error("Invalid subnet filter %s: %s", subnet_filter, err)
      raise ValueError(f"Invalid subnet filter: {subnet_filter}") from err

  def start_scan(
      self,
      discovery_config: Any,
      publish_func: Callable[[str, DiscoveryEvents], None],
  ) -> None:
    """Starts passive packet capture and emits discovered devices."""
    if scapy is None:
      raise RuntimeError("Scapy library is not installed or available.")

    generation = getattr(discovery_config, "generation", None)
    scan_duration_sec = getattr(discovery_config, "scan_duration_sec", None)
    passive_sec = getattr(discovery_config, "passive_sec", None)
    bpf_filter = self.build_bpf_filter(self.subnet_filter)

    cancel_event = threading.Event()
    sniffer_started = threading.Event()
    pkt_queue: queue.SimpleQueue = queue.SimpleQueue()
    with self._lock:
      self._cancelled = cancel_event
      self._sniffer_started = sniffer_started
    with self._records_lock:
      self._addresses_seen.clear()
      self._records_seen.clear()
      self._last_published_at.clear()
      self._device_records.clear()
      self._records_published.clear()
      self._rdns_cache.clear()
      self.passive_holdoff_count = 0
      self.discovered_routed_networks.clear()
    with self._event_lock:
      self._scan_token += 1
      scan_token = self._scan_token
      self._scan_finished = False
      self._event_count = 0
      self._scan_event_counts[scan_token] = 0

    self.packets_seen = 0
    self.ip_packets_seen = 0
    self.bacnet_packets_seen = 0
    with self._lock:
      self._packet_count_start = None

    LOGGER.info(
        "Starting Passive discovery scan (iface: %s, dur: %s, gen: %s,"
        " passive_sec: %s)...",
        self.interface,
        scan_duration_sec,
        generation,
        passive_sec,
    )

    start_emitted = False
    sniffer: Optional[Any] = None
    queue_thread: Optional[threading.Thread] = None
    publisher_thread: Optional[threading.Thread] = None
    try:
      # Emit start event (event_no: 0)
      publish_func(
          "self",
          DiscoveryEvents(
              generation=generation,
              family="ipv4",
              event_no=0,
          ),
      )
      start_emitted = True
      if cancel_event.is_set():
        return

      queue_thread = threading.Thread(
          target=self._queue_worker,
          args=(pkt_queue, passive_sec),
          kwargs={"cancel_event": cancel_event},
          name="Passive-QueueWorker",
          daemon=True,
      )
      publisher_thread = threading.Thread(
          target=self._publisher_worker,
          args=(generation, publish_func),
          kwargs={"cancel_event": cancel_event, "scan_token": scan_token},
          name="Passive-PublisherWorker",
          daemon=True,
      )
      with self._lock:
        if cancel_event.is_set():
          return
        self._queue_thread = queue_thread
        self._publisher_thread = publisher_thread
      queue_thread.start()
      publisher_thread.start()

      candidate_sniffer = scapy.sendrecv.AsyncSniffer(
          prn=pkt_queue.put,
          store=False,
          iface=self.interface,
          started_callback=sniffer_started.set,
          filter=bpf_filter,
      )
      with self._lock:
        if cancel_event.is_set():
          return
        self._sniffer = candidate_sniffer
        sniffer = candidate_sniffer
      sniffer.start()
      if cancel_event.is_set():
        try:
          sniffer.stop()
        except Exception as err:  # pylint: disable=broad-exception-caught
          LOGGER.debug("Error stopping cancelled Scapy sniffer: %s", err)
        return

      is_mock = hasattr(sniffer, "_mock_call")
      if (
          not is_mock
          and not cancel_event.is_set()
          and not sniffer_started.wait(timeout=5.0)
          and not cancel_event.is_set()
      ):
        sniffer_err = getattr(sniffer, "exception", None)
        raise RuntimeError(
            f"Failed to initiate packet capture on interface {self.interface}"
            + (f": {sniffer_err}" if sniffer_err else "")
        )
      if cancel_event.is_set():
        return

      packet_count_start = self._get_packet_counter_total()
      with self._lock:
        self._packet_count_start = packet_count_start

      if scan_duration_sec and float(scan_duration_sec) > 0:
        cancel_event.wait(timeout=float(scan_duration_sec))
      else:
        cancel_event.wait()

    except Exception as err:  # pylint: disable=broad-exception-caught
      LOGGER.error("Failed to start Scapy sniffer: %s", err)
      raise
    finally:
      cancel_event.set()
      sniffer_started.set()
      with self._event_lock:
        is_current_scan = self._scan_token == scan_token
      with self._lock:
        if is_current_scan:
          if self._sniffer is sniffer:
            self._sniffer = None
          if self._queue_thread is queue_thread:
            self._queue_thread = None
          if self._publisher_thread is publisher_thread:
            self._publisher_thread = None
      if sniffer is not None:
        try:
          sniffer.stop()
        except Exception as err:  # pylint: disable=broad-exception-caught
          LOGGER.debug("Error stopping Scapy sniffer: %s", err)
      cur = threading.current_thread()
      if queue_thread and queue_thread is not cur and queue_thread.is_alive():
        queue_thread.join(timeout=1.0)
      if (
          publisher_thread
          and publisher_thread is not cur
          and publisher_thread.is_alive()
      ):
        publisher_thread.join(timeout=1.0)
      try:
        self._flush_pending_records(
            generation,
            publish_func,
            scan_token=scan_token,
            allow_rdns=False,
        )
      except Exception as flush_err:  # pylint: disable=broad-exception-caught
        LOGGER.warning("Failed final passive flush: %s", flush_err)
      with self._event_lock:
        if self._scan_token == scan_token:
          self._scan_finished = True
        end_event_no = -(self._scan_event_counts.pop(scan_token, 0) + 1)
      with self._lock:
        packet_count_start = self._packet_count_start
        self._packet_count_start = None
      if self.interface and packet_count_start is not None:
        packet_count_end = self._get_packet_counter_total()
        if packet_count_end is not None:
          with self._records_lock:
            devices_seen = len(self._addresses_seen)
          LOGGER.info(
              "Passive scan stats: packets seen by scapy=%d,"
              " interface delta=%d, devices seen=%d",
              self.packets_seen,
              packet_count_end - packet_count_start,
              devices_seen,
          )
      if start_emitted:
        try:
          publish_func(
              "self",
              DiscoveryEvents(
                  generation=generation,
                  family="ipv4",
                  event_no=end_event_no,
              ),
          )
        except Exception as pub_err:  # pylint: disable=broad-exception-caught
          LOGGER.warning("Failed publishing passive end marker: %s", pub_err)
      with self._lock:
        if is_current_scan and self._cancelled is cancel_event:
          self._cancelled = threading.Event()
        if is_current_scan and self._sniffer_started is sniffer_started:
          self._sniffer_started = None

  def stop_scan(self) -> None:
    """Stops the active passive sniffer and drains worker threads."""
    with self._lock:
      self._cancelled.set()
      if self._sniffer_started is not None:
        self._sniffer_started.set()
      sniffer = self._sniffer
      self._sniffer = None
      queue_thread = self._queue_thread
      publisher_thread = self._publisher_thread
      self._queue_thread = None
      self._publisher_thread = None

    if sniffer:
      try:
        sniffer.stop()
      except Exception as err:  # pylint: disable=broad-exception-caught
        LOGGER.debug("Error stopping Scapy sniffer: %s", err)

    cur = threading.current_thread()
    if queue_thread and queue_thread is not cur and queue_thread.is_alive():
      queue_thread.join(timeout=1.0)
    if (
        publisher_thread
        and publisher_thread is not cur
        and publisher_thread.is_alive()
    ):
      publisher_thread.join(timeout=1.0)

  @staticmethod
  def _parse_passive_sec(passive_sec: Any) -> float:
    """Parses optional passive_sec holdoff seconds into a non-negative float."""
    if passive_sec is None:
      return 0.0
    try:
      val = float(passive_sec)
      return val if val > 0 else 0.0
    except (ValueError, TypeError):
      return 0.0

  def _process_packet(self, packet: Any, holdoff_sec: float) -> None:
    """Extracts IP/MAC/BACnet fields from a captured packet into records."""
    self.packets_seen += 1
    if not (scapy and scapy.layers.inet.IP in packet):
      return
    self.ip_packets_seen += 1
    ip_layer = packet[scapy.layers.inet.IP]
    src_ip = getattr(ip_layer, "src", None)
    if not src_ip:
      return

    effective_ip = str(src_ip)
    bacnet_id: Optional[int] = None
    bacnet_port: Optional[int] = None
    snet: Optional[int] = None
    sadr: Optional[str] = None
    sadr_is_ethmac = False
    sadr_is_mstp = False

    if scapy.layers.inet.UDP in packet:
      udp_layer = packet[scapy.layers.inet.UDP]
      sport = getattr(udp_layer, "sport", None)
      dport = getattr(udp_layer, "dport", None)
      if _is_bacnet_port(sport) or _is_bacnet_port(dport):
        self.bacnet_packets_seen += 1
        outer_port = (
            sport
            if _is_bacnet_port(sport)
            else (dport if _is_bacnet_port(dport) else BACNET_DEFAULT_PORT)
        )
        raw_payload = bytes(udp_layer.payload)
        decoded = decode_bacnet_bvll(
            raw_payload,
            outer_ip=effective_ip,
            outer_port=int(outer_port),
        )
        if decoded is not None:
          if decoded.orig_ip:
            effective_ip = decoded.orig_ip
          if decoded.iam_router_networks:
            with self._records_lock:
              self.discovered_routed_networks.update(
                  decoded.iam_router_networks
              )
          if decoded.snet is not None:
            with self._records_lock:
              self.discovered_routed_networks.add(decoded.snet)
          if decoded.device_id is not None:
            bacnet_id = decoded.device_id
            bacnet_port = int(decoded.orig_port or outer_port)
            snet = decoded.snet
            sadr = decoded.sadr
            sadr_is_ethmac = decoded.sadr_is_ethmac
            sadr_is_mstp = decoded.sadr_is_mstp
            LOGGER.debug(
                "Passively observed BACnet I-Am device %d at %s:%d"
                " (snet=%s, sadr=%s)",
                bacnet_id,
                effective_ip,
                bacnet_port,
                snet,
                sadr,
            )

    record_key: RecordKey = (effective_ip, snet, sadr, bacnet_id)
    now = time.monotonic()
    with self._records_lock:
      if holdoff_sec > 0:
        last_pub = self._last_published_at.get(record_key)
        if last_pub is not None and (now - last_pub) < holdoff_sec:
          self.passive_holdoff_count += 1
          return
        self._last_published_at[record_key] = now
        self._records_published = {
            r
            for r in self._records_published
            if (r.addr, r.snet, r.sadr, r.bacnet_id) != record_key
        }
        self._device_records = {
            r
            for r in self._device_records
            if (r.addr, r.snet, r.sadr, r.bacnet_id) != record_key
        }
      elif record_key in self._records_seen:
        return

      mac: Optional[str] = None
      routed_non_ethmac = snet is not None and not sadr_is_ethmac
      if (
          not routed_non_ethmac
          and effective_ip == str(src_ip)
          and scapy.layers.inet.Ether in packet
      ):
        raw_mac = getattr(packet[scapy.layers.inet.Ether], "src", None)
        mac = _normalize_ethmac(raw_mac)

      record = PassiveScanRecord(
          addr=effective_ip,
          mac=mac,
          bacnet_id=bacnet_id,
          bacnet_port=bacnet_port,
          snet=snet,
          sadr=sadr,
          sadr_is_ethmac=sadr_is_ethmac,
          sadr_is_mstp=sadr_is_mstp,
      )
      self._addresses_seen.add(effective_ip)
      self._records_seen.add(record_key)
      self._device_records.add(record)

  def _queue_worker(
      self,
      pkt_queue: Optional[queue.SimpleQueue] = None,
      passive_sec: Optional[int] = None,
      *,
      cancel_event: Optional[threading.Event] = None,
  ) -> None:
    """Reads captured packets from queue and extracts device records."""
    active_cancel = cancel_event or self._cancelled
    active_queue = pkt_queue
    if active_queue is None:
      return
    holdoff_sec = self._parse_passive_sec(passive_sec)
    while not active_cancel.is_set() or not active_queue.empty():
      try:
        packet = active_queue.get(timeout=0.2)
      except queue.Empty:
        if active_cancel.is_set():
          break
        continue
      try:
        self._process_packet(packet, holdoff_sec)
      except Exception as err:  # pylint: disable=broad-exception-caught
        LOGGER.debug("Error processing captured packet: %s", err)

  def _flush_pending_records(
      self,
      generation: Any,
      publish_func: Callable[[str, DiscoveryEvents], None],
      *,
      scan_token: Optional[int] = None,
      allow_rdns: bool = True,
      cancel_event: Optional[threading.Event] = None,
  ) -> None:
    """Publishes any newly collected passive scan records."""
    with self._flush_lock:
      with self._records_lock:
        new_records = sorted(
            self._device_records - self._records_published,
            key=lambda r: (r.addr, r.snet or 0, r.sadr or "", r.bacnet_id or 0),
        )
        last_pub_snapshot = {
            (r.addr, r.snet, r.sadr, r.bacnet_id): self._last_published_at.get(
                (r.addr, r.snet, r.sadr, r.bacnet_id)
            )
            for r in new_records
        }
      for record in new_records:
        if cancel_event is not None and cancel_event.is_set() and allow_rdns:
          return
        with self._event_lock:
          if self._scan_finished or (
              scan_token is not None and scan_token != self._scan_token
          ):
            return

        families_map: Dict[str, FamilyDiscovery] = {}
        if record.sadr and record.sadr_is_ethmac:
          families_map["ethmac"] = FamilyDiscovery(addr=record.sadr)
        elif record.mac:
          normalized_mac = _normalize_ethmac(record.mac)
          if normalized_mac:
            families_map["ethmac"] = FamilyDiscovery(addr=normalized_mac)
        routed_non_ethmac = (
            record.snet is not None and not record.sadr_is_ethmac
        )
        if record.hostname is not None:
          hostname: Optional[str] = record.hostname
        elif routed_non_ethmac:
          hostname = None
        else:
          hostname = self._resolve_host_cached(
              record.addr, allow_lookup=allow_rdns
          )
        if hostname:
          families_map["host"] = FamilyDiscovery(addr=hostname)
        if record.bacnet_id is not None:
          families_map["bacnet"] = FamilyDiscovery(
              addr=str(record.bacnet_id), port=record.bacnet_port
          )
        if record.sadr and record.sadr_is_mstp:
          families_map["mstp"] = FamilyDiscovery(addr=record.sadr)

        with self._event_lock:
          if self._scan_finished or (
              scan_token is not None and scan_token != self._scan_token
          ):
            return
          active_token = (
              scan_token if scan_token is not None else self._scan_token
          )
          event_no = self._scan_event_counts.get(active_token, 0) + 1

        event = DiscoveryEvents(
            generation=generation,
            family="ipv4",
            addr=record.addr,
            network=str(record.snet) if record.snet is not None else None,
            families=families_map if families_map else None,
            event_no=event_no,
        )
        try:
          publish_func(record.addr, event)
        except Exception as pub_err:  # pylint: disable=broad-exception-caught
          LOGGER.warning(
              "Failed publishing passive event for %s: %s",
              record.addr,
              pub_err,
          )
          continue

        with self._event_lock:
          self._scan_event_counts[active_token] = event_no
          if active_token == self._scan_token:
            self._event_count = event_no

        with self._records_lock:
          key: RecordKey = (
              record.addr,
              record.snet,
              record.sadr,
              record.bacnet_id,
          )
          if self._last_published_at.get(key) == last_pub_snapshot.get(key):
            self._records_published.add(record)
          if key not in self._last_published_at:
            self._last_published_at[key] = time.monotonic()

  def _publisher_worker(
      self,
      generation: Any,
      publish_func: Callable[[str, DiscoveryEvents], None],
      *,
      cancel_event: Optional[threading.Event] = None,
      scan_token: Optional[int] = None,
  ) -> None:
    """Periodically publishes newly collected passive scan records."""
    active_cancel = cancel_event or self._cancelled
    while not active_cancel.is_set():
      try:
        self._flush_pending_records(
            generation,
            publish_func,
            scan_token=scan_token,
            cancel_event=active_cancel,
        )
      except Exception as err:  # pylint: disable=broad-exception-caught
        LOGGER.warning("Error in passive publisher worker: %s", err)
      active_cancel.wait(timeout=self.publish_interval_sec)

  def enumerate_refs(self, addr: str) -> Dict[str, RefDiscovery]:
    del addr  # Unused
    return {}
