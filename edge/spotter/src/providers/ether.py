"""Ethernet Protocol Family Provider for UDMI Spotter."""

import concurrent.futures
import dataclasses
import ipaddress
import logging
import os
import signal
import subprocess
import tempfile
import threading
import time
from typing import Any, Callable, Dict, List, Optional
import xml.etree.ElementTree as ET

from udmi.core.managers.providers.family_provider import FamilyProvider
from udmi.schema import (
    DiscoveryEvents,
    FamilyDiscovery,
    RefDiscovery,
    System,
)

LOGGER = logging.getLogger(__name__)

_CANONICAL_ETHER_DEPTHS = frozenset({"buckets", "entries", "system", "details"})


def _signal_process_group(proc: subprocess.Popen, sig: int) -> None:
  """Sends a signal to the subprocess process group with safe fallback."""
  try:
    os.killpg(os.getpgid(proc.pid), sig)
  except (ProcessLookupError, PermissionError, OSError, TypeError):
    try:
      if sig == signal.SIGKILL:
        proc.kill()
      else:
        proc.terminate()
    except OSError:
      pass


def _expand_ping_targets(addrs: List[str]) -> List[str]:
  """Expands CIDR netblocks into individual host IP strings for ping."""
  expanded: List[str] = []
  for raw in addrs:
    target = str(raw).strip()
    if not target or target.startswith("-"):
      raise ValueError(f"Invalid ether discovery target: '{raw}'")
    if "/" in target:
      try:
        net = ipaddress.ip_network(target, strict=False)
      except ValueError as err:
        raise ValueError(f"Invalid CIDR target '{target}': {err}") from err
      if net.prefixlen == net.max_prefixlen:
        expanded.append(str(net.network_address))
      else:
        expanded.extend(str(host) for host in net.hosts())
    else:
      expanded.append(target)
  return expanded


def _validate_nmap_targets(addrs: List[str]) -> List[str]:
  """Validates target addresses/CIDRs before passing them to nmap."""
  validated: List[str] = []
  for raw in addrs:
    target = str(raw).strip()
    if not target or target.startswith("-"):
      raise ValueError(f"Invalid ether discovery target: '{raw}'")
    if "/" in target:
      try:
        ipaddress.ip_network(target, strict=False)
      except ValueError as err:
        raise ValueError(f"Invalid CIDR target '{target}': {err}") from err
    validated.append(target)
  return validated


def _log_nmap_progress(output: str) -> None:
  """Logs nmap --stats-every progress lines without polluting XML parsing."""
  for line in output.splitlines():
    if "Stats:" in line or "Timing:" in line:
      LOGGER.info("nmap: %s", line.strip())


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


def parse_nmap_xml(xml_content: str) -> List[HostInfo]:
  """Parses nmap XML output into structured HostInfo dataclasses."""
  hosts = []
  try:
    root = ET.fromstring(xml_content)
    for host_elem in root.findall("host"):
      status_elem = host_elem.find("status")
      if status_elem is not None and status_elem.get("state") != "up":
        continue

      address_elem = host_elem.find("address[@addrtype='ipv4']")
      if address_elem is None:
        continue
      ip = address_elem.get("addr")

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
          port_id = int(port_elem.get("portid"))
          protocol = port_elem.get("protocol")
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
      hosts.append(HostInfo(ip=ip, mac=mac, os_name=os_name, ports=ports))
  except Exception as err:  # pylint: disable=broad-exception-caught
    LOGGER.error("Failed to parse nmap XML: %s", err)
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

    if addrs:
      if depth in ("buckets", "entries"):
        targets = _expand_ping_targets(addrs)
      else:
        targets = _validate_nmap_targets(addrs)
    else:
      targets = []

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

    if depth in ("buckets", "entries"):
      self._run_ping_scan(targets, generation, publish_func, deadline=deadline)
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
      targets: List[str],
      generation: Any,
      publish_func: Callable[[str, DiscoveryEvents], None],
      deadline: Optional[float] = None,
  ) -> None:
    """Performs concurrent ICMP ping sweeps across target IP addresses."""
    ping_bin = (
        "/usr/bin/ping" if os.path.exists("/usr/bin/ping") else "/bin/ping"
    )
    if not os.path.exists(ping_bin):
      raise RuntimeError("Ping binary not found at /usr/bin/ping or /bin/ping")

    with concurrent.futures.ThreadPoolExecutor(
        max_workers=self.ping_concurrency
    ) as executor:
      futures = {
          executor.submit(
              self._ping_target, ip, generation, publish_func
          ): ip
          for ip in targets
      }
      for future in concurrent.futures.as_completed(futures):
        if self._cancelled.is_set() or (deadline and time.time() >= deadline):
          LOGGER.info(
              "Ping scan interrupted by cancellation or duration timeout."
          )
          executor.shutdown(wait=False, cancel_futures=True)
          break
        try:
          future.result()
        except Exception as e:  # pylint: disable=broad-exception-caught
          LOGGER.debug(
              "Ping worker exception for %s: %s", futures[future], e
          )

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
    if depth == "details":
      cmd.extend(["--script", "banner", "-sV", "-p-"])
    cmd.extend(["-T3", "--stats-every", "60s", "-oX", xml_path])
    cmd.extend(targets)

    try:
      with self._lock:
        proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            encoding="utf-8",
            start_new_session=True,
        )
        self._active_proc = proc

      with proc:
        while True:
          if self._cancelled.is_set() or (deadline and time.time() >= deadline):
            LOGGER.info(
                "Nmap scan timed out or cancelled; signaling process group."
            )
            _signal_process_group(proc, signal.SIGTERM)
            try:
              proc.wait(timeout=2.0)
            except subprocess.TimeoutExpired:
              _signal_process_group(proc, signal.SIGKILL)
            return
          try:
            stdout, stderr = proc.communicate(timeout=1.0)
            if stdout:
              _log_nmap_progress(stdout)
            if stderr:
              _log_nmap_progress(stderr)
            break
          except subprocess.TimeoutExpired:
            continue

        if self._cancelled.is_set():
          return

        if proc.returncode != 0:
          raise RuntimeError(
              f"Nmap process failed with exit code {proc.returncode}"
          )

        xml_content = ""
        if os.path.exists(xml_path):
          with open(xml_path, "r", encoding="utf-8") as xml_file:
            xml_content = xml_file.read()

        if xml_content:
          hosts = parse_nmap_xml(xml_content)
          for host in hosts:
            refs = {}
            if depth == "details":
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

  def enumerate_refs(self, addr: str) -> Dict[str, RefDiscovery]:
    """Enumerates references for target address (unused for ether)."""
    del addr
    return {}

