#!/usr/bin/env python3
"""Unit tests for Spotter BacnetFamilyProvider UDMI spec & #1518 parity."""

import ipaddress
import tempfile
import threading
import time
import unittest
from unittest.mock import MagicMock, PropertyMock, patch

from BAC0.core.io.IOExceptions import NoResponseFromController
from BAC0.core.io.IOExceptions import SegmentationNotSupported
from BAC0.core.io.IOExceptions import Timeout as BacnetTimeout
from BAC0.core.io.IOExceptions import UnknownPropertyError
from BAC0.core.io.IOExceptions import UnrecognizedService
from edge.spotter.src.providers.bacnet import (
    BacnetFamilyProvider,
    _iter_bacnet_ip_targets,
    _parse_bacnet_addrs,
    _parse_bacnet_device_address,
    _parse_bacnet_networks,
)
from udmi.schema import DiscoveryEvents, FamilyDiscoveryConfig
from udmi.schema.common import Depth


def _make_point(
    *,
    name,
    desc,
    obj_type,
    addr,
    units_state=None,
    last_value=None,
    bacnet_props=None,
    writable=None,
):
  """Constructs a mock BAC0 point with explicit property attributes."""
  pt = MagicMock()
  pt.properties.name = name
  pt.properties.description = desc
  pt.properties.type = obj_type
  pt.properties.address = addr
  pt.properties.units_state = units_state
  pt.properties.bacnet_properties = bacnet_props
  pt.properties.writable = writable
  pt.lastValue = last_value
  return pt


def _make_router(*, source_network, destination_networks, address):
  """Constructs a mock BAC0 Router entry matching Lite.routing_table."""
  router = MagicMock()
  router.source_network = source_network
  router.destination_networks = destination_networks
  router.address = address
  return router


