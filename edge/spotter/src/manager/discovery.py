"""Spotter Unified Discovery Manager.

Extends standard DiscoveryManager to natively handle both active protocol sweeps
(BACnet, Ether, Passive) and TRACE-level packet streaming (PCAP) over
uploads/discovery.
"""

import base64
import copy
from datetime import datetime, timedelta, timezone
import hashlib
import logging
import re
import threading
import time
from typing import Any, Callable, Dict, List, Optional, Set, Tuple

from udmi.constants import UDMI_VERSION
from udmi.core.managers import DiscoveryManager
from udmi.core.managers.base_manager import BaseManager
from udmi.schema import (
    Config,
    DiscoveryEvents,
    DiscoveryState,
    DiscoveryUploads,
    Entry,
    FamilyDiscoveryConfig,
    FamilyDiscoveryState,
    State,
)
from udmi.schema.common import Depth
from udmi.schema.state_discovery_family import Phase as DiscoveryPhase

try:
  from host_telemetry import check_safety_circuit_breaker
  from pcap import (
      build_trace_bpf_filter,
      capture_packets,
      check_raw_socket_permission,
      extract_bacnet_trace_observations,
      resolve_gateway_ip,
      run_bacnet_trace_whois_rounds,
      validate_trace_interface,
  )
except ImportError:
  from edge.spotter.src.host_telemetry import check_safety_circuit_breaker
  from edge.spotter.src.pcap import (
      build_trace_bpf_filter,
      capture_packets,
      check_raw_socket_permission,
      extract_bacnet_trace_observations,
      resolve_gateway_ip,
      run_bacnet_trace_whois_rounds,
      validate_trace_interface,
  )

LOGGER = logging.getLogger("spotter_agent")

ScanKey = Tuple[str, str]
_SCAN_NAME_RE = re.compile(r"^[a-z][a-z0-9]*(_[a-z0-9]+)*$")
_EXCLUSIVE_FAMILIES = frozenset({"bacnet"})
_VALID_DISCOVERY_MODES = frozenset({"full", "capture_only"})


def _parse_generation(gen_str: Optional[str]) -> Optional[datetime]:
  """Parses ISO-8601 generation timestamp into timezone-aware datetime."""
  if not gen_str:
    return None
  try:
    clean_str = gen_str.replace("Z", "+00:00")
    dt = datetime.fromisoformat(clean_str)
    if dt.tzinfo is None:
      dt = dt.replace(tzinfo=timezone.utc)
    return dt
  except (ValueError, TypeError):
    return None


def _format_generation(dt: datetime) -> str:
  """Formats datetime into UDMI-compliant RFC 3339 UTC string."""
  if dt.tzinfo is None:
    dt = dt.replace(tzinfo=timezone.utc)
  else:
    dt = dt.astimezone(timezone.utc)
  return dt.strftime("%Y-%m-%dT%H:%M:%SZ")


def _make_status(category: str, level: int, message: str) -> Entry:
  """Creates a schema-compliant UDMI status Entry with RFC 3339 timestamp."""
  return Entry(
      category=category,
      level=level,
      message=message,
      timestamp=_format_generation(datetime.now(timezone.utc)),
  )


