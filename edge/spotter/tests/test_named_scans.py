#!/usr/bin/env python3
"""Unit tests for Spotter named discovery scans and per-family exclusivity."""

from datetime import datetime, timedelta, timezone
import threading
import time
import unittest
from unittest.mock import MagicMock

from edge.spotter.src.agent import normalize_discovery_config
from edge.spotter.src.manager.discovery import SpotterDiscoveryManager
from udmi.schema import (
    Config,
    DiscoveryConfig,
    DiscoveryEvents,
    FamilyDiscoveryConfig,
    State,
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

    def _capture_publish(channel, msg, qos=1):
      del qos
      self.published_events.append((channel, msg))

    self.mock_dispatcher.publish_event.side_effect = _capture_publish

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
    for invalid_name in ("missing_fam", "Bad-Name", "double__under"):
      self.assertEqual(
          state.discovery.scans[invalid_name].phase, DiscoveryPhase.stopped
      )
      self.assertEqual(state.discovery.scans[invalid_name].status.level, 500)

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

  def test_bacnet_exclusivity_lock_blocks_overlapping_scans_and_releases(self):
    """Overlapping bacnet scans skip with 500 while another holds the lock."""
    started_first = threading.Event()
    release_first = threading.Event()

    mgr = self._make_manager()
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

    prov_a = _BlockingProvider("bacnet", started_first, release_first)
    t_a = threading.Thread(
        target=mgr._run_scan_key,
        args=(("scans", "scan_a"), "bacnet", prov_a, cfg_a),
    )
    t_a.start()
    self.assertTrue(started_first.wait(timeout=2.0))

    # Overlapping named scan skips with status 500
    prov_b = _BlockingProvider("bacnet", threading.Event(), threading.Event())
    mgr._run_scan_key(("scans", "scan_b"), "bacnet", prov_b, cfg_b)
    self.assertEqual(prov_b.run_count, 0)
    self.assertEqual(
        mgr._discovery_state.scans["scan_b"].phase, DiscoveryPhase.stopped
    )
    self.assertEqual(mgr._discovery_state.scans["scan_b"].status.level, 500)
    self.assertIn(
        "busy", mgr._discovery_state.scans["scan_b"].status.message.lower()
    )

    # Overlapping legacy family scan also skips with status 500
    prov_fam = _BlockingProvider("bacnet", threading.Event(), threading.Event())
    mgr._run_scan_key(("families", "bacnet"), "bacnet", prov_fam, cfg_fam)
    self.assertEqual(prov_fam.run_count, 0)
    self.assertEqual(
        mgr._discovery_state.families["bacnet"].status.level, 500
    )

    # Once scan_a finishes, lock is released and scan_b executes cleanly
    release_first.set()
    t_a.join(timeout=2.0)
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


if __name__ == "__main__":
  unittest.main()
