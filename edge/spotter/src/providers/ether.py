"""Ethernet Protocol Family Provider for UDMI Spotter."""

import codecs
import collections
import concurrent.futures
import dataclasses
import io
import ipaddress
import logging
import os
import signal
import subprocess
import tempfile
import threading
import time
from typing import Any, Callable, Deque, Dict, Iterable, Iterator, List, Optional, Set
import xml.etree.ElementTree as ET

from udmi.core.managers.providers.family_provider import FamilyProvider
from udmi.schema import (
    DiscoveryEvents,
    FamilyDiscovery,
    RefDiscovery,
    System,
)

LOGGER = logging.getLogger(__name__)

_CANONICAL_ETHER_DEPTHS = frozenset(
    {"entries", "parts", "system", "details"}
)
_NMAP_SERVICE_DEPTHS = frozenset({"parts", "details"})


def _signal_process_group(proc: subprocess.Popen, sig: int) -> None:
  """Sends a signal to the subprocess process group with safe fallback."""
  try:
    os.killpg(proc.pid, sig)
  except (ProcessLookupError, PermissionError, OSError, TypeError):
    try:
      if sig == signal.SIGKILL:
        proc.kill()
      else:
        proc.terminate()
    except OSError:
      pass


def _validate_targets(addrs: List[str]) -> List[str]:
  """Validates IPv4 target addresses/CIDRs before starting ping or nmap."""
  validated: List[str] = []
  for raw in addrs:
    if not isinstance(raw, str):
      raise ValueError(f"Invalid ether discovery target: {raw!r}")
    target = raw.strip()
    if (
        not target
        or target.startswith("-")
        or any(ch.isspace() for ch in target)
    ):
      raise ValueError(f"Invalid ether discovery target: {raw!r}")
    if "/" in target:
      try:
        net = ipaddress.ip_network(target, strict=False)
      except ValueError as err:
        raise ValueError(f"Invalid CIDR target '{target}': {err}") from err
      if net.version != 4:
        raise ValueError(
            f"IPv6 target '{target}' is not supported by ether discovery"
        )
    else:
      try:
        ip_obj = ipaddress.ip_address(target)
      except ValueError:
        ip_obj = None
      if ip_obj is not None and ip_obj.version != 4:
        raise ValueError(
            f"IPv6 target '{target}' is not supported by ether discovery"
        )
    validated.append(target)
  return validated


def _iter_ping_targets(addrs: List[str]) -> Iterator[str]:
  """Lazily yields individual IPv4 host strings from validated targets/CIDRs."""
  for target in addrs:
    if "/" in target:
      net = ipaddress.ip_network(target, strict=False)
      if net.prefixlen == net.max_prefixlen:
        yield str(net.network_address)
      else:
        for host in net.hosts():
          yield str(host)
    else:
      yield target


def _drain_pipe(stream: Any) -> bytes:
  """Reads currently available bytes from a non-blocking binary pipe."""
  if stream is None:
    return b""
  chunks: List[bytes] = []
  while True:
    try:
      data = stream.read(65536)
    except BlockingIOError:
      break
    except (OSError, ValueError):
      break
    if not data:
      break
    if isinstance(data, str):
      data = data.encode("utf-8", errors="replace")
    chunks.append(data)
    if len(data) < 65536:
      break
  return b"".join(chunks)


def _process_nmap_output(raw_bytes: bytes, error_tail: Deque[str]) -> None:
  """Logs live nmap progress lines and retains recent non-progress output."""
  text = raw_bytes.decode("utf-8", errors="replace")
  for line in text.splitlines():
    stripped = line.strip()
    if not stripped:
      continue
    if "Stats:" in stripped or "Timing:" in stripped:
      LOGGER.info("nmap: %s", stripped)
    else:
      error_tail.append(stripped)


@dataclasses.dataclass
class PortInfo:
  """Parsed network port attributes."""

  port_number: int
  protocol: str
  state: str
  service_name: Optional[str] = None
  product: Optional[str] = None
  version: Optional[str] = None
  banner: Optional[str] = None


@dataclasses.dataclass
class HostInfo:
  """Parsed network host attributes."""

  ip: str
  mac: Optional[str] = None
  os_name: Optional[str] = None
  ports: List[PortInfo] = dataclasses.field(default_factory=list)


