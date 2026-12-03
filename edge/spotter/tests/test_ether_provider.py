#!/usr/bin/env python3
"""Unit tests for Spotter EtherFamilyProvider Discovery Node (#1449) parity."""

import os
import signal
import subprocess
import unittest
from unittest.mock import MagicMock, patch

from edge.spotter.src.providers.ether import (
    EtherFamilyProvider,
    _expand_ping_targets,
    _signal_process_group,
    _validate_nmap_targets,
    parse_nmap_xml,
)
from udmi.schema import FamilyDiscoveryConfig
from udmi.schema.common import Depth

SAMPLE_NMAP_XML = """<?xml version="1.0"?>
<nmaprun>
  <host>
    <status state="up"/>
    <address addr="10.0.0.42" addrtype="ipv4"/>
    <address addr="AA:BB:CC:DD:EE:FF" addrtype="mac" vendor="Acme"/>
    <os>
      <osmatch name="Linux 5.15" accuracy="98"/>
      <osmatch name="Linux 5.10" accuracy="92"/>
    </os>
    <ports>
      <port protocol="tcp" portid="80">
        <state state="open"/>
        <service name="http" product="nginx" version="1.24"/>
        <script id="banner" output="HTTP/1.1 200 OK"/>
      </port>
    </ports>
  </host>
</nmaprun>
"""


