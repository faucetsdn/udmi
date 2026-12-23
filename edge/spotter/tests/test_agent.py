#!/usr/bin/env python3
"""Unit tests for Spotter Agent configuration, managers, and discovery."""

import base64
from datetime import datetime, timedelta, timezone
import hashlib
import json
import os
import tempfile
import threading
import time
import unittest
from unittest.mock import MagicMock, patch

from edge.spotter.src.agent import build_bacnet_provider
from edge.spotter.src.agent import build_endpoint_config
from edge.spotter.src.agent import calculate_local_password
from edge.spotter.src.agent import enable_non_null_serialization
from edge.spotter.src.agent import get_installed_version
from edge.spotter.src.agent import load_config
from edge.spotter.src.agent import merge_dicts
from edge.spotter.src.agent import normalize_discovery_config
from edge.spotter.src.agent import resolve_config_path
from edge.spotter.src.agent import strip_none_fields
from edge.spotter.src.agent import wait_for_broker_readiness
from edge.spotter.src.manager.discovery import SpotterDiscoveryManager
from edge.spotter.src.manager.system import SpotterSystemManager
from udmi.schema import Config
from udmi.schema import DataModel
from udmi.schema import Depth
from udmi.schema import DiscoveryConfig
from udmi.schema import DiscoveryEvents
from udmi.schema import FamilyDiscoveryConfig
from udmi.schema import FamilyDiscoveryState
from udmi.schema import Protocol
from udmi.schema import State
from udmi.schema import SystemConfig
from udmi.schema import SystemState
from udmi.schema import TraceDiscoveryConfig
from udmi.schema.state_discovery_family import Phase as DiscoveryPhase