def _parse_host_elem(host_elem: ET.Element) -> Optional[HostInfo]:
  """Parses a single <host> XML element into HostInfo if host is up."""
  status_elem = host_elem.find("status")
  if status_elem is not None and status_elem.get("state") != "up":
    return None

  address_elem = host_elem.find("address[@addrtype='ipv4']")
  if address_elem is None:
    return None
  ip = (address_elem.get("addr") or "").strip()
  if not ip:
    return None

  mac_elem = host_elem.find("address[@addrtype='mac']")
  mac = (
      mac_elem.get("addr").lower()
      if mac_elem is not None and mac_elem.get("addr")
      else None
  )

  osmatch_elem = host_elem.find("os/osmatch")
  os_name = osmatch_elem.get("name") if osmatch_elem is not None else None

  ports = []
  ports_elem = host_elem.find("ports")
  if ports_elem is not None:
    for port_elem in ports_elem.findall("port"):
      raw_port_id = port_elem.get("portid")
      try:
        port_id = int(raw_port_id)
      except (TypeError, ValueError):
        LOGGER.debug("Skipping malformed nmap portid: %r", raw_port_id)
        continue
      protocol = port_elem.get("protocol") or "unknown"
      state_elem = port_elem.find("state")
      state = (
          state_elem.get("state")
          if state_elem is not None
          else "unknown"
      )

      service_elem = port_elem.find("service")
      service_name = None
      product = None
      version = None
      if service_elem is not None:
        service_name = service_elem.get("name")
        product = service_elem.get("product")
        version = service_elem.get("version")

      banner = None
      script_elem = port_elem.find("script[@id='banner']")
      if script_elem is not None:
        banner = script_elem.get("output")

      ports.append(
          PortInfo(
              port_number=port_id,
              protocol=protocol,
              state=state,
              service_name=service_name,
              product=product,
              version=version,
              banner=banner,
          )
      )
  return HostInfo(ip=ip, mac=mac, os_name=os_name, ports=ports)


def parse_nmap_xml(xml_content: str) -> List[HostInfo]:
  """Parses nmap XML output into structured HostInfo dataclasses."""
  hosts = []
  try:
    root = ET.fromstring(xml_content)
    for host_elem in root.findall("host"):
      host = _parse_host_elem(host_elem)
      if host is not None:
        hosts.append(host)
  except Exception as err:  # pylint: disable=broad-exception-caught
    LOGGER.error("Failed to parse nmap XML: %s", err)
  return hosts


class _IncrementalNmapXmlReader:
  """Streams completed <host> entries from an active nmap -oX XML file."""

  def __init__(self, xml_path: str) -> None:
    self._xml_path = xml_path
    self._offset = 0
    self._stopped = False
    self._decoder = codecs.getincrementaldecoder("utf-8")(errors="replace")
    self._parser = ET.XMLPullParser(events=("start", "end"))
    self._root: Optional[ET.Element] = None

  def _drain_events(self, hosts: List[HostInfo]) -> None:
    """Collects completed <host> entries currently buffered in XMLPullParser."""
    for event_type, elem in self._parser.read_events():
      if event_type == "start":
        if elem.tag == "nmaprun":
          self._root = elem
        continue
      if elem.tag == "host":
        host = _parse_host_elem(elem)
        if host is not None:
          hosts.append(host)
        elem.clear()
        if self._root is not None:
          self._root.clear()

  def read_completed(self, *, final: bool = False) -> List[HostInfo]:
    """Reads newly appended bytes and returns newly completed HostInfo items."""
    if self._stopped:
      return []
    hosts: List[HostInfo] = []
    try:
      if os.path.exists(self._xml_path):
        if os.path.getsize(self._xml_path) > self._offset:
          with open(self._xml_path, "rb") as xml_file:
            xml_file.seek(self._offset)
            while True:
              chunk = xml_file.read(65536)
              if not chunk:
                break
              self._offset += len(chunk)
              text = self._decoder.decode(chunk, final=False)
              if text:
                self._parser.feed(text)
                self._drain_events(hosts)
      if final:
        tail = self._decoder.decode(b"", final=True)
        if tail:
          self._parser.feed(tail)
          self._drain_events(hosts)
    except ET.ParseError as err:
      self._stopped = True
      LOGGER.warning("Failed to parse incremental nmap XML: %s", err)
    except OSError as err:
      LOGGER.debug("Incremental nmap XML read stopped: %s", err)
    return hosts