# pylint: disable=protected-access
class TestBacnetProviderCompliance(unittest.TestCase):
  """Tests for UDMI BACnet discovery spec compliance and #1518 netblocks."""

  def test_depth_validation_rejects_invalid_and_trace(self):
    """Unsupported depths raise ValueError before emitting start marker."""
    provider = BacnetFamilyProvider()
    for bad_depth in ("trace", Depth.trace, "invalid", "ping"):
      published = []
      cfg = FamilyDiscoveryConfig(
          generation="2026-12-04T00:00:00Z",
          depth=bad_depth,
      )
      with self.assertRaises(ValueError):
        provider.start_scan(cfg, lambda a, e, p=published: p.append((a, e)))
      self.assertEqual(published, [])

  def test_parse_networks_and_addrs_validation(self):
    """Validates BACnet networks, instance ranges, and IPv4/CIDR targets."""
    self.assertEqual(
        _parse_bacnet_networks(["9288", "6100", "9288"]), [9288, 6100]
    )
    for bad_net in ("0", "65535", "09288", "abc", 9288):
      with self.assertRaises(ValueError):
        _parse_bacnet_networks([bad_net])

    ranges, ips = _parse_bacnet_addrs(["1000-1999", "291842"])
    self.assertEqual(ranges, [(1000, 1999), (291842, 291842)])
    self.assertEqual(ips, [])

    ranges, ips = _parse_bacnet_addrs(
        ["192.168.1.0/30", "10.0.0.1", "10.0.0.2:47809"]
    )
    self.assertEqual(ranges, [])
    self.assertEqual(
        ips,
        [
            ipaddress.IPv4Network("192.168.1.0/30"),
            ipaddress.IPv4Network("10.0.0.1/32"),
            "10.0.0.2:47809",
        ],
    )
    self.assertEqual(
        list(_iter_bacnet_ip_targets(ips)),
        ["192.168.1.1", "192.168.1.2", "10.0.0.1", "10.0.0.2:47809"],
    )

    # Mixing instance IDs/ranges and IP/CIDR targets is rejected
    with self.assertRaises(ValueError):
      _parse_bacnet_addrs(["192.168.1.5", "1000-1999"])

    for bad_addr in (
        None,
        123,
        "",
        "   ",
        "-100",
        "0",
        "4194304",
        "0123",
        "200-100",
        "not-an-ip",
        "192.168.1.999",
        "192.168.1.0/33",
        "192.168.1.1:0",
        "192.168.1.1:70000",
        "fe80::/64",
    ):
      with self.assertRaises(ValueError):
        _parse_bacnet_addrs([bad_addr])

  def test_parse_bacnet_device_address_ip_ethmac_and_mstp(self):
    """Parses IPv4+port+ARP, routed 6-byte ethmac, and MS/TP addresses."""
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8") as f:
      f.write(
          "IP address       HW type     Flags       HW address            Mask"
          "     Device\n"
          "192.168.10.45    0x1         0x2         82:CC:18:9A:45:1C     *"
          "        eth0\n"
      )
      f.flush()
      net, fams = _parse_bacnet_device_address(
          "192.168.10.45", default_port=47808, arp_file=f.name
      )
      self.assertIsNone(net)
      self.assertEqual(fams["ipv4"].addr, "192.168.10.45")
      self.assertEqual(fams["ipv4"].port, 47808)
      self.assertEqual(fams["ethmac"].addr, "82:cc:18:9a:45:1c")

    net, fams = _parse_bacnet_device_address("6100:10")
    self.assertEqual(net, "6100")
    self.assertEqual(fams["mstp"].addr, "10")
    self.assertNotIn("ipv4", fams)

    # Routed 6-byte colon-hex MAC classifies as ethmac, not mstp
    net, fams = _parse_bacnet_device_address("6100:AA:BB:CC:DD:EE:FF")
    self.assertEqual(net, "6100")
    self.assertEqual(fams["ethmac"].addr, "aa:bb:cc:dd:ee:ff")
    self.assertNotIn("mstp", fams)

    # Empty suffix does not produce empty mstp addr
    net, fams = _parse_bacnet_device_address("6100:")
    self.assertIsNone(net)
    self.assertEqual(fams, {})

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_buckets_depth_routing_table_and_releases_socket(self, mock_bac0):
    """Buckets depth decodes Router entries, ports, and releases socket."""
    mock_client = MagicMock()
    mock_client.known_network_numbers = {6100}
    mock_client.routing_table = {
        "192.168.1.1": _make_router(
            source_network=6100,
            destination_networks={9288: 0},
            address="192.168.1.1",
        ),
        "192.168.1.2:47809": _make_router(
            source_network=6100,
            destination_networks={7000: 0},
            address="192.168.1.2:47809",
        ),
    }
    mock_bac0.lite.return_value = mock_client

    provider = BacnetFamilyProvider(bacnet_port=47808)
    published = []
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z",
        depth=Depth.buckets,
        networks=["9288", "6100"],
    )
    provider.start_scan(cfg, lambda k, ev: published.append((k, ev)))

    mock_client.what_is_network_number.assert_called_once()
    mock_client.whois_router_to_network.assert_called_once()
    mock_client.disconnect.assert_called_once()
    self.assertEqual([ev.event_no for _, ev in published], [0, 1, 2, -3])
    self.assertEqual(published[1][1].network, "6100")
    self.assertIsNone(published[1][1].families["ipv4"].addr)
    self.assertEqual(published[1][1].families["ipv4"].port, 47808)
    self.assertEqual(published[2][1].network, "9288")
    self.assertEqual(published[2][1].families["ipv4"].addr, "192.168.1.1")
    self.assertEqual(published[2][1].families["ipv4"].port, 47808)
    self.assertIsNone(published[1][1].addr)

    # Unfiltered buckets scan includes 7000 with non-default router port 47809
    published_all = []
    provider.start_scan(
        FamilyDiscoveryConfig(
            generation="2026-12-04T00:00:00Z",
            depth=Depth.buckets,
        ),
        lambda k, ev: published_all.append((k, ev)),
    )
    by_net = {
        ev.network: ev for _, ev in published_all if ev.network is not None
    }
    self.assertEqual(set(by_net.keys()), {"6100", "7000", "9288"})
    self.assertEqual(by_net["7000"].families["ipv4"].addr, "192.168.1.2")
    self.assertEqual(by_net["7000"].families["ipv4"].port, 47809)

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_system_depth_rpm_fallbacks_and_partial_hardware(self, mock_bac0):
    """Falls back on Segmentation/UnrecognizedService/[""]/None RPM."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client
    prop_values = {
        "objectName": "AHU-1",
        "vendorName": "Delta Controls",
        "firmwareRevision": "4.10r3",
        "modelName": None,
        "serialNumber": "SN-99482104",
        "description": "Main North Wing",
        "location": "Mechanical Room 2B",
        "applicationSoftwareVersion": "1.2.0",
        "vendorIdentifier": 8,
        "protocolVersion": 1,
        "protocolRevision": 14,
    }
    mock_client.read.side_effect = (
        lambda req, **_kw: prop_values[req.split()[-1]]
    )

    provider = BacnetFamilyProvider()
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z",
        depth=Depth.system,
    )

    for rpm_behavior in (
        SegmentationNotSupported("segmentation not supported"),
        UnrecognizedService("unrecognized service"),
        [""],
        None,
    ):
      mock_client.readMultiple.side_effect = (
          rpm_behavior
          if isinstance(rpm_behavior, Exception)
          else (lambda _req, v=rpm_behavior: v)
      )
      event = provider.discover_device("192.168.10.45", 291842, cfg)
      self.assertEqual(event.system.name, "AHU-1")
      self.assertEqual(event.system.hardware.make, "Delta Controls")
      self.assertEqual(event.system.hardware.model, "unknown")
      self.assertEqual(event.system.ancillary["firmware-revision"], "4.10r3")
      self.assertEqual(
          event.system.ancillary["application-software-version"], "1.2.0"
      )
      self.assertEqual(event.system.ancillary["vendor-identifier"], 8)
      self.assertIsNone(event.refs)

    # Empty RPM + all individual RP failures or None replies -> error status
    for rp_side_effect in (
        NoResponseFromController("timeout"),
        lambda _req, **_kw: None,
    ):
      mock_client.readMultiple.side_effect = lambda _req: [""]
      mock_client.read.side_effect = rp_side_effect
      err_event = provider.discover_device("192.168.10.45", 291842, cfg)
      self.assertIsNone(err_event.system)
      self.assertEqual(err_event.status.category, "discovery.device.enumerate")
      self.assertEqual(err_event.status.level, 500)

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_details_depth_canonical_refs_and_hyphenated_ancillary(
      self, mock_bac0
  ):
    """Details depth emits <TYPE>/<INST>, writable, and hyphenated keys."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client
    mock_client.readMultiple.return_value = [
        "AHU-1",
        "Delta",
        "4.10",
        "DSC",
        "SN-1",
        "Desc",
        "Loc",
        "1.0",
        8,
        1,
        14,
    ]
    mock_dev = MagicMock()
    mock_dev.points = [
        _make_point(
            name="ZN-T",
            desc="Zone Temp",
            obj_type="analogInput",
            addr="2",
            units_state="degrees-celsius",
            last_value=21.5,
            bacnet_props={
                "statusFlags": [False, False, False, False],
                "eventState": "normal",
                "outOfService": False,
                "covIncrement": 0.1,
            },
        ),
        _make_point(
            name="ZN-SP",
            desc="Setpoint",
            obj_type="analogValue",
            addr="12",
            units_state="degrees-celsius",
            last_value=22.0,
            bacnet_props={"priorityArray": None},
        ),
        _make_point(
            name="SF-CMD",
            desc="Fan Cmd",
            obj_type="binaryOutput",
            addr="21",
            units_state=None,
            last_value="On",
        ),
        _make_point(
            name="OCC-MODE",
            desc="Occupancy",
            obj_type="multiStateValue",
            addr="1",
            units_state=["Occupied", "Unoccupied"],
            last_value=1,
            bacnet_props={"priorityArray": [None] * 16},
        ),
        _make_point(
            name="UNCMD-AV",
            desc="Uncmd Value",
            obj_type="analogValue",
            addr="13",
            units_state="degrees-celsius",
            last_value=19.0,
            bacnet_props=None,
        ),
    ]
    mock_bac0.device.return_value = mock_dev

    provider = BacnetFamilyProvider()
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z",
        depth=Depth.details,
    )
    event = provider.discover_device("192.168.10.45", 291842, cfg)

    self.assertIn("AI/2", event.refs)
    self.assertEqual(event.refs["AI/2"].type, "analog-input")
    self.assertFalse(event.refs["AI/2"].writable)
    self.assertEqual(event.refs["AI/2"].ancillary["present-value"], 21.5)
    self.assertEqual(event.refs["AI/2"].ancillary["cov-increment"], 0.1)
    self.assertEqual(event.refs["AI/2"].ancillary["event-state"], "normal")

    self.assertIn("AV/12", event.refs)
    self.assertFalse(event.refs["AV/12"].writable)
    self.assertIn("AV/13", event.refs)
    self.assertFalse(event.refs["AV/13"].writable)

    self.assertIn("BO/21", event.refs)
    self.assertTrue(event.refs["BO/21"].writable)
    self.assertEqual(
        event.refs["BO/21"].possible_values, ["inactive", "active"]
    )

    self.assertIn("MSV/1", event.refs)
    self.assertTrue(event.refs["MSV/1"].writable)
    self.assertEqual(
        event.refs["MSV/1"].possible_values, ["Occupied", "Unoccupied"]
    )

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_targeted_instance_range_and_self_id_filtered(self, mock_bac0):
    """Instance ranges issue bounded Who-Is and exclude self device ID."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client
    mock_client.discoveredDevices = {
        ("192.168.1.10", 4194300): "Self",
        ("192.168.1.11", 1000): "InRange",
        ("192.168.1.12", 200): "InRangeSmall",
        ("192.168.1.13", 9999): "OutOfRange",
    }

    provider = BacnetFamilyProvider(unchanged_threshold_sec=1)
    published = []
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z",
        depth=Depth.entries,
        networks=["6100"],
        addrs=["150-250", "1000-1999"],
    )
    provider.start_scan(cfg, lambda k, ev: published.append((k, ev)))

    mock_client.discover.assert_called_once_with(
        networks=[6100], limits=(150, 250), global_broadcast=False, reset=True
    )
    mock_client.whois.assert_called_once_with(
        "6100:* 1000 1999", global_broadcast=False
    )
    # Numeric ordering: 200 before 1000
    self.assertEqual([k for k, _ in published], ["self", "200", "1000", "self"])
    self.assertEqual(published[1][1].network, "6100")

    # _issue_who_is stops between ranges when cancelled
    mock_client.discover.reset_mock()
    mock_client.whois.reset_mock()
    mock_client.discover.side_effect = lambda **_kw: provider._cancelled.set()
    provider._cancelled.clear()
    provider._active_networks = [6100]
    provider._active_instance_ranges = [(1, 10), (20, 30)]
    provider._issue_who_is(mock_client)
    mock_client.discover.assert_called_once()
    mock_client.whois.assert_not_called()

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_targeted_netblock_waits_and_does_not_misattribute_network(
      self, mock_bac0
  ):
    """Netblock scan waits for resolver and leaves unicast network unset."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client

    def fake_read(request, *_args):
      target_ip = request.split()[0]
      if target_ip == "192.168.1.14":
        time.sleep(0.05)
        return ("device", 1234)
      time.sleep(0.02)
      raise NoResponseFromController()

    mock_client.read.side_effect = fake_read

    provider = BacnetFamilyProvider(unchanged_threshold_sec=0)
    published = []
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z",
        depth=Depth.entries,
        networks=["6100"],
        addrs=["192.168.1.0/28"],
    )
    provider.start_scan(cfg, lambda k, ev: published.append((k, ev)))

    self.assertEqual([k for k, _ in published], ["self", "1234", "self"])
    self.assertEqual(published[1][1].families["ipv4"].addr, "192.168.1.14")
    self.assertEqual(published[1][1].families["ipv4"].port, 47808)
    self.assertIsNone(published[1][1].network)
    mock_client.disconnect.assert_called_once()

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_concurrent_stop_scan_stops_cleanly_without_late_publishes(
      self, mock_bac0
  ):
    """Concurrent stop_scan cancels netblock and prevents late publishes."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client
    first_read = threading.Event()

    def slow_read(request, *_args):
      first_read.set()
      time.sleep(0.15)
      if request.startswith("192.168.1.1 "):
        return ("device", 1234)
      raise NoResponseFromController()

    mock_client.read.side_effect = slow_read

    provider = BacnetFamilyProvider(unchanged_threshold_sec=5)
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z",
        depth=Depth.entries,
        addrs=["192.168.1.0/25"],
    )
    published = []
    scan_thread = threading.Thread(
        target=provider.start_scan,
        args=(cfg, lambda k, ev: published.append((k, ev))),
    )
    scan_thread.start()
    self.assertTrue(first_read.wait(timeout=2.0))
    provider.stop_scan()
    scan_thread.join(timeout=3.0)

    self.assertFalse(scan_thread.is_alive())
    self.assertLess(mock_client.read.call_count, 50)
    self.assertEqual(published[0][1].event_no, 0)
    item_events = published[1:-1]
    self.assertEqual(
        published[-1][1].event_no, -(len(item_events) + 1)
    )
    mock_client.disconnect.assert_called()

  def test_routed_bacnet_ip_and_0x_ethmac_address_parsing(self):
    """Parses routed IPv4+port@route and 0x<12-hex> Ethernet MAC addresses."""
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8") as f:
      f.write(
          "IP address       HW type     Flags       HW address            Mask"
          "     Device\n"
          "10.2.3.4         0x1         0x2         11:22:33:44:55:66     *"
          "        eth0\n"
      )
      f.flush()
      net, fams = _parse_bacnet_device_address(
          "6100:10.2.3.4:47809@192.168.1.1:47808",
          default_port=47808,
          arp_file=f.name,
      )
      self.assertEqual(net, "6100")
      self.assertEqual(fams["ipv4"].addr, "10.2.3.4")
      self.assertEqual(fams["ipv4"].port, 47809)
      self.assertEqual(fams["ethmac"].addr, "11:22:33:44:55:66")

      net, fams = _parse_bacnet_device_address(
          "6100:10.2.3.4", default_port=47808, arp_file=f.name
      )
      self.assertEqual(net, "6100")
      self.assertEqual(fams["ipv4"].addr, "10.2.3.4")
      self.assertEqual(fams["ipv4"].port, 47808)

    net, fams = _parse_bacnet_device_address(
        "6100:0xAABBCCDDEEFF@192.168.1.1:47808"
    )
    self.assertEqual(net, "6100")
    self.assertEqual(fams["ethmac"].addr, "aa:bb:cc:dd:ee:ff")
    self.assertNotIn("mstp", fams)

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_lazy_bacnet_properties_fetch_and_value_writable_rules(
      self, mock_bac0
  ):
    """Lazily triggers point.bacnet_properties and gates VALUE writability."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client

    pt_cmd = _make_point(
        name="AV-CMD",
        desc="Commandable AV",
        obj_type="analogValue",
        addr="1",
        units_state="degreesCelsius",
        last_value=21.0,
        bacnet_props={},
    )
    type(pt_cmd).bacnet_properties = PropertyMock(
        return_value={
            "priorityArray": [None] * 16,
            "statusFlags": [False, False, False, False],
        }
    )

    pt_err = _make_point(
        name="BV-ERR",
        desc="Error reading props",
        obj_type="binaryValue",
        addr="2",
        units_state=None,
        last_value="inactive",
        bacnet_props={},
    )
    type(pt_err).bacnet_properties = PropertyMock(
        side_effect=RuntimeError("RPM failed")
    )

    mock_dev = MagicMock()
    mock_dev.points = [pt_cmd, pt_err]
    mock_bac0.device.return_value = mock_dev

    provider = BacnetFamilyProvider()
    refs = provider.enumerate_refs("192.168.1.50 1234")
    self.assertTrue(refs["AV/1"].writable)
    self.assertEqual(
        refs["AV/1"].ancillary["status-flags"], [False, False, False, False]
    )
    self.assertFalse(refs["BV/2"].writable)
    self.assertEqual(refs["BV/2"].possible_values, ["inactive", "active"])

    # Cancellation stops point loop cleanly during an active scan
    provider._cancelled.set()
    self.assertEqual(
        provider.enumerate_refs("192.168.1.50 1234", client=mock_client), {}
    )

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_read_properties_individually_timeout_and_unknown_prop(
      self, mock_bac0
  ):
    """Aborts early on objectName timeout; tolerates UnknownPropertyError."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client
    provider = BacnetFamilyProvider()
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z", depth=Depth.system
    )

    # objectName timeout aborts after 1 ReadProperty call instead of 11
    for err in (
        NoResponseFromController("no response"),
        BacnetTimeout("timed out"),
    ):
      mock_client.readMultiple.side_effect = SegmentationNotSupported("no seg")
      mock_client.read.reset_mock()
      mock_client.read.side_effect = err
      event = provider.discover_device("192.168.1.50", 1234, cfg)
      self.assertIsNotNone(event.status)
      self.assertEqual(mock_client.read.call_count, 1)
      self.assertEqual(mock_client.read.call_args.kwargs.get("timeout"), 3)

    # UnknownPropertyError on optional field continues reading remaining props
    def rp_with_unknown(req, **_kw):
      prop = req.split()[-1]
      if prop == "firmwareRevision":
        raise UnknownPropertyError("unknown firmwareRevision")
      if prop == "objectName":
        return "AHU-2"
      if prop == "vendorName":
        return "Acme"
      return None

    mock_client.read.side_effect = rp_with_unknown
    event = provider.discover_device("192.168.1.50", 1234, cfg)
    self.assertEqual(event.system.name, "AHU-2")
    self.assertEqual(event.system.hardware.make, "Acme")
    self.assertNotIn("firmware-revision", event.system.ancillary or {})

    # Mid-loop cancellation returns padded 11-element list cleanly
    def rp_cancel_after_first(req, **_kw):
      provider._cancelled.set()
      return "AHU-Cancel" if req.endswith("objectName") else None

    mock_client.read.reset_mock()
    mock_client.read.side_effect = rp_cancel_after_first
    res = provider._read_properties_individually(
        mock_client, "192.168.1.50", 1234
    )
    self.assertEqual(len(res), 11)
    self.assertEqual(res[0], "AHU-Cancel")
    self.assertEqual(mock_client.read.call_count, 1)

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_start_scan_resets_state_for_post_scan_standalone_calls(
      self, mock_bac0
  ):
    """Validates atomically and clears scan state so standalone calls work."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client
    mock_client.discoveredDevices = {("192.168.1.10", 200): "Dev200"}
    mock_client.readMultiple.return_value = ["AHU", "Acme"] + [None] * 9
    mock_dev = MagicMock()
    mock_dev.points = [
        _make_point(
            name="P1",
            desc="Desc",
            obj_type="analogInput",
            addr="0",
            units_state="degreesCelsius",
            last_value=20.0,
        )
    ]
    mock_bac0.device.return_value = mock_dev

    provider = BacnetFamilyProvider(unchanged_threshold_sec=0)
    published = []
    scan_cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z",
        depth=Depth.entries,
        networks=["6100"],
        addrs=["100-300"],
    )
    provider.start_scan(scan_cfg, lambda k, ev: published.append((k, ev)))
    self.assertEqual(provider._active_networks, [])
    self.assertEqual(provider._active_instance_ranges, [])
    self.assertFalse(provider._active_is_ip_targeted)
    self.assertFalse(provider._cancelled.is_set())

    # Invalid config fails atomically before BAC0.lite or mutating state
    bad_cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z",
        depth=Depth.entries,
        addrs=["not-valid-target"],
    )
    mock_bac0.lite.reset_mock()
    with self.assertRaises(ValueError):
      provider.start_scan(bad_cfg, lambda k, ev: published.append((k, ev)))
    mock_bac0.lite.assert_not_called()

    # Post-scan standalone calls succeed without inheriting stale network=6100
    ev = provider.discover_device(
        "192.168.1.50",
        555,
        FamilyDiscoveryConfig(
            generation="2026-12-04T00:00:00Z", depth=Depth.refs
        ),
    )
    self.assertIsNone(ev.network)
    self.assertEqual(ev.system.name, "AHU")
    self.assertIn("AI/0", ev.refs)

  def test_issue_who_is_respects_deadline_between_ranges(self):
    """_issue_who_is stops when scan_duration_sec deadline has elapsed."""
    mock_client = MagicMock()
    provider = BacnetFamilyProvider()
    provider._active_networks = [6100]
    provider._active_instance_ranges = [(1, 10), (20, 30)]
    provider._issue_who_is(mock_client, deadline=time.monotonic() - 1.0)
    mock_client.discover.assert_not_called()
    mock_client.whois.assert_not_called()

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_routed_network_suppresses_global_broadcast_and_bare_ip_fallback(
      self, mock_bac0
  ):
    """Routed DNET scans drop bare-IP replies and avoid DNET misattribution."""
    mock_client = MagicMock()
    mock_client.routing_table = {
        "192.168.1.1": _make_router(
            source_network=100,
            destination_networks={6100: 0},
            address="192.168.1.1",
        )
    }
    mock_client.discoveredDevices = {
        ("192.168.1.50", 200): "LocalBareIp",
        ("6100:10", 300): "RoutedMstp",
    }
    mock_bac0.lite.return_value = mock_client

    provider = BacnetFamilyProvider(unchanged_threshold_sec=0)
    published = []
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z",
        depth=Depth.entries,
        networks=["6100"],
    )
    provider.start_scan(cfg, lambda k, ev: published.append((k, ev)))

    mock_client.discover.assert_called_once_with(
        networks=[6100], global_broadcast=False, reset=True
    )
    self.assertEqual([k for k, _ in published], ["self", "300", "self"])
    self.assertEqual(published[1][1].network, "6100")
    self.assertEqual(published[1][1].families["mstp"].addr, "10")

    # Direct discover_device with routed active network leaves bare IP unset
    provider._active_networks = [6100]
    try:
      ev = provider.discover_device("192.168.1.50", 200, cfg)
      self.assertIsNone(ev.network)
    finally:
      provider._active_networks = []

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_per_scan_cancel_and_token_prevent_straggler_leakage(
      self, mock_bac0
  ):
    """Per-scan cancel_event and token block stragglers across scans."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client
    provider = BacnetFamilyProvider()
    published = []

    old_cancel = threading.Event()
    old_cancel.set()
    with provider._publish_lock:
      provider._scan_token = 2
      provider._scan_finished = False
    fresh_cancel = threading.Event()
    provider._cancelled = fresh_cancel

    stale_ev = DiscoveryEvents(family="bacnet", addr="99")
    self.assertFalse(
        provider._publish_discovery_item(
            "99",
            stale_ev,
            lambda k, e: published.append((k, e)),
            cancel_event=old_cancel,
            scan_token=1,
        )
    )
    self.assertFalse(
        provider._publish_discovery_item(
            "99",
            stale_ev,
            lambda k, e: published.append((k, e)),
            cancel_event=fresh_cancel,
            scan_token=1,
        )
    )
    self.assertTrue(
        provider._publish_discovery_item(
            "100",
            DiscoveryEvents(family="bacnet", addr="100"),
            lambda k, e: published.append((k, e)),
            cancel_event=fresh_cancel,
            scan_token=2,
        )
    )
    self.assertEqual([k for k, _ in published], ["100"])

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_targeted_netblock_exits_immediately_after_resolver_finishes(
      self, mock_bac0
  ):
    """Targeted IP scan returns on resolver exit even with 300s threshold."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client
    mock_client.read.side_effect = NoResponseFromController("no reply")

    provider = BacnetFamilyProvider(unchanged_threshold_sec=300)
    published = []
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z",
        depth=Depth.entries,
        addrs=["192.168.1.5"],
    )
    t0 = time.monotonic()
    provider.start_scan(cfg, lambda k, ev: published.append((k, ev)))
    elapsed = time.monotonic() - t0
    self.assertLess(elapsed, 2.5)
    self.assertEqual([ev.event_no for _, ev in published], [0, -1])

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_start_scan_emits_end_marker_when_scan_step_raises(self, mock_bac0):
    """start_scan still emits negative completion marker if scan fails."""
    mock_client = MagicMock()
    mock_client.discover.side_effect = RuntimeError("who-is failed")
    mock_bac0.lite.return_value = mock_client

    provider = BacnetFamilyProvider()
    published = []
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z", depth=Depth.entries
    )
    with self.assertRaises(RuntimeError):
      provider.start_scan(cfg, lambda k, ev: published.append((k, ev)))
    self.assertEqual([ev.event_no for _, ev in published], [0, -1])
    self.assertFalse(provider._cancelled.is_set())

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_read_properties_individually_aborts_on_mid_sequence_timeout(
      self, mock_bac0
  ):
    """Fallback breaks on timeout at any index to avoid 30s+ stalls."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client
    provider = BacnetFamilyProvider()
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z", depth=Depth.system
    )

    # objectName UnknownPropertyError followed by timeout -> 2 calls, status 500
    def unknown_then_timeout(req, **_kw):
      if req.endswith("objectName"):
        raise UnknownPropertyError("no objectName")
      raise BacnetTimeout("timed out")

    mock_client.readMultiple.side_effect = SegmentationNotSupported("no seg")
    mock_client.read.side_effect = unknown_then_timeout
    err_ev = provider.discover_device("192.168.1.50", 1234, cfg)
    self.assertIsNotNone(err_ev.status)
    self.assertEqual(mock_client.read.call_count, 2)

    # objectName succeeds then vendorName times out -> 2 calls, partial system
    def name_then_timeout(req, **_kw):
      if req.endswith("objectName"):
        return "AHU-Partial"
      raise NoResponseFromController("dropped")

    mock_client.read.reset_mock()
    mock_client.read.side_effect = name_then_timeout
    partial_ev = provider.discover_device("192.168.1.50", 1234, cfg)
    self.assertEqual(partial_ev.system.name, "AHU-Partial")
    self.assertIsNone(partial_ev.status)
    self.assertEqual(mock_client.read.call_count, 2)

  def test_discover_buckets_stops_before_second_probe_when_cancelled(self):
    """_discover_buckets checks cancel_event between network/router probes."""
    mock_client = MagicMock()
    cancel_ev = threading.Event()
    mock_client.what_is_network_number.side_effect = cancel_ev.set
    provider = BacnetFamilyProvider()
    published = []
    provider._discover_buckets(
        mock_client,
        "2026-12-04T00:00:00Z",
        lambda k, ev: published.append((k, ev)),
        cancel_event=cancel_ev,
    )
    mock_client.what_is_network_number.assert_called_once()
    mock_client.whois_router_to_network.assert_not_called()
    self.assertEqual(published, [])

  def test_global_device_producer_handles_concurrent_dict_mutation(self):
    """Concurrent I-Am dict mutation retries instead of aborting scan."""

    class MutatingDict:
      """Simulates RuntimeError during concurrent bacpypes iteration."""

      def __init__(self):
        self.calls = 0

      def keys(self):
        self.calls += 1
        if self.calls == 1:
          raise RuntimeError("dictionary changed size during iteration")
        return [("192.168.1.25", 777)]

    mock_client = MagicMock()
    mock_client.discoveredDevices = MutatingDict()
    provider = BacnetFamilyProvider()
    devices = provider._global_device_producer(mock_client)
    self.assertEqual(devices, {("192.168.1.25", 777)})
    self.assertEqual(mock_client.discoveredDevices.calls, 2)

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_point_rpm_disabled_after_device_or_first_point_failure(
      self, mock_bac0
  ):
    """Skips point RPM when device RPM fell back or first point RPM fails."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client
    mock_client.readMultiple.side_effect = SegmentationNotSupported("no seg")
    mock_client.read.side_effect = (
        lambda req, **_kw: "AHU" if req.endswith("objectName") else None
    )

    pt1 = _make_point(
        name="P1",
        desc="D1",
        obj_type="analogValue",
        addr="1",
        bacnet_props={},
    )
    prop_mock_1 = PropertyMock(return_value={"priorityArray": [None] * 16})
    type(pt1).bacnet_properties = prop_mock_1

    mock_dev = MagicMock()
    mock_dev.points = [pt1]
    mock_bac0.device.return_value = mock_dev

    provider = BacnetFamilyProvider()
    ev = provider.discover_device(
        "192.168.1.50",
        1234,
        FamilyDiscoveryConfig(
            generation="2026-12-04T00:00:00Z", depth=Depth.details
        ),
    )
    prop_mock_1.assert_not_called()
    self.assertFalse(ev.refs["AV/1"].writable)

    # Standalone enumerate_refs disables point RPM after first segmentation err
    pt_a = _make_point(
        name="PA",
        desc="DA",
        obj_type="analogInput",
        addr="1",
        bacnet_props={},
    )
    pt_b = _make_point(
        name="PB",
        desc="DB",
        obj_type="analogValue",
        addr="2",
        bacnet_props={},
    )
    prop_a = PropertyMock(
        side_effect=RuntimeError("Segmentation not supported")
    )
    prop_b = PropertyMock(return_value={"priorityArray": [None] * 16})
    type(pt_a).bacnet_properties = prop_a
    type(pt_b).bacnet_properties = prop_b
    mock_dev.points = [pt_a, pt_b]

    refs = provider.enumerate_refs("192.168.1.50 1234")
    prop_a.assert_called_once()
    prop_b.assert_not_called()
    self.assertIn("AI/1", refs)
    self.assertFalse(refs["AV/2"].writable)

    # BAC0 Point.update_bacnet_properties() wraps empty SegmentationNotSupported
    # in Exception("Problem reading : ..."), keeping original on __context__.
    def raise_wrapped_bac0_seg():
      # pylint: disable=broad-exception-raised,raise-missing-from
      try:
        raise SegmentationNotSupported()
      except SegmentationNotSupported:
        raise Exception("Problem reading : PA | ")

    pt_wrap_a = _make_point(
        name="PA",
        desc="DA",
        obj_type="analogInput",
        addr="1",
        bacnet_props={},
    )
    pt_wrap_b = _make_point(
        name="PB",
        desc="DB",
        obj_type="analogValue",
        addr="2",
        bacnet_props={},
    )
    prop_wrap_a = PropertyMock(side_effect=raise_wrapped_bac0_seg)
    prop_wrap_b = PropertyMock(return_value={"priorityArray": [None] * 16})
    type(pt_wrap_a).bacnet_properties = prop_wrap_a
    type(pt_wrap_b).bacnet_properties = prop_wrap_b
    mock_dev.points = [pt_wrap_a, pt_wrap_b]

    refs = provider.enumerate_refs("192.168.1.50 1234")
    prop_wrap_a.assert_called_once()
    prop_wrap_b.assert_not_called()
    self.assertIn("AI/1", refs)
    self.assertFalse(refs["AV/2"].writable)

    # BAC0 silent timeout returns {} without raising; trip point_rpm_enabled
    pt_empty_a = _make_point(
        name="EA", desc="DA", obj_type="analogInput", addr="1", bacnet_props={}
    )
    pt_empty_b = _make_point(
        name="EB", desc="DB", obj_type="analogValue", addr="2", bacnet_props={}
    )
    prop_empty_a = PropertyMock(return_value={})
    prop_empty_b = PropertyMock(return_value={"priorityArray": [None] * 16})
    type(pt_empty_a).bacnet_properties = prop_empty_a
    type(pt_empty_b).bacnet_properties = prop_empty_b
    mock_dev.points = [pt_empty_a, pt_empty_b]

    refs = provider.enumerate_refs("192.168.1.50 1234")
    prop_empty_a.assert_called_once()
    prop_empty_b.assert_not_called()
    self.assertIn("AI/1", refs)
    self.assertFalse(refs["AV/2"].writable)

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_status_flags_normalized_to_booleans(self, mock_bac0):
    """Integer BitString statusFlags values normalize to JSON booleans."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client
    pt = _make_point(
        name="AI-SF",
        desc="With int statusFlags",
        obj_type="analogInput",
        addr="3",
        bacnet_props={"statusFlags": [0, 1, 0, 1]},
    )
    mock_dev = MagicMock()
    mock_dev.points = [pt]
    mock_bac0.device.return_value = mock_dev

    provider = BacnetFamilyProvider()
    refs = provider.enumerate_refs("192.168.1.50 1234")
    sf = refs["AI/3"].ancillary["status-flags"]
    self.assertEqual(sf, [False, True, False, True])
    self.assertTrue(all(isinstance(v, bool) for v in sf))

  def test_resolve_single_ip_ignores_late_reply_after_cancel(self):
    """Cancelled _resolve_single_ip does not leak late devices on return."""
    cancel_ev = threading.Event()
    mock_client = MagicMock()

    def slow_read(*_args):
      cancel_ev.set()
      return ("device", 9876)

    mock_client.read.side_effect = slow_read
    provider = BacnetFamilyProvider()
    provider._resolve_single_ip(mock_client, "192.168.1.50", cancel_ev)
    self.assertEqual(provider._targeted_devices_found, set())

  def test_iter_bacnet_ip_targets_deduplicates_cidrs_and_ports(self):
    """Deduplicates overlapping CIDRs and equivalent ip / ip:default_port."""
    targets = _parse_bacnet_addrs(
        [
            "192.168.1.0/30",
            "192.168.1.1",
            "192.168.1.1:47808",
            "192.168.1.2:47809",
            "192.168.1.2",
            "10.0.0.5:47808",
            "10.0.0.5",
        ]
    )[1]
    self.assertEqual(
        list(_iter_bacnet_ip_targets(targets)),
        [
            "192.168.1.1",
            "192.168.1.2",
            "192.168.1.2:47809",
            "10.0.0.5",
        ],
    )

  def test_devices_consumer_isolates_per_scan_resolver_thread(self):
    """Straggler _devices_consumer does not join a newer scan's resolver."""
    provider = BacnetFamilyProvider(unchanged_threshold_sec=0)
    provider._active_is_ip_targeted = True
    old_cancel = threading.Event()
    old_resolver = threading.Thread(target=lambda: None)
    old_resolver.start()
    old_resolver.join()

    stop_new_resolver = threading.Event()
    new_resolver = threading.Thread(
        target=stop_new_resolver.wait, kwargs={"timeout": 2.0}
    )
    new_resolver.start()
    try:
      with provider._lock:
        provider._resolver_thread = new_resolver
      provider._devices_consumer(
          MagicMock(),
          set,
          FamilyDiscoveryConfig(depth=Depth.entries),
          lambda _k, _e: None,
          cancel_event=old_cancel,
          scan_token=1,
          resolver_thread=old_resolver,
      )
      self.assertTrue(new_resolver.is_alive())
      self.assertFalse(old_cancel.is_set())
    finally:
      stop_new_resolver.set()
      new_resolver.join(timeout=2.0)

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_read_properties_individually_normalizes_property_not_implemented(
      self, mock_bac0
  ):
    """Normalizes BAC0's 'Property Not Implemented' sentinel to None."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client
    mock_client.readMultiple.side_effect = SegmentationNotSupported("no seg")

    def rp_with_sentinel(req, **_kw):
      prop = req.split()[-1]
      if prop == "objectName":
        return "AHU-3"
      if prop == "description":
        return "Property Not Implemented"
      return None

    mock_client.read.side_effect = rp_with_sentinel
    provider = BacnetFamilyProvider()
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z", depth=Depth.system
    )
    ev = provider.discover_device("192.168.1.50", 1234, cfg)
    self.assertEqual(ev.system.name, "AHU-3")
    self.assertIsNone(ev.system.description)

    # Sentinel alone does not count as success when all other properties fail
    def rp_only_sentinel(req, **_kw):
      if req.endswith("description"):
        return "Property Not Implemented"
      raise UnknownPropertyError("unknown")

    mock_client.read.side_effect = rp_only_sentinel
    err_ev = provider.discover_device("192.168.1.50", 1234, cfg)
    self.assertIsNone(err_ev.system)
    self.assertIsNotNone(err_ev.status)
    self.assertEqual(err_ev.status.level, 500)

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_non_default_bacnet_port_targets_devices_and_buckets(
      self, mock_bac0
  ):
    """Non-default bacnet_port preserves bacpypes 47808 address default."""
    targets = _parse_bacnet_addrs(
        [
            "192.168.1.5:47809",
            "192.168.1.6",
            "192.168.1.5/32",
            "192.168.1.7:47808",
        ]
    )[1]
    self.assertEqual(
        list(_iter_bacnet_ip_targets(targets, default_port=47809)),
        ["192.168.1.5:47809", "192.168.1.6:47809", "192.168.1.7"],
    )

    mock_client = MagicMock()
    mock_client.known_network_numbers = {6100}
    mock_client.routing_table = {
        "192.168.1.1": _make_router(
            source_network=6100,
            destination_networks={9288: 0},
            address="192.168.1.1",
        )
    }
    mock_bac0.lite.return_value = mock_client

    provider = BacnetFamilyProvider(bacnet_port=47809)
    cfg_entries = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z", depth=Depth.entries
    )
    ev_default = provider.discover_device("192.168.1.5", 100, cfg_entries)
    self.assertEqual(ev_default.families["ipv4"].port, 47808)
    ev_explicit = provider.discover_device(
        "192.168.1.5:47809", 101, cfg_entries
    )
    self.assertEqual(ev_explicit.families["ipv4"].port, 47809)

    published = []
    provider.start_scan(
        FamilyDiscoveryConfig(
            generation="2026-12-04T00:00:00Z", depth=Depth.buckets
        ),
        lambda k, ev: published.append((k, ev)),
    )
    by_net = {
        ev.network: ev for _, ev in published if ev.network is not None
    }
    self.assertEqual(by_net["6100"].families["ipv4"].port, 47809)
    self.assertEqual(by_net["9288"].families["ipv4"].addr, "192.168.1.1")
    self.assertEqual(by_net["9288"].families["ipv4"].port, 47808)


if __name__ == "__main__":
  unittest.main()