class SpotterDiscoveryManager(DiscoveryManager):
  """Unified Discovery Manager for Spotter.

  Extends standard DiscoveryManager to handle active protocol sweeps and
  TRACE packet streaming over uploads/discovery with circuit breaker checks
  and UDMI discovery phase lifecycle tracking (pending/active/stopped).
  """

  def __init__(
      self,
      max_mem_pct: float = 85.0,
      provider_factories: Optional[Dict[str, Callable[[], Any]]] = None,
      trace_flush_interval_sec: float = 5.0,
      discovery_mode: Optional[str] = "full",
  ) -> None:
    super().__init__()
    if discovery_mode is None:
      normalized_mode = "full"
    elif isinstance(discovery_mode, str):
      normalized_mode = discovery_mode.strip().lower()
    else:
      normalized_mode = ""
    if normalized_mode not in _VALID_DISCOVERY_MODES:
      raise ValueError(
          f"Unsupported udmi.discovery.mode {discovery_mode!r}; expected one"
          f" of {sorted(_VALID_DISCOVERY_MODES)}"
      )
    self.discovery_mode = normalized_mode
    self.max_mem_pct = max_mem_pct
    self.trace_flush_interval_sec = float(trace_flush_interval_sec)
    self._provider_factories: Dict[str, Callable[[], Any]] = dict(
        provider_factories or {}
    )
    self._state_lock = threading.RLock()
    self._active_event_counts: Dict[ScanKey, int] = {}
    self._active_runs: Dict[ScanKey, Tuple[object, Any]] = {}
    self._configured_scan_families: Dict[str, Optional[str]] = {}
    self._exclusive_providers: Dict[str, Any] = {}
    self._trace_stop_events: Dict[ScanKey, threading.Event] = {}
    self._last_scan_times_by_key: Dict[ScanKey, float] = {}
    self._family_locks: Dict[str, threading.Lock] = {}
    self._family_locks_guard = threading.Lock()

  def update_state(self, state: State) -> None:
    """Publishes a thread-safe snapshot of discovery state."""
    with self._state_lock:
      if not self._discovery_state:
        return
      families_copy = (
          {k: copy.copy(v) for k, v in self._discovery_state.families.items()}
          if self._discovery_state.families is not None
          else None
      )
      scans_copy = (
          {k: copy.copy(v) for k, v in self._discovery_state.scans.items()}
          if self._discovery_state.scans is not None
          else None
      )
      state.discovery = DiscoveryState(
          generation=self._discovery_state.generation,
          families=families_copy,
          scans=scans_copy,
      )

  def stop(self) -> None:
    """Stops scheduler first, then stops active scans and exclusive clients."""
    BaseManager.stop(self)

    with self._state_lock:
      providers_to_stop = list(self._active_providers)
      self._active_providers.clear()
      self._active_runs.clear()
      exclusive_to_close = list(self._exclusive_providers.values())
      self._exclusive_providers.clear()
      trace_stops = list(self._trace_stop_events.values())

    for stop_evt in trace_stops:
      stop_evt.set()

    for provider in providers_to_stop:
      try:
        provider.stop_scan()
      except Exception as err:  # pylint: disable=broad-exception-caught
        LOGGER.error("Error stopping scan provider: %s", err)

    for provider in exclusive_to_close:
      close_fn = getattr(provider, "close", None)
      if callable(close_fn):
        try:
          close_fn()
        except Exception as err:  # pylint: disable=broad-exception-caught
          LOGGER.warning("Error closing exclusive provider: %s", err)

  @staticmethod
  def _scan_label(scan_key: ScanKey) -> str:
    return f"[{scan_key[0]}/{scan_key[1]}]"

  def _is_scan_configured(self, scan_key: ScanKey) -> bool:
    section, name = scan_key
    if section == "scans":
      return bool(
          self._config and self._config.scans and name in self._config.scans
      )
    if self._config is None:
      return True
    return bool(self._config.families and name in self._config.families)

  def _is_active_owner(
      self, scan_key: ScanKey, run_token: Optional[object]
  ) -> bool:
    """Checks under _state_lock that scan_key is configured and owned."""
    if not self._is_scan_configured(scan_key):
      return False
    if run_token is not None:
      active = self._active_runs.get(scan_key)
      return active is not None and active[0] is run_token
    return True

  def _get_state_map(self, section: str) -> Dict[str, FamilyDiscoveryState]:
    if section == "scans":
      if self._discovery_state.scans is None:
        self._discovery_state.scans = {}
      return self._discovery_state.scans
    if self._discovery_state.families is None:
      self._discovery_state.families = {}
    return self._discovery_state.families

  def _get_or_create_state(self, scan_key: ScanKey) -> FamilyDiscoveryState:
    section, name = scan_key
    state_map = self._get_state_map(section)
    if name not in state_map:
      state_map[name] = FamilyDiscoveryState()
    return state_map[name]

  def _get_scan_config(
      self, scan_key: ScanKey
  ) -> Optional[FamilyDiscoveryConfig]:
    if not self._config:
      return None
    section, name = scan_key
    cfg_map = (
        self._config.scans if section == "scans" else self._config.families
    )
    return cfg_map.get(name) if cfg_map else None

  @staticmethod
  def _resolve_family(
      scan_key: ScanKey, cfg: Optional[FamilyDiscoveryConfig]
  ) -> Optional[str]:
    section, name = scan_key
    if section == "families":
      return name
    return getattr(cfg, "family", None) if cfg else None

  def _iter_configured_scans(
      self,
  ) -> List[Tuple[ScanKey, FamilyDiscoveryConfig]]:
    with self._state_lock:
      if not self._config:
        return []
      entries: List[Tuple[ScanKey, FamilyDiscoveryConfig]] = []
      if self._config.families:
        for family, fam_cfg in self._config.families.items():
          if fam_cfg is not None:
            entries.append((("families", family), fam_cfg))
      if self._config.scans:
        for scan_name, scan_cfg in self._config.scans.items():
          if scan_cfg is not None:
            entries.append((("scans", scan_name), scan_cfg))
      return entries

  def _get_last_scan_time(self, scan_key: ScanKey) -> float:
    with self._state_lock:
      if scan_key in self._last_scan_times_by_key:
        return self._last_scan_times_by_key[scan_key]
      if scan_key[0] == "families":
        return self._last_scan_times.get(scan_key[1], 0)
      return 0

  def _set_last_scan_time(self, scan_key: ScanKey, ts: float) -> None:
    with self._state_lock:
      self._last_scan_times_by_key[scan_key] = ts
      if scan_key[0] == "families":
        self._last_scan_times[scan_key[1]] = ts

  def _get_family_lock(self, family: str) -> threading.Lock:
    with self._family_locks_guard:
      lock = self._family_locks.get(family)
      if lock is None:
        lock = threading.Lock()
        self._family_locks[family] = lock
      return lock

  def _get_localnet_provider(self, family: str) -> Optional[Any]:
    if not self._device or not hasattr(self._device, "get_manager"):
      return None
    # pylint: disable=import-outside-toplevel
    from udmi.core.managers.localnet_manager import LocalnetManager

    localnet_manager = self._device.get_manager(LocalnetManager)
    if not localnet_manager:
      return None
    return localnet_manager.get_provider(family)

  def _create_provider(self, family: str) -> Optional[Any]:
    if family in _EXCLUSIVE_FAMILIES:
      provider = self._get_localnet_provider(family)
      if provider is not None:
        return provider
      with self._state_lock:
        cached = self._exclusive_providers.get(family)
        if cached is not None:
          return cached
        factory = self._provider_factories.get(family)
        if factory is not None:
          cached = factory()
          self._exclusive_providers[family] = cached
          return cached
      return None

    factory = self._provider_factories.get(family)
    if factory is not None:
      return factory()
    return self._get_localnet_provider(family)

  def _reconcile_scan_entry(
      self,
      scan_key: ScanKey,
      scan_cfg: FamilyDiscoveryConfig,
      now_dt: datetime,
  ) -> bool:
    """Marks upcoming generations as pending for a family or named scan."""
    section, name = scan_key
    state_map = self._get_state_map(section)
    f_state = state_map.get(name)
    state_gen = f_state.generation if f_state else None
    if not (
        scan_cfg and scan_cfg.generation and scan_cfg.generation != state_gen
    ):
      return False

    if not f_state:
      f_state = FamilyDiscoveryState()
      state_map[name] = f_state
    if (
        scan_key in self._active_runs
        or getattr(f_state, "phase", None) == DiscoveryPhase.active
        or getattr(f_state, "active", False)
    ):
      return False

    gen_dt = _parse_generation(scan_cfg.generation)
    interval_sec = getattr(scan_cfg, "scan_interval_sec", None)
    if gen_dt and gen_dt > now_dt:
      f_state.phase = DiscoveryPhase.pending
      f_state.generation = scan_cfg.generation
    elif interval_sec and interval_sec > 0 and gen_dt:
      elapsed = (now_dt - gen_dt).total_seconds()
      cycles = int(elapsed // interval_sec)
      target_dt = gen_dt + timedelta(seconds=interval_sec * cycles)
      last_run = self._get_last_scan_time(scan_key)
      if (
          (now_dt - target_dt).total_seconds() > 10.0
          or target_dt.timestamp() <= last_run
      ):
        target_dt += timedelta(seconds=interval_sec)
      target_gen = _format_generation(target_dt)
      if f_state.phase == DiscoveryPhase.pending and state_gen == target_gen:
        return False
      f_state.generation = target_gen
      f_state.phase = DiscoveryPhase.pending
    else:
      f_state.phase = DiscoveryPhase.pending
      f_state.generation = scan_cfg.generation
    f_state.status = None
    return True

  def _signal_trace_stop(self, scan_key: ScanKey) -> None:
    """Signals active trace stop_event (caller holds _state_lock)."""
    stop_evt = self._trace_stop_events.get(scan_key)
    if stop_evt is not None:
      stop_evt.set()

  def handle_config(self, config: Config) -> None:
    """Handles discovery config for families and named scans."""
    if not config.discovery:
      return

    now_dt = datetime.now(timezone.utc)
    state_updated = False
    providers_to_stop: List[Any] = []

    with self._state_lock:
      self._config = config.discovery
      should_enumerate = bool(self._config.enumerations)
      wake_event = self._scan_wake_event

      families_state = self._get_state_map("families")
      configured_families = (
          set(self._config.families.keys()) if self._config.families else set()
      )
      stale_families = set(families_state.keys()) - configured_families
      for stale in stale_families:
        del families_state[stale]
        stale_key = ("families", stale)
        self._active_event_counts.pop(stale_key, None)
        self._last_scan_times_by_key.pop(stale_key, None)
        self._last_scan_times.pop(stale, None)
        active_run = self._active_runs.pop(stale_key, None)
        self._signal_trace_stop(stale_key)
        if active_run is not None and active_run[1] is not None:
          providers_to_stop.append(active_run[1])
        state_updated = True
      for stale_key in list(self._trace_stop_events.keys()):
        if (
            stale_key[0] == "families"
            and stale_key[1] not in configured_families
        ):
          self._signal_trace_stop(stale_key)
          active_run = self._active_runs.pop(stale_key, None)
          if active_run is not None and active_run[1] is not None:
            providers_to_stop.append(active_run[1])
          state_updated = True

      if self._config.families:
        for family, fam_config in self._config.families.items():
          if self._reconcile_scan_entry(
              ("families", family), fam_config, now_dt
          ):
            state_updated = True

      if self._config.scans:
        scans_state = self._get_state_map("scans")
        stale_names = set(scans_state.keys()) - set(self._config.scans.keys())
        for stale in stale_names:
          del scans_state[stale]
          stale_key = ("scans", stale)
          self._active_event_counts.pop(stale_key, None)
          self._last_scan_times_by_key.pop(stale_key, None)
          self._configured_scan_families.pop(stale, None)
          active_run = self._active_runs.pop(stale_key, None)
          self._signal_trace_stop(stale_key)
          if active_run is not None:
            providers_to_stop.append(active_run[1])
          state_updated = True

        for scan_name, scan_cfg in self._config.scans.items():
          if not _SCAN_NAME_RE.fullmatch(scan_name):
            LOGGER.error(
                "Ignoring invalid named scan identifier '%s' (must match %s)",
                scan_name,
                _SCAN_NAME_RE.pattern,
            )
            continue

          new_family = getattr(scan_cfg, "family", None)
          has_prev = scan_name in self._configured_scan_families
          prev_family = self._configured_scan_families.get(scan_name)
          family_changed = has_prev and prev_family != new_family
          self._configured_scan_families[scan_name] = new_family
          scan_key = ("scans", scan_name)

          if not new_family:
            active_run = self._active_runs.pop(scan_key, None)
            self._signal_trace_stop(scan_key)
            if active_run is not None:
              providers_to_stop.append(active_run[1])
            self._active_event_counts.pop(scan_key, None)
            self._last_scan_times_by_key.pop(scan_key, None)
            f_state = self._get_or_create_state(scan_key)
            f_state.active = False
            f_state.phase = DiscoveryPhase.stopped
            f_state.active_count = None
            f_state.status = _make_status(
                "discovery.family.scan",
                500,
                f"Named scan '{scan_name}' is missing required 'family' field",
            )
            state_updated = True
            continue

          if family_changed:
            active_run = self._active_runs.pop(scan_key, None)
            self._signal_trace_stop(scan_key)
            if active_run is not None:
              providers_to_stop.append(active_run[1])
            self._active_event_counts.pop(scan_key, None)
            self._last_scan_times_by_key.pop(scan_key, None)
            f_state = self._get_or_create_state(scan_key)
            f_state.active = False
            f_state.phase = DiscoveryPhase.stopped
            f_state.generation = None
            f_state.active_count = None
            f_state.status = None
            state_updated = True

          if self._reconcile_scan_entry(scan_key, scan_cfg, now_dt):
            state_updated = True

        if (
            self._discovery_state.scans is not None
            and not self._discovery_state.scans
        ):
          self._discovery_state.scans = None
      elif self._discovery_state.scans:
        for stale in list(self._discovery_state.scans.keys()):
          stale_key = ("scans", stale)
          self._active_event_counts.pop(stale_key, None)
          self._last_scan_times_by_key.pop(stale_key, None)
          self._configured_scan_families.pop(stale, None)
          active_run = self._active_runs.pop(stale_key, None)
          self._signal_trace_stop(stale_key)
          if active_run is not None:
            providers_to_stop.append(active_run[1])
        self._discovery_state.scans = None
        state_updated = True

    for provider in providers_to_stop:
      with self._state_lock:
        if provider not in self._active_providers or any(
            prov is provider for _, prov in self._active_runs.values()
        ):
          continue
      try:
        provider.stop_scan()
      except Exception as err:  # pylint: disable=broad-exception-caught
        LOGGER.warning("Error stopping removed scan provider: %s", err)

    if should_enumerate:
      self._enumerate_capabilities()

    if state_updated:
      self.trigger_state_update()

    if wake_event:
      wake_event.set()

  def _get_check_interval(self) -> float:
    """Calculates check interval from pending generations and intervals."""
    min_wait = 60.0
    now_dt = datetime.now(timezone.utc)
    with self._state_lock:
      for scan_key, scan_cfg in self._iter_configured_scans():
        section, name = scan_key
        state_map = (
            self._discovery_state.scans
            if section == "scans"
            else self._discovery_state.families
        )
        f_state = state_map.get(name) if state_map else None
        if (
            f_state
            and f_state.phase == DiscoveryPhase.pending
            and f_state.generation
        ):
          target_dt = _parse_generation(f_state.generation)
          if target_dt:
            diff = (target_dt - now_dt).total_seconds()
            if diff > 0:
              min_wait = min(min_wait, diff)
            else:
              family = self._resolve_family(scan_key, scan_cfg)
              if not (
                  family in _EXCLUSIVE_FAMILIES
                  and self._get_family_lock(family).locked()
              ):
                min_wait = min(min_wait, 1.0)
        if scan_cfg.scan_interval_sec and scan_cfg.scan_interval_sec > 0:
          min_wait = min(min_wait, float(scan_cfg.scan_interval_sec))
    return max(1.0, min_wait)

  def _check_scheduled_scans(self) -> None:
    """Checks both family and named scans for due executions."""
    for scan_key, scan_cfg in self._iter_configured_scans():
      section, name = scan_key
      if section == "scans" and not _SCAN_NAME_RE.fullmatch(name):
        continue
      family = self._resolve_family(scan_key, scan_cfg)
      if not family:
        continue
      if self._should_scan_key(scan_key, scan_cfg):
        LOGGER.info(
            "%s Scheduled scan triggered for family '%s'",
            self._scan_label(scan_key),
            family,
        )
        self._trigger_scan_key(scan_key, family, scan_cfg)

  def _update_scan_state(self, scan_key: ScanKey, active: bool) -> None:
    """Updates active flag and UDMI discovery phase for a scan key."""
    with self._state_lock:
      if not active and not self._is_scan_configured(scan_key):
        return
      f_state = self._get_or_create_state(scan_key)
      f_state.active = active

      if active:
        f_state.phase = DiscoveryPhase.active
      else:
        scan_cfg = self._get_scan_config(scan_key)
        interval_sec = (
            getattr(scan_cfg, "scan_interval_sec", None) if scan_cfg else None
        )
        is_error = (
            f_state.status
            and f_state.status.level
            and f_state.status.level >= 500
        )

        if interval_sec and interval_sec > 0 and not is_error:
          current_dt = _parse_generation(f_state.generation) or datetime.now(
              timezone.utc
          )
          next_dt = current_dt + timedelta(seconds=interval_sec)
          f_state.generation = _format_generation(next_dt)
          f_state.phase = DiscoveryPhase.pending
          f_state.active_count = 0
        else:
          f_state.phase = DiscoveryPhase.stopped
          if scan_cfg and scan_cfg.generation and not f_state.generation:
            f_state.generation = scan_cfg.generation

  def _update_family_state(self, family: str, active: bool) -> None:
    """Updates family active flag and sets UDMI discovery phase."""
    self._update_scan_state(("families", family), active)

  def _handle_scan_result_for_key(
      self,
      scan_key: Optional[ScanKey],
      device_id: str,
      event: DiscoveryEvents,
      run_token: Optional[object] = None,
  ) -> None:
    """Handles discovered device event, tags named scan, tracks active count."""
    del device_id  # Unused; events are published to the local gateway topic.
    count_key = scan_key or (
        ("families", event.family) if event.family else None
    )
    should_trigger_state = False
    if count_key:
      with self._state_lock:
        if not self._is_active_owner(count_key, run_token):
          return
        section, name = count_key
        state_map = (
            self._discovery_state.scans
            if section == "scans"
            else self._discovery_state.families
        )
        f_state = state_map.get(name) if state_map else None
        if event.event_no is not None:
          if event.event_no > 0:
            self._active_event_counts[count_key] = event.event_no
            if f_state:
              f_state.active_count = self._active_event_counts[count_key]
              should_trigger_state = True
        else:
          self._active_event_counts[count_key] = (
              self._active_event_counts.get(count_key, 0) + 1
          )
          if f_state:
            f_state.active_count = self._active_event_counts[count_key]
            should_trigger_state = True

    label = self._scan_label(scan_key) if scan_key else ""
    LOGGER.info(
        "%s Discovery event received for device: %s",
        label,
        event.addr or "unknown",
    )
    if not event.timestamp:
      event.timestamp = _format_generation(datetime.now(timezone.utc))
    if not event.version:
      event.version = UDMI_VERSION
    if scan_key and scan_key[0] == "scans" and not event.scan:
      event.scan = scan_key[1]

    if should_trigger_state:
      self.trigger_state_update()

    self.publish_event(event, "discovery")

  def _handle_scan_result(self, device_id: str, event: DiscoveryEvents) -> None:
    """Handles discovered device event for a legacy family scan."""
    scan_key = ("families", event.family) if event.family else None
    self._handle_scan_result_for_key(scan_key, device_id, event)

  def _should_scan_key(
      self, scan_key: ScanKey, config: FamilyDiscoveryConfig
  ) -> bool:
    """Determines whether a discovery scan is due for the given scan key."""
    with self._state_lock:
      if not self._is_scan_configured(scan_key):
        return False
      f_state = self._get_or_create_state(scan_key)

      if (
          f_state.phase == DiscoveryPhase.active
          or getattr(f_state, "active", False)
      ):
        return False

      gen_str = getattr(config, "generation", None)
      now_dt = datetime.now(timezone.utc)
      gen_dt = _parse_generation(gen_str)
      state_gen = getattr(f_state, "generation", None)
      state_gen_dt = _parse_generation(state_gen)

      interval_sec = getattr(config, "scan_interval_sec", None)
      if interval_sec and interval_sec > 0:
        if f_state.phase == DiscoveryPhase.pending and state_gen_dt:
          return now_dt >= state_gen_dt
        if not state_gen_dt:
          if gen_dt and gen_dt > now_dt:
            f_state.generation = gen_str
            f_state.phase = DiscoveryPhase.pending
            return False
          if gen_dt:
            elapsed = (now_dt - gen_dt).total_seconds()
            cycles = int(elapsed // interval_sec)
            target_dt = gen_dt + timedelta(seconds=interval_sec * cycles)
            if (now_dt - target_dt).total_seconds() > 10.0:
              target_dt += timedelta(seconds=interval_sec)
            f_state.generation = _format_generation(target_dt)
            f_state.phase = DiscoveryPhase.pending
            return now_dt >= target_dt
        last_run = self._get_last_scan_time(scan_key)
        return (time.time() - last_run) >= interval_sec

      if not gen_str:
        return False
      if gen_str == state_gen and f_state.phase == DiscoveryPhase.stopped:
        return False
      if gen_dt and gen_dt > now_dt:
        f_state.phase = DiscoveryPhase.pending
        f_state.generation = gen_str
        return False
      return True

  def _should_scan(self, family: str, config: FamilyDiscoveryConfig) -> bool:
    """Determines whether a discovery scan is due for the given family."""
    return self._should_scan_key(("families", family), config)

  def _defer_busy_scan(
      self,
      scan_key: ScanKey,
      scan_cfg: Optional[FamilyDiscoveryConfig],
  ) -> bool:
    """Defers a scan when its exclusive family lock is busy per UDMI spec.

    Sporadic scans stay pending (no error) and run once the lock frees;
    periodic scans skip the busy slot and advance to the next interval slot.
    """
    with self._state_lock:
      if not self._is_scan_configured(scan_key):
        return False
      f_state = self._get_or_create_state(scan_key)
      f_state.active = False
      f_state.phase = DiscoveryPhase.pending
      f_state.status = None

      interval_sec = (
          getattr(scan_cfg, "scan_interval_sec", None) if scan_cfg else None
      )
      if interval_sec and interval_sec > 0:
        now_dt = datetime.now(timezone.utc)
        base_dt = (
            _parse_generation(f_state.generation)
            or _parse_generation(getattr(scan_cfg, "generation", None))
            or now_dt
        )
        if base_dt <= now_dt:
          steps = int((now_dt - base_dt).total_seconds() // interval_sec) + 1
          next_dt = base_dt + timedelta(seconds=interval_sec * steps)
        else:
          next_dt = base_dt + timedelta(seconds=interval_sec)
        f_state.generation = _format_generation(next_dt)
        self._set_last_scan_time(scan_key, time.time())
      elif scan_cfg and scan_cfg.generation and not f_state.generation:
        f_state.generation = scan_cfg.generation
      return True

  def _trigger_scan(self, family: str) -> None:
    """Initiates a command-triggered family scan via the unified scan path."""
    with self._state_lock:
      fam_cfg = self._get_scan_config(("families", family))
    self._trigger_scan_key(("families", family), family, fam_cfg)

  def _trigger_scan_key(
      self,
      scan_key: ScanKey,
      family: str,
      scan_cfg: Optional[FamilyDiscoveryConfig],
  ) -> None:
    """Spawns a worker thread for the specified scan key."""
    section, _ = scan_key
    label = self._scan_label(scan_key)
    status_category = (
        "discovery.family.scan" if section == "scans" else "discovery.family"
    )
    with self._state_lock:
      if (
          not self._is_scan_configured(scan_key)
          or scan_key in self._active_runs
      ):
        LOGGER.debug("%s Scan is already active or removed; skipping.", label)
        return

    depth_val = getattr(scan_cfg, "depth", None) if scan_cfg else None
    is_trace = depth_val in (Depth.trace, Depth.trace.value)

    if self.discovery_mode == "capture_only" and not is_trace:
      LOGGER.warning(
          "%s Rejecting non-trace discovery scan for family '%s' in"
          " capture_only mode.",
          label,
          family,
      )
      with self._state_lock:
        if self._is_scan_configured(scan_key):
          f_state = self._get_or_create_state(scan_key)
          f_state.active = False
          f_state.phase = DiscoveryPhase.stopped
          f_state.active_count = None
          if scan_cfg and scan_cfg.generation and not f_state.generation:
            f_state.generation = scan_cfg.generation
          f_state.status = _make_status(
              status_category,
              500,
              "Non-trace discovery scans are disabled in capture_only mode",
          )
          self._set_last_scan_time(scan_key, time.time())
      self.trigger_state_update()
      return

    provider = None if is_trace else self._create_provider(family)
    if not is_trace and not provider:
      LOGGER.warning(
          "%s No provider registered for family '%s'.",
          label,
          family,
      )
      with self._state_lock:
        if self._is_scan_configured(scan_key):
          f_state = self._get_or_create_state(scan_key)
          f_state.active = False
          f_state.phase = DiscoveryPhase.stopped
          f_state.active_count = None
          if scan_cfg and scan_cfg.generation and not f_state.generation:
            f_state.generation = scan_cfg.generation
          f_state.status = _make_status(
              status_category,
              500,
              f"No provider registered for family '{family}'",
          )
          self._set_last_scan_time(scan_key, time.time())
      self.trigger_state_update()
      return

    fam_lock: Optional[threading.Lock] = None
    if family in _EXCLUSIVE_FAMILIES:
      candidate_lock = self._get_family_lock(family)
      if not candidate_lock.acquire(blocking=False):
        LOGGER.info(
            "%s Family '%s' is busy with another active scan; deferring.",
            label,
            family,
        )
        if self._defer_busy_scan(scan_key, scan_cfg):
          self.trigger_state_update()
        return
      fam_lock = candidate_lock

    run_token = object()
    with self._state_lock:
      if (
          not self._is_scan_configured(scan_key)
          or scan_key in self._active_runs
      ):
        if fam_lock is not None:
          fam_lock.release()
        return
      if provider is not None:
        self._active_providers.append(provider)
      self._active_runs[scan_key] = (run_token, provider)
      if not is_trace:
        self._update_scan_state(scan_key, True)
      self._set_last_scan_time(scan_key, time.time())
    if not is_trace:
      self.trigger_state_update()

    thread = threading.Thread(
        target=self._run_scan_key,
        args=(scan_key, family, provider, scan_cfg),
        kwargs={"lock_held": fam_lock is not None, "run_token": run_token},
        name=f"Discovery-{scan_key[0]}-{scan_key[1]}",
        daemon=True,
    )
    try:
      thread.start()
    except Exception:
      with self._state_lock:
        is_owner = self._is_active_owner(scan_key, run_token)
        self._cleanup_active_run(scan_key, run_token, provider)
        if is_owner:
          self._update_scan_state(scan_key, False)
        wake_event = self._scan_wake_event
      if fam_lock is not None:
        fam_lock.release()
        if wake_event:
          wake_event.set()
      if is_owner:
        self.trigger_state_update()
      raise

  def _cleanup_active_run(
      self, scan_key: ScanKey, run_token: object, provider: Any
  ) -> None:
    with self._state_lock:
      if provider in self._active_providers:
        self._active_providers.remove(provider)
      active_run = self._active_runs.get(scan_key)
      if active_run is not None and active_run[0] is run_token:
        del self._active_runs[scan_key]

  def _run_scan_key(
      self,
      scan_key: ScanKey,
      family: str,
      provider: Any,
      scan_cfg: Optional[FamilyDiscoveryConfig] = None,
      *,
      lock_held: bool = False,
      run_token: Optional[object] = None,
  ) -> None:
    """Executes a family or named scan with circuit breaker and exclusivity."""
    section, _ = scan_key
    label = self._scan_label(scan_key)
    status_category = (
        "discovery.family.scan" if section == "scans" else "discovery.family"
    )
    fam_lock: Optional[threading.Lock] = (
        self._get_family_lock(family)
        if lock_held and family in _EXCLUSIVE_FAMILIES
        else None
    )
    direct_call = run_token is None
    active_token = object() if direct_call else run_token
    deferred = False

    try:
      if check_safety_circuit_breaker(self.max_mem_pct):
        LOGGER.warning(
            "%s Safety circuit breaker active: Host memory exceeds %.1f%%"
            " threshold. Throttling scan for family '%s'.",
            label,
            self.max_mem_pct,
            family,
        )
        with self._state_lock:
          if (
              direct_call
              and self._is_scan_configured(scan_key)
              and scan_key not in self._active_runs
          ):
            self._active_runs[scan_key] = (active_token, provider)
          if self._is_active_owner(scan_key, active_token):
            f_state = self._get_or_create_state(scan_key)
            f_state.active = False
            f_state.phase = DiscoveryPhase.stopped
            f_state.status = _make_status(
                status_category,
                400,
                "Scan throttled by safety circuit breaker (memory usage"
                f" exceeds {self.max_mem_pct}%)",
            )
        return

      with self._state_lock:
        if not self._is_scan_configured(scan_key):
          return
        if direct_call and scan_key not in self._active_runs:
          self._active_runs[scan_key] = (active_token, provider)
        if not self._is_active_owner(scan_key, active_token):
          return
        if scan_cfg is None:
          scan_cfg = self._get_scan_config(scan_key)

      if family in _EXCLUSIVE_FAMILIES and fam_lock is None:
        candidate_lock = self._get_family_lock(family)
        if not candidate_lock.acquire(blocking=False):
          LOGGER.info(
              "%s Family '%s' is busy with another active scan; deferring.",
              label,
              family,
          )
          deferred = self._defer_busy_scan(scan_key, scan_cfg)
          if deferred:
            self.trigger_state_update()
          return
        fam_lock = candidate_lock

      depth_val = getattr(scan_cfg, "depth", None) if scan_cfg else None
      is_trace = depth_val in (Depth.trace, Depth.trace.value)
      if self.discovery_mode == "capture_only" and not is_trace:
        with self._state_lock:
          if self._is_active_owner(scan_key, active_token):
            f_state = self._get_or_create_state(scan_key)
            f_state.active = False
            f_state.phase = DiscoveryPhase.stopped
            f_state.status = _make_status(
                status_category,
                500,
                "Non-trace discovery scans are disabled in capture_only mode",
            )
        return
      if is_trace:
        self._run_trace_capture_key(
            scan_key,
            family,
            scan_cfg,
            run_token=active_token,
            trigger_on_exit=False,
        )
        return

      with self._state_lock:
        if not self._is_active_owner(scan_key, active_token):
          return
        f_state = self._get_or_create_state(scan_key)
        f_state.active = True
        f_state.phase = DiscoveryPhase.active
        f_state.active_count = 0
        self._active_event_counts[scan_key] = 0
      self.trigger_state_update()

      LOGGER.info("%s Scanning family '%s'...", label, family)
      try:
        provider.start_scan(
            scan_cfg,
            lambda dev_id, ev: self._handle_scan_result_for_key(
                scan_key, dev_id, ev, run_token=active_token
            ),
        )
        LOGGER.info("%s Scan finished for '%s'.", label, family)
        with self._state_lock:
          if self._is_active_owner(scan_key, active_token):
            self._get_or_create_state(scan_key).status = None
      except Exception as e:  # pylint: disable=broad-exception-caught
        LOGGER.error(
            "%s Scan failed for '%s': %s", label, family, e, exc_info=True
        )
        err_msg = str(e).strip() or type(e).__name__
        err_category = (
            "discovery.family.scan"
            if section == "scans"
            else "discovery.error"
        )
        with self._state_lock:
          if self._is_active_owner(scan_key, active_token):
            self._get_or_create_state(scan_key).status = _make_status(
                err_category,
                500,
                err_msg,
            )
    finally:
      with self._state_lock:
        is_owner = self._is_active_owner(scan_key, active_token)
        self._cleanup_active_run(scan_key, active_token, provider)
        if is_owner and not deferred:
          self._update_scan_state(scan_key, False)
        wake_event = self._scan_wake_event
      if fam_lock is not None:
        fam_lock.release()
        if wake_event:
          wake_event.set()
      if is_owner and not deferred:
        self.trigger_state_update()

  def _run_scan(self, family: str, provider: Any) -> None:
    """Executes a family scan with safety circuit breaker protection."""
    self._run_scan_key(("families", family), family, provider)

  def _run_trace_capture(self, family: str, fam_config: Any) -> None:
    """Executes PCAP capture for a legacy family scan."""
    self._run_trace_capture_key(("families", family), family, fam_config)

  def _run_trace_capture_key(
      self,
      scan_key: ScanKey,
      family: str,
      fam_config: Any,
      *,
      run_token: Optional[object] = None,
      trigger_on_exit: bool = True,
  ) -> None:
    """Executes PCAP capture, BACnet Who-Is rounds, and uploads/discovery."""
    section, name = scan_key
    scan_name = name if _SCAN_NAME_RE.fullmatch(name) else family
    status_category = (
        "discovery.family.scan" if section == "scans" else "discovery.family"
    )
    with self._state_lock:
      if not self._is_active_owner(scan_key, run_token):
        return
      f_state = self._get_or_create_state(scan_key)

    if check_safety_circuit_breaker(self.max_mem_pct):
      LOGGER.warning(
          "Safety circuit breaker active: Throttling trace capture for '%s'.",
          family,
      )
      with self._state_lock:
        if self._is_active_owner(scan_key, run_token):
          f_state.active = False
          f_state.phase = DiscoveryPhase.stopped
          f_state.status = _make_status(
              status_category,
              400,
              "Trace capture throttled by safety circuit breaker",
          )
      return

    target_gen = None
    interval_val = None
    is_periodic = False
    if fam_config:
      target_gen = getattr(fam_config, "generation", None) or (
          fam_config.get("generation") if isinstance(fam_config, dict) else None
      )
      interval_val = getattr(fam_config, "scan_interval_sec", None) or (
          fam_config.get("scan_interval_sec")
          if isinstance(fam_config, dict)
          else None
      )
      is_periodic = bool(interval_val)

    whois_stop_event = threading.Event()
    whois_thread: Optional[threading.Thread] = None
    whois_errors: List[BaseException] = []
    start_emitted = False
    chunk_count = 0
    generation = ""

    try:
      with self._state_lock:
        if not self._is_active_owner(scan_key, run_token):
          return
        prior_failed = (
            f_state.phase == DiscoveryPhase.stopped
            and f_state.status is not None
            and (getattr(f_state.status, "level", 0) or 0) >= 500
        )
        if is_periodic and f_state.generation and prior_failed:
          now_dt = datetime.now(timezone.utc)
          prev_gen = f_state.generation
          base_dt = _parse_generation(target_gen) if target_gen else None
          if (
              base_dt
              and interval_val
              and interval_val > 0
              and now_dt >= base_dt
          ):
            cycles = int((now_dt - base_dt).total_seconds() // interval_val)
            slot_dt = base_dt + timedelta(seconds=interval_val * cycles)
          else:
            slot_dt = now_dt
          new_gen = _format_generation(slot_dt)
          prev_dt = _parse_generation(prev_gen)
          slot_sec = slot_dt.replace(microsecond=0)
          prev_sec = prev_dt.replace(microsecond=0) if prev_dt else None
          if new_gen == prev_gen or (
              prev_sec is not None and slot_sec <= prev_sec
          ):
            base_prev = prev_dt or now_dt
            new_gen = _format_generation(
                max(now_dt, base_prev + timedelta(seconds=1))
            )
          f_state.generation = new_gen
        elif target_gen and (not f_state.generation or not is_periodic):
          f_state.generation = target_gen
        if not f_state.generation:
          f_state.generation = _format_generation(datetime.now(timezone.utc))
        generation = f_state.generation

      trace_cfg = getattr(fam_config, "trace", None)
      if isinstance(fam_config, dict):
        trace_cfg = fam_config.get("trace")

      if isinstance(trace_cfg, dict):
        raw_interface = trace_cfg.get("interface")
        filter_str = trace_cfg.get("filter") or ""
        raw_max_bytes = trace_cfg.get("max_bytes")
        exclude_capture_host = bool(
            trace_cfg.get("exclude_capture_host", False)
        )
      elif trace_cfg:
        raw_interface = getattr(trace_cfg, "interface", None)
        filter_str = getattr(trace_cfg, "filter", None) or ""
        raw_max_bytes = getattr(trace_cfg, "max_bytes", None)
        exclude_capture_host = bool(
            getattr(trace_cfg, "exclude_capture_host", False)
        )
      else:
        raw_interface = None
        filter_str = ""
        raw_max_bytes = None
        exclude_capture_host = False

      interface = validate_trace_interface(raw_interface)

      raw_duration = getattr(fam_config, "scan_duration_sec", None)
      if isinstance(fam_config, dict):
        raw_duration = fam_config.get("scan_duration_sec")
      if (
          raw_duration is None
          or isinstance(raw_duration, bool)
          or int(raw_duration) <= 0
      ):
        raise ValueError(
            "scan_duration_sec must be explicitly set and > 0 for trace capture"
        )
      max_duration_sec = int(raw_duration)

      if (
          raw_max_bytes is None
          or isinstance(raw_max_bytes, bool)
          or int(raw_max_bytes) <= 0
      ):
        raise ValueError(
            "trace.max_bytes must be explicitly set and > 0 for trace capture"
        )
      max_bytes = int(raw_max_bytes)

      if family == "bacnet":
        with self._state_lock:
          exclusive_prov = self._exclusive_providers.pop(family, None)
        if exclusive_prov is not None and callable(
            getattr(exclusive_prov, "close", None)
        ):
          exclusive_prov.close()

        # pylint: disable=import-outside-toplevel
        from udmi.core.managers.localnet_manager import LocalnetManager

        localnet = (
            self._device.get_manager(LocalnetManager)
            if self._device and hasattr(self._device, "get_manager")
            else None
        )
        if localnet is not None:
          bacnet_prov = getattr(localnet, "get_provider", lambda *_: None)(
              "bacnet"
          )
          if bacnet_prov is not None and callable(
              getattr(bacnet_prov, "close", None)
          ):
            bacnet_prov.close()
        check_raw_socket_permission()

      gateway_ip = resolve_gateway_ip(
          interface, require_interface_ip=exclude_capture_host
      )
      if not filter_str and family == "bacnet":
        filter_str = "udp port 47808"
      effective_filter = build_trace_bpf_filter(
          filter_str,
          exclude_capture_host=exclude_capture_host,
          gateway_ip=gateway_ip,
      )

      with self._state_lock:
        if not self._is_active_owner(scan_key, run_token):
          return
        f_state.active = True
        f_state.phase = DiscoveryPhase.active
        f_state.active_count = 0
        f_state.status = _make_status(
            status_category,
            200,
            f"Starting trace capture for family '{family}'...",
        )
        self._trace_stop_events[scan_key] = whois_stop_event
      self.trigger_state_update()

      LOGGER.info(
          "Spawning TRACE capture worker on '%s' (filter: '%s', max_duration:"
          " %ds, max_bytes: %d)",
          interface,
          effective_filter,
          max_duration_sec,
          max_bytes,
      )

      start_emitted = True

      discovered_routed_networks: Set[int] = set()
      routed_networks_lock = threading.Lock()
      bvll_tail = b""

      def _start_whois_rounds() -> None:
        nonlocal whois_thread
        if family != "bacnet" or whois_stop_event.is_set():
          return
        whois_thread = threading.Thread(
            target=run_bacnet_trace_whois_rounds,
            kwargs={
                "discovered_routed_networks": discovered_routed_networks,
                "stop_event": whois_stop_event,
                "max_duration_sec": max_duration_sec,
                "interface": interface,
                "src_ip": gateway_ip,
                "error_out": whois_errors,
                "routed_networks_lock": routed_networks_lock,
            },
            name="BACnet-Trace-WhoIs",
            daemon=True,
        )
        whois_thread.start()

      chunk_size = 32 * 1024
      pending_buf = bytearray()
      sha256_hasher = hashlib.sha256()
      total_bytes = 0
      circuit_breaker_tripped = False
      last_flush_mono = time.monotonic()

      def _emit_chunk(raw_bytes: bytes) -> None:
        nonlocal chunk_count, last_flush_mono
        with self._state_lock:
          if not self._is_active_owner(scan_key, run_token):
            return
        sha256_hasher.update(raw_bytes)
        b64_data = base64.b64encode(raw_bytes).decode("ascii")
        chunk_count += 1
        chunk_msg = DiscoveryUploads(
            timestamp=_format_generation(datetime.now(timezone.utc)),
            version=UDMI_VERSION,
            generation=generation,
            family=family,
            event_no=chunk_count,
            data=b64_data,
        )
        self.publish_upload(
            chunk_msg,
            "discovery",
            subset_key=scan_name,
            wait=(chunk_count % 8 == 0),
        )
        with self._state_lock:
          if self._is_active_owner(scan_key, run_token):
            f_state.active_count = chunk_count
        last_flush_mono = time.monotonic()
        self.trigger_state_update()
        LOGGER.info(
            "Published uploads/discovery/%s chunk %d (event_no: %d, %d raw"
            " bytes)",
            scan_name,
            chunk_count,
            chunk_count,
            len(raw_bytes),
        )

      heartbeat = (
          min(1.0, self.trace_flush_interval_sec)
          if self.trace_flush_interval_sec > 0
          else None
      )
      capture_cb_flag: List[bool] = []
      data_generator = capture_packets(
          interface=interface,
          filter_str=effective_filter,
          max_duration_sec=max_duration_sec,
          max_bytes=max_bytes,
          stop_event=whois_stop_event,
          on_ready=_start_whois_rounds if family == "bacnet" else None,
          heartbeat_sec=heartbeat,
          max_mem_pct=self.max_mem_pct,
          circuit_breaker_flag=capture_cb_flag,
      )

      try:
        for chunk in data_generator:
          with self._state_lock:
            if not self._is_active_owner(scan_key, run_token):
              whois_stop_event.set()
              break
          if check_safety_circuit_breaker(self.max_mem_pct):
            LOGGER.warning(
                "Safety circuit breaker triggered during trace capture. Halting"
                " capture loop."
            )
            circuit_breaker_tripped = True
            break
          if chunk:
            total_bytes += len(chunk)
            if family == "bacnet":
              routed, _, bvll_tail = extract_bacnet_trace_observations(
                  chunk, tail=bvll_tail
              )
              if routed:
                with routed_networks_lock:
                  discovered_routed_networks.update(routed)
            pending_buf.extend(chunk)
            while len(pending_buf) >= chunk_size:
              slice_bytes = bytes(pending_buf[:chunk_size])
              del pending_buf[:chunk_size]
              _emit_chunk(slice_bytes)
          if (
              pending_buf
              and self.trace_flush_interval_sec > 0
              and (time.monotonic() - last_flush_mono)
              >= self.trace_flush_interval_sec
          ):
            _emit_chunk(bytes(pending_buf))
            pending_buf.clear()
      finally:
        close_fn = getattr(data_generator, "close", None)
        if callable(close_fn):
          close_fn()

      if capture_cb_flag:
        circuit_breaker_tripped = True

      cancelled_externally = whois_stop_event.is_set() and not whois_errors
      whois_stop_event.set()
      if whois_thread and whois_thread.is_alive():
        whois_thread.join(timeout=2.0)

      if whois_errors:
        raise whois_errors[0]

      if pending_buf:
        _emit_chunk(bytes(pending_buf))
        pending_buf.clear()

      def _publish_terminal_abort(abort_msg: DiscoveryUploads) -> None:
        nonlocal start_emitted
        start_emitted = False
        try:
          self.publish_upload(
              abort_msg, "discovery", subset_key=scan_name, wait=True
          )
        except Exception as pub_err:  # pylint: disable=broad-exception-caught
          LOGGER.warning("Failed to publish abort status marker: %s", pub_err)

      with self._state_lock:
        still_owner = self._is_active_owner(scan_key, run_token)
      if not still_owner:
        if start_emitted:
          abort_status = _make_status(
              status_category,
              500,
              "Trace capture cancelled or superseded before completion",
          )
          abort_msg = DiscoveryUploads(
              timestamp=_format_generation(datetime.now(timezone.utc)),
              version=UDMI_VERSION,
              generation=generation,
              family=family,
              event_no=-(chunk_count + 1),
              status=abort_status,
          )
          _publish_terminal_abort(abort_msg)
        return

      if circuit_breaker_tripped and chunk_count == 0:
        abort_status = _make_status(
            status_category,
            500,
            "Trace capture throttled by safety circuit breaker",
        )
        abort_msg = DiscoveryUploads(
            timestamp=_format_generation(datetime.now(timezone.utc)),
            version=UDMI_VERSION,
            generation=generation,
            family=family,
            event_no=-1,
            status=abort_status,
        )
        _publish_terminal_abort(abort_msg)
        with self._state_lock:
          if self._is_active_owner(scan_key, run_token):
            f_state.phase = DiscoveryPhase.stopped
            f_state.active_count = 0
            f_state.status = _make_status(
                status_category,
                400,
                "Trace capture throttled by safety circuit breaker",
            )
        return

      if cancelled_externally and total_bytes == 0:
        abort_status = _make_status(
            status_category,
            500,
            "Trace capture stopped before any packets were captured",
        )
        abort_msg = DiscoveryUploads(
            timestamp=_format_generation(datetime.now(timezone.utc)),
            version=UDMI_VERSION,
            generation=generation,
            family=family,
            event_no=-1,
            status=abort_status,
        )
        _publish_terminal_abort(abort_msg)
        with self._state_lock:
          if self._is_active_owner(scan_key, run_token):
            f_state.phase = DiscoveryPhase.stopped
            f_state.status = abort_status
        return

      if total_bytes == 0:
        raise RuntimeError(
            f"Packet capture on '{interface}' (filter: '{effective_filter}')"
            " produced 0 bytes"
        )

      digest = sha256_hasher.hexdigest()
      eof_msg = DiscoveryUploads(
          timestamp=_format_generation(datetime.now(timezone.utc)),
          version=UDMI_VERSION,
          generation=generation,
          family=family,
          event_no=-(chunk_count + 1),
          sha256=digest,
      )
      start_emitted = False
      self.publish_upload(
          eof_msg, "discovery", subset_key=scan_name, wait=True
      )
      LOGGER.info(
          "Capture complete (%d bytes, %d chunks, sha256=%s).",
          total_bytes,
          chunk_count,
          digest,
      )

      with self._state_lock:
        if self._is_active_owner(scan_key, run_token):
          f_state.phase = DiscoveryPhase.stopped
          f_state.active_count = chunk_count
          if circuit_breaker_tripped:
            f_state.status = _make_status(
                status_category,
                400,
                "Trace capture throttled by safety circuit breaker after"
                f" {chunk_count} uploads/discovery chunks.",
            )
          else:
            f_state.status = _make_status(
                status_category,
                200,
                f"Trace capture complete. {chunk_count} upload chunks emitted.",
            )

    except Exception as e:  # pylint: disable=broad-exception-caught
      LOGGER.error(
          "Trace capture failed for family '%s': %s", family, e, exc_info=True
      )
      err_status = _make_status(status_category, 500, str(e))
      if start_emitted:
        try:
          abort_msg = DiscoveryUploads(
              timestamp=_format_generation(datetime.now(timezone.utc)),
              version=UDMI_VERSION,
              generation=generation,
              family=family,
              event_no=-(chunk_count + 1),
              status=err_status,
          )
          self.publish_upload(
              abort_msg, "discovery", subset_key=scan_name, wait=True
          )
        except Exception as pub_err:  # pylint: disable=broad-exception-caught
          LOGGER.warning("Failed to publish abort status marker: %s", pub_err)
      with self._state_lock:
        if self._is_active_owner(scan_key, run_token):
          f_state.phase = DiscoveryPhase.stopped
          f_state.status = err_status
    finally:
      whois_stop_event.set()
      if whois_thread and whois_thread.is_alive():
        whois_thread.join(timeout=2.0)
      with self._state_lock:
        if self._trace_stop_events.get(scan_key) is whois_stop_event:
          del self._trace_stop_events[scan_key]
        is_owner = self._is_active_owner(scan_key, run_token)
        if is_owner:
          f_state.active = False
      if is_owner and trigger_on_exit:
        self.trigger_state_update()

