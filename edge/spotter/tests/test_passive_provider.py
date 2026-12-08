#!/usr/bin/env python3
"""Unit tests for Spotter PassiveFamilyProvider and SpotterSystemManager."""

from datetime import datetime, timezone
import queue
import socket
import threading
import unittest
from unittest.mock import MagicMock, patch

from edge.spotter.src.manager.system import SpotterSystemManager
from edge.spotter.src.providers.passive import (
    PassiveFamilyProvider,
    PassiveScanRecord,
    decode_bacnet_bvll,
    extract_bacnet_iam,
)
from udmi.schema import FamilyDiscoveryConfig, State


class _FakeLayer:
  """Minimal packet layer stand-in supporting Scapy field attributes."""

  def __init__(self, **kwargs):
    for k, v in kwargs.items():
      setattr(self, k, v)


class _FakePacket:
  """Minimal dict-like Scapy packet mock supporting `Layer in pkt`."""

  def __init__(self, layers):
    self._layers = layers

  def __contains__(self, layer):
    return layer in self._layers

  def __getitem__(self, layer):
    return self._layers[layer]


def _build_bvlc_original_broadcast_iam(device_id: int) -> bytes:
  """Builds BVLC Original-Broadcast-NPDU carrying an unrouted BACnet I-Am."""
  apdu = b"\x10\x00\xc4" + ((8 << 22) | device_id).to_bytes(4, "big")
  npdu = b"\x01\x00"
  body = npdu + apdu
  return b"\x81\x0b" + (4 + len(body)).to_bytes(2, "big") + body


def _build_bvlc_forwarded_npdu_routed_iam(
    orig_ip: str,
    orig_port: int,
    snet: int,
    sadr_bytes: bytes,
    device_id: int,
    *,
    dnet: int = 0xFFFF,
    dadr_bytes: bytes = b"",
) -> bytes:
  """Builds BVLC Forwarded-NPDU with SNET/SADR + DNET/hop + I-Am."""
  apdu = b"\x10\x00\xc4" + ((8 << 22) | device_id).to_bytes(4, "big")
  control = 0x28  # Destination specifier (0x20) + Source specifier (0x08)
  npdu = bytearray([0x01, control])
  npdu += dnet.to_bytes(2, "big") + bytes([len(dadr_bytes)]) + dadr_bytes
  npdu += snet.to_bytes(2, "big") + bytes([len(sadr_bytes)]) + sadr_bytes
  npdu.append(0xFF)  # Hop count
  body = bytes(npdu) + apdu
  fwd_hdr = socket.inet_aton(orig_ip) + orig_port.to_bytes(2, "big")
  total_len = 4 + len(fwd_hdr) + len(body)
  return b"\x81\x04" + total_len.to_bytes(2, "big") + fwd_hdr + body


def _build_bvlc_iam_router_to_network(dnets: list[int]) -> bytes:
  """Builds BVLC Original-Broadcast-NPDU carrying I-Am-Router-To-Network."""
  net_msg = bytearray([0x01, 0x80, 0x01])  # v1, network-layer msg, msg=0x01
  for net in dnets:
    net_msg += net.to_bytes(2, "big")
  return b"\x81\x0b" + (4 + len(net_msg)).to_bytes(2, "big") + bytes(net_msg)