class TestAgentConfig(unittest.TestCase):
  """Tests for agent configuration parsing and password calculation."""

  def setUp(self):
    # pylint: disable=consider-using-with
    self.test_dir = tempfile.TemporaryDirectory()

    # Create a mock private key
    self.key_file = os.path.join(self.test_dir.name, "rsa_private.pem")
    with open(self.key_file, "wb") as f:
      f.write(b"MOCK PRIVATE KEY DATA")

    # Create pkcs8 version as well
    self.pkcs8_file = os.path.join(self.test_dir.name, "rsa_private.pkcs8")
    with open(self.pkcs8_file, "wb") as f:
      f.write(b"MOCK PKCS8 KEY DATA")

  def tearDown(self):
    self.test_dir.cleanup()

  def test_calculate_local_password_from_pkcs8(self):
    """Verifies password derivation from pkcs8 key file."""
    h = hashlib.sha256(b"MOCK PKCS8 KEY DATA").hexdigest()[:8]
    pwd = calculate_local_password(self.key_file)
    self.assertEqual(pwd, h)

  def test_calculate_local_password_fallback(self):
    """Verifies password derivation falls back to PEM when pkcs8 missing."""
    os.remove(self.pkcs8_file)
    h = hashlib.sha256(b"MOCK PRIVATE KEY DATA").hexdigest()[:8]
    pwd = calculate_local_password(self.key_file)
    self.assertEqual(pwd, h)

  def test_build_endpoint_config_udmi_local(self):
    """Verifies endpoint configuration under udmi_local authentication."""
    config = {
        "mqtt": {
            "device_id": "AHU-1",
            "host": "127.0.0.1",
            "port": "8883",
            "registry_id": "ZZ-TRI-FECTA",
            "key_file": self.key_file,
            "cert_file": "/path/to/cert.crt",
            "ca_file": "/path/to/ca.crt",
            "algorithm": "RS256",
            "authentication_mechanism": "udmi_local",
        }
    }

    endpoint = build_endpoint_config(config)

    self.assertEqual(endpoint.hostname, "127.0.0.1")
    self.assertEqual(endpoint.port, 8883)
    self.assertEqual(endpoint.client_id, "/r/ZZ-TRI-FECTA/d/AHU-1")
    self.assertEqual(endpoint.topic_prefix, "/r/ZZ-TRI-FECTA/d/")
    self.assertEqual(endpoint.algorithm, "RS256")
    self.assertEqual(endpoint.key_file, self.key_file)
    self.assertEqual(endpoint.cert_file, "/path/to/cert.crt")
    self.assertEqual(endpoint.ca_file, "/path/to/ca.crt")
    self.assertEqual(endpoint.protocol, Protocol.mqtt)

    self.assertIsNotNone(endpoint.auth_provider)
    self.assertIsNotNone(endpoint.auth_provider.basic)
    self.assertEqual(
        endpoint.auth_provider.basic.username, "/r/ZZ-TRI-FECTA/d/AHU-1"
    )

    h = hashlib.sha256(b"MOCK PKCS8 KEY DATA").hexdigest()[:8]
    self.assertEqual(endpoint.auth_provider.basic.password, h)

  def test_build_endpoint_config_relative_paths(self):
    """Verifies relative path resolution against base directory."""
    config = {
        "mqtt": {
            "device_id": "AHU-1",
            "host": "127.0.0.1",
            "port": "8883",
            "registry_id": "ZZ-TRI-FECTA",
            "key_file": "rsa_private.pem",
            "cert_file": "certs/rsa_private.crt",
            "ca_file": "../reflector/ca.crt",
            "algorithm": "RS256",
            "authentication_mechanism": "udmi_local",
        }
    }
    endpoint = build_endpoint_config(config, base_dir=self.test_dir.name)
    self.assertEqual(
        endpoint.key_file, os.path.join(self.test_dir.name, "rsa_private.pem")
    )
    self.assertEqual(
        endpoint.cert_file,
        os.path.join(self.test_dir.name, "certs", "rsa_private.crt"),
    )
    expected_ca = os.path.normpath(
        os.path.join(self.test_dir.name, "..", "reflector", "ca.crt")
    )
    self.assertEqual(endpoint.ca_file, expected_ca)

  def test_build_endpoint_config_jwt_gcp(self):
    """Verifies endpoint configuration under jwt_gcp authentication."""
    config = {
        "mqtt": {
            "device_id": "AHU-1",
            "host": "mqtt.googleapis.com",
            "port": "443",
            "registry_id": "ZZ-TRI-FECTA",
            "region": "us-central1",
            "project_id": "my-project",
            "key_file": self.key_file,
            "algorithm": "RS256",
            "authentication_mechanism": "jwt_gcp",
        }
    }

    endpoint = build_endpoint_config(config)

    self.assertEqual(endpoint.hostname, "mqtt.googleapis.com")
    self.assertEqual(endpoint.port, 443)
    expected_id = (
        "projects/my-project/locations/us-central1/registries/ZZ-TRI-FECTA/"
        "devices/AHU-1"
    )
    self.assertEqual(endpoint.client_id, expected_id)
    self.assertEqual(endpoint.topic_prefix, "/devices/")
    self.assertEqual(endpoint.algorithm, "RS256")
    self.assertIsNotNone(endpoint.auth_provider)
    self.assertEqual(endpoint.auth_provider.jwt.audience, "my-project")

  def test_build_endpoint_config_custom_client_id(self):
    """Verifies explicit client_id config override."""
    config = {
        "mqtt": {
            "device_id": "AHU-1",
            "host": "localhost",
            "port": 1883,
            "registry_id": "ZZ-TRI-FECTA",
            "key_file": self.key_file,
            "authentication_mechanism": "udmi_local",
            "client_id": "/r/ZZ-TRI-FECTA/d/custom-spotter-id",
        }
    }

    endpoint = build_endpoint_config(config)
    self.assertEqual(endpoint.client_id, "/r/ZZ-TRI-FECTA/d/custom-spotter-id")

  def test_merge_dicts(self):
    """Verifies recursive dictionary merging behavior."""
    base = {"a": 1, "nested": {"k1": "v1", "k2": "v2"}}
    override = {"b": 2, "nested": {"k2": "v2_new", "k3": "v3"}}
    result = merge_dicts(base, override)
    self.assertEqual(result["a"], 1)
    self.assertEqual(result["b"], 2)
    self.assertEqual(result["nested"]["k1"], "v1")
    self.assertEqual(result["nested"]["k2"], "v2_new")
    self.assertEqual(result["nested"]["k3"], "v3")

  def test_normalize_discovery_config_legacy_depths(self):
    """Verifies legacy discovery depths normalize to schema enums."""
    payload = {
        "timestamp": "2026-09-11T08:00:00Z",
        "version": "1.5.7",
        "discovery": {
            "families": {
                "ether": {"generation": "gen-1", "depth": "ping"},
                "nmap": {"generation": "gen-2", "depth": "ports"},
                "services_scan": {"generation": "gen-3", "depth": "services"},
                "bacnet": {"generation": "gen-4", "depth": "system"},
            },
            "enumerations": {
                "families": "ping",
                "devices": "ports",
                "points": "services",
            },
        },
    }

    normalized = normalize_discovery_config(payload)

    # Families normalized
    self.assertEqual(
        normalized["discovery"]["families"]["ether"]["depth"], "entries"
    )
    self.assertEqual(
        normalized["discovery"]["families"]["nmap"]["depth"], "details"
    )
    self.assertEqual(
        normalized["discovery"]["families"]["services_scan"]["depth"], "parts"
    )
    self.assertEqual(
        normalized["discovery"]["families"]["bacnet"]["depth"], "system"
    )

    # Enumerations normalized
    self.assertEqual(
        normalized["discovery"]["enumerations"]["families"], "entries"
    )
    self.assertEqual(
        normalized["discovery"]["enumerations"]["devices"], "details"
    )
    self.assertEqual(
        normalized["discovery"]["enumerations"]["points"], "parts"
    )

    # Verifies that Config.from_dict() parses cleanly without ValueError
    parsed = Config.from_dict(normalized)
    self.assertEqual(
        parsed.discovery.families["ether"].depth, Depth.entries
    )
    self.assertEqual(
        parsed.discovery.families["nmap"].depth, Depth.details
    )
    self.assertEqual(
        parsed.discovery.families["services_scan"].depth, Depth.parts
    )
    self.assertEqual(
        parsed.discovery.families["bacnet"].depth, Depth.system
    )

  def test_normalize_discovery_config_edge_cases(self):
    """Verifies normalize_discovery_config handles non-dicts and case."""
    # Non-dict inputs are preserved without error
    self.assertIsNone(normalize_discovery_config(None))
    self.assertEqual(normalize_discovery_config("not-a-dict"), "not-a-dict")

    # Case insensitivity and unrecognized depths
    payload = {
        "discovery": {
            "families": {
                "ether": {"depth": "PING"},
                "nmap": {"depth": "Ports"},
                "custom": {"depth": "custom_depth"},
            }
        }
    }
    normalized = normalize_discovery_config(payload)
    self.assertEqual(
        normalized["discovery"]["families"]["ether"]["depth"], "entries"
    )
    self.assertEqual(
        normalized["discovery"]["families"]["nmap"]["depth"], "details"
    )
    self.assertEqual(
        normalized["discovery"]["families"]["custom"]["depth"], "custom_depth"
    )

  def test_load_config_with_configs_dir_overlay(self):
    """Verifies load_config merges overlay files in configs_dir."""
    extra_dir = os.path.join(self.test_dir.name, "extra.d")
    os.makedirs(extra_dir, exist_ok=True)

    base_config_path = os.path.join(self.test_dir.name, "base_config.json")
    base_data = {
        "mqtt": {"device_id": "DSN-1", "port": 1883},
        "ether": {"ping_concurrency": 2},
        "configs_dir": extra_dir,
    }
    with open(base_config_path, "w", encoding="utf-8") as f:
      json.dump(base_data, f)

    overlay_path = os.path.join(extra_dir, "01-override.json")
    overlay_data = {
        "mqtt": {"port": 8883},
        "ether": {"ping_concurrency": 10},
        "ip": {"subnet_filter": "10.0.0.0/24"},
    }
    with open(overlay_path, "w", encoding="utf-8") as f:
      json.dump(overlay_data, f)

    merged = load_config(base_config_path)

    self.assertEqual(merged["mqtt"]["device_id"], "DSN-1")
    self.assertEqual(merged["mqtt"]["port"], 8883)
    self.assertEqual(merged["ether"]["ping_concurrency"], 10)
    self.assertEqual(merged["ip"]["subnet_filter"], "10.0.0.0/24")

  def test_resolve_config_path_container_remapping(self):
    """Verifies resolve_config_path handles container volume remapping."""
    # 1. Relative path
    res = resolve_config_path("/app/config", "certs/key.pem")
    self.assertEqual(res, "/app/config/certs/key.pem")

    # 2. Existing file
    test_file = os.path.join(self.test_dir.name, "test.pem")
    with open(test_file, "w", encoding="utf-8") as f:
      f.write("key")
    self.assertEqual(
        resolve_config_path(self.test_dir.name, test_file), test_file
    )

    # 3. Missing host path remapped to container base_dir
    non_existent_host_path = "/opt/discovery_node/configs/test.pem"
    remapped = resolve_config_path(self.test_dir.name, non_existent_host_path)
    self.assertEqual(remapped, test_file)

  def test_metrics_rate_sec_default_and_override(self):
    """Verifies system metrics rate default and dynamic update."""
    # pylint: disable=protected-access
    # 1. Default initialization (300s, 85% memory threshold)
    mgr_default = SpotterSystemManager()
    self.assertEqual(mgr_default._metrics_rate_sec, 300)
    self.assertEqual(mgr_default.max_mem_pct, 85.0)

    # 2. Custom initialization override
    mgr_custom = SpotterSystemManager(max_mem_pct=75.0, metrics_rate_sec=15)
    self.assertEqual(mgr_custom._metrics_rate_sec, 15)
    self.assertEqual(mgr_custom.max_mem_pct, 75.0)

    # 3. Dynamic update via UDMI Config message
    config_update = Config(system=SystemConfig(metrics_rate_sec=60))
    mgr_custom.handle_config(config_update)
    self.assertEqual(mgr_custom._metrics_rate_sec, 60)

  @patch("edge.spotter.src.manager.system.get_cpu_and_memory_metrics")
  def test_spotter_system_manager_publish_metrics(self, mock_metrics):
    """Verifies metrics publishing with host resource metrics."""
    mock_metrics.return_value = {
        "mem_total_mb": 4096.0,
        "mem_free_mb": 2048.0,
        "mem_used_pct": 50.0,
        "load_1m": 0.25,
        "load_5m": 0.50,
        "load_15m": 0.75,
    }
    mgr = SpotterSystemManager(max_mem_pct=80.0)
    mock_publish = MagicMock()
    mgr.publish_event = mock_publish

    mgr.publish_metrics()

    self.assertTrue(mock_publish.called)
    event, category = mock_publish.call_args[0]
    self.assertEqual(category, "system")
    self.assertEqual(event.metrics.mem_total_mb, 4096.0)
    self.assertEqual(event.metrics.mem_free_mb, 2048.0)
    self.assertEqual(event.metrics.system_load, 0.25)

  @patch("edge.spotter.src.manager.system.check_safety_circuit_breaker")
  @patch("edge.spotter.src.manager.system.get_cpu_and_memory_metrics")
  def test_spotter_system_manager_circuit_breaker_alert(
      self, mock_metrics, mock_cb
  ):
    """Verifies safety circuit breaker evaluation during metrics publish."""
    mock_metrics.return_value = {
        "mem_total_mb": 4096.0,
        "mem_free_mb": 200.0,
        "load_1m": 1.5,
    }
    mock_cb.return_value = True
    mgr = SpotterSystemManager(max_mem_pct=80.0)
    mgr.publish_event = MagicMock()

    mgr.publish_metrics()
    mock_cb.assert_called_once_with(80.0)

  @patch("socket.create_connection")
  def test_wait_for_broker_readiness_immediate_success(self, mock_create_conn):
    """Verifies immediate readiness check when port is open."""
    mock_sock = MagicMock()
    mock_create_conn.return_value = mock_sock
    res = wait_for_broker_readiness("localhost", 18883, timeout_sec=5)
    self.assertTrue(res)
    mock_create_conn.assert_called_once_with(("localhost", 18883), timeout=2.0)

  @patch("time.sleep")
  @patch("socket.create_connection")
  def test_wait_for_broker_readiness_retries_and_succeeds(
      self, mock_create_conn, mock_sleep
  ):
    """Verifies broker retry loop until socket connection succeeds."""
    mock_sock = MagicMock()
    mock_create_conn.side_effect = [
        ConnectionRefusedError("Port closed"),
        mock_sock,
    ]
    res = wait_for_broker_readiness("localhost", 18883, timeout_sec=5)
    self.assertTrue(res)
    self.assertEqual(mock_create_conn.call_count, 2)
    mock_sleep.assert_called_once_with(1)

  @patch("time.sleep")
  @patch("socket.create_connection")
  def test_wait_for_broker_readiness_timeout_failure(
      self, mock_create_conn, mock_sleep
  ):
    """Verifies false result when broker readiness check times out."""
    # pylint: disable=unused-argument
    mock_create_conn.side_effect = ConnectionRefusedError("Unreachable")
    with patch("time.time", side_effect=[100.0, 101.0, 102.5]):
      res = wait_for_broker_readiness("localhost", 18883, timeout_sec=2)
      self.assertFalse(res)


