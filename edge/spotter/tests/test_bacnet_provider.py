#!/usr/bin/env python3
"""Unit tests for Spotter BacnetFamilyProvider UDMI spec & #1518 parity."""

import ipaddress
import tempfile
import time
import unittest
from unittest.mock import MagicMock, patch

from BAC0.core.io.IOExceptions import NoResponseFromController
from BAC0.core.io.IOExceptions import SegmentationNotSupported
from edge.spotter.src.providers.bacnet import (
    BacnetFamilyProvider,
    _iter_bacnet_ip_targets,
    _parse_bacnet_addrs,
    _parse_bacnet_device_address,
    _parse_bacnet_networks,
)
from udmi.schema import FamilyDiscoveryConfig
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

    ranges, ips = _parse_bacnet_addrs(
        ["1000-1999", "291842", "192.168.1.0/30", "10.0.0.1", "10.0.0.2:47809"]
    )
    self.assertEqual(ranges, [(1000, 1999), (291842, 291842)])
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
    """Parses IPv4+port+ARP ethmac and routed MS/TP <net>:<mac> addresses."""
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

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_buckets_depth_discovers_networks_and_releases_socket(
      self, mock_bac0
  ):
    """Buckets depth emits network+UDP port events and disconnects BAC0."""
    mock_client = MagicMock()
    mock_client.known_network_numbers = {9288, 6100}
    mock_client.routing_table = {9288: "r1", 7000: "r2"}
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
    self.assertEqual(published[1][1].families["ipv4"].port, 47808)
    self.assertIsNone(published[1][1].addr)
    self.assertEqual(published[2][1].network, "9288")

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_system_depth_segmentation_fallback_to_read_property(
      self, mock_bac0
  ):
    """Falls back to individual ReadProperty on SegmentationNotSupported."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client
    mock_client.readMultiple.side_effect = SegmentationNotSupported(
        "segmentation not supported"
    )
    prop_values = {
        "objectName": "AHU-1",
        "vendorName": "Delta Controls",
        "firmwareRevision": "4.10r3",
        "modelName": "DSC-1616E",
        "serialNumber": "SN-99482104",
        "description": "Main North Wing",
        "location": "Mechanical Room 2B",
        "applicationSoftwareVersion": "1.2.0",
        "vendorIdentifier": 8,
        "protocolVersion": 1,
        "protocolRevision": 14,
    }
    mock_client.read.side_effect = lambda req: prop_values[req.split()[-1]]

    provider = BacnetFamilyProvider()
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z",
        depth=Depth.system,
    )
    event = provider.discover_device("192.168.10.45", 291842, cfg)

    self.assertEqual(event.system.name, "AHU-1")
    self.assertEqual(event.system.hardware.make, "Delta Controls")
    self.assertEqual(event.system.ancillary["firmware-revision"], "4.10r3")
    self.assertEqual(
        event.system.ancillary["application-software-version"], "1.2.0"
    )
    self.assertEqual(event.system.ancillary["vendor-identifier"], 8)
    self.assertEqual(event.system.ancillary["protocol-version"], 1)
    self.assertEqual(event.system.ancillary["protocol-revision"], 14)
    self.assertIsNone(event.refs)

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

    self.assertEqual(mock_client.discover.call_count, 2)
    mock_client.discover.assert_any_call(
        networks=[6100], limits=(150, 250), global_broadcast=True, reset=True
    )
    mock_client.discover.assert_any_call(
        networks=[6100], limits=(1000, 1999), global_broadcast=True, reset=False
    )
    # Numeric ordering: 200 before 1000
    self.assertEqual([k for k, _ in published], ["self", "200", "1000", "self"])
    self.assertEqual(published[1][1].network, "6100")

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_targeted_netblock_waits_for_resolver_and_publishes_all(
      self, mock_bac0
  ):
    """Netblock scan waits for resolver thread even past idle threshold."""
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
        addrs=["192.168.1.0/28"],
    )
    provider.start_scan(cfg, lambda k, ev: published.append((k, ev)))

    self.assertEqual([k for k, _ in published], ["self", "1234", "self"])
    self.assertEqual(published[1][1].families["ipv4"].addr, "192.168.1.14")
    self.assertEqual(published[1][1].families["ipv4"].port, 47808)
    mock_client.disconnect.assert_called_once()

  @patch("edge.spotter.src.providers.bacnet.BAC0")
  def test_targeted_netblock_early_cancel_stops_bounded_resolver(
      self, mock_bac0
  ):
    """stop_scan cancels a large /25 netblock without queuing all hosts."""
    mock_client = MagicMock()
    mock_bac0.lite.return_value = mock_client

    def slow_read(*_args):
      time.sleep(0.2)
      raise NoResponseFromController()

    mock_client.read.side_effect = slow_read

    provider = BacnetFamilyProvider(unchanged_threshold_sec=5)
    cfg = FamilyDiscoveryConfig(
        generation="2026-12-04T00:00:00Z",
        depth=Depth.entries,
        addrs=["192.168.1.0/25"],
        scan_duration_sec=0.1,
    )
    published = []
    provider.start_scan(cfg, lambda k, ev: published.append((k, ev)))

    self.assertLess(mock_client.read.call_count, 50)
    mock_client.disconnect.assert_called_once()


if __name__ == "__main__":
  unittest.main()
