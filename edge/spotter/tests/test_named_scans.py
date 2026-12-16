#!/usr/bin/env python3
"""Unit tests for Spotter named discovery scans and per-family exclusivity."""

from datetime import datetime, timedelta, timezone
import threading
import time
import unittest
from unittest.mock import MagicMock, patch

from edge.spotter.src.agent import normalize_discovery_config
from edge.spotter.src.manager.discovery import SpotterDiscoveryManager
from udmi.schema import (
    Config,
    DiscoveryConfig,
    DiscoveryEvents,
    FamilyDiscoveryConfig,
    State,
    TraceDiscoveryConfig,
)
from udmi.schema.common import Depth
from udmi.schema.state_discovery_family import Phase as DiscoveryPhase


class _BlockingProvider:
  """Fake FamilyProvider that blocks on an Event to test concurrency/locks."""

  def __init__(
      self,
      family: str,
      started_event: threading.Event,
      release_event: threading.Event,
      device_count: int = 1,
  ) -> None:
    self.family = family
    self.started_event = started_event
    self.release_event = release_event
    self.device_count = device_count
    self.stopped = False
    self.run_count = 0

  def start_scan(self, config, publish_func):
    """Signals start, waits for release, and emits synthetic events."""
    self.run_count += 1
    self.started_event.set()
    self.release_event.wait(timeout=5.0)
    for idx in range(1, self.device_count + 1):
      publish_func(
          f"dev-{idx}",
          DiscoveryEvents(
              generation=getattr(config, "generation", None),
              family=self.family,
              addr=f"10.0.0.{idx}",
              event_no=idx,
          ),
      )

  def stop_scan(self):
    """Releases the blocking wait."""
    self.stopped = True
    self.release_event.set()