# pylint: disable=protected-access
class TestSpotterDiscoveryManager(unittest.TestCase):
  """Tests for SpotterDiscoveryManager execution and state tracking."""

  def setUp(self):
    self.manager = SpotterDiscoveryManager()
    self.mock_device = MagicMock()
    self.mock_dispatcher = MagicMock()
    self.mock_device.dispatcher = self.mock_dispatcher
    self.manager._device = self.mock_device
    self.manager._dispatcher = self.mock_dispatcher

  @patch(
      "edge.spotter.src.manager.discovery.resolve_gateway_ip",
      return_value="192.168.1.10",
  )
  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_run_trace_worker_streaming(self, mock_capture, unused_mock_gw):
    """Verifies uploads/discovery chunk sequence, base64, and sha256 EOF."""
    raw_bytes = b"MOCK_PACKET_HEADER" + b"MOCK_PACKET_BODY"
    mock_capture.return_value = [b"MOCK_PACKET_HEADER", b"MOCK_PACKET_BODY"]

    fam_config = FamilyDiscoveryConfig(
        generation="2026-07-08T14:35:00Z",
        depth=Depth.trace,
        trace=TraceDiscoveryConfig(
            interface="eth0",
            filter="udp port 47808",
            max_bytes=100000,
        ),
        scan_duration_sec=2,
    )

    self.manager._discovery_state.families["ether"] = MagicMock()
    self.manager._run_trace_capture("ether", fam_config)

    upload_calls = [
        c
        for c in self.mock_dispatcher.publish_upload.call_args_list
        if c[0][0] == "uploads/discovery/ether"
    ]
    self.assertEqual(len(upload_calls), 2)
    self.assertFalse(upload_calls[0].kwargs.get("wait", False))
    self.assertTrue(upload_calls[1].kwargs.get("wait", False))

    chunk_msg = upload_calls[0][0][1]
    self.assertEqual(chunk_msg.event_no, 1)
    self.assertEqual(chunk_msg.family, "ether")
    self.assertEqual(base64.b64decode(chunk_msg.data, validate=True), raw_bytes)

    eof_msg = upload_calls[1][0][1]
    self.assertEqual(eof_msg.event_no, -2)
    self.assertEqual(eof_msg.family, "ether")
    self.assertEqual(eof_msg.sha256, hashlib.sha256(raw_bytes).hexdigest())
    self.assertIsNone(eof_msg.data)
    self.assertIsNone(eof_msg.status)

    # Verify non-blocking state updates only (no immediate=True deadlock risk)
    for call in self.mock_device.trigger_state_update.call_args_list:
      self.assertFalse(call.kwargs.get("immediate", False))

    f_state = self.manager._discovery_state.families["ether"]
    self.assertEqual(f_state.phase, DiscoveryPhase.stopped)
    self.assertEqual(f_state.active_count, 1)
    self.assertEqual(f_state.status.level, 200)

  @patch(
      "edge.spotter.src.manager.discovery.resolve_gateway_ip",
      return_value="192.168.1.10",
  )
  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_run_trace_worker_failure_emits_abort_status(
      self, mock_capture, unused_mock_gw
  ):
    """Verifies state error and terminal abort status on uploads/discovery."""
    mock_capture.side_effect = RuntimeError("Network interface down")

    fam_config = FamilyDiscoveryConfig(
        generation="2026-07-08T14:35:00Z",
        depth=Depth.trace,
        trace=TraceDiscoveryConfig(
            interface="eth0",
            filter="udp port 47808",
            max_bytes=100000,
        ),
        scan_duration_sec=2,
    )

    self.manager._discovery_state.families["ether"] = MagicMock()
    self.manager._run_trace_capture("ether", fam_config)

    upload_calls = [
        c
        for c in self.mock_dispatcher.publish_upload.call_args_list
        if c[0][0] == "uploads/discovery/ether"
    ]
    self.assertEqual(len(upload_calls), 1)
    self.assertTrue(upload_calls[0].kwargs.get("wait", False))
    self.assertEqual(upload_calls[0][0][1].event_no, -1)
    self.assertIsNone(upload_calls[0][0][1].sha256)
    self.assertEqual(upload_calls[0][0][1].status.level, 500)

    f_state = self.manager._discovery_state.families["ether"]
    self.assertEqual(f_state.phase, DiscoveryPhase.stopped)
    self.assertEqual(f_state.status.level, 500)
    self.assertIn("Network interface down", f_state.status.message)

  @patch(
      "edge.spotter.src.manager.discovery.resolve_gateway_ip",
      return_value="192.168.1.10",
  )
  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_run_scan_trace_cleans_up_active_providers(
      self, mock_capture, unused_mock_gw
  ):
    """Verifies provider eviction and active state reset after trace scan."""
    mock_capture.return_value = [b"TRACE_DATA"]
    mock_provider = MagicMock()
    self.manager._active_providers.append(mock_provider)

    old_state = FamilyDiscoveryState(generation="old-gen")
    old_state.active = True
    self.manager._discovery_state.families["ether"] = old_state

    fam_config = FamilyDiscoveryConfig(
        generation="new-gen-2026",
        depth=Depth.trace,
        trace=TraceDiscoveryConfig(
            interface="eth0", filter="", max_bytes=100000
        ),
        scan_duration_sec=1,
    )
    self.manager._config = DiscoveryConfig(families={"ether": fam_config})

    self.manager._run_scan("ether", mock_provider)

    self.assertNotIn(mock_provider, self.manager._active_providers)
    self.manager.stop()
    mock_provider.stop_scan.assert_not_called()

    f_state = self.manager._discovery_state.families["ether"]
    self.assertFalse(f_state.active)
    self.assertEqual(f_state.generation, "new-gen-2026")
    self.assertEqual(f_state.phase, DiscoveryPhase.stopped)

  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_run_trace_named_scan_and_fail_fast_validation(self, mock_capture):
    """Verifies named scan upload preserves scan name and rejects 'any'."""
    bad_cfg = FamilyDiscoveryConfig(
        generation="2026-07-08T14:35:00Z",
        family="bacnet",
        depth=Depth.trace,
        trace=TraceDiscoveryConfig(interface="any", max_bytes=1000),
        scan_duration_sec=2,
    )
    self.manager._config = DiscoveryConfig(scans={"bacnet_trace": bad_cfg})
    self.manager._run_trace_capture_key(
        ("scans", "bacnet_trace"), "bacnet", bad_cfg
    )
    mock_capture.assert_not_called()
    scan_state = self.manager._discovery_state.scans["bacnet_trace"]
    self.assertEqual(scan_state.status.level, 500)

    mock_capture.return_value = [b"\xd4\xc3\xb2\xa1" + b"\x00" * 20]
    good_cfg = FamilyDiscoveryConfig(
        generation="2026-07-08T14:36:00Z",
        family="bacnet",
        depth=Depth.trace,
        trace=TraceDiscoveryConfig(interface="eth0", max_bytes=100000),
        scan_duration_sec=2,
    )
    self.manager._config = DiscoveryConfig(scans={"bacnet_trace": good_cfg})
    with (
        patch(
            "edge.spotter.src.manager.discovery.check_raw_socket_permission"
        ),
        patch(
            "edge.spotter.src.manager.discovery.resolve_gateway_ip",
            return_value="192.168.1.10",
        ),
    ):
      self.manager._run_trace_capture_key(
          ("scans", "bacnet_trace"), "bacnet", good_cfg
      )

    upload_calls = [
        c[0][1]
        for c in self.mock_dispatcher.publish_upload.call_args_list
        if c[0][0] == "uploads/discovery/bacnet_trace"
    ]
    self.assertGreaterEqual(len(upload_calls), 2)
    self.assertEqual(upload_calls[-1].family, "bacnet")
    self.assertEqual(upload_calls[-1].event_no, -2)
    self.assertEqual(
        self.manager._discovery_state.scans["bacnet_trace"].active_count, 1
    )

  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_run_trace_chunks_bounded_to_32kib(self, mock_capture):
    """Verifies emitted DiscoveryUploads chunks stay <= 32 KiB decoded."""
    raw_70k = b"\xd4\xc3\xb2\xa1" + b"\xab" * (70 * 1024 - 4)
    mock_capture.return_value = [raw_70k]
    cfg = FamilyDiscoveryConfig(
        generation="2026-07-08T14:40:00Z",
        family="bacnet",
        depth=Depth.trace,
        trace=TraceDiscoveryConfig(interface="eth0", max_bytes=200000),
        scan_duration_sec=2,
    )
    self.manager._config = DiscoveryConfig(scans={"bounded_trace": cfg})
    with (
        patch("edge.spotter.src.manager.discovery.check_raw_socket_permission"),
        patch(
            "edge.spotter.src.manager.discovery.resolve_gateway_ip",
            return_value="192.168.1.10",
        ),
    ):
      self.manager._run_trace_capture_key(
          ("scans", "bounded_trace"), "bacnet", cfg
      )

    uploads = [
        c[0][1]
        for c in self.mock_dispatcher.publish_upload.call_args_list
        if c[0][0] == "uploads/discovery/bounded_trace"
    ]
    data_chunks = [u for u in uploads if u.event_no > 0]
    self.assertEqual(len(data_chunks), 3)
    for chunk_msg in data_chunks:
      self.assertLessEqual(len(base64.b64decode(chunk_msg.data)), 32 * 1024)
    self.assertEqual(uploads[-1].event_no, -4)

  @patch("edge.spotter.src.manager.discovery.run_bacnet_trace_whois_rounds")
  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_run_trace_stops_whois_thread_on_capture_exception(
      self, mock_capture, mock_whois
  ):
    """Verifies BACnet-Trace-WhoIs thread is stopped/joined on capture error."""
    started = threading.Event()
    stopped = threading.Event()

    def _fake_whois(**kwargs):
      started.set()
      kwargs["stop_event"].wait(timeout=5.0)
      stopped.set()

    mock_whois.side_effect = _fake_whois

    def _failing_capture(**kwargs):
      kwargs["on_ready"]()
      started.wait(timeout=2.0)
      raise RuntimeError("tcpdump crashed mid-capture")
      yield b""  # pragma: no cover  # pylint: disable=unreachable

    mock_capture.side_effect = _failing_capture
    cfg = FamilyDiscoveryConfig(
        generation="2026-07-08T14:41:00Z",
        family="bacnet",
        depth=Depth.trace,
        trace=TraceDiscoveryConfig(interface="eth0", max_bytes=100000),
        scan_duration_sec=10,
    )
    self.manager._config = DiscoveryConfig(scans={"crash_trace": cfg})
    with (
        patch("edge.spotter.src.manager.discovery.check_raw_socket_permission"),
        patch(
            "edge.spotter.src.manager.discovery.resolve_gateway_ip",
            return_value="192.168.1.10",
        ),
    ):
      self.manager._run_trace_capture_key(
          ("scans", "crash_trace"), "bacnet", cfg
      )

    self.assertTrue(started.is_set())
    self.assertTrue(stopped.is_set())
    self.assertEqual(
        self.manager._discovery_state.scans["crash_trace"].status.level, 500
    )

  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_periodic_trace_preserves_advanced_generation(self, mock_capture):
    """Verifies periodic trace scans do not rewind f_state.generation to T0."""
    mock_capture.side_effect = [
        [b"\xd4\xc3\xb2\xa1" + b"\x01" * 20],
        [b"\xd4\xc3\xb2\xa1" + b"\x02" * 20],
    ]
    cfg = FamilyDiscoveryConfig(
        generation="2026-07-08T14:00:00Z",
        family="bacnet",
        depth=Depth.trace,
        scan_interval_sec=300,
        scan_duration_sec=2,
        trace=TraceDiscoveryConfig(interface="eth0", max_bytes=100000),
    )
    self.manager._config = DiscoveryConfig(scans={"periodic_trace": cfg})
    if self.manager._discovery_state.scans is None:
      self.manager._discovery_state.scans = {}
    self.manager._discovery_state.scans["periodic_trace"] = (
        FamilyDiscoveryState(generation="2026-07-08T14:00:00Z")
    )
    f_state = self.manager._discovery_state.scans["periodic_trace"]
    with (
        patch("edge.spotter.src.manager.discovery.check_raw_socket_permission"),
        patch(
            "edge.spotter.src.manager.discovery.resolve_gateway_ip",
            return_value="192.168.1.10",
        ),
    ):
      # Interval 1: T0
      f_state.generation = "2026-07-08T14:00:00Z"
      self.manager._run_trace_capture_key(
          ("scans", "periodic_trace"), "bacnet", cfg
      )
      # Interval 2: scheduler advances generation to T0 + 300s
      f_state.generation = "2026-07-08T14:05:00Z"
      self.manager._run_trace_capture_key(
          ("scans", "periodic_trace"), "bacnet", cfg
      )

    eofs = [
        c[0][1]
        for c in self.mock_dispatcher.publish_upload.call_args_list
        if c[0][0] == "uploads/discovery/periodic_trace"
        and c[0][1].event_no < 0
    ]
    self.assertEqual(len(eofs), 2)
    self.assertEqual(eofs[0].generation, "2026-07-08T14:00:00Z")
    self.assertEqual(eofs[1].generation, "2026-07-08T14:05:00Z")
    self.assertEqual(f_state.generation, "2026-07-08T14:05:00Z")

  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_periodic_trace_retry_after_failure_advances_generation(
      self, mock_capture
  ):
    """Verifies periodic trace retry after level=500 failure uses a new generation."""
    mock_capture.side_effect = [
        RuntimeError("tcpdump transient error"),
        [b"\xd4\xc3\xb2\xa1" + b"\x03" * 20],
    ]
    cfg = FamilyDiscoveryConfig(
        generation="2026-07-08T14:00:00Z",
        family="bacnet",
        depth=Depth.trace,
        scan_interval_sec=300,
        scan_duration_sec=2,
        trace=TraceDiscoveryConfig(interface="eth0", max_bytes=100000),
    )
    self.manager._config = DiscoveryConfig(scans={"retry_trace": cfg})
    if self.manager._discovery_state.scans is None:
      self.manager._discovery_state.scans = {}
    self.manager._discovery_state.scans["retry_trace"] = FamilyDiscoveryState(
        generation="2026-07-08T14:00:00Z"
    )
    with (
        patch("edge.spotter.src.manager.discovery.check_raw_socket_permission"),
        patch(
            "edge.spotter.src.manager.discovery.resolve_gateway_ip",
            return_value="192.168.1.10",
        ),
    ):
      # Run 1 fails -> emits abort for 2026-07-08T14:00:00Z and leaves phase=stopped
      self.manager._run_trace_capture_key(("scans", "retry_trace"), "bacnet", cfg)
      self.assertEqual(
          self.manager._discovery_state.scans["retry_trace"].status.level, 500
      )
      self.assertEqual(
          self.manager._discovery_state.scans["retry_trace"].phase,
          DiscoveryPhase.stopped,
      )
      # Run 2 retries -> must advance generation instead of reusing failed slot
      self.manager._run_trace_capture_key(("scans", "retry_trace"), "bacnet", cfg)

    terminals = [
        c[0][1]
        for c in self.mock_dispatcher.publish_upload.call_args_list
        if c[0][0] == "uploads/discovery/retry_trace" and c[0][1].event_no < 0
    ]
    self.assertEqual(len(terminals), 2)
    self.assertEqual(terminals[0].generation, "2026-07-08T14:00:00Z")
    self.assertIsNotNone(terminals[0].status)
    self.assertNotEqual(terminals[1].generation, terminals[0].generation)
    self.assertIsNotNone(terminals[1].sha256)

  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_periodic_trace_consecutive_intra_interval_failures_monotonic(
      self, mock_capture
  ):
    """Verifies consecutive intra-interval failures never regress generation."""
    mock_capture.side_effect = [
        RuntimeError("fail 1"),
        RuntimeError("fail 2"),
        [b"\xd4\xc3\xb2\xa1" + b"\x04" * 20],
    ]
    now_dt = datetime.now(timezone.utc).replace(microsecond=0)
    t0_gen = (now_dt - timedelta(seconds=10)).strftime("%Y-%m-%dT%H:%M:%SZ")
    cfg = FamilyDiscoveryConfig(
        generation=t0_gen,
        family="bacnet",
        depth=Depth.trace,
        scan_interval_sec=300,
        scan_duration_sec=2,
        trace=TraceDiscoveryConfig(interface="eth0", max_bytes=100000),
    )
    self.manager._config = DiscoveryConfig(scans={"mono_trace": cfg})
    if self.manager._discovery_state.scans is None:
      self.manager._discovery_state.scans = {}
    self.manager._discovery_state.scans["mono_trace"] = FamilyDiscoveryState(
        generation=t0_gen
    )
    with (
        patch("edge.spotter.src.manager.discovery.check_raw_socket_permission"),
        patch(
            "edge.spotter.src.manager.discovery.resolve_gateway_ip",
            return_value="192.168.1.10",
        ),
    ):
      for _ in range(3):
        self.manager._run_trace_capture_key(("scans", "mono_trace"), "bacnet", cfg)

    terminals = [
        c[0][1]
        for c in self.mock_dispatcher.publish_upload.call_args_list
        if c[0][0] == "uploads/discovery/mono_trace" and c[0][1].event_no < 0
    ]
    self.assertEqual(len(terminals), 3)
    gens = [t.generation for t in terminals]
    self.assertLess(gens[0], gens[1])
    self.assertLess(gens[1], gens[2])
    self.assertIsNotNone(terminals[2].sha256)

  @patch(
      "edge.spotter.src.manager.discovery.resolve_gateway_ip",
      return_value="192.168.1.10",
  )
  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_eof_timeout_does_not_emit_conflicting_abort_and_backpressure_waits(
      self, mock_capture, unused_mock_gw
  ):
    """Verifies EOF timeout does not emit a second abort and chunk 8 sets wait=True."""
    # 8 full 32 KiB chunks -> chunk 8 triggers periodic backpressure wait=True
    mock_capture.return_value = [b"\xd4\xc3\xb2\xa1" + b"\xab" * (8 * 32 * 1024 - 4)]

    def _timeout_on_eof(_channel, msg, *_args, **_kwargs):
      if msg.event_no < 0:
        raise TimeoutError("EOF ack timeout")

    self.mock_dispatcher.publish_upload.side_effect = _timeout_on_eof
    fam_config = FamilyDiscoveryConfig(
        generation="2026-07-08T15:30:00Z",
        depth=Depth.trace,
        trace=TraceDiscoveryConfig(interface="eth0", max_bytes=300000),
        scan_duration_sec=2,
    )
    self.manager._discovery_state.families["ether"] = MagicMock()
    self.manager._run_trace_capture("ether", fam_config)

    calls = self.mock_dispatcher.publish_upload.call_args_list
    # 8 data chunks + 1 EOF attempt (NO conflicting abort emitted after EOF timeout)
    self.assertEqual(len(calls), 9)
    self.assertFalse(calls[6].kwargs.get("wait", False))  # chunk 7
    self.assertTrue(calls[7].kwargs.get("wait", False))   # chunk 8 backpressure
    self.assertEqual(calls[8][0][1].event_no, -9)         # EOF
    self.assertIsNotNone(calls[8][0][1].sha256)
    self.assertEqual(
        self.manager._discovery_state.families["ether"].status.level, 500
    )

  def test_load_config_reads_mqtt_configs_dir_fallback(self):
    """Verifies load_config merges overlays from mqtt.configs_dir."""
    with tempfile.TemporaryDirectory() as tmpdir:
      extra_dir = os.path.join(tmpdir, "extra.d")
      os.makedirs(extra_dir, exist_ok=True)
      with open(os.path.join(extra_dir, "01_overlay.json"), "w", encoding="utf-8") as f:
        json.dump({"udmi": {"discovery": {"mode": "capture_only"}}}, f)
      cfg_path = os.path.join(tmpdir, "config.json")
      with open(cfg_path, "w", encoding="utf-8") as f:
        json.dump({"mqtt": {"configs_dir": extra_dir, "device_id": "DEV-1"}}, f)

      merged = load_config(cfg_path)
      self.assertEqual(merged["udmi"]["discovery"]["mode"], "capture_only")
      self.assertEqual(merged["mqtt"]["device_id"], "DEV-1")

      # Truthy non-dict mqtt value must not raise AttributeError
      bad_mqtt_path = os.path.join(tmpdir, "bad_mqtt.json")
      with open(bad_mqtt_path, "w", encoding="utf-8") as f:
        json.dump({"mqtt": "not-a-dict"}, f)
      self.assertEqual(load_config(bad_mqtt_path), {"mqtt": "not-a-dict"})

  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_trace_allowed_without_registered_provider_and_capture_only_mode(
      self, mock_capture
  ):
    """Verifies trace runs when bacnet provider is absent and capture_only blocks non-trace."""
    mock_capture.return_value = [b"\xd4\xc3\xb2\xa1" + b"\x00" * 20]
    self.assertEqual(
        SpotterDiscoveryManager(discovery_mode=None).discovery_mode, "full"
    )
    for bad_mode in ("bogus", "", "   ", 123):
      with self.assertRaises(ValueError):
        SpotterDiscoveryManager(discovery_mode=bad_mode)

    mgr = SpotterDiscoveryManager(discovery_mode="capture_only")
    mgr.set_device_context(self.mock_device, self.mock_dispatcher)
    # LocalnetManager with NO bacnet provider registered (bacnet: false)
    empty_localnet = MagicMock()
    empty_localnet.get_provider.return_value = None
    self.mock_device.get_manager.return_value = empty_localnet

    # 1. Non-trace scan is rejected with status 500 in capture_only mode
    non_trace_cfg = FamilyDiscoveryConfig(
        generation="2026-07-08T15:00:00Z",
        family="bacnet",
        depth=Depth.entries,
    )
    mgr.handle_config(
        Config(discovery=DiscoveryConfig(scans={"active_scan": non_trace_cfg}))
    )
    mgr._trigger_scan_key(("scans", "active_scan"), "bacnet", non_trace_cfg)
    self.assertEqual(mgr._discovery_state.scans["active_scan"].status.level, 500)
    self.assertIn(
        "capture_only",
        mgr._discovery_state.scans["active_scan"].status.message,
    )

    # 2. depth: "trace" via _trigger_scan_key respects _EXCLUSIVE_FAMILIES lock
    # and runs cleanly even with NO bacnet provider registered
    trace_done = threading.Event()

    def _capture_and_signal(**_kwargs):
      trace_done.set()
      return iter([b"\xd4\xc3\xb2\xa1" + b"\x00" * 20])

    mock_capture.side_effect = _capture_and_signal
    trace_cfg = FamilyDiscoveryConfig(
        generation="2026-07-08T15:01:00Z",
        family="bacnet",
        depth=Depth.trace,
        scan_duration_sec=2,
        trace=TraceDiscoveryConfig(interface="eth0", max_bytes=100000),
    )
    mgr.handle_config(
        Config(discovery=DiscoveryConfig(scans={"trace_only": trace_cfg}))
    )
    # While bacnet family lock is held, _trigger_scan_key defers (does not run)
    fam_lock = mgr._get_family_lock("bacnet")
    with fam_lock:
      mgr._trigger_scan_key(("scans", "trace_only"), "bacnet", trace_cfg)
    mock_capture.assert_not_called()

    # Once lock is released, _trigger_scan_key launches trace without provider
    with (
        patch("edge.spotter.src.manager.discovery.check_raw_socket_permission"),
        patch(
            "edge.spotter.src.manager.discovery.resolve_gateway_ip",
            return_value="192.168.1.10",
        ),
    ):
      mgr._trigger_scan_key(("scans", "trace_only"), "bacnet", trace_cfg)
      self.assertTrue(trace_done.wait(timeout=2.0))
      deadline = time.time() + 2.0
      while (
          mgr._discovery_state.scans["trace_only"].status.level != 200
          or mgr._discovery_state.scans["trace_only"].phase
          != DiscoveryPhase.stopped
      ) and time.time() < deadline:
        time.sleep(0.01)
    mock_capture.assert_called_once()
    self.assertEqual(mgr._discovery_state.scans["trace_only"].status.level, 200)

  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_removing_family_in_handle_config_stops_active_family_trace(
      self, mock_capture
  ):
    """Verifies removing config.discovery.families.<fam> stops active trace."""
    started = threading.Event()
    stopped = threading.Event()

    def _blocking_capture(**kwargs):
      started.set()
      kwargs["stop_event"].wait(timeout=5.0)
      stopped.set()
      return iter([b"\xd4\xc3\xb2\xa1" + b"\x00" * 20])

    mock_capture.side_effect = _blocking_capture
    trace_cfg = FamilyDiscoveryConfig(
        generation="2026-07-08T15:05:00Z",
        depth=Depth.trace,
        scan_duration_sec=10,
        trace=TraceDiscoveryConfig(interface="eth0", max_bytes=100000),
    )
    self.manager.handle_config(
        Config(discovery=DiscoveryConfig(families={"bacnet": trace_cfg}))
    )
    with (
        patch("edge.spotter.src.manager.discovery.check_raw_socket_permission"),
        patch(
            "edge.spotter.src.manager.discovery.resolve_gateway_ip",
            return_value="192.168.1.10",
        ),
    ):
      t = threading.Thread(
          target=self.manager._run_trace_capture_key,
          args=(("families", "bacnet"), "bacnet", trace_cfg),
      )
      t.start()
      self.assertTrue(started.wait(timeout=2.0))
      # Remove families.bacnet from config: stops trace and clears state
      self.manager.handle_config(Config(discovery=DiscoveryConfig(families={})))
      self.assertTrue(stopped.wait(timeout=2.0))
      t.join(timeout=2.0)
      self.assertNotIn("bacnet", self.manager._discovery_state.families or {})
      # Re-adding families.bacnet must schedule cleanly (not wedged active)
      self.manager.handle_config(
          Config(discovery=DiscoveryConfig(families={"bacnet": trace_cfg}))
      )
      readded = self.manager._discovery_state.families["bacnet"]
      self.assertFalse(getattr(readded, "active", False))
      self.assertEqual(readded.phase, DiscoveryPhase.pending)
      self.assertTrue(
          self.manager._should_scan_key(("families", "bacnet"), trace_cfg)
      )

  def test_preflight_trace_validation_rejects_bool_and_avoids_active_flap(self):
    """Verifies invalid trace config fails to stopped(500) without active flap."""
    phases_seen = []
    self.mock_device.trigger_state_update.side_effect = (
        lambda immediate=False: phases_seen.append(
            self.manager._discovery_state.scans["bad_bool"].phase
        )
    )
    bad_cfg = FamilyDiscoveryConfig(
        generation="2026-07-08T15:10:00Z",
        family="ether",
        depth=Depth.trace,
        scan_duration_sec=True,  # bool must be rejected
        trace=TraceDiscoveryConfig(interface="eth0", max_bytes=1000),
    )
    self.manager._config = DiscoveryConfig(scans={"bad_bool": bad_cfg})
    self.manager._run_trace_capture_key(
        ("scans", "bad_bool"), "ether", bad_cfg
    )
    self.assertNotIn(DiscoveryPhase.active, phases_seen)
    self.assertEqual(
        self.manager._discovery_state.scans["bad_bool"].status.level, 500
    )

  @patch("edge.spotter.src.manager.discovery.check_safety_circuit_breaker")
  def test_run_scan_circuit_breaker_throttles_execution(self, mock_cb):
    """Verifies scan throttling when memory safety circuit breaker trips."""
    mock_cb.return_value = True
    mock_provider = MagicMock()
    self.manager._active_providers.append(mock_provider)

    self.manager._run_scan("bacnet", mock_provider)

    mock_provider.start_scan.assert_not_called()
    self.assertNotIn(mock_provider, self.manager._active_providers)

    f_state = self.manager._discovery_state.families["bacnet"]
    self.assertFalse(f_state.active)
    self.assertEqual(f_state.phase, DiscoveryPhase.stopped)
    self.assertEqual(f_state.status.level, 400)
    self.assertIn(
        "Scan throttled by safety circuit breaker", f_state.status.message
    )

  @patch("edge.spotter.src.manager.discovery.check_safety_circuit_breaker")
  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_run_trace_capture_circuit_breaker_throttles(
      self, mock_capture, mock_cb
  ):
    """Verifies trace capture throttling when circuit breaker trips."""
    mock_cb.return_value = True
    fam_config = FamilyDiscoveryConfig(
        generation="gen-trace", depth=Depth.trace, scan_duration_sec=5
    )

    self.manager._run_trace_capture("bacnet", fam_config)

    mock_capture.assert_not_called()
    f_state = self.manager._discovery_state.families["bacnet"]
    self.assertFalse(f_state.active)
    self.assertEqual(f_state.phase, DiscoveryPhase.stopped)
    self.assertEqual(f_state.status.level, 400)
    self.assertIn("throttled by safety circuit breaker", f_state.status.message)

  @patch(
      "edge.spotter.src.manager.discovery.resolve_gateway_ip",
      return_value="192.168.1.10",
  )
  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_run_trace_chunk_publish_failure_reports_500_and_aborts(
      self, mock_capture, unused_mock_gw
  ):
    """Verifies chunk publish failure fails trace with status 500 instead of 200."""
    mock_capture.return_value = [b"\xd4\xc3\xb2\xa1" + b"\x00" * 20]
    calls = []

    def _fail_first_upload(channel, msg, *_args, **kwargs):
      calls.append((channel, msg, kwargs))
      if msg.event_no > 0:
        raise RuntimeError("MQTT publish failed rc=4")

    self.mock_dispatcher.publish_upload.side_effect = _fail_first_upload
    fam_config = FamilyDiscoveryConfig(
        generation="2026-07-08T15:20:00Z",
        depth=Depth.trace,
        trace=TraceDiscoveryConfig(interface="eth0", max_bytes=100000),
        scan_duration_sec=2,
    )
    self.manager._discovery_state.families["ether"] = MagicMock()
    self.manager._run_trace_capture("ether", fam_config)

    f_state = self.manager._discovery_state.families["ether"]
    self.assertEqual(f_state.phase, DiscoveryPhase.stopped)
    self.assertEqual(f_state.status.level, 500)
    self.assertIn("rc=4", f_state.status.message)
    self.assertEqual(len(calls), 2)
    self.assertEqual(calls[1][1].event_no, -2)
    self.assertEqual(calls[1][1].status.level, 500)
    self.assertTrue(calls[1][2].get("wait"))

  @patch(
      "edge.spotter.src.manager.discovery.resolve_gateway_ip",
      return_value="192.168.1.10",
  )
  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_run_trace_zero_chunk_cb_sets_state_400_and_abort_500(
      self, mock_capture, unused_mock_gw
  ):
    """Verifies 0-chunk CB stop sets upload abort=500 and state status=400."""

    def _trip_cb(**kwargs):
      kwargs["circuit_breaker_flag"].append(True)
      return iter([])

    mock_capture.side_effect = _trip_cb
    fam_config = FamilyDiscoveryConfig(
        generation="2026-07-08T15:25:00Z",
        depth=Depth.trace,
        trace=TraceDiscoveryConfig(interface="eth0", max_bytes=100000),
        scan_duration_sec=2,
    )
    self.manager._discovery_state.families["ether"] = MagicMock()
    self.manager._run_trace_capture("ether", fam_config)

    f_state = self.manager._discovery_state.families["ether"]
    self.assertEqual(f_state.phase, DiscoveryPhase.stopped)
    self.assertEqual(f_state.status.level, 400)
    upload_calls = self.mock_dispatcher.publish_upload.call_args_list
    self.assertEqual(len(upload_calls), 1)
    self.assertEqual(upload_calls[0][0][1].event_no, -1)
    self.assertEqual(upload_calls[0][0][1].status.level, 500)
    self.assertTrue(upload_calls[0].kwargs.get("wait"))

    # If the early abort publish times out, it must not double-publish a second abort
    self.mock_dispatcher.publish_upload.reset_mock()
    self.mock_dispatcher.publish_upload.side_effect = TimeoutError("ack timeout")
    self.manager._run_trace_capture("ether", fam_config)
    self.assertEqual(self.mock_dispatcher.publish_upload.call_count, 1)
    self.assertEqual(
        self.manager._discovery_state.families["ether"].status.level, 400
    )

  def test_reconcile_skips_active_runs_and_family_removal_clears_last_scan_time(
      self,
  ):
    """Verifies active_runs guard during pre-flight and _last_scan_times cleanup."""
    scan_key = ("scans", "preflight_trace")
    self.manager._active_runs[scan_key] = (object(), None)
    f_state = self.manager._get_or_create_state(scan_key)
    f_state.active = False
    f_state.phase = DiscoveryPhase.pending
    f_state.generation = "2026-07-08T14:00:00Z"

    new_cfg = FamilyDiscoveryConfig(
        generation="2026-07-08T15:00:00Z",
        family="bacnet",
        depth=Depth.trace,
    )
    changed = self.manager._reconcile_scan_entry(
        scan_key, new_cfg, datetime.now(timezone.utc)
    )
    self.assertFalse(changed)
    self.assertEqual(f_state.generation, "2026-07-08T14:00:00Z")

    # Removing a family must clear both _last_scan_times_by_key and _last_scan_times
    self.manager._set_last_scan_time(("families", "ether"), 12345.0)
    self.manager._get_or_create_state(("families", "ether"))
    self.manager.handle_config(Config(discovery=DiscoveryConfig(families={})))
    self.assertNotIn(("families", "ether"), self.manager._last_scan_times_by_key)
    self.assertNotIn("ether", self.manager._last_scan_times)

  @patch("edge.spotter.src.agent.wait_for_broker_readiness", return_value=True)
  @patch("edge.spotter.src.agent.build_bacnet_provider")
  @patch("edge.spotter.src.agent.LocalnetManager")
  @patch("edge.spotter.src.agent.create_device")
  @patch("edge.spotter.src.agent.load_config")
  def test_agent_main_capture_only_skips_active_provider_registration(
      self, mock_load_config, mock_create_device, mock_localnet_cls,
      mock_build_bacnet, unused_mock_broker
  ):
    """Verifies capture_only mode registers no active providers by default."""
    mock_load_config.return_value = {
        "mqtt": {"device_id": "SPOTTER-1"},
        "udmi": {"discovery": {"mode": "capture_only"}},
    }
    mock_device = MagicMock()
    mock_create_device.return_value = mock_device
    mock_localnet = MagicMock()
    mock_localnet_cls.return_value = mock_localnet

    with (
        patch("sys.argv", ["agent.py", "--config", "dummy.json"]),
        patch("edge.spotter.src.agent.signal.signal"),
        patch("edge.spotter.src.agent.enable_non_null_serialization"),
        patch("edge.spotter.src.agent.logging.basicConfig"),
    ):
      from edge.spotter.src.agent import main as agent_main  # pylint: disable=import-outside-toplevel

      agent_main()

    mock_build_bacnet.assert_not_called()
    mock_localnet.register_provider.assert_not_called()

  def test_handle_config_marks_new_generation_as_pending(self):
    """Verifies new generation in discovery config marks phase as pending."""
    fam_cfg = FamilyDiscoveryConfig(
        generation="2026-09-14T13:00:00Z",
        depth=Depth.system,
    )
    config = Config(discovery=DiscoveryConfig(families={"bacnet": fam_cfg}))

    self.manager.handle_config(config)

    f_state = self.manager._discovery_state.families.get("bacnet")
    self.assertIsNotNone(f_state)
    self.assertEqual(f_state.phase, DiscoveryPhase.pending)
    self.assertEqual(f_state.generation, "2026-09-14T13:00:00Z")
    self.mock_device.trigger_state_update.assert_called()

  def test_update_family_state_transitions_active_and_stopped(self):
    """Verifies that _update_family_state transitions active/stopped phases."""
    self.manager._update_family_state("bacnet", True)
    f_state = self.manager._discovery_state.families.get("bacnet")
    self.assertEqual(f_state.phase, DiscoveryPhase.active)

    self.manager._update_family_state("bacnet", False)
    self.assertEqual(f_state.phase, DiscoveryPhase.stopped)

  def test_future_generation_held_in_pending_phase(self):
    """Verifies that future generation timestamps hold in pending phase."""
    future_time = datetime.now(timezone.utc) + timedelta(hours=2)
    future_gen_str = future_time.strftime("%Y-%m-%dT%H:%M:%SZ")
    fam_cfg = FamilyDiscoveryConfig(
        generation=future_gen_str,
        depth=Depth.system,
    )
    self.manager._config = DiscoveryConfig(families={"bacnet": fam_cfg})

    # _should_scan must return False because generation is in the future
    self.assertFalse(self.manager._should_scan("bacnet", fam_cfg))
    f_state = self.manager._discovery_state.families.get("bacnet")
    self.assertIsNotNone(f_state)
    self.assertEqual(f_state.phase, DiscoveryPhase.pending)
    self.assertEqual(f_state.generation, future_gen_str)

  def test_past_generation_triggers_when_due(self):
    """Verifies that past/due generation timestamps trigger scanning."""
    past_time = datetime.now(timezone.utc) - timedelta(seconds=10)
    past_gen_str = past_time.strftime("%Y-%m-%dT%H:%M:%SZ")
    fam_cfg = FamilyDiscoveryConfig(
        generation=past_gen_str,
        depth=Depth.system,
    )
    self.manager._config = DiscoveryConfig(families={"bacnet": fam_cfg})

    self.assertTrue(self.manager._should_scan("bacnet", fam_cfg))

  def test_trace_generation_triggers_when_due(self):
    """Verifies that trace capture triggers when due after config update."""
    past_time = datetime.now(timezone.utc) - timedelta(seconds=10)
    past_gen_str = past_time.strftime("%Y-%m-%dT%H:%M:%SZ")
    fam_cfg = FamilyDiscoveryConfig(
        generation=past_gen_str,
        depth=Depth.trace,
        scan_duration_sec=4,
    )
    config = Config(discovery=DiscoveryConfig(families={"ether": fam_cfg}))
    self.manager.handle_config(config)

    # After handle_config, the scan is pending and due, so _should_scan is True
    self.assertTrue(self.manager._should_scan("ether", fam_cfg))

    # Once the scan runs and stops, it should not trigger again
    f_state = self.manager._discovery_state.families.get("ether")
    self.assertIsNotNone(f_state)
    f_state.phase = DiscoveryPhase.stopped
    self.assertFalse(self.manager._should_scan("ether", fam_cfg))

  def test_recurring_interval_advances_generation_and_pending(self):
    """Verifies recurring interval advances generation and marks pending."""
    fam_cfg = FamilyDiscoveryConfig(
        generation="2026-09-14T10:00:00Z",
        scan_interval_sec=300,
        depth=Depth.system,
    )
    self.manager._config = DiscoveryConfig(families={"bacnet": fam_cfg})
    f_state = FamilyDiscoveryState(
        generation="2026-09-14T10:00:00Z",
        phase=DiscoveryPhase.active,
    )
    self.manager._discovery_state.families["bacnet"] = f_state

    # When scan finishes, _update_family_state advances generation by 300s
    self.manager._update_family_state("bacnet", False)

    self.assertFalse(f_state.active)
    self.assertEqual(f_state.phase, DiscoveryPhase.pending)
    self.assertEqual(f_state.generation, "2026-09-14T10:05:00Z")
    self.assertEqual(f_state.active_count, 0)

  def test_active_count_increments_on_scan_results(self):
    """Verifies active_count dynamically tracks discovered devices in state."""
    f_state = FamilyDiscoveryState(
        generation="2026-09-14T10:00:00Z",
        phase=DiscoveryPhase.active,
        active_count=0,
    )
    self.manager._discovery_state.families["bacnet"] = f_state

    # Start marker (event_no: 0) should not increment active_count
    start_evt = DiscoveryEvents(family="bacnet", event_no=0)
    self.manager._handle_scan_result("self", start_evt)
    self.assertEqual(f_state.active_count, 0)

    evt1 = DiscoveryEvents(family="bacnet", addr="dev-1")
    self.manager._handle_scan_result("dev-1", evt1)
    self.assertEqual(f_state.active_count, 1)

    evt2 = DiscoveryEvents(family="bacnet", addr="dev-2", event_no=2)
    self.manager._handle_scan_result("dev-2", evt2)
    self.assertEqual(f_state.active_count, 2)

    # Finish marker (event_no: -3) should not increment active_count
    finish_evt = DiscoveryEvents(family="bacnet", event_no=-3)
    self.manager._handle_scan_result("self", finish_evt)
    self.assertEqual(f_state.active_count, 2)

  def test_provider_exception_propagates_status_500_and_stopped(self):
    """Verifies provider exceptions set status level 500 and stopped phase."""
    mock_provider = MagicMock()
    mock_provider.start_scan.side_effect = RuntimeError("BACnet socket failure")
    self.manager._active_providers.append(mock_provider)

    fam_cfg = FamilyDiscoveryConfig(
        generation="2026-09-14T10:00:00Z", depth=Depth.system
    )
    self.manager._config = DiscoveryConfig(families={"bacnet": fam_cfg})

    self.manager._run_scan("bacnet", mock_provider)

    f_state = self.manager._discovery_state.families.get("bacnet")
    self.assertIsNotNone(f_state)
    self.assertFalse(f_state.active)
    self.assertEqual(f_state.phase, DiscoveryPhase.stopped)
    self.assertIsNotNone(f_state.status)
    self.assertEqual(f_state.status.level, 500)
    self.assertEqual(f_state.status.category, "discovery.error")
    self.assertIn("BACnet socket failure", f_state.status.message)

  def test_build_bacnet_provider_forwards_device_id(self):
    """Verifies configured bacnet.device_id forwards to BacnetFamilyProvider."""
    provider = build_bacnet_provider({
        "bacnet": {"ip": "10.0.0.10", "port": 47809, "device_id": 291842}
    })
    self.assertEqual(provider.bacnet_ip, "10.0.0.10")
    self.assertEqual(provider.bacnet_port, 47809)
    self.assertEqual(provider.bacnet_device_id, 291842)

    default_provider = build_bacnet_provider({"bacnet": {"device_id": 4194303}})
    self.assertEqual(default_provider.bacnet_device_id, 4194300)

    bool_provider = build_bacnet_provider({"bacnet": {"device_id": True}})
    self.assertEqual(bool_provider.bacnet_device_id, 4194300)

    unicode_provider = build_bacnet_provider({"bacnet": {"device_id": "²"}})
    self.assertEqual(unicode_provider.bacnet_device_id, 4194300)

  def test_non_null_serialization_omits_none_preserves_falsy(self):
    """Omits None dict entries while preserving lists, 0, and False."""
    cleaned = strip_none_fields({
        "a": None,
        "b": 0,
        "c": False,
        "d": "",
        "nested": {"x": None, "y": []},
        "items": [1, None, {"z": None, "k": 0}],
    })
    self.assertEqual(
        cleaned,
        {
            "b": 0,
            "c": False,
            "d": "",
            "nested": {"y": []},
            "items": [1, None, {"k": 0}],
        },
    )

    orig_to_json = DataModel.to_json
    had_flag = hasattr(DataModel, "_spotter_non_null_patched")
    orig_flag = getattr(DataModel, "_spotter_non_null_patched", False)
    try:
      enable_non_null_serialization()
      state_payload = json.loads(
          State(
              timestamp="2026-01-01T00:00:00Z",
              version="1.5.1",
              system=SystemState(serial_no="NA"),
          ).to_json()
      )
      self.assertEqual(
          state_payload,
          {
              "timestamp": "2026-01-01T00:00:00Z",
              "version": "1.5.1",
              "system": {"serial_no": "NA"},
          },
      )
      event_payload = json.loads(
          DiscoveryEvents(
              timestamp="2026-01-01T00:00:00Z",
              event_no=0,
          ).to_json()
      )
      self.assertEqual(
          event_payload,
          {
              "timestamp": "2026-01-01T00:00:00Z",
              "event_no": 0,
          },
      )
    finally:
      DataModel.to_json = orig_to_json
      if had_flag:
        setattr(DataModel, "_spotter_non_null_patched", orig_flag)
      elif hasattr(DataModel, "_spotter_non_null_patched"):
        delattr(DataModel, "_spotter_non_null_patched")