# pylint: disable=protected-access
class TestEtherProviderParity(unittest.TestCase):
  """Tests for nmap tempfile XML, -O OS detection, killpg, CIDR, and depths."""

  def test_canonical_depth_validation_rejects_legacy_and_unknown(self):
    """Rejects non-canonical depths without emitting a start marker."""
    provider = EtherFamilyProvider()
    for bad_depth in ("ping", "ports", "services", "parts", "invalid"):
      published = []
      cfg = FamilyDiscoveryConfig(
          generation="2026-12-03T00:00:00Z",
          depth=bad_depth,
          addrs=["10.0.0.1"],
      )
      with self.assertRaises(ValueError):
        provider.start_scan(cfg, lambda a, e, p=published: p.append((a, e)))
      self.assertEqual(published, [])

  def test_expand_ping_targets_handles_cidr_and_single_ips(self):
    """Expands CIDR blocks into usable host IPs and rejects bad inputs."""
    self.assertEqual(
        _expand_ping_targets(["10.0.0.0/30"]), ["10.0.0.1", "10.0.0.2"]
    )
    self.assertEqual(_expand_ping_targets(["10.0.0.5/32"]), ["10.0.0.5"])
    self.assertEqual(_expand_ping_targets(["10.0.0.9"]), ["10.0.0.9"])
    with self.assertRaises(ValueError):
      _expand_ping_targets(["10.0.0.0/99"])
    with self.assertRaises(ValueError):
      _expand_ping_targets(["-iL"])

  def test_validate_nmap_targets_rejects_flags_and_bad_cidr(self):
    """Validates nmap target arguments against option injection & bad CIDR."""
    self.assertEqual(
        _validate_nmap_targets(["10.0.0.0/24", "10.0.0.5"]),
        ["10.0.0.0/24", "10.0.0.5"],
    )
    with self.assertRaises(ValueError):
      _validate_nmap_targets(["--script=evil"])
    with self.assertRaises(ValueError):
      _validate_nmap_targets(["10.0.0.0/99"])

  def test_parse_nmap_xml_extracts_osmatch_and_lowercase_mac(self):
    """Extracts highest-ranked osmatch name and lowercase MAC from XML."""
    hosts = parse_nmap_xml(SAMPLE_NMAP_XML)
    self.assertEqual(len(hosts), 1)
    self.assertEqual(hosts[0].ip, "10.0.0.42")
    self.assertEqual(hosts[0].mac, "aa:bb:cc:dd:ee:ff")
    self.assertEqual(hosts[0].os_name, "Linux 5.15")
    self.assertEqual(len(hosts[0].ports), 1)

  @patch("subprocess.Popen")
  def test_nmap_system_depth_tempfile_os_stats_and_cleanup(self, mock_popen):
    """System depth uses -O, -oX <tempfile>, --stats-every 60s, no refs."""
    real_exists = os.path.exists
    captured_cmd = []
    captured_kwargs = {}

    def fake_popen(cmd, **kwargs):
      captured_cmd.extend(cmd)
      captured_kwargs.update(kwargs)
      xml_path = cmd[cmd.index("-oX") + 1]
      with open(xml_path, "w", encoding="utf-8") as f:
        f.write(SAMPLE_NMAP_XML)
      proc = MagicMock()
      proc.__enter__.return_value = proc
      proc.__exit__.return_value = False
      proc.returncode = 0
      proc.pid = 42424
      proc.communicate.return_value = ("Stats: 0:01:00 elapsed\n", "")
      return proc

    mock_popen.side_effect = fake_popen
    published = []
    provider = EtherFamilyProvider()
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-03T00:00:00Z",
        depth=Depth.system,
        addrs=["10.0.0.0/24"],
    )
    with patch(
        "os.path.exists",
        side_effect=lambda p: True if p == "/usr/bin/nmap" else real_exists(p),
    ):
      provider.start_scan(cfg, lambda addr, ev: published.append((addr, ev)))

    self.assertIn("-O", captured_cmd)
    self.assertNotIn("-sV", captured_cmd)
    self.assertIn("--stats-every", captured_cmd)
    self.assertIn("60s", captured_cmd)
    xml_path = captured_cmd[captured_cmd.index("-oX") + 1]
    self.assertNotEqual(xml_path, "-")
    self.assertFalse(real_exists(xml_path))
    self.assertTrue(captured_kwargs.get("start_new_session"))
    self.assertIsNone(provider._active_proc)

    # Start (0), host (1), finish (-2)
    self.assertEqual(len(published), 3)
    host_ev = published[1][1]
    self.assertEqual(host_ev.addr, "aa:bb:cc:dd:ee:ff")
    self.assertEqual(host_ev.families["ipv4"].addr, "10.0.0.42")
    self.assertEqual(host_ev.system.ancillary["os"], "Linux 5.15")
    self.assertIsNone(host_ev.refs)

  @patch("subprocess.Popen")
  def test_nmap_details_depth_includes_service_refs_and_os(self, mock_popen):
    """Details depth runs -O -sV --script banner -p- and emits system + refs."""
    real_exists = os.path.exists
    captured_cmd = []

    def fake_popen(cmd, **kwargs):
      del kwargs
      captured_cmd.extend(cmd)
      xml_path = cmd[cmd.index("-oX") + 1]
      with open(xml_path, "w", encoding="utf-8") as f:
        f.write(SAMPLE_NMAP_XML)
      proc = MagicMock()
      proc.__enter__.return_value = proc
      proc.__exit__.return_value = False
      proc.returncode = 0
      proc.pid = 42425
      proc.communicate.return_value = ("", "")
      return proc

    mock_popen.side_effect = fake_popen
    published = []
    provider = EtherFamilyProvider()
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-03T00:00:00Z",
        depth=Depth.details,
        addrs=["10.0.0.42"],
    )
    with patch(
        "os.path.exists",
        side_effect=lambda p: True if p == "/usr/bin/nmap" else real_exists(p),
    ):
      provider.start_scan(cfg, lambda addr, ev: published.append((addr, ev)))

    self.assertIn("-O", captured_cmd)
    self.assertIn("-sV", captured_cmd)
    self.assertIn("--script", captured_cmd)
    self.assertIn("banner", captured_cmd)
    self.assertIn("-p-", captured_cmd)
    xml_path = captured_cmd[captured_cmd.index("-oX") + 1]
    self.assertFalse(real_exists(xml_path))

    host_ev = published[1][1]
    self.assertEqual(host_ev.system.ancillary["os"], "Linux 5.15")
    self.assertIn("80", host_ev.refs)
    self.assertEqual(host_ev.refs["80"].adjunct["product"], "nginx")

  @patch("subprocess.Popen")
  def test_nmap_timeout_kills_process_group_and_cleans_tempfile(
      self, mock_popen
  ):
    """Timeout/cancel signals process group (SIGTERM -> SIGKILL) & unlinks."""
    real_exists = os.path.exists
    captured_xml = []

    def fake_popen(cmd, **kwargs):
      del kwargs
      captured_xml.append(cmd[cmd.index("-oX") + 1])
      proc = MagicMock()
      proc.__enter__.return_value = proc
      proc.__exit__.return_value = False
      proc.pid = 55555
      proc.wait.side_effect = subprocess.TimeoutExpired(cmd="nmap", timeout=2.0)
      return proc

    mock_popen.side_effect = fake_popen
    provider = EtherFamilyProvider()
    with patch(
        "os.path.exists",
        side_effect=lambda p: True if p == "/usr/bin/nmap" else real_exists(p),
    ), patch(
        "edge.spotter.src.providers.ether._signal_process_group"
    ) as mock_sig:
      provider._run_nmap_scan(
          ["10.0.0.42"],
          "system",
          "2026-12-03T00:00:00Z",
          MagicMock(),
          deadline=0.1,
      )
      self.assertEqual(mock_sig.call_count, 2)
      self.assertEqual(mock_sig.call_args_list[0][0][1], signal.SIGTERM)
      self.assertEqual(mock_sig.call_args_list[1][0][1], signal.SIGKILL)

    self.assertEqual(len(captured_xml), 1)
    self.assertFalse(real_exists(captured_xml[0]))
    self.assertIsNone(provider._active_proc)

  def test_signal_process_group_uses_killpg_and_falls_back(self):
    """_signal_process_group calls os.killpg and falls back on OSError."""
    fake_proc = MagicMock()
    fake_proc.pid = 12345
    with patch("os.getpgid", return_value=12345) as mock_pgid, patch(
        "os.killpg"
    ) as mock_killpg:
      _signal_process_group(fake_proc, signal.SIGTERM)
      mock_pgid.assert_called_once_with(12345)
      mock_killpg.assert_called_once_with(12345, signal.SIGTERM)

    with patch("os.getpgid", side_effect=ProcessLookupError):
      _signal_process_group(fake_proc, signal.SIGKILL)
      fake_proc.kill.assert_called_once()

  @patch("subprocess.run")
  def test_ping_scan_expands_cidr_netblock(self, mock_run):
    """Entries/buckets depth expands CIDR targets before running ping."""
    mock_res = MagicMock()
    mock_res.returncode = 0
    mock_run.return_value = mock_res

    provider = EtherFamilyProvider(ping_concurrency=2)
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-03T00:00:00Z",
        depth=Depth.buckets,
        addrs=["10.0.0.0/30"],
    )
    published = []
    provider.start_scan(cfg, lambda addr, ev: published.append((addr, ev)))
    # Start (0), 10.0.0.1, 10.0.0.2, finish (-3)
    self.assertEqual(len(published), 4)
    ips = {ev.families["ipv4"].addr for _, ev in published[1:3]}
    self.assertEqual(ips, {"10.0.0.1", "10.0.0.2"})


if __name__ == "__main__":
  unittest.main()
