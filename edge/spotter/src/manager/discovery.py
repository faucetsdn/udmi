"""Spotter Unified Discovery Manager.

Extends standard DiscoveryManager to natively handle both active protocol sweeps
(BACnet, Ether, Passive) and TRACE-level packet streaming (PCAP) over
events/streams.
"""

import base64
import copy
from datetime import datetime, timedelta, timezone
import logging
import re
import threading
import time
from typing import Any, Callable, Dict, List, Optional, Tuple

from udmi.constants import UDMI_VERSION
from udmi.core.managers import DiscoveryManager
from udmi.core.managers.base_manager import BaseManager
from udmi.schema import (
    Config,
    DiscoveryEvents,
    DiscoveryState,
    Entry,
    FamilyDiscoveryConfig,
    FamilyDiscoveryState,
    State,
    StreamsEvents,
)
from udmi.schema.common import Depth
from udmi.schema.state_discovery_family import Phase as DiscoveryPhase

try:
  from host_telemetry import check_safety_circuit_breaker
  from pcap import capture_packets
except ImportError:
  from edge.spotter.src.host_telemetry import check_safety_circuit_breaker
  from edge.spotter.src.pcap import capture_packets

LOGGER = logging.getLogger("spotter_agent")

ScanKey = Tuple[str, str]
_SCAN_NAME_RE = re.compile(r"^[a-z][a-z0-9]*(_[a-z0-9]+)*$")
_EXCLUSIVE_FAMILIES = frozenset({"bacnet"})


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
  TRACE packet streaming over events/streams with safety circuit breaker checks
  and UDMI discovery phase lifecycle tracking (pending/active/stopped).
  """

  def __init__(
      self,
      max_mem_pct: float = 85.0,
      provider_factories: Optional[Dict[str, Callable[[], Any]]] = None,
  ) -> None:
    super().__init__()
    self.max_mem_pct = max_mem_pct
    self._provider_factories: Dict[str, Callable[[], Any]] = dict(
        provider_factories or {}
    )
    self._state_lock = threading.RLock()
    self._active_event_counts: Dict[ScanKey, int] = {}
    self._active_runs: Dict[ScanKey, Tuple[object, Any]] = {}
    self._configured_scan_families: Dict[str, Optional[str]] = {}
    self._exclusive_providers: Dict[str, Any] = {}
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
    if section != "scans":
      return True
    return bool(
        self._config and self._config.scans and name in self._config.scans
    )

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
        getattr(f_state, "phase", None) == DiscoveryPhase.active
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
          if active_run is not None:
            providers_to_stop.append(active_run[1])
          state_updated = True

        for scan_name, scan_cfg in self._config.scans.items():
          if not _SCAN_NAME_RE.match(scan_name):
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
      if section == "scans" and not _SCAN_NAME_RE.match(name):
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

    provider = self._create_provider(family)
    if not provider:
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
      self._active_providers.append(provider)
      self._active_runs[scan_key] = (run_token, provider)
      self._update_scan_state(scan_key, True)
      self._set_last_scan_time(scan_key, time.time())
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
      if depth_val in (Depth.trace, Depth.trace.value):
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
    """Executes PCAP capture and streams chunks over events/streams."""
    section, name = scan_key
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
    if fam_config:
      target_gen = getattr(fam_config, "generation", None) or (
          fam_config.get("generation") if isinstance(fam_config, dict) else None
      )
    with self._state_lock:
      if not self._is_active_owner(scan_key, run_token):
        return
      if target_gen:
        f_state.generation = target_gen
      f_state.active = True
      f_state.phase = DiscoveryPhase.active
      f_state.status = _make_status(
          status_category,
          200,
          f"Starting trace capture for family '{family}'...",
      )
    self.trigger_state_update()

    try:
      trace_cfg = getattr(fam_config, "trace", None)
      if isinstance(fam_config, dict):
        trace_cfg = fam_config.get("trace")

      if isinstance(trace_cfg, dict):
        interface = trace_cfg.get("interface") or "any"
        filter_str = trace_cfg.get("filter") or ""
        max_bytes = int(trace_cfg.get("max_bytes") or (10 * 1024 * 1024))
      elif trace_cfg:
        interface = getattr(trace_cfg, "interface", None) or "any"
        filter_str = getattr(trace_cfg, "filter", None) or ""
        max_bytes = int(
            getattr(trace_cfg, "max_bytes", None) or (10 * 1024 * 1024)
        )
      else:
        interface = (
            getattr(fam_config, "interface", None)
            or (
                fam_config.get("interface")
                if isinstance(fam_config, dict)
                else None
            )
            or "any"
        )
        filter_str = (
            getattr(fam_config, "filter", None)
            or (
                fam_config.get("filter")
                if isinstance(fam_config, dict)
                else None
            )
            or ""
        )
        max_bytes = int(
            getattr(fam_config, "max_bytes", None)
            or (
                fam_config.get("max_bytes")
                if isinstance(fam_config, dict)
                else None
            )
            or (10 * 1024 * 1024)
        )

      max_duration_sec = int(
          getattr(fam_config, "scan_duration_sec", None)
          or (
              fam_config.get("scan_duration_sec")
              if isinstance(fam_config, dict)
              else None
          )
          or 60
      )

      LOGGER.info(
          "Spawning TRACE capture worker on '%s' (filter: '%s', max_duration:"
          " %ds, max_bytes: %d)",
          interface,
          filter_str,
          max_duration_sec,
          max_bytes,
      )

      data_generator = capture_packets(
          interface=interface,
          filter_str=filter_str,
          max_duration_sec=max_duration_sec,
          max_bytes=max_bytes,
      )

      captured_chunks = []
      for chunk in data_generator:
        if check_safety_circuit_breaker(self.max_mem_pct):
          LOGGER.warning(
              "Safety circuit breaker triggered during trace capture. Halting"
              " capture loop."
          )
          break
        captured_chunks.append(chunk)
      full_data = b"".join(captured_chunks)

      LOGGER.info(
          "Capture complete (%d bytes). Emitting StreamsEvents...",
          len(full_data),
      )
      chunk_size = 128 * 1024  # 128KB chunks
      total_bytes = len(full_data)
      total_chunks = (
          (total_bytes + chunk_size - 1) // chunk_size if total_bytes > 0 else 1
      )
      session_id = (
          f"trace-{family}-{name}-{int(time.time())}"
          if section == "scans"
          else f"trace-{family}-{int(time.time())}"
      )

      for idx in range(total_chunks):
        with self._state_lock:
          if not self._is_active_owner(scan_key, run_token):
            return
        start = idx * chunk_size
        end = min(start + chunk_size, total_bytes)
        chunk_data = full_data[start:end]
        b64_data = base64.b64encode(chunk_data).decode()

        chunk_event = StreamsEvents(
            timestamp=_format_generation(datetime.now(timezone.utc)),
            version=UDMI_VERSION,
            session_id=session_id,
            event_no=idx,
            chunk_index=idx,
            total_chunks=total_chunks,
            data=b64_data,
        )
        self.publish_event(chunk_event, "streams")
        LOGGER.info(
            "Published stream chunk %d/%d (event_no: %d, %d bytes)",
            idx + 1,
            total_chunks,
            idx,
            len(chunk_data),
        )

      with self._state_lock:
        if self._is_active_owner(scan_key, run_token):
          f_state.phase = DiscoveryPhase.stopped
          f_state.active_count = total_chunks
          f_state.status = _make_status(
              status_category,
              200,
              f"Trace capture complete. {total_chunks} stream chunks emitted.",
          )

    except Exception as e:  # pylint: disable=broad-exception-caught
      LOGGER.error(
          "Trace capture failed for family '%s': %s", family, e, exc_info=True
      )
      with self._state_lock:
        if self._is_active_owner(scan_key, run_token):
          f_state.phase = DiscoveryPhase.stopped
          f_state.status = _make_status(
              status_category,
              500,
              str(e),
          )
    finally:
      with self._state_lock:
        is_owner = self._is_active_owner(scan_key, run_token)
        if is_owner:
          f_state.active = False
      if is_owner and trigger_on_exit:
        self.trigger_state_update()

