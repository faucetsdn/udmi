#!/usr/bin/env python3
"""Unit tests for Spotter EtherFamilyProvider Discovery Node (#1449) parity."""

import io
import os
import signal
import subprocess
import tempfile
import threading
import time
import unittest
from unittest.mock import MagicMock, patch

from edge.spotter.src.agent import normalize_discovery_config
from edge.spotter.src.providers.ether import (
    EtherFamilyProvider,
    _IncrementalNmapXmlReader,
    _iter_ping_targets,
    _signal_process_group,
    _validate_targets,
    parse_nmap_xml,
)
from udmi.schema import Config, FamilyDiscoveryConfig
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


def _make_fake_proc(stdout_bytes=b"", returncode=0, pid=42424):
  """Creates a mock subprocess.Popen compatible with non-blocking pipe loop."""
  proc = MagicMock()
  proc.__enter__.return_value = proc
  proc.__exit__.return_value = False
  proc.returncode = returncode
  proc.pid = pid
  proc.poll.return_value = returncode
  proc.stdout = io.BytesIO(stdout_bytes)
  return proc


# pylint: disable=protected-access
class TestEtherProviderParity(unittest.TestCase):
  """Tests for nmap tempfile XML, -O OS detection, killpg, CIDR, and depths."""

  def test_canonical_depth_validation_rejects_legacy_and_unsupported(self):
    """Rejects legacy, unknown, and unsupported depths without start marker."""
    provider = EtherFamilyProvider()
    for bad_depth in (
        "ping",
        "ports",
        "services",
        "buckets",
        "refs",
        Depth.buckets,
        Depth.refs,
        "invalid",
    ):
      published = []
      cfg = FamilyDiscoveryConfig(
          generation="2026-12-03T00:00:00Z",
          depth=bad_depth,
          addrs=["10.0.0.1"],
      )
      with self.assertRaises(ValueError):
        provider.start_scan(cfg, lambda a, e, p=published: p.append((a, e)))
      self.assertEqual(published, [])

  def test_validate_and_iter_targets_handles_cidr_and_rejects_ipv6(self):
    """Validates IPv4 CIDRs, rejects IPv6/flags/whitespace/non-str."""
    self.assertEqual(
        list(_iter_ping_targets(_validate_targets(["10.0.0.0/30"]))),
        ["10.0.0.1", "10.0.0.2"],
    )
    self.assertEqual(
        list(_iter_ping_targets(_validate_targets(["10.0.0.5/32"]))),
        ["10.0.0.5"],
    )
    self.assertEqual(
        list(_iter_ping_targets(_validate_targets([" 10.0.0.9 "]))),
        ["10.0.0.9"],
    )
    for bad in (
        None,
        123,
        "",
        "   ",
        "10.0.0.1 10.0.0.2",
        "10.0.0.1\t-iL",
        "10.0.0.0/99",
        "-iL",
        "--script=evil",
        "2001:db8::/64",
        "::1",
    ):
      with self.assertRaises(ValueError):
        _validate_targets([bad])

  def test_parse_nmap_xml_extracts_osmatch_and_lowercase_mac(self):
    """Extracts highest-ranked osmatch name and lowercase MAC from XML."""
    hosts = parse_nmap_xml(SAMPLE_NMAP_XML)
    self.assertEqual(len(hosts), 1)
    self.assertEqual(hosts[0].ip, "10.0.0.42")
    self.assertEqual(hosts[0].mac, "aa:bb:cc:dd:ee:ff")
    self.assertEqual(hosts[0].os_name, "Linux 5.15")
    self.assertEqual(len(hosts[0].ports), 1)

  def test_parse_nmap_xml_edge_cases(self):
    """Skips down/empty-ip hosts and malformed ports without aborting."""
    xml_doc = """<?xml version="1.0"?>
    <nmaprun>
      <host>
        <status state="down"/>
        <address addr="10.0.0.1" addrtype="ipv4"/>
      </host>
      <host>
        <status state="up"/>
        <address addr="" addrtype="ipv4"/>
      </host>
      <host>
        <status state="up"/>
        <address addr="10.0.0.2" addrtype="ipv4"/>
        <ports>
          <port protocol="tcp" portid="not-a-port"><state state="open"/></port>
          <port protocol="tcp" portid="443"><state state="open"/></port>
        </ports>
      </host>
      <host>
        <status state="up"/>
        <address addr="10.0.0.3" addrtype="ipv4"/>
      </host>
    </nmaprun>
    """
    hosts = parse_nmap_xml(xml_doc)
    self.assertEqual([h.ip for h in hosts], ["10.0.0.2", "10.0.0.3"])
    self.assertEqual([p.port_number for p in hosts[0].ports], [443])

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
      return _make_fake_proc(b"Stats: 0:01:00 elapsed\n", returncode=0)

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
    self.assertIn("--max-hostgroup", captured_cmd)
    self.assertEqual(
        captured_cmd[captured_cmd.index("--max-hostgroup") + 1], "32"
    )
    self.assertIn("--stats-every", captured_cmd)
    self.assertIn("60s", captured_cmd)
    xml_path = captured_cmd[captured_cmd.index("-oX") + 1]
    self.assertNotEqual(xml_path, "-")
    self.assertFalse(real_exists(xml_path))
    self.assertTrue(captured_kwargs.get("start_new_session"))
    self.assertIsNone(provider._active_proc)

    self.assertEqual(len(published), 3)
    host_ev = published[1][1]
    self.assertEqual(host_ev.addr, "aa:bb:cc:dd:ee:ff")
    self.assertEqual(host_ev.families["ipv4"].addr, "10.0.0.42")
    self.assertEqual(host_ev.system.ancillary["os"], "Linux 5.15")
    self.assertIsNone(host_ev.refs)

  @patch("subprocess.Popen")
  def test_parts_depth_and_legacy_services_normalization(self, mock_popen):
    """Legacy 'services' -> 'parts' runs -O -sV --script banner -p- + refs."""
    real_exists = os.path.exists
    captured_cmd = []

    def fake_popen(cmd, **kwargs):
      del kwargs
      captured_cmd.extend(cmd)
      xml_path = cmd[cmd.index("-oX") + 1]
      with open(xml_path, "w", encoding="utf-8") as f:
        f.write(SAMPLE_NMAP_XML)
      return _make_fake_proc(b"", returncode=0)

    mock_popen.side_effect = fake_popen
    payload = normalize_discovery_config({
        "discovery": {
            "families": {
                "ether": {
                    "generation": "2026-12-03T00:00:00Z",
                    "depth": "services",
                    "addrs": ["10.0.0.42"],
                }
            }
        }
    })
    parsed = Config.from_dict(payload)
    self.assertEqual(parsed.discovery.families["ether"].depth, Depth.parts)

    published = []
    provider = EtherFamilyProvider()
    with patch(
        "os.path.exists",
        side_effect=lambda p: True if p == "/usr/bin/nmap" else real_exists(p),
    ):
      provider.start_scan(
          parsed.discovery.families["ether"],
          lambda addr, ev: published.append((addr, ev)),
      )

    self.assertIn("-O", captured_cmd)
    self.assertIn("-sV", captured_cmd)
    self.assertIn("--script", captured_cmd)
    self.assertIn("banner", captured_cmd)
    self.assertIn("-p-", captured_cmd)
    host_ev = published[1][1]
    self.assertEqual(host_ev.system.ancillary["os"], "Linux 5.15")
    self.assertIn("80", host_ev.refs)
    self.assertEqual(host_ev.refs["80"].adjunct["product"], "nginx")

  @patch("subprocess.Popen")
  def test_nmap_live_progress_logging_during_execution(self, mock_popen):
    """Stats/Timing lines are logged live before nmap finishes."""
    real_exists = os.path.exists
    poll_calls = [0]

    class _StreamingPipe:
      """Yields a live stats chunk on first read, then EOF."""

      def __init__(self):
        self._reads = [b"Stats: 0:00:60 elapsed; 1 hosts up\n", b""]

      def read(self, size=-1):
        del size
        return self._reads.pop(0) if self._reads else b""

    def fake_popen(cmd, **kwargs):
      del kwargs
      xml_path = cmd[cmd.index("-oX") + 1]
      with open(xml_path, "w", encoding="utf-8") as f:
        f.write("<nmaprun/>")
      proc = MagicMock()
      proc.__enter__.return_value = proc
      proc.__exit__.return_value = False
      proc.pid = 42426
      proc.returncode = 0
      proc.stdout = _StreamingPipe()

      def _poll():
        poll_calls[0] += 1
        return None if poll_calls[0] == 1 else 0

      proc.poll.side_effect = _poll
      return proc

    mock_popen.side_effect = fake_popen
    provider = EtherFamilyProvider()
    with patch(
        "os.path.exists",
        side_effect=lambda p: True if p == "/usr/bin/nmap" else real_exists(p),
    ), self.assertLogs(
        "edge.spotter.src.providers.ether", level="INFO"
    ) as logs:
      provider._run_nmap_scan(
          ["10.0.0.42"], "system", "2026-12-03T00:00:00Z", MagicMock()
      )
    self.assertTrue(any("Stats: 0:00:60" in msg for msg in logs.output))

  @patch("subprocess.Popen")
  def test_nmap_nonzero_exit_includes_diagnostics_and_cleans_tempfile(
      self, mock_popen
  ):
    """Non-zero exit surfaces stderr tail in RuntimeError and unlinks XML."""
    real_exists = os.path.exists
    captured_xml = []

    def fake_popen(cmd, **kwargs):
      del kwargs
      captured_xml.append(cmd[cmd.index("-oX") + 1])
      return _make_fake_proc(
          b"TCP/IP fingerprinting (for OS scan) requires root privileges.\n",
          returncode=1,
      )

    mock_popen.side_effect = fake_popen
    provider = EtherFamilyProvider()
    with patch(
        "os.path.exists",
        side_effect=lambda p: True if p == "/usr/bin/nmap" else real_exists(p),
    ):
      with self.assertRaises(RuntimeError) as ctx:
        provider._run_nmap_scan(
            ["10.0.0.42"], "system", "2026-12-03T00:00:00Z", MagicMock()
        )
    self.assertIn("requires root privileges", str(ctx.exception))
    self.assertFalse(real_exists(captured_xml[0]))

  @patch("subprocess.Popen")
  def test_stop_scan_cancels_active_nmap_subprocess(self, mock_popen):
    """Calling stop_scan() immediately wakes and signals active nmap group."""
    real_exists = os.path.exists
    started = threading.Event()
    captured_xml = []

    def fake_popen(cmd, **kwargs):
      del kwargs
      captured_xml.append(cmd[cmd.index("-oX") + 1])
      proc = MagicMock()
      proc.__enter__.return_value = proc
      proc.__exit__.return_value = False
      proc.pid = 55556
      proc.poll.return_value = None
      proc.stdout = io.BytesIO(b"")
      proc.wait.return_value = -15
      started.set()
      return proc

    mock_popen.side_effect = fake_popen
    provider = EtherFamilyProvider()
    with patch(
        "os.path.exists",
        side_effect=lambda p: True if p == "/usr/bin/nmap" else real_exists(p),
    ), patch(
        "edge.spotter.src.providers.ether._signal_process_group"
    ) as mock_sig:
      t = threading.Thread(
          target=provider._run_nmap_scan,
          args=(["10.0.0.42"], "system", "2026-12-03T00:00:00Z", MagicMock()),
      )
      t.start()
      self.assertTrue(started.wait(timeout=2.0))
      provider.stop_scan()
      t.join(timeout=2.0)
      self.assertFalse(t.is_alive())
      self.assertGreaterEqual(mock_sig.call_count, 1)
      self.assertEqual(mock_sig.call_args_list[0][0][1], signal.SIGTERM)

    self.assertFalse(real_exists(captured_xml[0]))
    self.assertIsNone(provider._active_proc)

  @patch("subprocess.Popen")
  def test_nmap_timeout_kills_process_group_and_cleans_tempfile(
      self, mock_popen
  ):
    """Timeout signals process group (SIGTERM -> SIGKILL) and unlinks XML."""
    real_exists = os.path.exists
    captured_xml = []

    def fake_popen(cmd, **kwargs):
      del kwargs
      captured_xml.append(cmd[cmd.index("-oX") + 1])
      proc = MagicMock()
      proc.__enter__.return_value = proc
      proc.__exit__.return_value = False
      proc.pid = 55555
      proc.poll.return_value = None
      proc.stdout = io.BytesIO(b"")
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
          deadline=time.time() - 1.0,
      )
      self.assertEqual(mock_sig.call_count, 2)
      self.assertEqual(mock_sig.call_args_list[0][0][1], signal.SIGTERM)
      self.assertEqual(mock_sig.call_args_list[1][0][1], signal.SIGKILL)

    self.assertFalse(real_exists(captured_xml[0]))
    self.assertIsNone(provider._active_proc)

  def test_signal_process_group_uses_killpg_and_falls_back(self):
    """_signal_process_group calls os.killpg(proc.pid) and falls back."""
    fake_proc = MagicMock()
    fake_proc.pid = 12345
    with patch("os.killpg") as mock_killpg:
      _signal_process_group(fake_proc, signal.SIGTERM)
      mock_killpg.assert_called_once_with(12345, signal.SIGTERM)

    with patch("os.killpg", side_effect=ProcessLookupError):
      _signal_process_group(fake_proc, signal.SIGKILL)
      fake_proc.kill.assert_called_once()

    with patch("os.killpg", side_effect=OSError):
      _signal_process_group(fake_proc, signal.SIGTERM)
      fake_proc.terminate.assert_called_once()

  @patch("subprocess.run")
  def test_ping_scan_expands_cidr_lazily_with_bounded_concurrency(
      self, mock_run
  ):
    """Ping sweep expands CIDR lazily and never exhausts huge subnets."""
    mock_res = MagicMock()
    mock_res.returncode = 0
    mock_run.return_value = mock_res

    provider = EtherFamilyProvider(ping_concurrency=2)
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-03T00:00:00Z",
        depth=Depth.entries,
        addrs=["10.0.0.0/30"],
    )
    published = []
    provider.start_scan(cfg, lambda addr, ev: published.append((addr, ev)))
    self.assertEqual(len(published), 4)
    ips = {ev.families["ipv4"].addr for _, ev in published[1:3]}
    self.assertEqual(ips, {"10.0.0.1", "10.0.0.2"})

    # Large /16 with immediate cancellation must not materialize all 65k hosts
    yielded = []

    def _counting_gen():
      for i in range(1, 10000):
        yielded.append(i)
        yield f"10.0.{i // 256}.{i % 256}"

    provider._cancelled.set()
    provider._run_ping_scan(
        _counting_gen(), "2026-12-03T00:00:00Z", MagicMock()
    )
    self.assertEqual(yielded, [])

  @patch("concurrent.futures.wait")
  def test_ping_scan_cancellation_during_submission_skips_wait(
      self, mock_wait
  ):
    """Cancellation mid-submission calls shutdown(wait=True) without wait()."""
    provider = EtherFamilyProvider(ping_concurrency=1)

    def _targets():
      yield "10.0.0.1"
      provider._cancelled.set()
      yield "10.0.0.2"

    with patch.object(provider, "_ping_target", return_value=False) as mock_p:
      with patch(
          "concurrent.futures.ThreadPoolExecutor.shutdown", autospec=True
      ) as mock_shutdown:
        provider._run_ping_scan(
            _targets(), "2026-12-03T00:00:00Z", MagicMock()
        )
    mock_wait.assert_not_called()
    mock_p.assert_called_once()
    self.assertIn(
        ((), {"wait": True, "cancel_futures": True}),
        [(c.args[1:], c.kwargs) for c in mock_shutdown.call_args_list],
    )

  @patch("subprocess.Popen")
  def test_nmap_non_utf8_banner_bytes_replaced(self, mock_popen):
    """Non-UTF-8 bytes in XML banners are replaced instead of aborting scan."""
    real_exists = os.path.exists
    bad_xml = (
        b'<?xml version="1.0"?><nmaprun><host><status state="up"/>'
        b'<address addr="10.0.0.50" addrtype="ipv4"/><ports>'
        b'<port protocol="tcp" portid="23"><state state="open"/>'
        b'<service name="telnet"/><script id="banner" output="hi\xff"/>'
        b"</port></ports></host></nmaprun>"
    )

    def fake_popen(cmd, **kwargs):
      del kwargs
      xml_path = cmd[cmd.index("-oX") + 1]
      with open(xml_path, "wb") as f:
        f.write(bad_xml)
      return _make_fake_proc(b"", returncode=0)

    mock_popen.side_effect = fake_popen
    published = []
    provider = EtherFamilyProvider()
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-03T00:00:00Z",
        depth=Depth.parts,
        addrs=["10.0.0.50"],
    )
    with patch(
        "os.path.exists",
        side_effect=lambda p: True if p == "/usr/bin/nmap" else real_exists(p),
    ):
      provider.start_scan(cfg, lambda addr, ev: published.append((addr, ev)))

    self.assertEqual(len(published), 3)
    host_ev = published[1][1]
    self.assertEqual(host_ev.families["ipv4"].addr, "10.0.0.50")
    self.assertEqual(host_ev.refs["23"].adjunct["banner"], "hi\ufffd")

  @patch("subprocess.Popen")
  def test_nmap_timeout_preserves_completed_hosts_from_partial_xml(
      self, mock_popen
  ):
    """Timeout flushes completed <host> entries even without </nmaprun>."""
    real_exists = os.path.exists
    partial_xml = (
        '<?xml version="1.0"?><nmaprun>'
        '<host><status state="up"/>'
        '<address addr="10.0.0.60" addrtype="ipv4"/></host>'
        '<host><status state="up"/><address addr="10.0.0.61"'
    )

    def fake_popen(cmd, **kwargs):
      del kwargs
      xml_path = cmd[cmd.index("-oX") + 1]
      with open(xml_path, "w", encoding="utf-8") as f:
        f.write(partial_xml)
      proc = MagicMock()
      proc.__enter__.return_value = proc
      proc.__exit__.return_value = False
      proc.pid = 55557
      proc.poll.return_value = None
      proc.stdout = io.BytesIO(b"")
      proc.wait.return_value = -15
      return proc

    mock_popen.side_effect = fake_popen
    published = []
    provider = EtherFamilyProvider()
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-03T00:00:00Z",
        depth=Depth.system,
        addrs=["10.0.0.0/24"],
        scan_duration_sec=0.001,
    )
    with patch(
        "os.path.exists",
        side_effect=lambda p: True if p == "/usr/bin/nmap" else real_exists(p),
    ), patch("edge.spotter.src.providers.ether._signal_process_group"):
      provider.start_scan(cfg, lambda addr, ev: published.append((addr, ev)))

    self.assertEqual([ev.event_no for _, ev in published], [0, 1, -2])
    self.assertEqual(published[1][1].families["ipv4"].addr, "10.0.0.60")

  def test_incremental_xml_reader_multi_chunk_utf8_split_and_no_duplicates(
      self,
  ):
    """Streams hosts across appends, handles split UTF-8, avoids duplicates."""
    with tempfile.NamedTemporaryFile(suffix=".xml", delete=False) as tmp:
      xml_path = tmp.name
    try:
      reader = _IncrementalNmapXmlReader(xml_path)
      with open(xml_path, "ab") as f:
        f.write(
            b'<?xml version="1.0"?><nmaprun>'
            b'<host><status state="up"/>'
            b'<address addr="10.0.0.70" addrtype="ipv4"/></host>'
        )
      hosts_1 = reader.read_completed()
      self.assertEqual([h.ip for h in hosts_1], ["10.0.0.70"])

      with open(xml_path, "ab") as f:
        f.write(
            b'<host><status state="up"/>'
            b'<address addr="10.0.0.71" addrtype="ipv4"/><ports>'
            b'<port protocol="tcp" portid="80"><state state="open"/>'
            b'<script id="banner" output="caf\xc3'
        )
      self.assertEqual(reader.read_completed(), [])

      with open(xml_path, "ab") as f:
        f.write(b'\xa9"/></port></ports></host></nmaprun>')
      hosts_2 = reader.read_completed()
      self.assertEqual([h.ip for h in hosts_2], ["10.0.0.71"])
      self.assertEqual(hosts_2[0].ports[0].banner, "caf\u00e9")
      self.assertEqual(reader.read_completed(final=True), [])
    finally:
      os.unlink(xml_path)

  def test_incremental_xml_reader_final_flushes_dangling_utf8_byte(self):
    """final=True flushes a trailing incomplete UTF-8 byte as U+FFFD."""
    with tempfile.NamedTemporaryFile(suffix=".xml", delete=False) as tmp:
      xml_path = tmp.name
    try:
      reader = _IncrementalNmapXmlReader(xml_path)
      with open(xml_path, "wb") as f:
        f.write(
            b'<?xml version="1.0"?><nmaprun><host><status state="up"/>'
            b'<address addr="10.0.0.73" addrtype="ipv4"/><ports>'
            b'<port protocol="tcp" portid="80"><state state="open"/>'
            b'<script id="banner" output="hi\xc3'
        )
      self.assertEqual(reader.read_completed(), [])
      self.assertEqual(reader._decoder.getstate()[0], b"\xc3")

      with patch.object(
          reader._parser, "feed", wraps=reader._parser.feed
      ) as mock_feed:
        self.assertEqual(reader.read_completed(final=True), [])
        mock_feed.assert_called_once_with("\ufffd")
      self.assertEqual(reader._decoder.getstate()[0], b"")
    finally:
      os.unlink(xml_path)

  def test_incremental_xml_reader_parse_error_warns_once_and_stops(self):
    """Returns prior valid hosts, warns once on ET.ParseError, and stops."""
    with tempfile.NamedTemporaryFile(suffix=".xml", delete=False) as tmp:
      xml_path = tmp.name
    try:
      reader = _IncrementalNmapXmlReader(xml_path)
      with open(xml_path, "wb") as f:
        f.write(
            b'<?xml version="1.0"?><nmaprun>'
            b'<host><status state="up"/>'
            b'<address addr="10.0.0.74" addrtype="ipv4"/></host>'
            b"<host>\x01</host>"
        )
      with self.assertLogs(
          "edge.spotter.src.providers.ether", level="WARNING"
      ) as logs:
        hosts = reader.read_completed()
      self.assertEqual([h.ip for h in hosts], ["10.0.0.74"])
      self.assertEqual(len(logs.output), 1)
      self.assertTrue(reader._stopped)

      with open(xml_path, "ab") as f:
        f.write(
            b'<host><status state="up"/>'
            b'<address addr="10.0.0.72" addrtype="ipv4"/></host>'
        )
      with patch.object(reader._parser, "feed") as mock_feed:
        self.assertEqual(reader.read_completed(), [])
        mock_feed.assert_not_called()
    finally:
      os.unlink(xml_path)


if __name__ == "__main__":
  unittest.main()
