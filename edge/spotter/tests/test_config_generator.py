#!/usr/bin/env python3
"""Tests for Spotter site-model configuration generator utility."""

import json
import os
import shutil
import tempfile
import unittest

from edge.spotter.src.config_generator import generate_spotter_config
from edge.spotter.src.config_generator import parse_project_spec


class TestConfigGenerator(unittest.TestCase):
  """Unit tests for configuration generator functions."""

  def setUp(self):
    self.test_dir = tempfile.mkdtemp()
    self.site_path = os.path.join(self.test_dir, "sites", "test_site")
    os.makedirs(self.site_path, exist_ok=True)

    site_config = {
        "project_id": "test-project",
        "registry_id": "ZZ-TRI-FECTA",
        "cloud_region": "us-central1",
    }
    with open(
        os.path.join(self.site_path, "cloud_iot_config.json"),
        "w",
        encoding="utf-8",
    ) as f:
      json.dump(site_config, f)

    device_dir = os.path.join(self.site_path, "devices", "DSN-1")
    os.makedirs(device_dir, exist_ok=True)
    with open(
        os.path.join(device_dir, "rsa_private.pem"), "w", encoding="utf-8"
    ) as f:
      f.write("mock-key")
    with open(
        os.path.join(device_dir, "rsa_private.crt"), "w", encoding="utf-8"
    ) as f:
      f.write("mock-cert")

  def tearDown(self):
    shutil.rmtree(self.test_dir)

  def test_parse_project_spec_local_mqtt(self):
    """Verifies parsing of local mqtt project spec."""
    site_config = {"registry_id": "ZZ-TRI-FECTA", "cloud_region": "us-central1"}
    parsed = parse_project_spec("//mqtt/localhost:46432", site_config)
    self.assertEqual(parsed["iot_provider"], "mqtt")
    self.assertEqual(parsed["host"], "localhost")
    self.assertEqual(parsed["port"], 46432)
    self.assertEqual(parsed["auth_mechanism"], "udmi_local")

  def test_parse_project_spec_gref(self):
    """Verifies parsing of gref cloud IoT project spec."""
    site_config = {"registry_id": "ZZ-TRI-FECTA", "cloud_region": "us-central1"}
    parsed = parse_project_spec(
        "//gref/bos-platform-dev/my-namespace", site_config
    )
    self.assertEqual(parsed["iot_provider"], "gref")
    self.assertEqual(parsed["host"], "mqtt.googleapis.com")
    self.assertEqual(parsed["port"], 8883)
    self.assertEqual(parsed["auth_mechanism"], "jwt_gcp")
    self.assertEqual(parsed["registry_id"], "my-namespace~ZZ-TRI-FECTA")

  def test_parse_project_spec_rejects_unsupported_provider(self):
    """Verifies that removed/unsupported providers like clearblade fail fast."""
    site_config = {"registry_id": "ZZ-TRI-FECTA", "cloud_region": "us-central1"}
    with self.assertRaises(ValueError):
      parse_project_spec("//clearblade/bos-platform-dev/my-namespace", site_config)
    with self.assertRaises(ValueError):
      parse_project_spec("//gbos/bos-platform-dev/my-namespace", site_config)

  def test_generate_spotter_config(self):
    """Verifies configuration file generation from site model files."""
    out_path = os.path.join(self.test_dir, "out", "spotter_config.json")
    config = generate_spotter_config(
        site_path=self.site_path,
        project_spec="//mqtt/localhost:18883",
        device_id="DSN-1",
        out_path=out_path,
    )

    self.assertEqual(config["mqtt"]["device_id"], "DSN-1")
    self.assertEqual(config["mqtt"]["port"], 18883)
    self.assertEqual(config["system"]["metrics_rate_sec"], 300)
    self.assertTrue(os.path.isfile(out_path))

    # Test custom metrics_rate_sec override
    config_override = generate_spotter_config(
        site_path=self.site_path,
        project_spec="//mqtt/localhost:18883",
        device_id="DSN-1",
        metrics_rate_sec=10,
    )
    self.assertEqual(config_override["system"]["metrics_rate_sec"], 10)
    self.assertEqual(config_override["mqtt"]["algorithm"], "RS256")
    self.assertEqual(config_override["bacnet"], {})

  def test_generate_spotter_config_ec_key(self):
    """Verifies ES256 algorithm selection when EC key is found."""
    ec_device_dir = os.path.join(self.site_path, "devices", "EC-1")
    os.makedirs(ec_device_dir, exist_ok=True)
    with open(
        os.path.join(ec_device_dir, "ec_private.pem"), "w", encoding="utf-8"
    ) as f:
      f.write("mock-ec-key")

    config = generate_spotter_config(
        site_path=self.site_path,
        project_spec="//mqtt/localhost:18883",
        device_id="EC-1",
    )
    self.assertEqual(config["mqtt"]["algorithm"], "ES256")

  def test_generate_spotter_config_bacnet_ip_override(self):
    """Verifies explicit bacnet_ip argument override in config."""
    config = generate_spotter_config(
        site_path=self.site_path,
        project_spec="//mqtt/localhost:18883",
        device_id="DSN-1",
        bacnet_ip="192.168.1.5",
    )
    self.assertEqual(config["bacnet"]["ip"], "192.168.1.5")

  def test_generate_spotter_config_bacnet_ip_from_metadata(self):
    """Verifies bacnet IP and device_id extraction from device metadata.json."""
    device_dir = os.path.join(self.site_path, "devices", "DSN-1")
    metadata = {
        "localnet": {
            "families": {
                "bacnet": {
                    "ip": "10.0.0.42",
                    "addr": "291842",
                }
            }
        }
    }
    metadata_file = os.path.join(device_dir, "metadata.json")
    with open(metadata_file, "w", encoding="utf-8") as f:
      json.dump(metadata, f)

    config = generate_spotter_config(
        site_path=self.site_path,
        project_spec="//mqtt/localhost:18883",
        device_id="DSN-1",
    )
    self.assertEqual(config["bacnet"]["ip"], "10.0.0.42")
    self.assertEqual(config["bacnet"]["device_id"], 291842)

    # Wildcard BACnet device instance 4194303 (0x3FFFFF) is ignored
    metadata["localnet"]["families"]["bacnet"]["addr"] = "4194303"
    with open(metadata_file, "w", encoding="utf-8") as f:
      json.dump(metadata, f)
    config_wild = generate_spotter_config(
        site_path=self.site_path,
        project_spec="//mqtt/localhost:18883",
        device_id="DSN-1",
    )
    self.assertNotIn("device_id", config_wild["bacnet"])

    # Null metadata sub-objects do not raise AttributeError
    with open(metadata_file, "w", encoding="utf-8") as f:
      json.dump({"cloud": None, "localnet": {"families": None}}, f)
    config_nulls = generate_spotter_config(
        site_path=self.site_path,
        project_spec="//mqtt/localhost:18883",
        device_id="DSN-1",
    )
    self.assertEqual(config_nulls["bacnet"], {})

    # Non-ASCII Unicode digits in addr are ignored safely
    with open(metadata_file, "w", encoding="utf-8") as f:
      json.dump({"localnet": {"families": {"bacnet": {"addr": "²"}}}}, f)
    config_unicode = generate_spotter_config(
        site_path=self.site_path,
        project_spec="//mqtt/localhost:18883",
        device_id="DSN-1",
    )
    self.assertEqual(config_unicode["bacnet"], {})

    with open(metadata_file, "w", encoding="utf-8") as f:
      f.write("{corrupted_json")
    with self.assertRaises(ValueError):
      generate_spotter_config(
          site_path=self.site_path,
          project_spec="//mqtt/localhost:18883",
          device_id="DSN-1",
      )


if __name__ == "__main__":
  unittest.main()