# pylint: disable=protected-access
class TestSpotterNamedScans(unittest.TestCase):
  """Tests for config.discovery.scans, state.discovery.scans, and locking."""

  def setUp(self):
    self.mock_device = MagicMock()
    self.mock_device.get_manager.return_value = None
    self.mock_dispatcher = MagicMock()
    self.published_events = []

    def _capture_publish(channel, msg, *_args, **_kwargs):
      self.published_events.append((channel, msg))

    self.mock_dispatcher.publish_event.side_effect = _capture_publish
    self.mock_dispatcher.publish_upload.side_effect = _capture_publish

  def _make_manager(self, provider_factories=None):
    mgr = SpotterDiscoveryManager(provider_factories=provider_factories)
    mgr._device = self.mock_device
    mgr._dispatcher = self.mock_dispatcher
    return mgr

  def test_normalize_discovery_config_handles_scans_section(self):
    """Normalizes legacy depth strings inside discovery.scans."""
    payload = {
        "discovery": {
            "scans": {
                "quick_ping": {"family": "ether", "depth": "ping"},
                "full_ports": {"family": "ether", "depth": "PORTS"},
            }
        }
    }
    normalized = normalize_discovery_config(payload)
    self.assertEqual(
        normalized["discovery"]["scans"]["quick_ping"]["depth"], "entries"
    )
    self.assertEqual(
        normalized["discovery"]["scans"]["full_ports"]["depth"], "details"
    )

  def test_named_scans_reconcile_validate_and_cleanup(self):
    """Validates scan names and required family, and prunes removed scans."""
    mgr = self._make_manager(provider_factories={"ether": MagicMock})
    future_gen = (
        datetime.now(timezone.utc) + timedelta(minutes=5)
    ).strftime("%Y-%m-%dT%H:%M:%SZ")

    cfg = Config(
        discovery=DiscoveryConfig(
            scans={
                "ether_ping": FamilyDiscoveryConfig(
                    family="ether", generation=future_gen, depth=Depth.entries
                ),
                "missing_fam": FamilyDiscoveryConfig(
                    generation=future_gen, depth=Depth.entries
                ),
                "Bad-Name": FamilyDiscoveryConfig(
                    family="ether", generation=future_gen, depth=Depth.entries
                ),
                "double__under": FamilyDiscoveryConfig(
                    family="ether", generation=future_gen, depth=Depth.entries
                ),
            }
        )
    )
    mgr.handle_config(cfg)

    state = State()
    mgr.update_state(state)
    self.assertIsNotNone(state.discovery)
    self.assertIsNotNone(state.discovery.scans)
    self.assertEqual(
        state.discovery.scans["ether_ping"].phase, DiscoveryPhase.pending
    )
    self.assertEqual(
        state.discovery.scans["missing_fam"].phase, DiscoveryPhase.stopped
    )
    self.assertEqual(state.discovery.scans["missing_fam"].status.level, 500)
    # Invalid scan names must never be inserted into state.discovery.scans
    for invalid_name in ("Bad-Name", "double__under"):
      self.assertNotIn(invalid_name, state.discovery.scans)

    # Removing scans from config prunes them from state.discovery.scans
    mgr.handle_config(
        Config(
            discovery=DiscoveryConfig(
                scans={
                    "ether_ping": FamilyDiscoveryConfig(
                        family="ether",
                        generation=future_gen,
                        depth=Depth.entries,
                    )
                }
            )
        )
    )
    self.assertEqual(set(mgr._discovery_state.scans.keys()), {"ether_ping"})

    # Clearing all scans clears state.discovery.scans
    mgr.handle_config(Config(discovery=DiscoveryConfig(scans={})))
    self.assertIsNone(mgr._discovery_state.scans)

  def test_concurrent_named_ether_scans_isolate_providers_and_tag_events(self):
    """Concurrent named ether scans get distinct providers and event.scan."""
    created_providers = []
    started_a = threading.Event()
    started_b = threading.Event()
    release_all = threading.Event()

    def _ether_factory():
      idx = len(created_providers)
      started = started_a if idx == 0 else started_b
      count = 1 if idx == 0 else 2
      prov = _BlockingProvider(
          "ether", started, release_all, device_count=count
      )
      created_providers.append(prov)
      return prov

    mgr = self._make_manager(provider_factories={"ether": _ether_factory})
    now_gen = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    mgr.handle_config(
        Config(
            discovery=DiscoveryConfig(
                scans={
                    "quick_ping": FamilyDiscoveryConfig(
                        family="ether", generation=now_gen, depth=Depth.entries
                    ),
                    "deep_scan": FamilyDiscoveryConfig(
                        family="ether", generation=now_gen, depth=Depth.system
                    ),
                }
            )
        )
    )
    mgr._check_scheduled_scans()

    self.assertTrue(started_a.wait(timeout=2.0))
    self.assertTrue(started_b.wait(timeout=2.0))
    self.assertEqual(len(created_providers), 2)
    self.assertIsNot(created_providers[0], created_providers[1])

    release_all.set()
    deadline = time.monotonic() + 3.0
    while time.monotonic() < deadline:
      if (
          mgr._discovery_state.scans["quick_ping"].phase
          == DiscoveryPhase.stopped
          and mgr._discovery_state.scans["deep_scan"].phase
          == DiscoveryPhase.stopped
      ):
        break
      time.sleep(0.05)

    self.assertEqual(
        mgr._discovery_state.scans["quick_ping"].phase, DiscoveryPhase.stopped
    )
    self.assertEqual(
        mgr._discovery_state.scans["deep_scan"].phase, DiscoveryPhase.stopped
    )
    self.assertEqual(mgr._discovery_state.scans["quick_ping"].active_count, 1)
    self.assertEqual(mgr._discovery_state.scans["deep_scan"].active_count, 2)

    scan_tags = {
        msg.scan
        for ch, msg in self.published_events
        if ch == "events/discovery"
    }
    self.assertEqual(scan_tags, {"quick_ping", "deep_scan"})

  def test_bacnet_exclusivity_lock_defers_overlapping_scans_until_free(self):
    """Overlapping bacnet scans defer in pending (no error) until lock frees."""
    started_first = threading.Event()
    release_first = threading.Event()

    mgr = self._make_manager()
    wake_event = threading.Event()
    mgr._scan_wake_event = wake_event
    now_gen = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    cfg_a = FamilyDiscoveryConfig(
        family="bacnet", generation=now_gen, depth=Depth.entries
    )
    cfg_b = FamilyDiscoveryConfig(
        family="bacnet", generation=now_gen, depth=Depth.system
    )
    cfg_fam = FamilyDiscoveryConfig(generation=now_gen, depth=Depth.entries)
    mgr.handle_config(
        Config(
            discovery=DiscoveryConfig(
                families={"bacnet": cfg_fam},
                scans={"scan_a": cfg_a, "scan_b": cfg_b},
            )
        )
    )
    wake_event.clear()

    prov_a = _BlockingProvider("bacnet", started_first, release_first)
    t_a = threading.Thread(
        target=mgr._run_scan_key,
        args=(("scans", "scan_a"), "bacnet", prov_a, cfg_a),
    )
    t_a.start()
    self.assertTrue(started_first.wait(timeout=2.0))

    # Overlapping named scan stays pending (no error) and does not hot-loop
    prov_b = _BlockingProvider("bacnet", threading.Event(), threading.Event())
    mgr._run_scan_key(("scans", "scan_b"), "bacnet", prov_b, cfg_b)
    self.assertEqual(prov_b.run_count, 0)
    self.assertEqual(
        mgr._discovery_state.scans["scan_b"].phase, DiscoveryPhase.pending
    )
    self.assertIsNone(mgr._discovery_state.scans["scan_b"].status)
    self.assertEqual(mgr._get_check_interval(), 60.0)

    # Overlapping legacy family scan also defers in pending with no error
    prov_fam = _BlockingProvider("bacnet", threading.Event(), threading.Event())
    mgr._run_scan_key(("families", "bacnet"), "bacnet", prov_fam, cfg_fam)
    self.assertEqual(prov_fam.run_count, 0)
    self.assertEqual(
        mgr._discovery_state.families["bacnet"].phase, DiscoveryPhase.pending
    )
    self.assertIsNone(mgr._discovery_state.families["bacnet"].status)

    # Once scan_a finishes, lock releases, wake_event fires, and scan_b runs
    release_first.set()
    t_a.join(timeout=2.0)
    self.assertTrue(wake_event.is_set())
    self.assertIsNone(mgr._discovery_state.scans["scan_a"].status)

    prov_b2 = _BlockingProvider("bacnet", threading.Event(), threading.Event())
    prov_b2.release_event.set()
    mgr._run_scan_key(("scans", "scan_b"), "bacnet", prov_b2, cfg_b)
    self.assertEqual(prov_b2.run_count, 1)
    self.assertIsNone(mgr._discovery_state.scans["scan_b"].status)

  def test_recurring_named_scan_advances_generation_and_check_interval(self):
    """Recurring named scan advances state.discovery.scans generation."""
    mgr = self._make_manager()
    future_gen = (
        datetime.now(timezone.utc) + timedelta(seconds=15)
    ).strftime("%Y-%m-%dT%H:%M:%SZ")
    scan_cfg = FamilyDiscoveryConfig(
        family="ether",
        generation=future_gen,
        scan_interval_sec=300,
        depth=Depth.entries,
    )
    mgr.handle_config(
        Config(discovery=DiscoveryConfig(scans={"periodic_ether": scan_cfg}))
    )

    # _get_check_interval should wake for the pending named scan (<= 16s)
    self.assertLessEqual(mgr._get_check_interval(), 16.0)

    # Advancing generation on scan completion
    f_state = mgr._discovery_state.scans["periodic_ether"]
    f_state.generation = "2026-12-02T10:00:00Z"
    mgr._update_scan_state(("scans", "periodic_ether"), False)
    self.assertEqual(f_state.phase, DiscoveryPhase.pending)
    self.assertEqual(f_state.generation, "2026-12-02T10:05:00Z")
    self.assertEqual(f_state.active_count, 0)

  def test_sequential_bacnet_scans_reuse_singleton_provider(self):
    """Sequential bacnet scans reuse one provider instance (no UDP leak)."""
    created = []

    def _bacnet_factory():
      ev = threading.Event()
      ev.set()
      prov = _BlockingProvider("bacnet", threading.Event(), ev)
      created.append(prov)
      return prov

    mgr = self._make_manager(provider_factories={"bacnet": _bacnet_factory})
    gen1 = (datetime.now(timezone.utc) - timedelta(seconds=5)).strftime(
        "%Y-%m-%dT%H:%M:%SZ"
    )
    cfg1 = FamilyDiscoveryConfig(
        family="bacnet", generation=gen1, depth=Depth.entries
    )
    mgr.handle_config(Config(discovery=DiscoveryConfig(scans={"b1": cfg1})))
    mgr._check_scheduled_scans()

    deadline = time.monotonic() + 3.0
    while time.monotonic() < deadline:
      if (
          mgr._discovery_state.scans["b1"].phase == DiscoveryPhase.stopped
          and not mgr._get_family_lock("bacnet").locked()
      ):
        break
      time.sleep(0.05)

    gen2 = (datetime.now(timezone.utc) - timedelta(seconds=1)).strftime(
        "%Y-%m-%dT%H:%M:%SZ"
    )
    cfg2 = FamilyDiscoveryConfig(
        family="bacnet", generation=gen2, depth=Depth.entries
    )
    mgr.handle_config(Config(discovery=DiscoveryConfig(scans={"b1": cfg2})))
    mgr._check_scheduled_scans()

    deadline = time.monotonic() + 3.0
    while time.monotonic() < deadline:
      if (
          mgr._discovery_state.scans["b1"].phase == DiscoveryPhase.stopped
          and created[0].run_count == 2
      ):
        break
      time.sleep(0.05)

    self.assertEqual(len(created), 1)
    self.assertEqual(created[0].run_count, 2)

  def test_unregistered_family_transitions_to_stopped_without_busy_loop(self):
    """Unregistered family stops with 500 instead of spinning every 1s."""
    mgr = self._make_manager(provider_factories={})
    past_gen = (datetime.now(timezone.utc) - timedelta(seconds=5)).strftime(
        "%Y-%m-%dT%H:%M:%SZ"
    )
    scan_cfg = FamilyDiscoveryConfig(
        family="modbus", generation=past_gen, depth=Depth.entries
    )
    mgr.handle_config(
        Config(discovery=DiscoveryConfig(scans={"modbus_scan": scan_cfg}))
    )
    mgr._check_scheduled_scans()

    f_state = mgr._discovery_state.scans["modbus_scan"]
    self.assertFalse(f_state.active)
    self.assertEqual(f_state.phase, DiscoveryPhase.stopped)
    self.assertEqual(f_state.status.level, 500)
    self.assertIn("modbus", f_state.status.message)
    self.assertEqual(mgr._get_check_interval(), 60.0)

  def test_removing_inflight_named_scan_stops_provider_no_resurrection(self):
    """Removing an active named scan stops its provider and keeps it pruned."""
    started = threading.Event()
    release = threading.Event()
    prov = _BlockingProvider("ether", started, release)

    mgr = self._make_manager(provider_factories={"ether": lambda: prov})
    now_gen = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    scan_cfg = FamilyDiscoveryConfig(
        family="ether", generation=now_gen, depth=Depth.entries
    )
    mgr.handle_config(
        Config(discovery=DiscoveryConfig(scans={"ephemeral": scan_cfg}))
    )
    mgr._check_scheduled_scans()
    self.assertTrue(started.wait(timeout=2.0))

    # Remove the scan while it is actively running
    mgr.handle_config(Config(discovery=DiscoveryConfig(scans={})))
    self.assertTrue(prov.stopped)
    self.assertIsNone(mgr._discovery_state.scans)

    # Wait briefly for worker thread to exit and confirm no resurrection
    deadline = time.monotonic() + 2.0
    while time.monotonic() < deadline and prov in mgr._active_providers:
      time.sleep(0.05)
    self.assertNotIn(prov, mgr._active_providers)
    self.assertIsNone(mgr._discovery_state.scans)

  @patch(
      "edge.spotter.src.manager.discovery.resolve_gateway_ip",
      return_value="10.0.0.1",
  )
  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_named_trace_capture_uses_scan_category_and_unique_session(
      self, mock_capture, unused_mock_gw
  ):
    """Named trace uses discovery.family.scan category and scan upload."""
    mock_capture.return_value = [b"PCAP_DATA"]
    mgr = self._make_manager()
    now_gen = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    trace_cfg = FamilyDiscoveryConfig(
        family="ether",
        generation=now_gen,
        depth=Depth.trace,
        scan_duration_sec=2,
        trace=TraceDiscoveryConfig(
            interface="eth0", filter="", max_bytes=100000
        ),
    )
    mgr.handle_config(
        Config(discovery=DiscoveryConfig(scans={"pcap_a": trace_cfg}))
    )
    mgr._run_trace_capture_key(("scans", "pcap_a"), "ether", trace_cfg)

    upload_events = [
        msg
        for ch, msg in self.published_events
        if ch == "uploads/discovery/pcap_a"
    ]
    self.assertEqual(len(upload_events), 2)
    self.assertTrue(all(ev.family == "ether" for ev in upload_events))
    f_state = mgr._discovery_state.scans["pcap_a"]
    self.assertEqual(f_state.status.category, "discovery.family.scan")
    self.assertEqual(f_state.status.level, 200)
    self.assertIsNotNone(f_state.status.timestamp)

  def test_overlapping_bacnet_trigger_never_marks_active_or_stops_active(self):
    """Overlapping bacnet trigger never flips active=True or stops scan_a."""
    started_a = threading.Event()
    release_a = threading.Event()
    bacnet_prov = _BlockingProvider("bacnet", started_a, release_a)

    mgr = self._make_manager(provider_factories={"bacnet": lambda: bacnet_prov})
    now_gen = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    cfg_a = FamilyDiscoveryConfig(
        family="bacnet", generation=now_gen, depth=Depth.entries
    )
    cfg_b = FamilyDiscoveryConfig(
        family="bacnet", generation=now_gen, depth=Depth.system
    )
    mgr.handle_config(
        Config(
            discovery=DiscoveryConfig(scans={"scan_a": cfg_a, "scan_b": cfg_b})
        )
    )

    # Track every state snapshot triggered for scan_b
    scan_b_active_seen = []

    def _record_state(immediate=False):
      del immediate
      st = mgr._discovery_state.scans.get("scan_b")
      if st is not None:
        scan_b_active_seen.append(
            getattr(st, "active", False) or st.phase == DiscoveryPhase.active
        )

    self.mock_device.trigger_state_update.side_effect = _record_state

    mgr._trigger_scan_key(("scans", "scan_a"), "bacnet", cfg_a)
    self.assertTrue(started_a.wait(timeout=2.0))

    # Trigger overlapping scan_b -> deferred synchronously in pending
    mgr._trigger_scan_key(("scans", "scan_b"), "bacnet", cfg_b)
    self.assertNotIn(True, scan_b_active_seen)
    self.assertEqual(
        mgr._discovery_state.scans["scan_b"].phase, DiscoveryPhase.pending
    )
    self.assertIsNone(mgr._discovery_state.scans["scan_b"].status)

    # Removing deferred scan_b must NOT stop scan_a's shared bacnet singleton
    mgr.handle_config(
        Config(discovery=DiscoveryConfig(scans={"scan_a": cfg_a}))
    )
    self.assertFalse(bacnet_prov.stopped)

    release_a.set()
    deadline = time.monotonic() + 2.0
    while time.monotonic() < deadline:
      if mgr._discovery_state.scans["scan_a"].phase == DiscoveryPhase.stopped:
        break
      time.sleep(0.05)
    self.assertEqual(
        mgr._discovery_state.scans["scan_a"].phase, DiscoveryPhase.stopped
    )

  def test_stale_worker_exit_does_not_clobber_readded_named_scan(self):
    """Unwinding worker from removed scan cannot clobber re-added scan."""
    started_1 = threading.Event()
    release_1 = threading.Event()
    started_2 = threading.Event()
    release_2 = threading.Event()
    prov_1 = _BlockingProvider("ether", started_1, release_1, device_count=1)
    prov_2 = _BlockingProvider("ether", started_2, release_2, device_count=2)
    # Prevent stop_scan() on prov_1 from releasing immediately (simulates lag)
    prov_1.stop_scan = MagicMock()
    providers = [prov_1, prov_2]

    mgr = self._make_manager(
        provider_factories={"ether": lambda: providers.pop(0)}
    )
    gen1 = (datetime.now(timezone.utc) - timedelta(seconds=5)).strftime(
        "%Y-%m-%dT%H:%M:%SZ"
    )
    cfg1 = FamilyDiscoveryConfig(
        family="ether", generation=gen1, depth=Depth.entries
    )
    mgr.handle_config(Config(discovery=DiscoveryConfig(scans={"foo": cfg1})))
    mgr._check_scheduled_scans()
    self.assertTrue(started_1.wait(timeout=2.0))

    # Remove 'foo' (prov_1 still unwinding), then re-add 'foo' with prov_2
    mgr.handle_config(Config(discovery=DiscoveryConfig(scans={})))
    prov_1.stop_scan.assert_called_once()

    gen2 = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    cfg2 = FamilyDiscoveryConfig(
        family="ether", generation=gen2, depth=Depth.system
    )
    mgr.handle_config(Config(discovery=DiscoveryConfig(scans={"foo": cfg2})))
    mgr._check_scheduled_scans()
    self.assertTrue(started_2.wait(timeout=2.0))

    # Release stale prov_1; it must NOT mark the new 'foo' scan as stopped
    release_1.set()
    deadline = time.monotonic() + 2.0
    while time.monotonic() < deadline and prov_1 in mgr._active_providers:
      time.sleep(0.05)
    self.assertNotIn(prov_1, mgr._active_providers)
    self.assertTrue(mgr._discovery_state.scans["foo"].active)
    self.assertEqual(
        mgr._discovery_state.scans["foo"].phase, DiscoveryPhase.active
    )

    # Now finish prov_2 cleanly
    release_2.set()
    deadline = time.monotonic() + 2.0
    while time.monotonic() < deadline:
      if mgr._discovery_state.scans["foo"].phase == DiscoveryPhase.stopped:
        break
      time.sleep(0.05)
    self.assertEqual(mgr._discovery_state.scans["foo"].active_count, 2)

  def test_handle_config_reconciles_state_before_waking_scheduler(self):
    """Scheduler wake event fires only after _discovery_state is reconciled."""
    mgr = self._make_manager()
    observed_phase = []

    class _CheckingEvent:

      def set(self):
        scans = mgr._discovery_state.scans or {}
        st = scans.get("wake_test")
        observed_phase.append(st.phase if st else None)

    mgr._scan_wake_event = _CheckingEvent()
    future_gen = (
        datetime.now(timezone.utc) + timedelta(minutes=5)
    ).strftime("%Y-%m-%dT%H:%M:%SZ")
    mgr.handle_config(
        Config(
            discovery=DiscoveryConfig(
                scans={
                    "wake_test": FamilyDiscoveryConfig(
                        family="ether",
                        generation=future_gen,
                        depth=Depth.entries,
                    )
                }
            )
        )
    )
    self.assertEqual(observed_phase, [DiscoveryPhase.pending])

  def test_invalid_only_scans_keeps_none_and_stop_closes_exclusive(self):
    """Invalid-only scans keeps state.scans=None; stop() closes exclusive."""
    close_mock = MagicMock()
    prov = MagicMock()
    prov.close = close_mock

    mgr = self._make_manager(provider_factories={"bacnet": lambda: prov})
    future_gen = (
        datetime.now(timezone.utc) + timedelta(minutes=5)
    ).strftime("%Y-%m-%dT%H:%M:%SZ")
    mgr.handle_config(
        Config(
            discovery=DiscoveryConfig(
                scans={
                    "Bad-Name": FamilyDiscoveryConfig(
                        family="ether",
                        generation=future_gen,
                        depth=Depth.entries,
                    )
                }
            )
        )
    )
    self.assertIsNone(mgr._discovery_state.scans)

    # Create cached exclusive provider and verify stop() closes it
    self.assertIs(mgr._create_provider("bacnet"), prov)
    mgr.stop()
    close_mock.assert_called_once()

  def test_trigger_scan_key_skips_already_active_scan(self):
    """Re-triggering an active scan_key does not overwrite state or dup."""
    started = threading.Event()
    release = threading.Event()
    bacnet_prov = _BlockingProvider("bacnet", started, release)
    ether_created = []

    def _ether_factory():
      p = _BlockingProvider("ether", threading.Event(), release)
      ether_created.append(p)
      return p

    mgr = self._make_manager(
        provider_factories={
            "bacnet": lambda: bacnet_prov,
            "ether": _ether_factory,
        }
    )
    now_gen = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    cfg_b = FamilyDiscoveryConfig(
        family="bacnet", generation=now_gen, depth=Depth.entries
    )
    cfg_e = FamilyDiscoveryConfig(
        family="ether", generation=now_gen, depth=Depth.entries
    )
    mgr.handle_config(
        Config(
            discovery=DiscoveryConfig(
                families={"bacnet": cfg_b, "ether": cfg_e}
            )
        )
    )

    mgr._trigger_scan("bacnet")
    self.assertTrue(started.wait(timeout=2.0))

    # Re-triggering same bacnet scan while active must be a no-op
    mgr._trigger_scan("bacnet")
    self.assertTrue(mgr._discovery_state.families["bacnet"].active)
    self.assertEqual(
        mgr._discovery_state.families["bacnet"].phase, DiscoveryPhase.active
    )
    self.assertIsNone(mgr._discovery_state.families["bacnet"].status)

    # Re-triggering same ether scan while active must not spawn a 2nd provider
    mgr._trigger_scan("ether")
    self.assertTrue(ether_created[0].started_event.wait(timeout=2.0))
    mgr._trigger_scan("ether")
    self.assertEqual(len(ether_created), 1)

    release.set()

  def test_recurring_unregistered_scan_does_not_hot_loop(self):
    """Recurring scan failing on unregistered family waits for interval."""
    mgr = self._make_manager(provider_factories={})
    past_gen = (datetime.now(timezone.utc) - timedelta(seconds=5)).strftime(
        "%Y-%m-%dT%H:%M:%SZ"
    )
    scan_cfg = FamilyDiscoveryConfig(
        family="modbus",
        generation=past_gen,
        scan_interval_sec=300,
        depth=Depth.entries,
    )
    mgr.handle_config(
        Config(discovery=DiscoveryConfig(scans={"rec_modbus": scan_cfg}))
    )
    mgr._check_scheduled_scans()

    f_state = mgr._discovery_state.scans["rec_modbus"]
    self.assertEqual(f_state.phase, DiscoveryPhase.stopped)
    self.assertEqual(f_state.status.level, 500)
    self.assertEqual(f_state.status.category, "discovery.family.scan")
    self.assertIsNotNone(f_state.status.timestamp)
    # Next tick must NOT immediately re-trigger
    self.assertFalse(mgr._should_scan_key(("scans", "rec_modbus"), scan_cfg))

  def test_inplace_family_change_stops_old_and_reconciles_new(self):
    """Changing family with same generation stops old scan and re-schedules."""
    started = threading.Event()
    release = threading.Event()
    prov = _BlockingProvider("ether", started, release)

    mgr = self._make_manager(provider_factories={"ether": lambda: prov})
    gen = (datetime.now(timezone.utc) - timedelta(seconds=5)).strftime(
        "%Y-%m-%dT%H:%M:%SZ"
    )
    mgr.handle_config(
        Config(
            discovery=DiscoveryConfig(
                scans={
                    "flex": FamilyDiscoveryConfig(
                        family="ether", generation=gen, depth=Depth.entries
                    )
                }
            )
        )
    )
    mgr._check_scheduled_scans()
    self.assertTrue(started.wait(timeout=2.0))

    # Change family in-place to unregistered 'invalid_family' with SAME gen
    mgr.handle_config(
        Config(
            discovery=DiscoveryConfig(
                scans={
                    "flex": FamilyDiscoveryConfig(
                        family="invalid_family",
                        generation=gen,
                        depth=Depth.entries,
                    )
                }
            )
        )
    )
    self.assertTrue(prov.stopped)
    self.assertEqual(
        mgr._discovery_state.scans["flex"].phase, DiscoveryPhase.pending
    )
    mgr._check_scheduled_scans()
    f_state = mgr._discovery_state.scans["flex"]
    self.assertEqual(f_state.phase, DiscoveryPhase.stopped)
    self.assertIsNone(f_state.active_count)
    self.assertEqual(f_state.status.level, 500)
    self.assertEqual(f_state.status.category, "discovery.family.scan")

  def test_stale_worker_drops_late_events_and_cannot_resurrect(self):
    """Stale worker drops late publish_event calls and cannot self-register."""
    mgr = self._make_manager()
    future_gen = (
        datetime.now(timezone.utc) + timedelta(minutes=5)
    ).strftime("%Y-%m-%dT%H:%M:%SZ")
    cfg = FamilyDiscoveryConfig(
        family="ether", generation=future_gen, depth=Depth.entries
    )
    mgr.handle_config(Config(discovery=DiscoveryConfig(scans={"s1": cfg})))

    # Simulate a stale worker calling _handle_scan_result_for_key after eviction
    stale_token = object()
    mgr._handle_scan_result_for_key(
        ("scans", "s1"),
        "dev-stale",
        DiscoveryEvents(family="ether", addr="10.0.0.9", event_no=-2),
        run_token=stale_token,
    )
    self.assertEqual(self.published_events, [])

    # Simulate a cancelled worker entering _run_scan_key with stale run_token
    stale_prov = MagicMock()
    mgr._run_scan_key(
        ("scans", "s1"), "ether", stale_prov, cfg, run_token=stale_token
    )
    stale_prov.start_scan.assert_not_called()
    self.assertEqual(
        mgr._discovery_state.scans["s1"].phase, DiscoveryPhase.pending
    )

  def test_periodic_bacnet_busy_skips_slot_and_sporadic_runs_on_release(self):
    """Periodic busy bacnet scan advances slot; sporadic auto-runs on free."""
    started_a = threading.Event()
    release_a = threading.Event()
    bacnet_prov = _BlockingProvider("bacnet", started_a, release_a)

    mgr = self._make_manager(provider_factories={"bacnet": lambda: bacnet_prov})
    wake_event = threading.Event()
    mgr._scan_wake_event = wake_event

    past_gen = (datetime.now(timezone.utc) - timedelta(seconds=5)).strftime(
        "%Y-%m-%dT%H:%M:%SZ"
    )
    cfg_a = FamilyDiscoveryConfig(
        family="bacnet", generation=past_gen, depth=Depth.entries
    )
    cfg_periodic = FamilyDiscoveryConfig(
        family="bacnet",
        generation=past_gen,
        scan_interval_sec=300,
        depth=Depth.entries,
    )
    cfg_sporadic = FamilyDiscoveryConfig(
        family="bacnet", generation=past_gen, depth=Depth.system
    )
    mgr.handle_config(
        Config(
            discovery=DiscoveryConfig(
                scans={
                    "scan_a": cfg_a,
                    "periodic_b": cfg_periodic,
                    "sporadic_b": cfg_sporadic,
                }
            )
        )
    )
    wake_event.clear()

    # Start scan_a holding the bacnet lock
    mgr._trigger_scan_key(("scans", "scan_a"), "bacnet", cfg_a)
    self.assertTrue(started_a.wait(timeout=2.0))

    # Periodic scan skips busy slot and schedules next upcoming 300s slot
    mgr._trigger_scan_key(("scans", "periodic_b"), "bacnet", cfg_periodic)
    p_state = mgr._discovery_state.scans["periodic_b"]
    self.assertEqual(p_state.phase, DiscoveryPhase.pending)
    self.assertIsNone(p_state.status)
    self.assertNotEqual(p_state.generation, past_gen)
    self.assertFalse(
        mgr._should_scan_key(("scans", "periodic_b"), cfg_periodic)
    )

    # Sporadic scan stays pending on same generation without hot-looping
    mgr._trigger_scan_key(("scans", "sporadic_b"), "bacnet", cfg_sporadic)
    s_state = mgr._discovery_state.scans["sporadic_b"]
    self.assertEqual(s_state.phase, DiscoveryPhase.pending)
    self.assertIsNone(s_state.status)
    self.assertGreater(mgr._get_check_interval(), 1.0)

    # Release scan_a -> wake_event fires and next scheduler tick runs sporadic_b
    release_a.set()
    self.assertTrue(wake_event.wait(timeout=2.0))
    mgr._check_scheduled_scans()
    deadline = time.monotonic() + 2.0
    while time.monotonic() < deadline:
      if (
          mgr._discovery_state.scans["sporadic_b"].phase
          == DiscoveryPhase.stopped
      ):
        break
      time.sleep(0.05)
    self.assertEqual(
        mgr._discovery_state.scans["sporadic_b"].phase, DiscoveryPhase.stopped
    )
    self.assertEqual(bacnet_prov.run_count, 2)

  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_stale_trace_worker_does_not_overwrite_replacement_scan(
      self, mock_capture
  ):
    """Unwinding trace worker with stale run_token drops chunks and state."""
    mgr = self._make_manager()
    gen = (datetime.now(timezone.utc) + timedelta(minutes=5)).strftime(
        "%Y-%m-%dT%H:%M:%SZ"
    )
    trace_cfg = FamilyDiscoveryConfig(
        family="ether",
        generation=gen,
        depth=Depth.trace,
        scan_duration_sec=2,
        trace=TraceDiscoveryConfig(
            interface="eth0", filter="", max_bytes=100000
        ),
    )
    mgr.handle_config(
        Config(discovery=DiscoveryConfig(scans={"pcap_a": trace_cfg}))
    )

    # Simulate replacement mid-capture: capture_packets yields after eviction
    token_1 = object()
    mgr._active_runs[("scans", "pcap_a")] = (token_1, MagicMock())

    def _capture_and_replace(**kwargs):
      del kwargs
      mgr.handle_config(
          Config(
              discovery=DiscoveryConfig(
                  scans={
                      "pcap_a": FamilyDiscoveryConfig(
                          family="ipv4",
                          generation=gen,
                          depth=Depth.entries,
                      )
                  }
              )
          )
      )
      yield b"LATE_PCAP_DATA"

    mock_capture.side_effect = _capture_and_replace
    with patch(
        "edge.spotter.src.manager.discovery.resolve_gateway_ip",
        return_value="10.0.0.1",
    ):
      mgr._run_trace_capture_key(
          ("scans", "pcap_a"), "ether", trace_cfg, run_token=token_1
      )

    data_uploads = [
        msg
        for ch, msg in self.published_events
        if ch == "uploads/discovery/pcap_a" and msg.event_no > 0
    ]
    self.assertEqual(data_uploads, [])
    abort_eofs = [
        msg
        for ch, msg in self.published_events
        if ch == "uploads/discovery/pcap_a" and msg.event_no < 0
    ]
    self.assertEqual(len(abort_eofs), 1)
    self.assertEqual(abort_eofs[0].event_no, -1)
    self.assertEqual(abort_eofs[0].status.level, 500)
    self.assertIsNone(abort_eofs[0].sha256)
    f_state = mgr._discovery_state.scans["pcap_a"]
    self.assertEqual(f_state.phase, DiscoveryPhase.pending)
    self.assertIsNone(f_state.status)

  def test_handle_config_signals_trace_stop_event_on_removal(self):
    """Removing a trace scan signals its active _trace_stop_events."""
    mgr = self._make_manager()
    scan_key = ("scans", "pcap_live")
    stop_evt = threading.Event()
    mgr._active_runs[scan_key] = (object(), MagicMock())
    mgr._trace_stop_events[scan_key] = stop_evt
    mgr._discovery_state.scans = {"pcap_live": MagicMock()}

    mgr.handle_config(Config(discovery=DiscoveryConfig(scans={})))
    self.assertTrue(stop_evt.is_set())

  def test_redelivered_config_does_not_rewind_skipped_periodic_slot(self):
    """Re-delivering config within 10s grace window keeps skipped slot."""
    started_a = threading.Event()
    release_a = threading.Event()
    bacnet_prov = _BlockingProvider("bacnet", started_a, release_a)
    mgr = self._make_manager(provider_factories={"bacnet": lambda: bacnet_prov})

    slot_gen = (datetime.now(timezone.utc) - timedelta(seconds=2)).strftime(
        "%Y-%m-%dT%H:%M:%SZ"
    )
    cfg_a = FamilyDiscoveryConfig(
        family="bacnet", generation=slot_gen, depth=Depth.entries
    )
    cfg_periodic = FamilyDiscoveryConfig(
        family="bacnet",
        generation=slot_gen,
        scan_interval_sec=300,
        depth=Depth.entries,
    )
    cfg = Config(
        discovery=DiscoveryConfig(
            scans={"scan_a": cfg_a, "periodic_b": cfg_periodic}
        )
    )
    mgr.handle_config(cfg)
    mgr._trigger_scan_key(("scans", "scan_a"), "bacnet", cfg_a)
    self.assertTrue(started_a.wait(timeout=2.0))

    # Defer periodic_b to next 300s slot
    mgr._trigger_scan_key(("scans", "periodic_b"), "bacnet", cfg_periodic)
    advanced_gen = mgr._discovery_state.scans["periodic_b"].generation
    self.assertNotEqual(advanced_gen, slot_gen)

    # Re-deliver identical config within 10s grace window -> must not rewind
    self.mock_device.trigger_state_update.reset_mock()
    mgr.handle_config(cfg)
    self.assertEqual(
        mgr._discovery_state.scans["periodic_b"].generation, advanced_gen
    )
    self.mock_device.trigger_state_update.assert_not_called()

    release_a.set()

  @patch("edge.spotter.src.manager.discovery.resolve_gateway_ip", return_value="10.0.0.1")
  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_run_scan_key_trace_triggers_state_update_once_on_completion(
      self, mock_capture, _mock_gw_ip
  ):
    """Running a trace scan via _run_scan_key does not double-trigger state."""
    mock_capture.return_value = [b"PCAP_DATA"]
    mgr = self._make_manager()
    now_gen = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    trace_cfg = FamilyDiscoveryConfig(
        family="ether",
        generation=now_gen,
        depth=Depth.trace,
        scan_duration_sec=2,
        trace=TraceDiscoveryConfig(
            interface="eth0", filter="", max_bytes=100000
        ),
    )
    mgr.handle_config(
        Config(discovery=DiscoveryConfig(scans={"pcap_once": trace_cfg}))
    )
    self.mock_device.trigger_state_update.reset_mock()

    mgr._run_scan_key(("scans", "pcap_once"), "ether", MagicMock(), trace_cfg)
    mock_capture.assert_called_once()
    scan_state = mgr._discovery_state.scans["pcap_once"]
    self.assertEqual(scan_state.status.level, 200)
    # 3 state updates: start (active), chunk publish, and single completion (stopped)
    self.assertEqual(self.mock_device.trigger_state_update.call_count, 3)


if __name__ == "__main__":
  unittest.main()
