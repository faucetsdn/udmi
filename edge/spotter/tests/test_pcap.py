#!/usr/bin/env python3
"""Unit tests for tcpdump packet capture generator and buffer draining."""

import base64
import hashlib
import importlib.machinery
import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import MagicMock, patch

from edge.spotter.src.pcap import (
    GLOBAL_BACNET_DNET,
    _compute_udp_checksum,
    build_trace_bpf_filter,
    build_whois_bvll,
    build_whois_router_to_network_bvll,
    capture_packets,
    extract_bacnet_trace_observations,
    resolve_gateway_ip,
    run_bacnet_trace_whois_rounds,
    send_raw_bvll,
    validate_trace_interface,
)

_RealPopen = subprocess.Popen
REASSEMBLE_BIN = os.path.join(
    os.path.dirname(os.path.dirname(__file__)), "bin", "reassemble_pcap"
)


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
        monotonic_fn=lambda: (
            clock.__setitem__(0, clock[0] + 10.0) or clock[0]
        ),
    )
    self.assertEqual(len(timestamps), 2)
    # 4 sends/round: WIRTN + local Who-Is + global 0xFFFF + DNET 2001
    self.assertEqual(mock_send.call_count, 8)
    global_pdu = mock_send.call_args_list[-2].kwargs["pdu"]
    last_pdu = mock_send.call_args_list[-1].kwargs["pdu"]
    self.assertEqual(global_pdu, build_whois_bvll(dnet=GLOBAL_BACNET_DNET))
    self.assertEqual(last_pdu, build_whois_bvll(dnet=2001))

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

      # Identical QoS 1 duplicate delivery is deduplicated cleanly
      dup_path = os.path.join(tmpdir, "dup_events.json")
      dup_events = [events[0], events[0], events[1], events[2]]
      with open(dup_path, "w", encoding="utf-8") as f:
        json.dump(dup_events, f)
      dup_res = mod.reassemble_pcap(dup_path, out_path)
      self.assertEqual(dup_res["chunks"], 2)
      self.assertEqual(dup_res["sha256"], digest)

      # Conflicting duplicate chunk for same event_no fails
      conflict_path = os.path.join(tmpdir, "conflict_events.json")
      conflict_chunk = dict(events[0])
      conflict_chunk["data"] = base64.b64encode(b"DIFFERENT").decode("ascii")
      with open(conflict_path, "w", encoding="utf-8") as f:
        json.dump([events[0], conflict_chunk, events[1], events[2]], f)
      with self.assertRaises(SystemExit) as conflict_ctx:
        mod.reassemble_pcap(conflict_path, out_path)
      self.assertIn("Conflicting duplicate chunk", str(conflict_ctx.exception))

      # Sequence gap (e.g. {1, 3} with expected_chunks=2) fails contiguity check
      gap_path = os.path.join(tmpdir, "gap_events.json")
      gap_chunk = dict(events[1])
      gap_chunk["event_no"] = 3
      with open(gap_path, "w", encoding="utf-8") as f:
        json.dump([events[0], gap_chunk, events[2]], f)
      with self.assertRaises(SystemExit) as gap_ctx:
        mod.reassemble_pcap(gap_path, out_path)
      self.assertIn("Non-contiguous chunk sequence", str(gap_ctx.exception))

      # Bool, null, and missing event_no all fail cleanly with SystemExit
      for bad_evt_no in (False, True, None, "not-an-int"):
        bad_path = os.path.join(tmpdir, "bad_evt.json")
        with open(bad_path, "w", encoding="utf-8") as f:
          json.dump([{"event_no": bad_evt_no, "data": "Zm9v"}], f)
        with self.assertRaises(SystemExit) as bad_ctx:
          mod.reassemble_pcap(bad_path, out_path)
        self.assertIn("Invalid event_no", str(bad_ctx.exception))

      # Missing terminal EOF fails instead of silently exiting 0
      no_eof_path = os.path.join(tmpdir, "no_eof.json")
      with open(no_eof_path, "w", encoding="utf-8") as f:
        json.dump([events[0], events[1]], f)
      with self.assertRaises(SystemExit) as no_eof_ctx:
        mod.reassemble_pcap(no_eof_path, out_path)
      self.assertIn("Missing terminal EOF", str(no_eof_ctx.exception))

      # Multi-stream mosquitto_sub capture filters by terminal generation and
      # parses <subSetKey> from topic prefix
      mosq_path = os.path.join(tmpdir, "mosq.out")
      old_chunk = dict(events[0])
      old_chunk["generation"] = "2026-08-20T00:00:00Z"
      old_chunk["data"] = base64.b64encode(b"STALE_GEN").decode("ascii")
      with open(mosq_path, "w", encoding="utf-8") as f:
        for ev in [old_chunk, events[0], events[1], events[2]]:
          f.write(
              f"/r/REG/d/DEV-1/uploads/discovery/custom_scan {json.dumps(ev)}\n"
          )
      mosq_res = mod.reassemble_pcap(mosq_path, out_path)
      self.assertEqual(mosq_res["scan"], "custom_scan")
      self.assertEqual(mosq_res["sha256"], digest)

      # Conflicting terminal markers (abort + EOF) on same stream fail
      conflict_term_path = os.path.join(tmpdir, "conflict_term.json")
      abort_same_gen = {
          "generation": "2026-08-21T00:00:00Z",
          "family": "bacnet",
          "event_no": -1,
          "status": {
              "category": "discovery.family",
              "level": 500,
              "message": "boom",
          },
      }
      with open(conflict_term_path, "w", encoding="utf-8") as f:
        json.dump([events[0], events[1], abort_same_gen, events[2]], f)
      with self.assertRaises(SystemExit) as ct_ctx:
        mod.reassemble_pcap(conflict_term_path, out_path)
      self.assertIn("Conflicting terminal markers", str(ct_ctx.exception))

      # Multi-device wildcard mosquitto_sub isolates chunks by full device topic
      wild_path = os.path.join(tmpdir, "wild.out")
      other_dev_chunk = dict(events[0])
      other_dev_chunk["data"] = base64.b64encode(b"OTHER_DEV").decode("ascii")
      with open(wild_path, "w", encoding="utf-8") as f:
        f.write(
            "/r/REG/d/DEV-1/uploads/discovery/bacnet "
            f"{json.dumps(other_dev_chunk)}\n"
        )
        for ev in events:
          f.write(
              f"/r/REG/d/DEV-2/uploads/discovery/bacnet {json.dumps(ev)}\n"
          )
      wild_res = mod.reassemble_pcap(wild_path, out_path)
      self.assertEqual(wild_res["scan"], "bacnet")
      self.assertEqual(wild_res["sha256"], digest)

  def test_resolve_gateway_ip_requires_interface_ip_when_requested(self):
    """Verifies require_interface_ip raises ValueError instead of fallback."""
    with self.assertRaises(ValueError):
      resolve_gateway_ip("noiface0", require_interface_ip=True)

  def test_resolve_gateway_ip_returns_zero_on_explicit_iface_miss(self):
    """Verifies explicit interface SIOCGIFADDR failure returns 0.0.0.0."""
    ip = resolve_gateway_ip("noiface0", require_interface_ip=False)
    self.assertEqual(ip, "0.0.0.0")
    self.assertEqual(_compute_udp_checksum(ip, "255.255.255.255", b"\x00" * 8), 0)

  def test_cli_flag_injection_rejected_in_interface_and_filter(self):
    """Verifies leading dashes and bad chars are rejected for tcpdump safety."""
    for bad_iface in ("-w/tmp/out", "-r/etc/passwd", "eth0 -z sh", "a" * 16):
      with self.assertRaises(ValueError):
        validate_trace_interface(bad_iface)
    for bad_filter in ("-w/tmp/out", "  -r /etc/passwd", "-z /bin/sh"):
      with self.assertRaises(ValueError):
        build_trace_bpf_filter(bad_filter)
      with self.assertRaises(ValueError):
        list(capture_packets("eth0", bad_filter, 5, 1000))

  def test_extract_observations_recovers_after_false_positive_0x81(self):
    """Verifies invalid 0x81 match advances by 1 byte, not bvlc_len."""
    # False positive 0x81 0x0b with bvlc_len=16 right before a valid router msg
    fake_prefix = b"\x81\x0b\x00\x10\xff\xff"
    real_router = b"\x81\x0b\x00\x09\x01\x80\x01\x00\x64"  # I-Am-Router DNET=100
    dnets, _, _ = extract_bacnet_trace_observations(
        fake_prefix + real_router + b"\x00" * 16
    )
    self.assertIn(100, dnets)

  @patch("edge.spotter.src.pcap.check_safety_circuit_breaker")
  def test_capture_packets_forwards_max_mem_pct_and_sets_flag(self, mock_cb):
    """Verifies capture_packets forwards max_mem_pct and records CB trip."""
    mock_cb.return_value = True
    cb_flag = []
    chunks = list(
        capture_packets(
            "eth0",
            "udp port 47808",
            5,
            1000,
            max_mem_pct=72.5,
            circuit_breaker_flag=cb_flag,
        )
    )
    self.assertEqual(chunks, [])
    self.assertEqual(cb_flag, [True])
    mock_cb.assert_called_once_with(72.5)

  @patch("edge.spotter.src.pcap.send_raw_bvll")
  def test_whois_rounds_complete_on_short_and_medium_captures(self, mock_send):
    """Verifies 30s and 4s captures execute all 3 rounds without 15s trailing sleep."""
    for duration in (30, 4):
      mock_send.reset_mock()
      fake_now = [0.0]
      stop_evt = MagicMock(spec=threading.Event)
      stop_evt.is_set.return_value = False

      def _advance(timeout=None, clock=fake_now):
        if timeout:
          clock[0] += timeout
        return False

      stop_evt.wait.side_effect = _advance
      timestamps = []
      run_bacnet_trace_whois_rounds(
          discovered_routed_networks=set(),
          scan_round_timestamps=timestamps,
          stop_event=stop_evt,
          max_duration_sec=duration,
          interface="eth0",
          rounds=3,
          router_wait_sec=2.0,
          monotonic_fn=lambda clock=fake_now: clock[0],
      )
      self.assertEqual(len(timestamps), 3)
      self.assertLessEqual(fake_now[0], duration)

  def test_false_positive_0x81_large_len_does_not_stall_dnet_parsing(self):
    """Verifies coincidental 0x81 0x0b 0x05 0xdc does not block following DNET."""
    # 30-byte dummy prefix + false positive 0x81 0x0b len=1500 + real router
    false_pos = b"\x00" * 30 + b"\x81\x0b\x05\xdc"
    real_router = b"\x81\x0b\x00\x09\x01\x80\x01\x07\xd1"  # DNET=2001
    dnets, _, tail = extract_bacnet_trace_observations(false_pos + real_router)
    self.assertEqual(dnets, {2001})
    self.assertEqual(tail, b"")

  def test_truncated_ipv4_udp_bvll_breaks_and_preserves_next_tail(self):
    """Verifies verified truncated UDP/BVLL breaks instead of scanning inside."""
    # Construct valid IPv4 (20B) + UDP (8B) header claiming BVLL len=40 (udp_len=48)
    ipv4_hdr = bytearray(20)
    ipv4_hdr[0] = 0x45
    ipv4_hdr[9] = 17  # IPPROTO_UDP
    ipv4_hdr[12:16] = bytes([192, 168, 1, 50])
    udp_hdr = bytes([0xBA, 0xC0, 0xBA, 0xC0, 0x00, 48, 0x00, 0x00])
    # Truncated BVLL header claiming len=40, with an embedded coincidental valid router frame
    embedded_router = b"\x81\x0b\x00\x09\x01\x80\x01\x07\xd1"
    truncated_bvll = b"\x81\x0b\x00\x28" + b"\x01\x00" + embedded_router
    chunk = bytes(ipv4_hdr) + udp_hdr + truncated_bvll
    dnets, _, tail = extract_bacnet_trace_observations(chunk)
    self.assertEqual(dnets, set())
    self.assertEqual(tail, chunk)

  def test_extract_observations_records_passive_snet(self):
    """Verifies decoded.snet is added to discovered_dnets."""
    # BVLL Original-Broadcast-NPDU (0x0b), NPDU v1, ctrl=0x08 (SNET present),
    # SNET=3005 (0x0bbd), SLEN=1, SADR=0x05, APDU Unconfirmed I-Am dev=1234
    npdu = bytes([0x01, 0x08, 0x0B, 0xBD, 0x01, 0x05])
    apdu = bytes([0x10, 0x00, 0xC4, 0x02, 0x00, 0x04, 0xD2])
    bvll = bytes([0x81, 0x0B, 0x00, 4 + len(npdu) + len(apdu)]) + npdu + apdu
    dnets, obs, _ = extract_bacnet_trace_observations(bvll)
    self.assertIn(3005, dnets)
    self.assertEqual(len(obs), 1)
    self.assertEqual(obs[0][0], 1234)

  @patch("edge.spotter.src.pcap.send_raw_bvll", return_value=True)
  def test_whois_sends_global_before_per_dnet_loop(self, mock_send):
    """Verifies global Who-Is is transmitted before paced per-DNET probes."""
    stop_evt = threading.Event()
    run_bacnet_trace_whois_rounds(
        discovered_routed_networks={2001, 2002},
        stop_event=stop_evt,
        max_duration_sec=5,
        interface="eth0",
        rounds=1,
        router_wait_sec=0.0,
        dnet_pace_sec=0.0,
    )
    pdus = [call.kwargs["pdu"] for call in mock_send.call_args_list]
    global_pdu = build_whois_bvll(dnet=0xFFFF, unicast=False)
    dnet_2001_pdu = build_whois_bvll(dnet=2001, unicast=False)
    self.assertIn(global_pdu, pdus)
    self.assertIn(dnet_2001_pdu, pdus)
    self.assertLess(pdus.index(global_pdu), pdus.index(dnet_2001_pdu))

  @patch("edge.spotter.src.pcap.socket.socket")
  def test_send_raw_bvll_binds_explicit_src_ip(self, mock_sock_cls):
    """Verifies raw socket binds to src_ip when non-zero to match checksum."""
    mock_sock = MagicMock()
    mock_sock_cls.return_value.__enter__.return_value = mock_sock
    send_raw_bvll(
        pdu=build_whois_bvll(),
        dst_ip="255.255.255.255",
        src_ip="10.0.0.5",
        interface="eth0",
    )
    mock_sock.bind.assert_called_once_with(("10.0.0.5", 0))

    mock_sock.reset_mock()
    send_raw_bvll(
        pdu=build_whois_bvll(),
        dst_ip="255.255.255.255",
        src_ip="0.0.0.0",
        interface="eth0",
    )
    mock_sock.bind.assert_not_called()

  def test_reassemble_pcap_skips_non_upload_topics_and_strict_scoping(self):
    """Verifies non-upload topics are skipped, strict scoping, and TypeError."""
    raw = b"\xd4\xc3\xb2\xa1" + b"\x00" * 20
    b64 = base64.b64encode(raw).decode("ascii")
    sha = hashlib.sha256(raw).hexdigest()
    lines = [
        # Non-upload topic with event_no=0 must be ignored completely
        '/r/reg/d/dev1/events/discovery {"event_no": 0, "generation": "g1"}',
        # Valid upload stream
        (
            "/r/reg/d/dev1/uploads/discovery/bacnet "
            + json.dumps({
                "event_no": 1,
                "generation": "g1",
                "family": "bacnet",
                "data": b64,
            })
        ),
        # Untagged chunk without generation must not leak into scoped stream
        json.dumps({"event_no": 2, "family": "bacnet", "data": b64}),
        (
            "/r/reg/d/dev1/uploads/discovery/bacnet "
            + json.dumps({
                "event_no": -2,
                "generation": "g1",
                "family": "bacnet",
                "sha256": sha,
            })
        ),
    ]
    with tempfile.TemporaryDirectory() as tmpdir:
      in_path = os.path.join(tmpdir, "in.txt")
      out_path = os.path.join(tmpdir, "out.pcap")
      with open(in_path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
      res = subprocess.run(
          [sys.executable, REASSEMBLE_BIN, in_path, out_path],
          capture_output=True,
          text=True,
          check=False,
      )
      self.assertEqual(res.returncode, 0, res.stderr)
      with open(out_path, "rb") as f:
        self.assertEqual(f.read(), raw)

      # Non-string data must exit cleanly with decode error (catching TypeError)
      bad_path = os.path.join(tmpdir, "bad.txt")
      with open(bad_path, "w", encoding="utf-8") as f:
        f.write(
            json.dumps({"event_no": 1, "generation": "g1", "data": 12345})
            + "\n"
            + json.dumps({"event_no": -2, "generation": "g1", "sha256": sha})
            + "\n"
        )
      res_bad = subprocess.run(
          [sys.executable, REASSEMBLE_BIN, bad_path, out_path],
          capture_output=True,
          text=True,
          check=False,
      )
      self.assertNotEqual(res_bad.returncode, 0)
      self.assertIn("Failed to decode base64 chunk", res_bad.stderr)

      # Topic-less JSONL must isolate concurrent same-second traces by family
      raw_other = b"\xd4\xc3\xb2\xa1" + b"\xff" * 20
      b64_other = base64.b64encode(raw_other).decode("ascii")
      sha_other = hashlib.sha256(raw_other).hexdigest()
      mixed_path = os.path.join(tmpdir, "mixed_family.txt")
      with open(mixed_path, "w", encoding="utf-8") as f:
        f.write(
            "\n".join([
                json.dumps({
                    "event_no": 1,
                    "generation": "g1",
                    "family": "ether",
                    "data": b64_other,
                }),
                json.dumps({
                    "event_no": 1,
                    "generation": "g1",
                    "family": "bacnet",
                    "data": b64,
                }),
                json.dumps({
                    "event_no": -2,
                    "generation": "g1",
                    "family": "ether",
                    "sha256": sha_other,
                }),
                json.dumps({
                    "event_no": -2,
                    "generation": "g1",
                    "family": "bacnet",
                    "sha256": sha,
                }),
            ])
            + "\n"
        )
      res_mixed = subprocess.run(
          [sys.executable, REASSEMBLE_BIN, mixed_path, out_path],
          capture_output=True,
          text=True,
          check=False,
      )
      self.assertEqual(res_mixed.returncode, 0, res_mixed.stderr)
      with open(out_path, "rb") as f:
        self.assertEqual(f.read(), raw)


if __name__ == "__main__":
  unittest.main()


