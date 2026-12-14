#!/usr/bin/env python3
"""Unit tests for Spotter parity comparison and spec-compliance tooling."""

from importlib.machinery import SourceFileLoader
from importlib.util import module_from_spec, spec_from_loader
import json
import os
import tempfile
import unittest


def _load_compare_field_parity():
  """Loads edge/spotter/bin/compare_field_parity as a Python module."""
  repo_root = os.path.abspath(
      os.path.join(os.path.dirname(__file__), "../../..")
  )
  script_path = os.path.join(
      repo_root, "edge", "spotter", "bin", "compare_field_parity"
  )
  loader = SourceFileLoader("compare_field_parity", script_path)
  spec = spec_from_loader("compare_field_parity", loader)
  module = module_from_spec(spec)
  loader.exec_module(module)
  return module


CFP = _load_compare_field_parity()


class TestParityTooling(unittest.TestCase):
  """Deterministic unit tests for compare_field_parity compliance checks."""

  def test_normalize_legacy_and_compare_spec_compliant_spotter(self):
    """Normalizes legacy quirks and passes canonical Spotter parity check."""
    legacy_events = [
        {
            "event_no": 0,
            "family": "bacnet",
            "timestamp": "2026-01-01T00:00:00Z",
        },
        {
            "event_no": 1,
            "family": "bacnet",
            "addr": "291842",
            "families": {"ipv4": {"addr": "10.0.0.5"}},
            "system": {
                "hardware": {"make": "ACME", "model": "X1"},
                "ancillary": {
                    "name": "AHU-1",
                    "description": "North AHU",
                    "firmware": "1.2",
                    "application_version": "3.4",
                },
            },
            "refs": {
                "AV:0": {
                    "name": "ZoneTemp",
                    "type": "analogValue",
                    "ancillary": {"present_value": "-5"},
                },
                "BI:1": {
                    "name": "FanStatus",
                    "type": "binaryInput",
                    "ancillary": {"present_value": "1.5"},
                },
            },
        },
        {"event_no": -2, "family": "bacnet"},
    ]
    spotter_raw = [
        {
            "event_no": 0,
            "family": "bacnet",
            "timestamp": "2026-01-01T00:00:01Z",
        },
        {
            "event_no": 1,
            "family": "bacnet",
            "addr": "291842",
            "families": {
                "ipv4": {"addr": "10.0.0.5", "port": 47808},
                "ethmac": {"addr": "00:11:22:33:44:55"},
            },
            "system": {
                "name": "AHU-1",
                "description": "North AHU",
                "hardware": {"make": "ACME", "model": "X1"},
                "ancillary": {
                    "firmware-revision": "1.2",
                    "application-software-version": "3.4",
                },
            },
            "refs": {
                "AV/0": {
                    "name": "ZoneTemp",
                    "type": "analog-value",
                    "writable": True,
                    "ancillary": {"present-value": -5},
                },
                "BI/1": {
                    "name": "FanStatus",
                    "type": "binary-input",
                    "writable": False,
                    "possible_values": ["inactive", "active"],
                    "ancillary": {"present-value": 1.5},
                },
            },
        },
        {"event_no": -2, "family": "bacnet"},
    ]
    spotter_cleaned = [CFP.clean_event(e) for e in spotter_raw]
    self.assertTrue(
        CFP.compare_events(
            legacy_events,
            spotter_cleaned,
            raw_spotter_events=spotter_raw,
        )
    )

  def test_validate_spotter_spec_compliance_catches_violations(self):
    """Detects null fields, missing ipv4 port, legacy keys, and bad refs."""
    bad_events = [
        {
            "event_no": 1,
            "family": "bacnet",
            "addr": "100",
            "optional": None,
            "families": {"ipv4": {"addr": "10.0.0.1"}},
            "system": {"ancillary": {"firmware": "1.0"}},
            "refs": {
                "AI:0": {
                    "type": "analogInput",
                    "ancillary": {"present_value": 10},
                }
            },
        }
    ]
    violations = CFP.validate_spotter_spec_compliance(bad_events)
    joined = "\n".join(violations)
    self.assertIn("explicit null fields", joined)
    self.assertIn("missing integer families.ipv4.port", joined)
    self.assertIn("non-standard key 'firmware'", joined)
    self.assertIn("non-canonical BACnet ref key 'AI:0'", joined)
    self.assertIn("non-hyphenated type 'analogInput'", joined)
    self.assertIn("missing boolean 'writable'", joined)
    self.assertIn("uses underscore 'present_value'", joined)

    self.assertFalse(
        CFP.compare_events(
            [{"event_no": 0}, {"event_no": 1}, {"event_no": -2}],
            [CFP.clean_event(e) for e in bad_events],
            raw_spotter_events=bad_events,
        )
    )

  def test_load_raw_and_cleaned_events_from_mosquitto_log(self):
    """Parses mosquitto_sub topic-prefixed JSONL preserving raw nulls."""
    with tempfile.NamedTemporaryFile("w", encoding="utf-8", delete=False) as tf:
      tf.write(
          "/r/REG/d/DEV/events/discovery "
          + json.dumps({"event_no": 0, "timestamp": "t0", "x": None})
          + "\n"
      )
      tf.write(
          "/r/REG/d/DEV/events/discovery "
          + json.dumps({"event_no": 1, "family": "ipv4", "addr": "10.0.0.2"})
          + "\n"
      )
      tf.write(
          "/r/REG/d/DEV/events/discovery "
          + json.dumps({"event_no": -2})
          + "\n"
      )
      path = tf.name

    try:
      raw = CFP.load_raw_events_from_file(path)
      cleaned = CFP.load_events_from_file(path)
      summary = CFP.extract_summary(cleaned)
      self.assertIsNone(raw[0]["x"])
      self.assertNotIn("x", cleaned[0])
      self.assertTrue(summary["has_start_event"])
      self.assertTrue(summary["has_stop_event"])
      self.assertIn("ipv4:10.0.0.2", summary["devices"])
    finally:
      os.unlink(path)

  def test_edge_cases_families_null_empty_ancillary_and_double_dash(self):
    """Handles null families, empty ancillary cleanup, and '--5' strings."""
    violations = CFP.validate_spotter_spec_compliance([
        {
            "event_no": 1,
            "family": "bacnet",
            "addr": "100",
            "families": None,
        },
        {
            "event_no": 2,
            "family": "bacnet",
            "addr": "101",
            "network": "9288",
            "refs": {
                "AI/0": {"type": "analog_input", "writable": False},
                "AV/1": {"type": 123, "writable": True},
                "BV/2": {"type": "binary input", "writable": False},
            },
        },
        {
            "event_no": 3,
            "family": "bacnet",
            "addr": "102",
            "network": "9288",
            "families": {"ethmac": {"addr": "00:11:22:33:44:55"}},
        },
    ])
    self.assertEqual(len(violations), 6)
    self.assertIn("explicit null fields", violations[0])
    self.assertIn("Event #0 (addr=100) missing families.ipv4", violations[1])
    self.assertIn("Event #1 (addr=101) missing families.ipv4", violations[2])
    self.assertIn("non-hyphenated type 'analog_input'", violations[3])
    self.assertIn("non-hyphenated type '123'", violations[4])
    self.assertIn("non-hyphenated type 'binary input'", violations[5])

    norm = CFP.normalize_legacy_event({
        "event_no": 1,
        "family": "bacnet",
        "addr": "100",
        "system": {
            "ancillary": {
                "name": "AHU-1",
                "description": "North AHU",
            }
        },
        "refs": {
            "AV:0": {
                "type": "analogValue",
                "ancillary": {"present_value": "--5"},
            }
        },
    })
    self.assertEqual(norm["system"]["name"], "AHU-1")
    self.assertEqual(norm["system"]["description"], "North AHU")
    self.assertNotIn("ancillary", norm["system"])
    self.assertEqual(
        norm["refs"]["AV/0"]["ancillary"]["present-value"],
        "--5",
    )

    non_bacnet = CFP.normalize_legacy_event({
        "event_no": 1,
        "family": "ether",
        "addr": "10.0.0.5",
        "families": {"ipv4": {"addr": "10.0.0.5"}},
        "refs": {"foo:bar": {"type": "rawPoint"}},
    })
    self.assertNotIn("port", non_bacnet["families"]["ipv4"])
    self.assertIn("foo:bar", non_bacnet["refs"])

    bad_evt_no = CFP.normalize_legacy_event({"event_no": "bad", "x": None})
    self.assertEqual(bad_evt_no, {"event_no": "bad"})
    bool_evt_no = CFP.normalize_legacy_event({"event_no": True, "x": None})
    self.assertEqual(bool_evt_no, {"event_no": True})

  def test_compare_events_field_parity_edge_cases(self):
    """Covers ethmac-only families, event_no order, and writable defaults."""
    legacy_events = [
        {"event_no": 0, "family": "bacnet", "timestamp": "t0"},
        {
            "event_no": 1,
            "family": "bacnet",
            "addr": "200",
            "network": "9288",
            "refs": {
                "AV:0": {"type": "analogValue"},
                "BI:0": {"type": "binaryInput"},
            },
        },
        {"event_no": -2, "family": "bacnet"},
    ]
    spotter_events = [
        {"event_no": 0, "family": "bacnet", "timestamp": "t1"},
        {
            "event_no": 5,
            "family": "bacnet",
            "addr": "200",
            "network": "9288",
            "families": {"ethmac": {"addr": "00:11:22:33:44:55"}},
            "refs": {
                "AV/0": {"type": "analog-value", "writable": False},
                "BI/0": {
                    "type": "binary-input",
                    "writable": False,
                    "possible_values": ["Off", "On"],
                },
            },
        },
        {"event_no": -2, "family": "bacnet"},
    ]
    self.assertTrue(
        CFP.compare_events(
            legacy_events,
            spotter_events,
            raw_spotter_events=spotter_events,
        )
    )

    legacy_events[1]["refs"]["AV:0"]["writable"] = True
    self.assertFalse(
        CFP.compare_events(
            legacy_events,
            spotter_events,
            raw_spotter_events=spotter_events,
        )
    )


if __name__ == "__main__":
  unittest.main()
