#!/usr/bin/env python3
"""Unit tests for tcpdump packet capture generator and buffer draining."""

import base64
import hashlib
import importlib.machinery
import importlib.util
import json
import os
import subprocess
import tempfile
import threading
import time
import unittest
from unittest.mock import MagicMock, patch

from edge.spotter.src.pcap import (
    GLOBAL_BACNET_DNET,
    build_trace_bpf_filter,
    build_whois_bvll,
    build_whois_router_to_network_bvll,
    capture_packets,
    extract_bacnet_trace_observations,
    resolve_gateway_ip,
    run_bacnet_trace_whois_rounds,
    validate_trace_interface,
)

_RealPopen = subprocess.Popen


class TestPcapCapture(unittest.TestCase):
  """Tests verifying pcap capture streaming, timeouts, and resource cleanup."""

  @patch("subprocess.Popen")
  def test_capture_packets_success(self, mock_popen):
    """Verifies standard packet chunk capture and clean EOF completion."""
    mock_proc = MagicMock()
    mock_popen.return_value = mock_proc
    mock_proc.poll.return_value = 0

    mock_proc.stdout.read.side_effect = [b"HEADER", b"DATA", b""]
    mock_proc.stderr.read.return_value = b"8 packets captured"

    generator = capture_packets(
        interface="eth0",
        filter_str="udp port 47808",
        max_duration_sec=60,
        max_bytes=100000,
    )

    chunks = list(generator)
    self.assertEqual(chunks, [b"HEADER", b"DATA"])

    mock_popen.assert_called_once_with(
        ["tcpdump", "-i", "eth0", "-w", "-", "-U", "udp port 47808"],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        bufsize=0,
    )

    self.assertTrue(mock_proc.stderr.read.called)

  @patch("time.time")
  @patch("subprocess.Popen")
  def test_capture_packets_duration_limit(self, mock_popen, mock_time):
    """Verifies bounded execution when duration exceeds max_duration_sec."""
    mock_proc = MagicMock()
    mock_popen.return_value = mock_proc
    mock_proc.poll.return_value = None
    mock_proc.stdout.read.return_value = b"DATA_CHUNK"
    mock_proc.stderr.read.return_value = b""

    # Simulate start time 0, then jump past max_duration_sec after 1st iter
    mock_time.side_effect = [0.0, 5.0, 65.0]

    generator = capture_packets(
        interface="eth0", filter_str="", max_duration_sec=60, max_bytes=1000000
    )

    chunks = list(generator)
    self.assertEqual(len(chunks), 1)

    mock_proc.terminate.assert_called_once()
    mock_proc.wait.assert_called_once()

  @patch("subprocess.Popen")
  def test_capture_packets_size_limit_exceeded(self, mock_popen):
    """Verifies termination when captured byte count exceeds max_bytes."""
    mock_proc = MagicMock()
    mock_popen.return_value = mock_proc
    mock_proc.poll.return_value = None
    mock_proc.stdout.read.return_value = b"B" * 500
    mock_proc.stderr.read.return_value = b""

    generator = capture_packets(
        interface="lo",
        filter_str="port 80",
        max_duration_sec=60,
        max_bytes=400,  # Less than one 500-byte chunk
    )

    chunks = list(generator)
    self.assertEqual(len(chunks), 1)
    self.assertEqual(len(chunks[0]), 500)

    mock_proc.terminate.assert_called_once()
    mock_proc.wait.assert_called_once()

  @patch("subprocess.Popen")
  def test_capture_packets_kill_on_timeout_expired(self, mock_popen):
    """Verifies SIGKILL escalation when SIGTERM fails to stop process."""
    mock_proc = MagicMock()
    mock_popen.return_value = mock_proc
    mock_proc.poll.return_value = None
    mock_proc.stdout.read.return_value = b""

    mock_proc.poll.side_effect = None
    mock_proc.poll.return_value = None
    mock_proc.stdout.read.side_effect = [b"A" * 10, b""]
    mock_proc.wait.side_effect = [
        subprocess.TimeoutExpired(cmd="tcpdump", timeout=3),
        None,
    ]
    mock_proc.stderr.read.return_value = b""

    generator = capture_packets(
        interface="eth0", filter_str="", max_duration_sec=1, max_bytes=100
    )

    with patch("time.time", side_effect=[0.0, 2.0, 3.0]):
      list(generator)

    mock_proc.terminate.assert_called_once()
    mock_proc.kill.assert_called_once()
    self.assertEqual(mock_proc.wait.call_count, 2)

  def test_capture_packets_idle_timeout_nonblocking(self):
    """Verifies capture generator timeout on completely idle interfaces."""
    # pylint: disable=consider-using-with
    with patch(
        "subprocess.Popen",
        side_effect=lambda *args, **kwargs: _RealPopen(
            ["python3", "-c", "import time; time.sleep(10)"],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            bufsize=0,
        ),
    ):
      t0 = time.time()
      gen = capture_packets(
          interface="eth0", filter_str="", max_duration_sec=1, max_bytes=1000
      )
      chunks = list(gen)
      elapsed = time.time() - t0
      self.assertEqual(chunks, [])
      self.assertLess(
          elapsed, 2.5, "Idle capture did not terminate within limit"
      )

  def test_capture_packets_drains_large_stderr_no_deadlock(self):
    """Verifies that large stderr output does not block stdout pipe."""
    # pylint: disable=consider-using-with
    script = (
        "import sys, time; "
        "sys.stderr.write('E' * 131072); sys.stderr.flush(); "
        "sys.stdout.write('PACKET_DATA'); sys.stdout.flush()"
    )
    with patch(
        "subprocess.Popen",
        side_effect=lambda *args, **kwargs: _RealPopen(
            ["python3", "-c", script],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            bufsize=0,
        ),
    ):
      gen = capture_packets(
          interface="eth0", filter_str="", max_duration_sec=5, max_bytes=1000
      )
      chunks = list(gen)
      self.assertEqual(chunks, [b"PACKET_DATA"])

  @patch("edge.spotter.src.pcap.check_safety_circuit_breaker")
  @patch("subprocess.Popen")
  def test_capture_packets_circuit_breaker_throttles(
      self, mock_popen, mock_cb
  ):
    """Verifies circuit breaker blocks capture launch before spawning."""
    mock_cb.return_value = True
    gen = capture_packets(
        interface="eth0", filter_str="", max_duration_sec=5, max_bytes=1000
    )
    chunks = list(gen)
    self.assertEqual(chunks, [])
    mock_popen.assert_not_called()

  def test_validate_trace_interface_and_bpf_filter(self):
    """Verifies trace interface validation and exclude_capture_host BPF."""
    self.assertEqual(validate_trace_interface(" eth0 "), "eth0")
    for bad_iface in (None, "", "  ", "any", "ANY"):
      with self.assertRaises(ValueError):
        validate_trace_interface(bad_iface)

    self.assertEqual(
        build_trace_bpf_filter("udp port 47808", exclude_capture_host=False),
        "udp port 47808",
    )
    self.assertEqual(
        build_trace_bpf_filter(
            "udp port 47808",
            exclude_capture_host=True,
            gateway_ip="10.0.1.5",
        ),
        "(udp port 47808) and not host 10.0.1.5",
    )
    with self.assertRaises(ValueError):
      build_trace_bpf_filter("udp port 47808", exclude_capture_host=True)

  def test_bvll_builders_and_observation_tail_carryover(self):
    """Verifies BVLL Who-Is frames and I-Am extraction across chunks."""
    wirtn = build_whois_router_to_network_bvll()
    self.assertEqual(wirtn, bytes([0x81, 0x0B, 0x00, 0x07, 0x01, 0x80, 0x00]))
    whois_local = build_whois_bvll()
    self.assertEqual(whois_local[:4], bytes([0x81, 0x0B, 0x00, 0x08]))
    whois_dnet = build_whois_bvll(dnet=2001)
    self.assertEqual(whois_dnet[4:8], bytes([0x01, 0x20, 0x07, 0xD1]))

    # I-Am-Router-To-Network (NPDU mt=0x01, DNET=2001) split across two chunks
    router_bvll = bytes([0x81, 0x0B, 0x00, 0x09, 0x01, 0x80, 0x01, 0x07, 0xD1])
    dnets1, obs1, tail1 = extract_bacnet_trace_observations(router_bvll[:5])
    self.assertEqual(dnets1, set())
    self.assertEqual(obs1, [])
    self.assertEqual(tail1, router_bvll[:5])

    dnets2, obs2, tail2 = extract_bacnet_trace_observations(
        router_bvll[5:], tail=tail1
    )
    self.assertEqual(dnets2, {2001})
    self.assertEqual(obs2, [])
    self.assertEqual(tail2, b"")

  @patch("edge.spotter.src.pcap.send_raw_bvll", return_value=True)
  def test_run_bacnet_trace_whois_rounds_spacing_and_dnets(self, mock_send):
    """Verifies broadcast Who-Is round pacing and per-DNET targeting."""
    clock = [0.0]

    stop_evt = threading.Event()
    timestamps = []
    dnets = {2001}

    run_bacnet_trace_whois_rounds(
        discovered_routed_networks=dnets,
        scan_round_timestamps=timestamps,
        stop_event=stop_evt,
        max_duration_sec=3,
        interface="eth0",
        rounds=2,
        router_wait_sec=0.0,
        dnet_pace_sec=0.0,
        global_wait_sec=0.0,
        monotonic_fn=lambda: (
            clock.__setitem__(0, clock[0] + 10.0) or clock[0]
        ),
    )
    self.assertEqual(len(timestamps), 2)
    # 4 sends/round: WIRTN + local Who-Is + DNET 2001 + global 0xFFFF
    self.assertEqual(mock_send.call_count, 8)
    last_pdu = mock_send.call_args_list[-1].kwargs["pdu"]
    self.assertEqual(last_pdu, build_whois_bvll(dnet=GLOBAL_BACNET_DNET))

  def test_reassemble_pcap_uncompressed_and_sha256_verification(self):
    """Verifies reassemble_pcap sha256 match and status abort handling."""
    script_path = os.path.join(
        os.path.dirname(os.path.dirname(__file__)), "bin", "reassemble_pcap"
    )
    loader = importlib.machinery.SourceFileLoader(
        "reassemble_pcap", script_path
    )
    spec = importlib.util.spec_from_loader("reassemble_pcap", loader)
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)

    payload = b"\xd4\xc3\xb2\xa1" + b"\x01\x02\x03\x04" * 10
    digest = hashlib.sha256(payload).hexdigest()
    events = [
        {
            "generation": "2026-08-21T00:00:00Z",
            "family": "bacnet",
            "event_no": 1,
            "data": base64.b64encode(payload[:12]).decode("ascii"),
        },
        {
            "generation": "2026-08-21T00:00:00Z",
            "family": "bacnet",
            "event_no": 2,
            "data": base64.b64encode(payload[12:]).decode("ascii"),
        },
        {
            "generation": "2026-08-21T00:00:00Z",
            "family": "bacnet",
            "event_no": -3,
            "sha256": digest,
        },
    ]

    with tempfile.TemporaryDirectory() as tmpdir:
      in_path = os.path.join(tmpdir, "events.json")
      out_path = os.path.join(tmpdir, "out.pcap")
      with open(in_path, "w", encoding="utf-8") as f:
        json.dump(events, f)
      res = mod.reassemble_pcap(in_path, out_path)
      self.assertEqual(res["sha256"], digest)
      self.assertEqual(res["family"], "bacnet")
      with open(out_path, "rb") as f:
        self.assertEqual(f.read(), payload)

      zero_path = os.path.join(tmpdir, "zero.json")
      with open(zero_path, "w", encoding="utf-8") as f:
        json.dump(
            [
                {
                    "generation": "2026-08-21T00:00:00Z",
                    "family": "bacnet",
                    "event_no": 0,
                }
            ],
            f,
        )
      with self.assertRaises(SystemExit) as zero_ctx:
        mod.reassemble_pcap(zero_path, out_path)
      self.assertIn("event_no=0", str(zero_ctx.exception))

      abort_path = os.path.join(tmpdir, "abort.json")
      with open(abort_path, "w", encoding="utf-8") as f:
        json.dump(
            [
                {
                    "generation": "2026-08-21T00:00:00Z",
                    "family": "bacnet",
                    "event_no": -1,
                    "status": {
                        "category": "discovery.family",
                        "level": 500,
                        "message": "boom",
                    },
                }
            ],
            f,
        )
      with self.assertRaises(SystemExit) as ctx:
        mod.reassemble_pcap(abort_path, out_path)
      self.assertIn("Upload aborted by sender: boom", str(ctx.exception))

      # Duplicate QoS 1 delivery and data record omitting event_no
      dup_path = os.path.join(tmpdir, "dup_events.json")
      dup_events = [
          events[0],
          events[0],
          {"generation": "2026-08-21T00:00:00Z", "data": "Zm9v"},
          events[1],
          events[2],
      ]
      with open(dup_path, "w", encoding="utf-8") as f:
        json.dump(dup_events, f)
      dup_res = mod.reassemble_pcap(dup_path, out_path)
      self.assertEqual(dup_res["chunks"], 2)
      self.assertEqual(dup_res["sha256"], digest)

  def test_resolve_gateway_ip_requires_interface_ip_when_requested(self):
    """Verifies require_interface_ip raises ValueError instead of fallback."""
    with self.assertRaises(ValueError):
      resolve_gateway_ip("nonexistent_iface0", require_interface_ip=True)


if __name__ == "__main__":
  unittest.main()