class TestInstalledVersionAndPublicKeyWiring(unittest.TestCase):
  """Tests installed version discovery and agent.main wiring."""

  def setUp(self):
    # pylint: disable=consider-using-with
    self.test_dir = tempfile.TemporaryDirectory()

  def tearDown(self):
    self.test_dir.cleanup()

  def test_get_installed_version_strips_and_falls_back(self):
    """Reads first non-blank version file and defaults to 'unknown'."""
    missing = os.path.join(self.test_dir.name, "missing.txt")
    blank = os.path.join(self.test_dir.name, "blank.txt")
    valid = os.path.join(self.test_dir.name, "installed_version.txt")
    with open(blank, "w", encoding="utf-8") as f:
      f.write("  \n\t ")
    with open(valid, "w", encoding="utf-8") as f:
      f.write(" 20261222_abc1234\n")

    self.assertEqual(get_installed_version([valid]), "20261222_abc1234")
    self.assertEqual(
        get_installed_version([missing, blank, valid]), "20261222_abc1234"
    )
    self.assertEqual(get_installed_version([missing, blank]), "unknown")
    self.assertEqual(get_installed_version([]), "unknown")

    unreadable_dir = os.path.join(self.test_dir.name, "ver_dir")
    os.mkdir(unreadable_dir)
    bad_utf8 = os.path.join(self.test_dir.name, "bad_utf8.txt")
    with open(bad_utf8, "wb") as f:
      f.write(b"\xff\xfe")
    oversized = os.path.join(self.test_dir.name, "oversized.txt")
    with open(oversized, "wb") as f:
      f.write(b"v" * 1025)
    exact = os.path.join(self.test_dir.name, "exact.txt")
    with open(exact, "wb") as f:
      f.write(b"v" * 1024)

    self.assertEqual(
        get_installed_version([unreadable_dir, bad_utf8, oversized]), "unknown"
    )
    self.assertEqual(
        get_installed_version([unreadable_dir, bad_utf8, oversized, valid]),
        "20261222_abc1234",
    )
    self.assertEqual(get_installed_version([exact]), "v" * 1024)

  def test_get_installed_version_default_paths_and_cwd_independence(self):
    """Uses agent dir before parent dir and ignores current working dir."""
    pkg_dir = os.path.join(self.test_dir.name, "pkg")
    src_dir = os.path.join(pkg_dir, "src")
    other_cwd = os.path.join(self.test_dir.name, "other_cwd")
    os.makedirs(src_dir)
    os.makedirs(other_cwd)
    fake_agent = os.path.join(src_dir, "agent.py")
    with open(fake_agent, "w", encoding="utf-8") as f:
      f.write("")
    with open(
        os.path.join(other_cwd, "installed_version.txt"), "w", encoding="utf-8"
    ) as f:
      f.write("wrong-cwd-version\n")

    parent_ver = os.path.join(pkg_dir, "installed_version.txt")
    src_ver = os.path.join(src_dir, "installed_version.txt")
    orig_cwd = os.getcwd()
    try:
      os.chdir(other_cwd)
      with patch("edge.spotter.src.agent.__file__", fake_agent):
        self.assertEqual(get_installed_version(), "unknown")
        with open(parent_ver, "w", encoding="utf-8") as f:
          f.write("20261222_parent1\n")
        self.assertEqual(get_installed_version(), "20261222_parent1")
        with open(src_ver, "w", encoding="utf-8") as f:
          f.write("20261222_srcwin1\n")
        self.assertEqual(get_installed_version(), "20261222_srcwin1")
    finally:
      os.chdir(orig_cwd)

  def test_main_sets_software_version_and_resolves_public_key_file(self):
    """Populates software.version and resolves relative/remapped public keys."""
    import paho.mqtt.client as paho_mqtt  # pylint: disable=import-outside-toplevel
    from edge.spotter.src.agent import main as agent_main  # pylint: disable=import-outside-toplevel

    keys_dir = os.path.join(self.test_dir.name, "keys")
    os.mkdir(keys_dir)
    pub_key_pem = (
        "-----BEGIN PUBLIC KEY-----\nTESTKEYDATA\n-----END PUBLIC KEY-----\n"
    )
    with open(
        os.path.join(keys_dir, "rsa_public.pem"), "w", encoding="utf-8"
    ) as f:
      f.write(pub_key_pem)
    with open(
        os.path.join(keys_dir, "rsa_private.pem"), "w", encoding="utf-8"
    ) as f:
      f.write("PRIVATE_SECRET_DO_NOT_LOG\n")

    config_path = os.path.join(self.test_dir.name, "config.json")
    missing_host_pub = os.path.join(
        self.test_dir.name, "nonexistent_host", "configs", "keys",
        "rsa_public.pem",
    )
    for configured_pub in (
        "keys/rsa_public.pem",
        missing_host_pub,
    ):
      with self.subTest(public_key_file=configured_pub):
        config = {
            "mqtt": {
                "registry_id": "US-TST-1",
                "device_id": "DSN-1",
                "key_file": "keys/rsa_private.pem",
                "public_key_file": configured_pub,
            },
            "udmi": {"discovery": {"mode": "capture_only"}},
        }
        with open(config_path, "w", encoding="utf-8") as f:
          json.dump(config, f)

        registered_disconnect = {}

        class _FakeClient:

          def __init__(self, target):
            self._target = target

          def set_on_disconnect_handler(self, handler):
            self._target["handler"] = handler

        mock_device = MagicMock()
        mock_device.dispatcher.client = _FakeClient(registered_disconnect)
        captured_managers = {}

        class _FakeFactory:

          def __init__(self, target, device):
            self._target = target
            self._device = device

          def __call__(self, unused_endpoint, managers, **_kwargs):
            self._target["list"] = managers
            return self._device

        with (
            patch("sys.argv", ["agent.py", "--config_file", config_path]),
            patch("edge.spotter.src.agent.signal.signal"),
            patch("edge.spotter.src.agent.enable_non_null_serialization"),
            patch("edge.spotter.src.agent.logging.basicConfig"),
            patch("edge.spotter.src.agent.logging.FileHandler"),
            patch(
                "edge.spotter.src.agent.wait_for_broker_readiness",
                return_value=True,
            ),
            patch(
                "edge.spotter.src.agent.get_host_os_info",
                return_value={"PRETTY_NAME": "Debian 12", "VERSION_ID": "12"},
            ),
            patch(
                "edge.spotter.src.agent.get_installed_version",
                return_value="20261222_abc1234",
            ),
            patch(
                "edge.spotter.src.agent.create_device",
                side_effect=_FakeFactory(captured_managers, mock_device),
            ),
        ):
          agent_main()

        sys_mgr = next(
            m
            for m in captured_managers["list"]
            if isinstance(m, SpotterSystemManager)
        )
        self.assertEqual(
            sys_mgr.system_state.software,
            {
                "os": "Debian 12",
                "os_version": "12",
                "version": "20261222_abc1234",
            },
        )
        self.assertIn("handler", registered_disconnect)
        with self.assertLogs("mqtt", level="WARNING") as captured:
          registered_disconnect["handler"](paho_mqtt.MQTT_ERR_CONN_REFUSED)
        msg = captured.records[0].getMessage()
        self.assertIn("US-TST-1/DSN-1 not authenticated.", msg)
        self.assertIn("TESTKEYDATA", msg)
        self.assertNotIn("PRIVATE_SECRET_DO_NOT_LOG", msg)

    for omitted_pub in (None, "", "   ", 123, True, ["a"]):
      with self.subTest(omitted_public_key_file=omitted_pub):
        mqtt_cfg = {"registry_id": "US-TST-1", "device_id": "DSN-1"}
        if omitted_pub is not None:
          mqtt_cfg["public_key_file"] = omitted_pub
        with open(config_path, "w", encoding="utf-8") as f:
          json.dump(
              {
                  "mqtt": mqtt_cfg,
                  "udmi": {"discovery": {"mode": "capture_only"}},
              },
              f,
          )
        mock_device = MagicMock()
        with (
            patch("sys.argv", ["agent.py", "--config_file", config_path]),
            patch("edge.spotter.src.agent.signal.signal"),
            patch("edge.spotter.src.agent.enable_non_null_serialization"),
            patch("edge.spotter.src.agent.logging.basicConfig"),
            patch("edge.spotter.src.agent.logging.FileHandler"),
            patch(
                "edge.spotter.src.agent.wait_for_broker_readiness",
                return_value=True,
            ),
            patch(
                "edge.spotter.src.agent.create_device",
                return_value=mock_device,
            ),
        ):
          agent_main()
        mock_client = mock_device.dispatcher.client
        mock_client.set_on_disconnect_handler.assert_not_called()

    for nul_pub in ("bad\x00.pem", "/nonexistent/bad\x00.pem"):
      with self.subTest(nul_public_key_file=nul_pub):
        with open(config_path, "w", encoding="utf-8") as f:
          json.dump(
              {
                  "mqtt": {
                      "registry_id": "US-TST-1",
                      "device_id": "DSN-1",
                      "public_key_file": nul_pub,
                  },
                  "udmi": {"discovery": {"mode": "capture_only"}},
              },
              f,
          )
        mock_device = MagicMock()
        registered = {}

        class _CaptureClient:

          def __init__(self, target):
            self._target = target

          def set_on_disconnect_handler(self, handler):
            self._target["handler"] = handler

        mock_device.dispatcher.client = _CaptureClient(registered)
        with (
            patch("sys.argv", ["agent.py", "--config_file", config_path]),
            patch("edge.spotter.src.agent.signal.signal"),
            patch("edge.spotter.src.agent.enable_non_null_serialization"),
            patch("edge.spotter.src.agent.logging.basicConfig"),
            patch("edge.spotter.src.agent.logging.FileHandler"),
            patch(
                "edge.spotter.src.agent.wait_for_broker_readiness",
                return_value=True,
            ),
            patch(
                "edge.spotter.src.agent.create_device",
                return_value=mock_device,
            ),
        ):
          agent_main()
        with self.assertLogs("mqtt", level="WARNING") as captured:
          registered["handler"](paho_mqtt.MQTT_ERR_CONN_REFUSED)
        msg = captured.records[0].getMessage()
        self.assertNotIn("\x00", msg)
        self.assertIn("\\x00", msg)

  def _run_main_and_get_system_manager(self, config_path, extra_argv):
    from edge.spotter.src.agent import main as agent_main  # pylint: disable=import-outside-toplevel

    captured_managers = []
    mock_device = MagicMock()

    def fake_create_device(unused_endpoint, managers, **_kwargs):
      captured_managers.extend(managers)
      return mock_device

    argv = ["agent.py", "--config_file", config_path, *extra_argv]
    with (
        patch("sys.argv", argv),
        patch("edge.spotter.src.agent.signal.signal"),
        patch("edge.spotter.src.agent.enable_non_null_serialization"),
        patch("edge.spotter.src.agent.logging.basicConfig"),
        patch("edge.spotter.src.agent.logging.FileHandler"),
        patch(
            "edge.spotter.src.agent.wait_for_broker_readiness",
            return_value=True,
        ),
        patch(
            "edge.spotter.src.agent.create_device",
            side_effect=fake_create_device,
        ),
    ):
      agent_main()
    return next(
        m for m in captured_managers if isinstance(m, SpotterSystemManager)
    )

  def test_main_populates_system_serial_no(self):
    """Populates state.system.serial_no from --serial_no with 'NA' fallback."""
    config_path = os.path.join(self.test_dir.name, "serial_config.json")
    with open(config_path, "w", encoding="utf-8") as f:
      json.dump(
          {
              "mqtt": {"registry_id": "US-TST-1", "device_id": "DSN-1"},
              "udmi": {"discovery": {"mode": "capture_only"}},
          },
          f,
      )

    cases = (
        ([], "NA"),
        (["--serial_no", "SN-12345"], "SN-12345"),
        (["--serial_no", "  SN-12345  "], "SN-12345"),
        (["--serial_no", ""], "NA"),
        (["--serial_no", "   "], "NA"),
    )
    for extra_argv, expected in cases:
      with self.subTest(extra_argv=extra_argv):
        sys_mgr = self._run_main_and_get_system_manager(config_path, extra_argv)
        self.assertIsInstance(sys_mgr.system_state.serial_no, str)
        self.assertEqual(sys_mgr.system_state.serial_no, expected)
        state = State(version="1.5.7")
        sys_mgr.update_state(state)
        payload = strip_none_fields(json.loads(state.to_json()))
        self.assertEqual(payload["system"]["serial_no"], expected)


if __name__ == "__main__":
  unittest.main()



