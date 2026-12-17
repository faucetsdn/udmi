#!/usr/bin/env python3
"""Unit tests for Spotter PassiveFamilyProvider and SpotterSystemManager."""

from datetime import datetime, timezone
import queue
import socket
import threading
import unittest
from unittest.mock import MagicMock, patch

from edge.spotter.src.manager.discovery import SpotterDiscoveryManager
from edge.spotter.src.manager.system import SpotterSystemManager
from edge.spotter.src.providers.passive import (
    PassiveFamilyProvider,
    PassiveScanRecord,
    decode_bacnet_bvll,
    extract_bacnet_iam,
)
from udmi.schema import (
    DiscoveryConfig,
    DiscoveryEvents,
    FamilyDiscoveryConfig,
    State,
)
from udmi.schema.common import Phase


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
    self.assertTrue(dec_mstp.sadr_is_mstp)
    self.assertEqual(dec_mstp.device_id, 500001)

    # Routed 6-byte Ethernet MAC SADR classifies as ethmac
    raw_eth = _build_bvlc_forwarded_npdu_routed_iam(
        "10.20.30.41", 47808, 7000, bytes.fromhex("aabbccddeeff"), 500002
    )
    dec_eth = decode_bacnet_bvll(raw_eth)
    self.assertEqual(dec_eth.snet, 7000)
    self.assertEqual(dec_eth.sadr, "AA:BB:CC:DD:EE:FF")
    self.assertTrue(dec_eth.sadr_is_ethmac)
    self.assertFalse(dec_eth.sadr_is_mstp)
    self.assertEqual(dec_eth.device_id, 500002)

    # Routed 6-byte B/IP SADR (IPv4 + 0xBAC0..0xBACF port) extracts endpoint
    bip_sadr = socket.inet_aton("10.20.30.42") + (47809).to_bytes(2, "big")
    raw_bip = _build_bvlc_forwarded_npdu_routed_iam(
        "192.168.1.254", 47808, 7001, bip_sadr, 500003
    )
    dec_bip = decode_bacnet_bvll(raw_bip, outer_ip="192.168.1.254")
    self.assertEqual(dec_bip.orig_ip, "10.20.30.42")
    self.assertEqual(dec_bip.orig_port, 47809)
    self.assertEqual(dec_bip.snet, 7001)
    self.assertIsNone(dec_bip.sadr)
    self.assertFalse(dec_bip.sadr_is_ethmac)
    self.assertFalse(dec_bip.sadr_is_mstp)
    self.assertEqual(dec_bip.device_id, 500003)

    # Multi-byte non-Ethernet SADR (e.g. 2-byte ARCNET/LonTalk) is not MS/TP
    raw_arc = _build_bvlc_forwarded_npdu_routed_iam(
        "10.20.30.43", 47808, 7002, b"\x12\x34", 500004
    )
    dec_arc = decode_bacnet_bvll(raw_arc)
    self.assertEqual(dec_arc.snet, 7002)
    self.assertEqual(dec_arc.sadr, "1234")
    self.assertFalse(dec_arc.sadr_is_ethmac)
    self.assertFalse(dec_arc.sadr_is_mstp)
    self.assertEqual(dec_arc.device_id, 500004)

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
    # 5. Direct BACnet/IP on alternate standard port 47809 (0xBAC1) + 2B SADR
    pkt_alt_port = _FakePacket({
        ether_cls: _FakeLayer(src="00:11:22:aa:bb:cc"),
        ip_cls: _FakeLayer(src="192.168.1.20"),
        udp_cls: _FakeLayer(
            sport=47809,
            dport=47809,
            payload=_build_bvlc_forwarded_npdu_routed_iam(
                "192.168.1.20", 47809, 8000, b"\x12\x34", 3001
            ),
        ),
    })
    # 6. I-Am-Router-To-Network updates discovered_routed_networks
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
        pkt_alt_port,
        pkt_router,
    ):
      provider._process_packet(pkt, holdoff_sec=0.0)

    published = []
    provider._flush_pending_records(
        "2026-12-08T00:00:00Z", lambda k, ev: published.append((k, ev))
    )

    self.assertEqual(len(published), 5)
    self.assertEqual([ev.event_no for _, ev in published], [1, 2, 3, 4, 5])
    self.assertEqual(
        provider.discovered_routed_networks, {6100, 7000, 8000, 9288}
    )

    # Plain router IP retains its own ethmac + rDNS host
    router_ev = [
        ev
        for k, ev in published
        if k == "192.168.1.10" and "mstp" not in ev.families
    ][0]
    self.assertEqual(router_ev.families["ethmac"].addr, "00:11:22:AA:BB:CC")
    self.assertEqual(router_ev.families["host"].addr, "host-192-168-1-10.local")

    # Forwarded 6-byte ethmac record
    eth_ev = [ev for k, ev in published if k == "10.20.30.40"][0]
    self.assertEqual(eth_ev.network, "7000")
    self.assertEqual(eth_ev.families["ethmac"].addr, "AA:BB:CC:DD:EE:FF")
    self.assertEqual(eth_ev.families["bacnet"].addr, "2001")
    self.assertEqual(eth_ev.families["bacnet"].port, 47809)
    self.assertNotIn("host", eth_ev.families)

    # Alternate BACnet/IP port 47809 with 2-byte SADR omits mstp/ethmac/host
    alt_ev = [ev for k, ev in published if k == "192.168.1.20"][0]
    self.assertEqual(alt_ev.network, "8000")
    self.assertEqual(alt_ev.families["bacnet"].addr, "3001")
    self.assertEqual(alt_ev.families["bacnet"].port, 47809)
    self.assertNotIn("mstp", alt_ev.families)
    self.assertNotIn("ethmac", alt_ev.families)
    self.assertNotIn("host", alt_ev.families)

    # Routed MS/TP sub-devices omit router L2 ethmac and router rDNS host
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
      self.assertNotIn("ethmac", ev.families)
      self.assertNotIn("host", ev.families)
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

    def slow_rdns_with_overlapping_packet(ip, **_kwargs):
      nonlocal rdns_calls
      del ip, _kwargs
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

    mgr._update_blob_state(
        "firmware", Phase.final, "gen-1", "checksum mismatch"
    )
    blob_state = mgr._blob_states["firmware"]
    self.assertEqual(blob_state.status.category, "blobset.blob.apply")
    self.assertEqual(blob_state.status.level, 500)
    self.assertEqual(blob_state.status.message, "checksum mismatch")
    self.assertTrue(blob_state.status.timestamp.endswith("Z"))
    mgr._update_blob_state("firmware", Phase.final, "gen-2")
    self.assertIsNone(mgr._blob_states["firmware"].status)

  @patch("edge.spotter.src.providers.passive.socket.gethostbyaddr")
  def test_flush_serialization_and_rdns_skipped_on_shutdown(
      self, mock_gethost
  ):
    """Serializes concurrent flushes and skips uncached rDNS on shutdown."""
    provider = PassiveFamilyProvider(interface="eth0")
    with provider._records_lock:
      provider._device_records.add(
          PassiveScanRecord(addr="10.0.0.50", mac="00:11:22:33:44:55")
      )

    # allow_rdns=False skips uncached socket.gethostbyaddr()
    published_no_rdns = []
    provider._flush_pending_records(
        "2026-12-08T00:00:00Z",
        lambda k, ev: published_no_rdns.append((k, ev)),
        allow_rdns=False,
    )
    mock_gethost.assert_not_called()
    self.assertEqual(len(published_no_rdns), 1)
    self.assertNotIn("host", published_no_rdns[0][1].families)

    # Concurrent flush waits on _flush_lock so slow rDNS cannot emit duplicates
    with provider._records_lock:
      provider._device_records.clear()
      provider._records_published.clear()
      provider._rdns_cache.clear()
      provider._device_records.add(
          PassiveScanRecord(addr="10.0.0.51", mac="00:11:22:33:44:56")
      )

    in_rdns = threading.Event()
    release_rdns = threading.Event()

    def blocking_rdns(ip):
      in_rdns.set()
      release_rdns.wait(timeout=2.0)
      return ("host-51.local", [], [ip])

    mock_gethost.side_effect = blocking_rdns
    published = []
    t1 = threading.Thread(
        target=provider._flush_pending_records,
        args=("2026-12-08T00:00:00Z", lambda k, ev: published.append((k, ev))),
    )
    t1.start()
    self.assertTrue(in_rdns.wait(timeout=2.0))

    second_done = threading.Event()

    def run_second():
      provider._flush_pending_records(
          "2026-12-08T00:00:00Z",
          lambda k, ev: published.append((k, ev)),
          allow_rdns=False,
      )
      second_done.set()

    t2 = threading.Thread(target=run_second)
    t2.start()
    release_rdns.set()
    t1.join(timeout=2.0)
    t2.join(timeout=2.0)
    self.assertTrue(second_done.is_set())
    self.assertEqual(len(published), 1)
    self.assertEqual(published[0][1].families["host"].addr, "host-51.local")

  @patch("edge.spotter.src.providers.passive.LOGGER.info")
  @patch("edge.spotter.src.providers.passive.scapy")
  def test_publish_error_preserves_event_count_and_completes_finally(
      self, mock_scapy, mock_log_info
  ):
    """Publish errors never advance event_count or skip -N / stats cleanup."""
    provider = PassiveFamilyProvider(
        interface="eth0", publish_interval_sec=60.0
    )
    rec_a = PassiveScanRecord(addr="10.0.0.1", mac="00:11:22:33:44:01")
    rec_b = PassiveScanRecord(addr="10.0.0.2", mac="00:11:22:33:44:02")
    with provider._records_lock:
      provider._device_records.update({rec_a, rec_b})
      provider._rdns_cache.update({"10.0.0.1": None, "10.0.0.2": None})

    published = []

    def flaky_publish(key, ev):
      if key == "10.0.0.1":
        raise RuntimeError("transient broker failure")
      published.append((key, ev))

    provider._flush_pending_records("2026-12-08T00:00:00Z", flaky_publish)
    self.assertEqual(
        [(k, ev.event_no) for k, ev in published], [("10.0.0.2", 1)]
    )
    self.assertEqual(provider._event_count, 1)
    self.assertNotIn(rec_a, provider._records_published)
    self.assertIn(rec_b, provider._records_published)

    # Full start_scan with finally flush error still emits -1 and logs once
    sniffer_ready = threading.Event()
    sniffer = MagicMock()
    sniffer.start.side_effect = lambda: (
        mock_scapy.sendrecv.AsyncSniffer.call_args.kwargs[
            "started_callback"
        ](),
        sniffer_ready.set(),
    )
    mock_scapy.sendrecv.AsyncSniffer.return_value = sniffer

    scan_events = []

    def scan_pub(key, ev):
      scan_events.append((key, ev.event_no))

    with (
        patch.object(
            provider,
            "_get_packet_counter_total",
            side_effect=[100, 125],
        ),
        patch.object(
            provider,
            "_flush_pending_records",
            side_effect=RuntimeError("boom in flush"),
        ),
    ):
      t = threading.Thread(
          target=provider.start_scan,
          args=(
              FamilyDiscoveryConfig(
                  generation="2026-12-08T00:00:00Z", scan_duration_sec=30
              ),
              scan_pub,
          ),
      )
      t.start()
      self.assertTrue(sniffer_ready.wait(timeout=2.0))
      provider.stop_scan()
      t.join(timeout=3.0)

    self.assertEqual(scan_events, [("self", 0), ("self", -1)])
    self.assertTrue(provider._scan_finished)
    self.assertFalse(provider._cancelled.is_set())
    stats_logs = [
        call
        for call in mock_log_info.call_args_list
        if call.args and "Passive scan stats:" in str(call.args[0])
    ]
    self.assertEqual(len(stats_logs), 1)

  @patch("edge.spotter.src.providers.passive.scapy")
  def test_early_cancel_during_start_marker_skips_sniffer(self, mock_scapy):
    """stop_scan during event_no=0 avoids spawning threads or AsyncSniffer."""
    provider = PassiveFamilyProvider(interface="eth0")
    published = []

    def cancel_on_start(key, ev):
      published.append((key, ev.event_no))
      if ev.event_no == 0:
        provider.stop_scan()

    provider.start_scan(
        FamilyDiscoveryConfig(
            generation="2026-12-08T00:00:00Z", scan_duration_sec=30
        ),
        cancel_on_start,
    )
    mock_scapy.sendrecv.AsyncSniffer.assert_not_called()
    self.assertEqual(published, [("self", 0), ("self", -1)])

  @patch("edge.spotter.src.providers.passive.scapy")
  def test_overlapping_scan_token_isolates_end_marker(self, mock_scapy):
    """Newer scan resetting _event_count does not corrupt older scan -N."""
    provider = PassiveFamilyProvider(
        interface="eth0", publish_interval_sec=60.0
    )
    sniffer_ready = threading.Event()
    sniffer = MagicMock()
    sniffer.start.side_effect = lambda: (
        mock_scapy.sendrecv.AsyncSniffer.call_args.kwargs[
            "started_callback"
        ](),
        sniffer_ready.set(),
    )
    mock_scapy.sendrecv.AsyncSniffer.return_value = sniffer

    published = []
    scan_thread = threading.Thread(
        target=provider.start_scan,
        args=(
            FamilyDiscoveryConfig(
                generation="2026-12-08T00:00:00Z", scan_duration_sec=30
            ),
            lambda k, ev: published.append((k, ev.event_no)),
        ),
    )
    scan_thread.start()
    self.assertTrue(sniffer_ready.wait(timeout=2.0))

    # Simulate 2 events published on scan 1, then scan 2 resetting _event_count
    with provider._event_lock:
      token1 = provider._scan_token
      provider._scan_event_counts[token1] = 2
      provider._scan_token = token1 + 1
      provider._event_count = 0
      provider._scan_finished = False

    provider.stop_scan()
    scan_thread.join(timeout=3.0)

    self.assertEqual(published, [("self", 0), ("self", -3)])
    self.assertFalse(provider._scan_finished)

  @patch("edge.spotter.src.providers.passive.scapy")
  def test_concurrent_stop_before_sniffer_start_still_stops_sniffer(
      self, mock_scapy
  ):
    """stop_scan between _sniffer assignment and start() stops local sniffer."""
    provider = PassiveFamilyProvider(
        interface="eth0", publish_interval_sec=60.0
    )
    events_log = []
    sniffer = MagicMock()

    def sniffer_start():
      # Simulate external stop_scan() having cleared _sniffer before start()
      provider.stop_scan()
      events_log.append("start")

    def sniffer_stop():
      events_log.append("stop")

    sniffer.start.side_effect = sniffer_start
    sniffer.stop.side_effect = sniffer_stop
    mock_scapy.sendrecv.AsyncSniffer.return_value = sniffer

    published = []
    provider.start_scan(
        FamilyDiscoveryConfig(
            generation="2026-12-08T00:00:00Z", scan_duration_sec=30
        ),
        lambda k, ev: published.append((k, ev.event_no)),
    )
    start_idx = events_log.index("start")
    self.assertIn("stop", events_log[start_idx + 1 :])
    self.assertEqual(published, [("self", 0), ("self", -1)])

  @patch("edge.spotter.src.providers.passive.scapy")
  def test_overlapping_scan_finally_does_not_stop_newer_scan(
      self, mock_scapy
  ):
    """Superseded scan cleanup must not stop newer scan sniffer or threads."""
    provider = PassiveFamilyProvider(
        interface="eth0", publish_interval_sec=60.0
    )
    sniffer_ready = threading.Event()
    sniffer1 = MagicMock()
    sniffer1.start.side_effect = lambda: (
        mock_scapy.sendrecv.AsyncSniffer.call_args.kwargs[
            "started_callback"
        ](),
        sniffer_ready.set(),
    )
    mock_scapy.sendrecv.AsyncSniffer.return_value = sniffer1

    published = []
    scan_thread = threading.Thread(
        target=provider.start_scan,
        args=(
            FamilyDiscoveryConfig(
                generation="2026-12-08T00:00:00Z", scan_duration_sec=30
            ),
            lambda k, ev: published.append((k, ev.event_no)),
        ),
    )
    scan_thread.start()
    self.assertTrue(sniffer_ready.wait(timeout=2.0))

    # Install newer scan state before scan 1 exits finally
    sniffer2 = MagicMock()
    thread2 = MagicMock()
    cancel2 = threading.Event()
    with provider._event_lock:
      token1 = provider._scan_token
      provider._scan_token = token1 + 1
      provider._scan_finished = False
    with provider._lock:
      old_cancel = provider._cancelled
      provider._cancelled = cancel2
      provider._sniffer = sniffer2
      provider._queue_thread = thread2
      provider._publisher_thread = thread2
    old_cancel.set()
    scan_thread.join(timeout=3.0)

    sniffer1.stop.assert_called()
    sniffer2.stop.assert_not_called()
    self.assertIs(provider._sniffer, sniffer2)
    self.assertIs(provider._cancelled, cancel2)
    self.assertFalse(cancel2.is_set())

  @patch("edge.spotter.src.manager.system.psutil")
  @patch("edge.spotter.src.manager.system.get_cpu_and_memory_metrics")
  def test_spotter_system_manager_psutil_fallback_rfc3339_z(
      self, mock_metrics, mock_psutil
  ):
    """psutil fallback emits RFC 3339 UTC Z timestamps without +00:00."""
    mock_metrics.return_value = {
        "mem_total_mb": None,
        "mem_free_mb": None,
        "load_1m": None,
    }
    mock_psutil.virtual_memory.return_value = MagicMock(
        total=4096 * 1024 * 1024, available=1024 * 1024 * 1024
    )
    mgr = SpotterSystemManager(max_mem_pct=90.0)
    published = []
    mgr.publish_event = lambda ev, cat: published.append((ev, cat))
    mgr.publish_metrics()

    self.assertEqual(len(published), 1)
    ev, cat = published[0]
    self.assertEqual(cat, "system")
    self.assertTrue(ev.timestamp.endswith("Z"))
    self.assertNotIn("+00:00", ev.timestamp)
    self.assertEqual(ev.metrics.mem_total_mb, 4096.0)
    self.assertEqual(ev.metrics.mem_free_mb, 1024.0)

  @patch(
      "edge.spotter.src.manager.discovery.resolve_gateway_ip",
      return_value="10.0.0.1",
  )
  @patch("edge.spotter.src.manager.discovery.check_safety_circuit_breaker")
  @patch("edge.spotter.src.manager.discovery.capture_packets")
  def test_discovery_manager_events_emit_rfc3339_z_timestamps(
      self, mock_capture, mock_cb, unused_mock_gw
  ):
    """DiscoveryEvents and DiscoveryUploads timestamps emit RFC 3339 UTC Z."""
    from udmi.schema import TraceDiscoveryConfig  # pylint: disable=import-outside-toplevel

    mock_cb.return_value = False
    mock_capture.return_value = iter([b"pcap-bytes"])

    mgr = SpotterDiscoveryManager(max_mem_pct=90.0)
    published = []
    mgr.publish_event = lambda ev, cat: published.append((ev, cat))
    mgr.publish_upload = lambda ev, sub, subset_key=None, **_kw: published.append(
        (ev, f"uploads/{sub}/{subset_key}" if subset_key else f"uploads/{sub}")
    )

    scan_key = ("scans", "pasv_1")
    scan_cfg = FamilyDiscoveryConfig(
        family="ipv4",
        generation="2026-12-08T00:00:00Z",
        scan_duration_sec=5,
        trace=TraceDiscoveryConfig(interface="eth0", max_bytes=100000),
    )
    mgr._config = DiscoveryConfig(scans={"pasv_1": scan_cfg})
    mgr._get_or_create_state(scan_key)
    run_token = object()
    mgr._active_runs[scan_key] = (run_token, None)
    mgr._handle_scan_result_for_key(
        scan_key,
        "10.0.0.5",
        DiscoveryEvents(
            generation="2026-12-08T00:00:00Z",
            family="ipv4",
            addr="10.0.0.5",
            event_no=1,
        ),
        run_token=run_token,
    )

    disc_ev, disc_cat = published[0]
    self.assertEqual(disc_cat, "discovery")
    self.assertTrue(disc_ev.timestamp.endswith("Z"))
    self.assertNotIn("+00:00", disc_ev.timestamp)

    mgr._run_trace_capture_key(
        scan_key,
        "ipv4",
        scan_cfg,
        run_token=run_token,
    )

    upload_ev, upload_cat = published[1]
    self.assertEqual(upload_cat, "uploads/discovery/pasv_1")
    self.assertTrue(upload_ev.timestamp.endswith("Z"))
    self.assertNotIn("+00:00", upload_ev.timestamp)
    state_entry = mgr._get_or_create_state(scan_key).status
    self.assertEqual(state_entry.category, "discovery.family.scan")
    self.assertTrue(state_entry.timestamp.endswith("Z"))

  @patch("edge.spotter.src.providers.passive.scapy")
  def test_early_cancel_wakes_sniffer_started_immediately(self, mock_scapy):
    """stop_scan wakes scan-local _sniffer_started without waiting 5s."""
    provider = PassiveFamilyProvider(
        interface="eth0", publish_interval_sec=60.0
    )
    in_start = threading.Event()

    class _DummySniffer:
      """Non-MagicMock sniffer stand-in entering sniffer_started.wait()."""

      def __init__(self):
        self.stopped = False

      def start(self):
        in_start.set()

      def stop(self):
        self.stopped = True

    dummy = _DummySniffer()
    mock_scapy.sendrecv.AsyncSniffer.return_value = dummy

    published = []
    scan_thread = threading.Thread(
        target=provider.start_scan,
        args=(
            FamilyDiscoveryConfig(
                generation="2026-12-08T00:00:00Z", scan_duration_sec=30
            ),
            lambda k, ev: published.append((k, ev.event_no)),
        ),
    )
    scan_thread.start()
    self.assertTrue(in_start.wait(timeout=2.0))
    provider.stop_scan()
    scan_thread.join(timeout=1.5)

    self.assertFalse(scan_thread.is_alive())
    self.assertTrue(dummy.stopped)
    self.assertIsNone(provider._sniffer_started)
    self.assertEqual(published, [("self", 0), ("self", -1)])


if __name__ == "__main__":
  unittest.main()