# pylint: disable=protected-access
class TestPassiveCompliance(unittest.TestCase):
  """Tests for passive BACnet decoding, deduplication, and system compliance."""

  def test_decode_bacnet_bvll_variants(self):
    """Decodes Original-Broadcast I-Am, Forwarded-NPDU, and Router msgs."""
    raw_orig = _build_bvlc_original_broadcast_iam(291842)
    dec = decode_bacnet_bvll(
        raw_orig, outer_ip="192.168.10.45", outer_port=47808
    )
    self.assertIsNotNone(dec)
    self.assertEqual(dec.device_id, 291842)
    self.assertEqual(dec.orig_ip, "192.168.10.45")
    self.assertEqual(dec.orig_port, 47808)
    self.assertIsNone(dec.snet)
    self.assertEqual(extract_bacnet_iam(raw_orig), 291842)

    # Forwarded-NPDU routed MS/TP device
    raw_mstp = _build_bvlc_forwarded_npdu_routed_iam(
        "10.20.30.40", 47809, 6100, bytes([12]), 500001
    )
    dec_mstp = decode_bacnet_bvll(raw_mstp, outer_ip="192.168.1.254")
    self.assertEqual(dec_mstp.orig_ip, "10.20.30.40")
    self.assertEqual(dec_mstp.orig_port, 47809)
    self.assertEqual(dec_mstp.snet, 6100)
    self.assertEqual(dec_mstp.sadr, "12")
    self.assertFalse(dec_mstp.sadr_is_ethmac)
    self.assertEqual(dec_mstp.device_id, 500001)

    # Routed 6-byte Ethernet MAC SADR classifies as ethmac
    raw_eth = _build_bvlc_forwarded_npdu_routed_iam(
        "10.20.30.41", 47808, 7000, bytes.fromhex("aabbccddeeff"), 500002
    )
    dec_eth = decode_bacnet_bvll(raw_eth)
    self.assertEqual(dec_eth.snet, 7000)
    self.assertEqual(dec_eth.sadr, "AA:BB:CC:DD:EE:FF")
    self.assertTrue(dec_eth.sadr_is_ethmac)
    self.assertEqual(dec_eth.device_id, 500002)

    # I-Am-Router-To-Network
    raw_rtr = _build_bvlc_iam_router_to_network([6100, 9288, 6100, 0, 65535])
    dec_rtr = decode_bacnet_bvll(raw_rtr)
    self.assertEqual(dec_rtr.iam_router_networks, (6100, 9288))
    self.assertIsNone(dec_rtr.device_id)

    # Non-NPDU BVLC function (0x00 BVLC-Result) returns None
    self.assertIsNone(decode_bacnet_bvll(b"\x81\x00\x00\x06\x00\x00"))
    self.assertIsNone(decode_bacnet_bvll(b"\x80\x0b\x00\x04"))

  def test_decode_bacnet_bvll_object_type_bounds_and_truncation(self):
    """Enforces Device object_type=8, 0 <= inst < 0x3FFFFF, safe bounds."""
    # Valid instance 0 (NPDU v1 and synthetic fallback)
    apdu_0 = b"\x10\x00\xc4" + ((8 << 22) | 0).to_bytes(4, "big")
    pkt_npdu_0 = b"\x81\x0b" + (6 + len(apdu_0)).to_bytes(2, "big") + (
        b"\x01\x00" + apdu_0
    )
    self.assertEqual(decode_bacnet_bvll(pkt_npdu_0).device_id, 0)
    pkt_syn_0 = b"\x81\x0b" + (6 + len(apdu_0)).to_bytes(2, "big") + (
        b"\x02\x00" + apdu_0
    )
    self.assertEqual(decode_bacnet_bvll(pkt_syn_0).device_id, 0)

    # Wildcard 0x3FFFFF (4194303) rejected in both NPDU v1 and fallback
    apdu_wild = b"\x10\x00\xc4" + ((8 << 22) | 0x3FFFFF).to_bytes(4, "big")
    pkt_npdu_wild = b"\x81\x0b" + (6 + len(apdu_wild)).to_bytes(2, "big") + (
        b"\x01\x00" + apdu_wild
    )
    self.assertIsNone(decode_bacnet_bvll(pkt_npdu_wild))
    pkt_syn_wild = b"\x81\x0b" + (6 + len(apdu_wild)).to_bytes(2, "big") + (
        b"\x02\x00" + apdu_wild
    )
    self.assertIsNone(decode_bacnet_bvll(pkt_syn_wild))

    # Non-Device BACnet object_type != 8 (e.g. type=0 analogInput) ignored
    apdu_ai = b"\x10\x00\xc4" + ((0 << 22) | 123).to_bytes(4, "big")
    pkt_npdu_ai = b"\x81\x0b" + (6 + len(apdu_ai)).to_bytes(2, "big") + (
        b"\x01\x00" + apdu_ai
    )
    self.assertIsNone(decode_bacnet_bvll(pkt_npdu_ai))
    pkt_syn_ai = b"\x81\x0b" + (6 + len(apdu_ai)).to_bytes(2, "big") + (
        b"\x02\x00" + apdu_ai
    )
    self.assertIsNone(decode_bacnet_bvll(pkt_syn_ai))

    # Truncated BVLC and NPDU frames safely return None
    for truncated in (
        b"\x81\x0b\x00",  # truncated BVLC header
        b"\x81\x04\x00\x0a\x0a\x00\x00\x01",  # truncated Forwarded-NPDU
        b"\x81\x0b\x00\x08\x01\x20\x10\x00",  # truncated DNET
        b"\x81\x0b\x00\x08\x01\x08\x17\xd4",  # truncated SNET
        b"\x81\x0b\x00\x0a\x01\x08\x17\xd4\x06\xaa\xbb",  # SLEN > remaining
    ):
      self.assertIsNone(decode_bacnet_bvll(truncated))

  @patch("edge.spotter.src.providers.passive.socket.gethostbyaddr")
  @patch("edge.spotter.src.providers.passive.scapy")
  def test_routed_devices_behind_router_ethmac_and_host_dedup(
      self, mock_scapy, mock_gethost
  ):
    """Deduplicates per (ip, snet, sadr, bacnet_id) and emits ethmac/host."""
    mock_gethost.side_effect = lambda ip: (
        ("host-" + ip.replace(".", "-") + ".local", [], [ip])
        if ip == "192.168.1.10"
        else ("10.20.30.40", [], [ip])
    )
    ether_cls = object()
    ip_cls = object()
    udp_cls = object()
    mock_scapy.layers.inet.Ether = ether_cls
    mock_scapy.layers.inet.IP = ip_cls
    mock_scapy.layers.inet.UDP = udp_cls

    provider = PassiveFamilyProvider(
        interface="eth0", publish_interval_sec=0.05
    )

    # 1. Plain IP packet from router IP 192.168.1.10 (lowercase MAC -> upper)
    pkt_ip = _FakePacket({
        ether_cls: _FakeLayer(src="00:11:22:aa:bb:cc"),
        ip_cls: _FakeLayer(src="192.168.1.10"),
    })
    # 2 & 3. Two distinct MS/TP devices behind the same router IP
    pkt_mstp_1 = _FakePacket({
        ether_cls: _FakeLayer(src="00:11:22:aa:bb:cc"),
        ip_cls: _FakeLayer(src="192.168.1.10"),
        udp_cls: _FakeLayer(
            sport=47808,
            dport=47808,
            payload=_build_bvlc_forwarded_npdu_routed_iam(
                "192.168.1.10", 47808, 6100, bytes([10]), 1001
            ),
        ),
    })
    pkt_mstp_2 = _FakePacket({
        ether_cls: _FakeLayer(src="00:11:22:aa:bb:cc"),
        ip_cls: _FakeLayer(src="192.168.1.10"),
        udp_cls: _FakeLayer(
            sport=47808,
            dport=47808,
            payload=_build_bvlc_forwarded_npdu_routed_iam(
                "192.168.1.10", 47808, 6100, bytes([11]), 1002
            ),
        ),
    })
    # 4. Routed 6-byte Ethernet MAC via Forwarded-NPDU (uses sadr as ethmac)
    pkt_eth_routed = _FakePacket({
        ether_cls: _FakeLayer(src="de:ad:be:ef:00:01"),
        ip_cls: _FakeLayer(src="192.168.1.254"),
        udp_cls: _FakeLayer(
            sport=47808,
            dport=47808,
            payload=_build_bvlc_forwarded_npdu_routed_iam(
                "10.20.30.40", 47809, 7000, bytes.fromhex("aabbccddeeff"), 2001
            ),
        ),
    })
    # 5. I-Am-Router-To-Network updates discovered_routed_networks
    pkt_router = _FakePacket({
        ether_cls: _FakeLayer(src="00:11:22:aa:bb:cc"),
        ip_cls: _FakeLayer(src="192.168.1.10"),
        udp_cls: _FakeLayer(
            sport=47808,
            dport=47808,
            payload=_build_bvlc_iam_router_to_network([9288]),
        ),
    })

    for pkt in (
        pkt_ip,
        pkt_ip,
        pkt_mstp_1,
        pkt_mstp_1,
        pkt_mstp_2,
        pkt_eth_routed,
        pkt_router,
    ):
      provider._process_packet(pkt, holdoff_sec=0.0)

    published = []
    provider._flush_pending_records(
        "2026-12-08T00:00:00Z", lambda k, ev: published.append((k, ev))
    )

    self.assertEqual(len(published), 4)
    self.assertEqual([ev.event_no for _, ev in published], [1, 2, 3, 4])
    self.assertEqual(provider.discovered_routed_networks, {6100, 7000, 9288})

    # Forwarded 6-byte ethmac record
    eth_ev = [ev for k, ev in published if k == "10.20.30.40"][0]
    self.assertEqual(eth_ev.network, "7000")
    self.assertEqual(eth_ev.families["ethmac"].addr, "AA:BB:CC:DD:EE:FF")
    self.assertEqual(eth_ev.families["bacnet"].addr, "2001")
    self.assertEqual(eth_ev.families["bacnet"].port, 47809)
    self.assertNotIn("host", eth_ev.families)

    # Same router IP emitted plain host + both distinct MS/TP devices
    mstp_evs = [
        ev
        for k, ev in published
        if k == "192.168.1.10" and "mstp" in ev.families
    ]
    self.assertEqual(len(mstp_evs), 2)
    self.assertEqual(
        {ev.families["mstp"].addr for ev in mstp_evs}, {"10", "11"}
    )
    self.assertEqual(
        {ev.families["bacnet"].addr for ev in mstp_evs}, {"1001", "1002"}
    )
    for ev in mstp_evs:
      self.assertEqual(ev.network, "6100")
      self.assertEqual(ev.families["ethmac"].addr, "00:11:22:AA:BB:CC")
      self.assertEqual(
          ev.families["host"].addr, "host-192-168-1-10.local"
      )
      self.assertNotIn("ether", ev.families)

  @patch("edge.spotter.src.providers.passive.socket.gethostbyaddr")
  @patch("edge.spotter.src.providers.passive.scapy")
  def test_passive_sec_holdoff_and_reemit(self, mock_scapy, mock_gethost):
    """Holdoff suppresses duplicates within passive_sec and allows after."""
    mock_gethost.side_effect = OSError("no dns")
    ip_cls = object()
    mock_scapy.layers.inet.Ether = object()
    mock_scapy.layers.inet.IP = ip_cls
    mock_scapy.layers.inet.UDP = object()

    provider = PassiveFamilyProvider(interface="eth0")
    pkt = _FakePacket({ip_cls: _FakeLayer(src="10.0.0.42")})
    published = []

    with patch(
        "edge.spotter.src.providers.passive.time.monotonic",
        side_effect=[100.0, 102.0, 110.0],
    ):
      provider._process_packet(pkt, holdoff_sec=5.0)
      provider._flush_pending_records(
          "2026-12-08T00:00:00Z", lambda k, ev: published.append((k, ev))
      )
      provider._process_packet(pkt, holdoff_sec=5.0)
      self.assertEqual(provider.passive_holdoff_count, 1)
      provider._process_packet(pkt, holdoff_sec=5.0)
      provider._flush_pending_records(
          "2026-12-08T00:00:00Z", lambda k, ev: published.append((k, ev))
      )

    self.assertEqual([ev.event_no for _, ev in published], [1, 2])

  @patch("edge.spotter.src.providers.passive.socket.gethostbyaddr")
  @patch("edge.spotter.src.providers.passive.scapy")
  def test_holdoff_reemission_preserved_when_rdns_spans_holdoff(
      self, mock_scapy, mock_gethost
  ):
    """Re-emission is preserved if new packet arrives during slow rDNS."""
    mock_gethost.side_effect = OSError("no dns")
    ip_cls = object()
    mock_scapy.layers.inet.Ether = object()
    mock_scapy.layers.inet.IP = ip_cls
    mock_scapy.layers.inet.UDP = object()

    provider = PassiveFamilyProvider(interface="eth0")
    pkt = _FakePacket({ip_cls: _FakeLayer(src="10.0.0.42")})
    published = []

    rdns_calls = 0

    def slow_rdns_with_overlapping_packet(ip):
      nonlocal rdns_calls
      del ip
      rdns_calls += 1
      if rdns_calls == 1:
        with patch(
            "edge.spotter.src.providers.passive.time.monotonic",
            return_value=110.0,
        ):
          provider._process_packet(pkt, holdoff_sec=5.0)

    with patch(
        "edge.spotter.src.providers.passive.time.monotonic",
        return_value=100.0,
    ):
      provider._process_packet(pkt, holdoff_sec=5.0)

    with patch.object(
        provider,
        "_resolve_host_cached",
        side_effect=slow_rdns_with_overlapping_packet,
    ):
      provider._flush_pending_records(
          "2026-12-08T00:00:00Z", lambda k, ev: published.append((k, ev))
      )
      provider._flush_pending_records(
          "2026-12-08T00:00:00Z", lambda k, ev: published.append((k, ev))
      )

    self.assertEqual(rdns_calls, 2)
    self.assertEqual([ev.event_no for _, ev in published], [1, 2])

  @patch("edge.spotter.src.providers.passive.socket.gethostbyaddr")
  @patch("edge.spotter.src.providers.passive.scapy")
  def test_external_stop_scan_drains_queue_before_end_marker(
      self, mock_scapy, mock_gethost
  ):
    """External stop_scan drains pkt_queue and flushes before -N marker."""
    mock_gethost.side_effect = OSError("no dns")
    ip_cls = object()
    mock_scapy.layers.inet.Ether = object()
    mock_scapy.layers.inet.IP = ip_cls
    mock_scapy.layers.inet.UDP = object()

    provider = PassiveFamilyProvider(
        interface="eth0", publish_interval_sec=60.0
    )
    published = []
    sniffer_ready = threading.Event()

    def fake_sniffer_start():
      cb = mock_scapy.sendrecv.AsyncSniffer.call_args.kwargs[
          "started_callback"
      ]
      cb()
      sniffer_ready.set()

    sniffer = MagicMock()
    sniffer.start.side_effect = fake_sniffer_start
    mock_scapy.sendrecv.AsyncSniffer.return_value = sniffer

    scan_thread = threading.Thread(
        target=provider.start_scan,
        args=(
            FamilyDiscoveryConfig(
                generation="2026-12-08T00:00:00Z", scan_duration_sec=30
            ),
            lambda k, ev: published.append((k, ev)),
        ),
    )
    scan_thread.start()
    self.assertTrue(sniffer_ready.wait(timeout=2.0))
    prn = mock_scapy.sendrecv.AsyncSniffer.call_args.kwargs["prn"]
    prn(_FakePacket({ip_cls: _FakeLayer(src="10.0.0.99")}))
    provider.stop_scan()
    scan_thread.join(timeout=3.0)

    self.assertFalse(scan_thread.is_alive())
    self.assertEqual([k for k, _ in published], ["self", "10.0.0.99", "self"])
    self.assertEqual([ev.event_no for _, ev in published], [0, 1, -2])
    self.assertFalse(provider._cancelled.is_set())

  @patch("edge.spotter.src.providers.passive.scapy")
  def test_start_scan_rejects_invalid_subnet_before_start_marker(
      self, mock_scapy
  ):
    """Invalid or IPv6 subnet_filter fails atomically without event_no=0."""
    del mock_scapy
    for bad_cidr in ("not-a-cidr", "fe80::/64"):
      provider = PassiveFamilyProvider(interface="eth0", subnet_filter=bad_cidr)
      published = []
      with self.assertRaises(ValueError):
        provider.start_scan(
            FamilyDiscoveryConfig(generation="2026-12-08T00:00:00Z"),
            lambda k, ev, p=published: p.append((k, ev)),
        )
      self.assertEqual(published, [])

  def test_per_scan_token_blocks_straggler_flush(self):
    """Stale scan_token or finished scan blocks late record publishes."""
    provider = PassiveFamilyProvider(interface="eth0")
    with provider._records_lock:
      provider._device_records.add(
          PassiveScanRecord(addr="10.0.0.5", mac="aa:bb:cc:dd:ee:ff")
      )
    with provider._event_lock:
      provider._scan_token = 2
      provider._scan_finished = False

    published = []
    provider._flush_pending_records(
        "2026-12-08T00:00:00Z",
        lambda k, ev: published.append((k, ev)),
        scan_token=1,
    )
    self.assertEqual(published, [])

    with provider._event_lock:
      provider._scan_finished = True
    provider._flush_pending_records(
        "2026-12-08T00:00:00Z",
        lambda k, ev: published.append((k, ev)),
        scan_token=2,
    )
    self.assertEqual(published, [])

  def test_queue_worker_empty_or_malformed_packet_exits_cleanly(self):
    """_queue_worker handles empty queue and bad packets gracefully."""
    cancel_ev = threading.Event()
    pkt_queue: queue.SimpleQueue = queue.SimpleQueue()
    pkt_queue.put(object())  # `IP in object()` raises TypeError inside process
    provider = PassiveFamilyProvider(interface="eth0")
    cancel_ev.set()
    provider._queue_worker(pkt_queue, None, cancel_event=cancel_ev)

  @patch("edge.spotter.src.manager.system.get_cpu_and_memory_metrics")
  def test_spotter_system_manager_schema_compliance(self, mock_metrics):
    """Verifies RFC3339 Z timestamps, startup log, status, update_state."""
    mock_metrics.return_value = {
        "mem_total_mb": 2048.0,
        "mem_free_mb": 1024.0,
        "load_1m": 0.1,
    }
    mgr = SpotterSystemManager(max_mem_pct=90.0)
    mgr._last_config_ts = "2026-12-08T01:00:00Z"
    mgr._restart_count = 3
    mgr._start_time = datetime(2026, 12, 8, 0, 0, 0, tzinfo=timezone.utc)

    state = State()
    mgr.update_state(state)
    self.assertTrue(state.timestamp.endswith("Z"))
    self.assertTrue(state.system.operation.operational)
    self.assertEqual(state.system.operation.restart_count, 3)
    self.assertEqual(state.system.operation.last_start, "2026-12-08T00:00:00Z")
    self.assertEqual(state.system.last_config, "2026-12-08T01:00:00Z")

    published = []
    mgr.publish_event = lambda ev, cat: published.append((ev, cat))
    mgr._publish_startup_event()
    mgr.publish_metrics()

    startup_ev, startup_cat = published[0]
    self.assertEqual(startup_cat, "system")
    self.assertTrue(startup_ev.timestamp.endswith("Z"))
    self.assertEqual(startup_ev.logentries[0].category, "system.base.ready")
    self.assertEqual(startup_ev.logentries[0].level, 200)
    self.assertTrue(startup_ev.logentries[0].timestamp.endswith("Z"))

    metrics_ev, metrics_cat = published[1]
    self.assertEqual(metrics_cat, "system")
    self.assertTrue(metrics_ev.timestamp.endswith("Z"))

    mgr._report_status(500, "apply failed")
    self.assertEqual(mgr.system_state.status.category, "system.config.apply")
    self.assertEqual(mgr.system_state.status.level, 500)
    self.assertTrue(mgr.system_state.status.timestamp.endswith("Z"))


if __name__ == "__main__":
  unittest.main()