def get_mac_for_ip(ip: str, arp_file: str = "/proc/net/arp") -> Optional[str]:
  """Attempts to resolve Layer-2 MAC address for a local IP from arp file."""
  try:
    if os.path.exists(arp_file):
      with open(arp_file, "r", encoding="utf-8") as f:
        for line in f:
          parts = line.split()
          if len(parts) >= 4 and parts[0] == ip:
            mac = parts[3].lower()
            if mac != "00:00:00:00:00:00":
              return mac
  except Exception:  # pylint: disable=broad-exception-caught
    pass
  return None


class EtherFamilyProvider(FamilyProvider):
  """Pluggable Ethernet protocol discovery provider (Ping & Nmap)."""

  def __init__(self, ping_concurrency: int = 4) -> None:
    """Initializes EtherFamilyProvider.

    Args:
        ping_concurrency: Maximum number of concurrent ping worker threads.
            Guaranteed to be at least 1.
    """
    self.ping_concurrency = max(1, int(ping_concurrency))
    self._cancelled = threading.Event()
    self._active_proc: Optional[subprocess.Popen] = None
    self._lock = threading.Lock()
    self._event_count = 0
    self._event_lock = threading.Lock()

  def start_scan(
      self,
      discovery_config: Any,
      publish_func: Callable[[str, DiscoveryEvents], None],
  ) -> None:
    """Executes ping or nmap scan based on depth configuration."""
    self._cancelled.clear()
    with self._event_lock:
      self._event_count = 0

    generation = getattr(discovery_config, "generation", None)
    raw_depth = getattr(discovery_config, "depth", None)
    depth_val = getattr(raw_depth, "value", raw_depth)
    depth = str(depth_val).lower() if depth_val else "entries"
    if depth not in _CANONICAL_ETHER_DEPTHS:
      raise ValueError(
          f"Unsupported ether discovery depth '{depth}'; expected one of"
          f" {sorted(_CANONICAL_ETHER_DEPTHS)}"
      )

    addrs = getattr(discovery_config, "addrs", None) or []
    scan_duration_sec = getattr(discovery_config, "scan_duration_sec", None)
    deadline = (
        (time.time() + float(scan_duration_sec))
        if (scan_duration_sec and float(scan_duration_sec) > 0)
        else None
    )

    targets = _validate_targets(addrs) if addrs else []

    LOGGER.info(
        "Starting Ether discovery scan (depth: %s, generation: %s,"
        " targets: %s, duration: %s)...",
        depth,
        generation,
        addrs,
        scan_duration_sec,
    )

    # Emit start event (event_no: 0)
    publish_func(
        "self",
        DiscoveryEvents(
            generation=generation,
            family="ether",
            event_no=0,
        ),
    )

    if not targets:
      LOGGER.warning("No target addresses provided for ether scan.")
      publish_func(
          "self",
          DiscoveryEvents(
              generation=generation,
              family="ether",
              event_no=-1,
          ),
      )
      return

    if depth == "entries":
      self._run_ping_scan(
          _iter_ping_targets(targets),
          generation,
          publish_func,
          deadline=deadline,
      )
    else:
      self._run_nmap_scan(
          targets, depth, generation, publish_func, deadline=deadline
      )

    with self._event_lock:
      count = self._event_count
    publish_func(
        "self",
        DiscoveryEvents(
            generation=generation,
            family="ether",
            event_no=-(count + 1),
        ),
    )

  def stop_scan(self) -> None:
    """Stops any active ether scan subprocess group immediately."""
    LOGGER.info("Stopping Ether discovery scan...")
    self._cancelled.set()
    with self._lock:
      proc = self._active_proc
    if proc and proc.poll() is None:
      _signal_process_group(proc, signal.SIGTERM)

  def _run_ping_scan(
      self,
      targets: Iterable[str],
      generation: Any,
      publish_func: Callable[[str, DiscoveryEvents], None],
      deadline: Optional[float] = None,
  ) -> None:
    """Performs bounded concurrent ICMP ping sweeps lazily over targets."""
    ping_bin = (
        "/usr/bin/ping" if os.path.exists("/usr/bin/ping") else "/bin/ping"
    )
    if not os.path.exists(ping_bin):
      raise RuntimeError("Ping binary not found at /usr/bin/ping or /bin/ping")

    def _should_stop() -> bool:
      return self._cancelled.is_set() or bool(
          deadline and time.time() >= deadline
      )

    target_iter = iter(targets)
    max_in_flight = max(self.ping_concurrency * 2, 1)
    with concurrent.futures.ThreadPoolExecutor(
        max_workers=self.ping_concurrency
    ) as executor:
      in_flight: Set[concurrent.futures.Future] = set()
      future_to_ip: Dict[concurrent.futures.Future, str] = {}
      exhausted = False

      while not exhausted or in_flight:
        while not exhausted and len(in_flight) < max_in_flight:
          if _should_stop():
            break
          try:
            ip = next(target_iter)
          except StopIteration:
            exhausted = True
            break
          fut = executor.submit(self._ping_target, ip, generation, publish_func)
          in_flight.add(fut)
          future_to_ip[fut] = ip

        if _should_stop():
          LOGGER.info(
              "Ping scan interrupted by cancellation or duration timeout."
          )
          executor.shutdown(wait=True, cancel_futures=True)
          break

        if not in_flight:
          break

        wait_sec = (
            min(1.0, max(0.0, deadline - time.time())) if deadline else 1.0
        )
        return_when = (
            concurrent.futures.ALL_COMPLETED
            if exhausted
            else concurrent.futures.FIRST_COMPLETED
        )
        done, in_flight = concurrent.futures.wait(
            in_flight, timeout=wait_sec, return_when=return_when
        )
        for fut in done:
          ip = future_to_ip.pop(fut, "unknown")
          try:
            fut.result()
          except Exception as e:  # pylint: disable=broad-exception-caught
            LOGGER.debug("Ping worker exception for %s: %s", ip, e)

  def _ping_target(
      self,
      target_ip: str,
      generation: Any,
      publish_func: Callable[[str, DiscoveryEvents], None],
  ) -> bool:
    """Pings a single target IP and emits a discovery event if reachable."""
    if self._cancelled.is_set():
      return False

    ping_bin = (
        "/usr/bin/ping" if os.path.exists("/usr/bin/ping") else "/bin/ping"
    )
    try:
      res = subprocess.run(
          [ping_bin, "-c", "1", "-W", "2", target_ip],
          stdout=subprocess.PIPE,
          stderr=subprocess.STDOUT,
          encoding="utf-8",
          check=True,
          timeout=5,
      )
      if res.returncode == 0:
        mac = get_mac_for_ip(target_ip)
        with self._event_lock:
          self._event_count += 1
          event_no = self._event_count
        event = DiscoveryEvents(
            generation=generation,
            family="ether",
            addr=mac,
            families={"ipv4": FamilyDiscovery(addr=target_ip)},
            event_no=event_no,
        )
        publish_func(target_ip, event)
        return True
    except (
        subprocess.CalledProcessError,
        subprocess.TimeoutExpired,
    ):
      return False
    except FileNotFoundError as err:
      raise RuntimeError(f"Ping binary not found at {ping_bin}") from err
    return False

  def _run_nmap_scan(
      self,
      targets: List[str],
      depth: str,
      generation: Any,
      publish_func: Callable[[str, DiscoveryEvents], None],
      *,
      deadline: Optional[float] = None,
  ) -> None:
    """Executes an Nmap OS/port/service scan writing XML to a temp file."""
    if not os.path.exists("/usr/bin/nmap"):
      raise RuntimeError("nmap binary not found at /usr/bin/nmap")

    with tempfile.NamedTemporaryFile(
        prefix="spotter_nmap_", suffix=".xml", delete=False
    ) as tmp_xml:
      xml_path = tmp_xml.name

    cmd = ["/usr/bin/nmap", "-O"]
    if depth in _NMAP_SERVICE_DEPTHS:
      cmd.extend(["--script", "banner", "-sV", "-p-"])
    cmd.extend([
        "-T3",
        "--max-hostgroup",
        "32",
        "--stats-every",
        "60s",
        "-oX",
        xml_path,
    ])
    cmd.extend(targets)

    error_tail: Deque[str] = collections.deque(maxlen=20)
    xml_reader = _IncrementalNmapXmlReader(xml_path)
    try:
      with self._lock:
        if self._cancelled.is_set():
          return
        proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        self._active_proc = proc

      if proc.stdout is not None:
        try:
          os.set_blocking(proc.stdout.fileno(), False)
        except (AttributeError, OSError, io.UnsupportedOperation, TypeError):
          pass

      buf = b""
      with proc:
        while True:
          chunk = _drain_pipe(proc.stdout)
          if chunk:
            buf += chunk
            *complete_lines, buf = buf.split(b"\n")
            if complete_lines:
              _process_nmap_output(b"\n".join(complete_lines), error_tail)

          if proc.poll() is not None:
            tail = _drain_pipe(proc.stdout)
            if tail:
              buf += tail
            if buf:
              _process_nmap_output(buf, error_tail)
            break

          for host in xml_reader.read_completed():
            if self._cancelled.is_set():
              break
            self._publish_nmap_host(host, depth, generation, publish_func)

          wait_sec = (
              min(1.0, max(0.0, deadline - time.time())) if deadline else 1.0
          )
          cancelled = self._cancelled.wait(timeout=wait_sec)
          if cancelled or (deadline and time.time() >= deadline):
            LOGGER.info(
                "Nmap scan timed out or cancelled; signaling process group."
            )
            _signal_process_group(proc, signal.SIGTERM)
            try:
              proc.wait(timeout=2.0)
            except subprocess.TimeoutExpired:
              _signal_process_group(proc, signal.SIGKILL)
            if not cancelled and not self._cancelled.is_set():
              for host in xml_reader.read_completed(final=True):
                self._publish_nmap_host(host, depth, generation, publish_func)
            return

        if self._cancelled.is_set():
          return

        if proc.returncode != 0:
          detail = "; ".join(error_tail)
          msg = f"Nmap process failed with exit code {proc.returncode}"
          if detail:
            msg = f"{msg}: {detail}"
          raise RuntimeError(msg)

        for host in xml_reader.read_completed(final=True):
          self._publish_nmap_host(host, depth, generation, publish_func)

    except FileNotFoundError as err:
      LOGGER.error("nmap binary not found at /usr/bin/nmap: %s", err)
      raise RuntimeError("nmap binary not found at /usr/bin/nmap") from err
    except Exception as e:  # pylint: disable=broad-exception-caught
      LOGGER.error("Nmap scan failed: %s", e)
      raise
    finally:
      with self._lock:
        self._active_proc = None
      if os.path.exists(xml_path):
        try:
          os.unlink(xml_path)
        except OSError:
          pass

  def _publish_nmap_host(
      self,
      host: HostInfo,
      depth: str,
      generation: Any,
      publish_func: Callable[[str, DiscoveryEvents], None],
  ) -> None:
    """Formats and publishes a single parsed nmap HostInfo discovery event."""
    refs = {}
    if depth in _NMAP_SERVICE_DEPTHS:
      for p in host.ports:
        adjunct = {
            "port_number": str(p.port_number),
            "protocol": str(p.protocol),
            "state": str(p.state),
        }
        if p.service_name:
          adjunct["service"] = str(p.service_name)
        if p.product:
          adjunct["product"] = str(p.product)
        if p.version:
          adjunct["version"] = str(p.version)
        if p.banner:
          adjunct["banner"] = str(p.banner)

        refs[f"{p.port_number}"] = RefDiscovery(
            name=f"port_{p.port_number}",
            description=(
                f"{p.protocol} service"
                f' {p.service_name or "unknown"}'
            ),
            adjunct=adjunct,
        )
    mac = host.mac or get_mac_for_ip(host.ip)
    system_info = (
        System(ancillary={"os": host.os_name})
        if host.os_name
        else None
    )
    with self._event_lock:
      self._event_count += 1
      event_no = self._event_count
    event = DiscoveryEvents(
        generation=generation,
        family="ether",
        addr=mac,
        families={"ipv4": FamilyDiscovery(addr=host.ip)},
        system=system_info,
        refs=refs if refs else None,
        event_no=event_no,
    )
    publish_func(host.ip, event)

  def enumerate_refs(self, addr: str) -> Dict[str, RefDiscovery]:
    """Enumerates references for target address (unused for ether)."""
    del addr
    return {}

