"""Unit tests for BDNS-compliant device ID allocation in bin/dbo_merge."""

import importlib.machinery
import importlib.util
import json
from pathlib import Path
import re
import tempfile
import unittest
import yaml

REPO_ROOT = Path(__file__).resolve().parent.parent
BDNS_RE = re.compile(r"^[A-Z]{2,6}-[1-9][0-9]*\Z")


def _load_dbo_merge():
  script_path = REPO_ROOT / "bin" / "dbo_merge"
  loader = importlib.machinery.SourceFileLoader("dbo_merge", str(script_path))
  spec = importlib.util.spec_from_loader(loader.name, loader)
  module = importlib.util.module_from_spec(spec)
  loader.exec_module(module)
  return module


DBO_MERGE = _load_dbo_merge()


class DboMergeBdnsDeviceIdTest(unittest.TestCase):
  """Verify bin/dbo_merge assigns BDNS-compliant IDs to virtual devices."""

  def _write_device(self, site_dir: Path, device_id: str, metadata: dict):
    dev_dir = site_dir / "devices" / device_id
    dev_dir.mkdir(parents=True, exist_ok=True)
    (dev_dir / "metadata.json").write_text(
        json.dumps(metadata, indent=2), encoding="utf-8"
    )

  def _merge(self, tmp_path: Path, site_dir: Path, dbo_config: dict):
    yaml_path = tmp_path / "building_config.yaml"
    yaml_path.write_text(
        yaml.safe_dump(dbo_config, sort_keys=False), encoding="utf-8"
    )
    DBO_MERGE.merge_dbo_config(yaml_path, site_dir)

  def test_virtual_devices_get_bdns_ids_and_facilities_preserved(self):
    with tempfile.TemporaryDirectory() as tmp:
      tmp_path = Path(tmp)
      site_dir = tmp_path / "site_model"
      dbo_config = {
          "guid-bldg": {
              "code": "ZZ-TRI-FECTA",
              "type": "FACILITIES/BUILDING",
          },
          "guid-floor": {
              "code": "ZZ-TRI-FECTA-1",
              "type": ["FACILITIES/FLOOR"],
          },
          "guid-ashp-2": {
              "code": "ZZ-TRI-FECTA:ASHP:HP 2-1B",
              "type": "HVAC/ASHP_SS_HP2SWDSC",
          },
          "guid-ashp-1": {
              "code": "ZZ-TRI-FECTA:ASHP:HP 1-1A",
              "type": "HVAC/ASHP_SS_HP2SWDSC",
          },
          "guid-chws": {
              "code": "ZZ-TRI-FECTA:CHWS:CHW_SYSTEM",
          },
          "guid-typeless": {
              "code": "device2720802",
              "type": "UNTYPED/TYPELESS",
          },
          "guid-list-type": {
              "code": "ZZ-TRI-FECTA:VAV:VAVCO 1-1",
              "type": ["HVAC/VAV_SD_CSP", "HVAC/DMP"],
          },
      }

      self._merge(tmp_path, site_dir, dbo_config)

      device_dirs = sorted(p.name for p in (site_dir / "devices").iterdir())
      self.assertEqual(
          device_dirs, ["ASHP-1", "ASHP-2", "CHWS-1", "DEV-1", "VAV-1"]
      )
      for dev_id in device_dirs:
        self.assertRegex(dev_id, BDNS_RE)

      # Deterministic sort by code assigns HP 1-1A -> ASHP-1, HP 2-1B -> ASHP-2
      ashp1 = json.loads(
          (site_dir / "devices" / "ASHP-1" / "metadata.json").read_text(
              encoding="utf-8"
          )
      )
      self.assertEqual(ashp1["system"]["guid"], "guid-ashp-1")
      self.assertEqual(
          ashp1["localnet"]["families"]["bacnet"]["name"],
          "ZZ-TRI-FECTA:ASHP:HP 1-1A",
      )

      # FACILITIES entities (string or list type) stay under externals
      self.assertTrue(
          (
              site_dir / "externals" / "facilities" / "ZZ-TRI-FECTA.json"
          ).is_file()
      )
      self.assertTrue(
          (
              site_dir / "externals" / "facilities" / "ZZ-TRI-FECTA-1.json"
          ).is_file()
      )
      self.assertNotIn("ZZ-TRI-FECTA", device_dirs)
      self.assertNotIn("ZZ-TRI-FECTA-1", device_dirs)

  def test_avoids_collision_with_existing_untracked_physical_devices(self):
    with tempfile.TemporaryDirectory() as tmp:
      tmp_path = Path(tmp)
      site_dir = tmp_path / "site_model"
      self._write_device(
          site_dir,
          "VAV-1",
          {"timestamp": "2026-01-01T00:00:00Z", "version": "1.5.3"},
      )
      dbo_config = {
          "guid-virt-vav": {
              "code": "ZZ-TRI-FECTA:VAV:VAVCO_1-1-51",
              "type": "HVAC/VAV_SD",
          }
      }

      self._merge(tmp_path, site_dir, dbo_config)

      device_dirs = sorted(p.name for p in (site_dir / "devices").iterdir())
      self.assertEqual(device_dirs, ["VAV-1", "VAV-2"])
      vav1 = json.loads(
          (site_dir / "devices" / "VAV-1" / "metadata.json").read_text(
              encoding="utf-8"
          )
      )
      self.assertNotIn("system", vav1)

  def test_idempotent_remerge_preserves_guid_and_legacy_ext_id(self):
    with tempfile.TemporaryDirectory() as tmp:
      tmp_path = Path(tmp)
      site_dir = tmp_path / "site_model"
      self._write_device(
          site_dir,
          "PMP-9",
          {
              "timestamp": "2026-01-01T00:00:00Z",
              "version": "1.5.3",
              "externals": {"dbo": {"ext_id": "guid-legacy"}},
          },
      )
      first_config = {
          "guid-b": {
              "code": "ZZ-TRI-FECTA:ASHP:HP 2-1B",
              "type": "HVAC/ASHP_SS",
          },
          "guid-legacy": {
              "code": "ZZ-TRI-FECTA:PMP:PCHWP_1",
              "type": "HVAC/PMP_SS",
          },
      }
      self._merge(tmp_path, site_dir, first_config)
      self.assertTrue((site_dir / "devices" / "ASHP-1").is_dir())
      self.assertTrue((site_dir / "devices" / "PMP-9").is_dir())
      self.assertFalse((site_dir / "devices" / "PMP-1").exists())

      # Adding an entity that sorts earlier must not rename guid-b from ASHP-1
      second_config = {
          "guid-a": {
              "code": "ZZ-TRI-FECTA:ASHP:HP 1-1A",
              "type": "HVAC/ASHP_SS",
          },
          "guid-b": {
              "code": "ZZ-TRI-FECTA:ASHP:HP 2-1B",
              "type": "HVAC/ASHP_SS",
          },
      }
      self._merge(tmp_path, site_dir, second_config)

      ashp1 = json.loads(
          (site_dir / "devices" / "ASHP-1" / "metadata.json").read_text(
              encoding="utf-8"
          )
      )
      ashp2 = json.loads(
          (site_dir / "devices" / "ASHP-2" / "metadata.json").read_text(
              encoding="utf-8"
          )
      )
      self.assertEqual(ashp1["system"]["guid"], "guid-b")
      self.assertEqual(ashp2["system"]["guid"], "guid-a")

  def test_legacy_ext_id_dir_not_clobbered_by_conflicting_bdns_code(self):
    with tempfile.TemporaryDirectory() as tmp:
      tmp_path = Path(tmp)
      site_dir = tmp_path / "site_model"
      self._write_device(
          site_dir,
          "AC-1",
          {
              "timestamp": "2026-01-01T00:00:00Z",
              "version": "1.5.3",
              "externals": {"dbo": {"ext_id": "guid-old"}},
          },
      )
      dbo_config = {
          "guid-new": {
              "code": "AC-1",
              "type": "HVAC/AC_SS",
          },
      }

      self._merge(tmp_path, site_dir, dbo_config)

      device_dirs = sorted(p.name for p in (site_dir / "devices").iterdir())
      self.assertEqual(device_dirs, ["AC-1", "AC-2"])
      ac1 = json.loads(
          (site_dir / "devices" / "AC-1" / "metadata.json").read_text(
              encoding="utf-8"
          )
      )
      ac2 = json.loads(
          (site_dir / "devices" / "AC-2" / "metadata.json").read_text(
              encoding="utf-8"
          )
      )
      self.assertEqual(ac1["externals"]["dbo"]["ext_id"], "guid-old")
      self.assertNotIn("system", ac1)
      self.assertEqual(ac2["system"]["guid"], "guid-new")

  def test_unlinked_physical_dir_not_clobbered_by_matching_bdns_code(self):
    with tempfile.TemporaryDirectory() as tmp:
      tmp_path = Path(tmp)
      site_dir = tmp_path / "site_model"
      original_meta = {
          "timestamp": "2026-01-01T00:00:00Z",
          "version": "1.5.3",
      }
      self._write_device(site_dir, "VAV-1", original_meta)
      dbo_config = {
          "guid-virt": {
              "code": "VAV-1",
              "type": "HVAC/VAV_SD",
          },
      }

      self._merge(tmp_path, site_dir, dbo_config)

      device_dirs = sorted(p.name for p in (site_dir / "devices").iterdir())
      self.assertEqual(device_dirs, ["VAV-1", "VAV-2"])
      vav1 = json.loads(
          (site_dir / "devices" / "VAV-1" / "metadata.json").read_text(
              encoding="utf-8"
          )
      )
      vav2 = json.loads(
          (site_dir / "devices" / "VAV-2" / "metadata.json").read_text(
              encoding="utf-8"
          )
      )
      self.assertEqual(vav1, original_meta)
      self.assertEqual(vav2["system"]["guid"], "guid-virt")

  def test_cloud_num_id_fallback_when_discovery_csv_absent(self):
    with tempfile.TemporaryDirectory() as tmp:
      tmp_path = Path(tmp)
      site_dir = tmp_path / "site_model"
      self._write_device(
          site_dir,
          "AHU-5",
          {
              "timestamp": "2026-01-01T00:00:00Z",
              "version": "1.5.3",
              "cloud": {"num_id": 123456789},
          },
      )
      self._write_device(
          site_dir,
          "VAV-7",
          {
              "timestamp": "2026-01-01T00:00:00Z",
              "version": "1.5.3",
              "cloud": {"num_id": "987654321"},
          },
      )
      self._write_device(
          site_dir,
          "PMP-3",
          {
              "timestamp": "2026-01-01T00:00:00Z",
              "version": "1.5.3",
              "system": {"guid": "guid-other"},
              "cloud": {"num_id": "555555"},
          },
      )
      dbo_config = {
          "guid-ahu": {
              "cloud_device_id": "123456789",
              "code": "ZZ-TRI-FECTA:AHU:AHU 5",
              "type": "HVAC/AHU_SS",
          },
          "guid-vav": {
              "cloud_device_id": 987654321,
              "code": "ZZ-TRI-FECTA:VAV:VAV 7",
              "type": "HVAC/VAV_SD",
          },
          "guid-pmp-conflict": {
              "cloud_device_id": "555555",
              "code": "ZZ-TRI-FECTA:PMP:PMP 3",
              "type": "HVAC/PMP_SS",
          },
      }

      self._merge(tmp_path, site_dir, dbo_config)

      device_dirs = sorted(p.name for p in (site_dir / "devices").iterdir())
      self.assertEqual(device_dirs, ["AHU-5", "PMP-1", "PMP-3", "VAV-7"])
      ahu5 = json.loads(
          (site_dir / "devices" / "AHU-5" / "metadata.json").read_text(
              encoding="utf-8"
          )
      )
      vav7 = json.loads(
          (site_dir / "devices" / "VAV-7" / "metadata.json").read_text(
              encoding="utf-8"
          )
      )
      pmp3 = json.loads(
          (site_dir / "devices" / "PMP-3" / "metadata.json").read_text(
              encoding="utf-8"
          )
      )
      pmp1 = json.loads(
          (site_dir / "devices" / "PMP-1" / "metadata.json").read_text(
              encoding="utf-8"
          )
      )
      self.assertEqual(ahu5["system"]["guid"], "guid-ahu")
      self.assertEqual(vav7["system"]["guid"], "guid-vav")
      self.assertEqual(pmp3["system"]["guid"], "guid-other")
      self.assertEqual(pmp1["system"]["guid"], "guid-pmp-conflict")

  def test_discovery_csv_takes_precedence_over_cloud_num_id(self):
    with tempfile.TemporaryDirectory() as tmp:
      tmp_path = Path(tmp)
      site_dir = tmp_path / "site_model"
      self._write_device(
          site_dir,
          "AHU-5",
          {
              "timestamp": "2026-01-01T00:00:00Z",
              "version": "1.5.3",
              "cloud": {"num_id": "123456789"},
          },
      )
      (site_dir / "discovery.csv").write_text(
          "device_registry_id,device_id,device_num_id\n"
          "ZZ-TRI-FECTA,AHU-9,123456789\n",
          encoding="utf-8",
      )
      dbo_config = {
          "guid-ahu": {
              "cloud_device_id": "123456789",
              "code": "ZZ-TRI-FECTA:AHU:AHU 9",
              "type": "HVAC/AHU_SS",
          },
      }

      self._merge(tmp_path, site_dir, dbo_config)

      device_dirs = sorted(p.name for p in (site_dir / "devices").iterdir())
      self.assertEqual(device_dirs, ["AHU-5", "AHU-9"])
      ahu9 = json.loads(
          (site_dir / "devices" / "AHU-9" / "metadata.json").read_text(
              encoding="utf-8"
          )
      )
      self.assertEqual(ahu9["system"]["guid"], "guid-ahu")

  def test_facility_code_with_slash_is_sanitized_for_filename(self):
    with tempfile.TemporaryDirectory() as tmp:
      tmp_path = Path(tmp)
      site_dir = tmp_path / "site_model"
      dbo_config = {
          "guid-room": {
              "code": "SITE-10-N/A",
              "type": "FACILITIES/ROOM",
          },
      }

      self._merge(tmp_path, site_dir, dbo_config)

      fac_path = site_dir / "externals" / "facilities" / "SITE-10-N_A.json"
      self.assertTrue(fac_path.is_file())
      fac_data = json.loads(fac_path.read_text(encoding="utf-8"))
      self.assertEqual(fac_data["guid"], "guid-room")
      self.assertEqual(fac_data["code"], "SITE-10-N/A")

  def test_list_typed_facility_locations_populate_device_location(self):
    with tempfile.TemporaryDirectory() as tmp:
      tmp_path = Path(tmp)
      site_dir = tmp_path / "site_model"
      dbo_config = {
          "guid-bldg": {
              "code": "ZZ-TRI-FECTA",
              "type": ["FACILITIES/BUILDING"],
          },
          "guid-floor": {
              "code": "ZZ-TRI-FECTA-1",
              "type": ["FACILITIES/FLOOR"],
              "connections": {"guid-bldg": "CONTAINS"},
          },
          "guid-room": {
              "code": "ZZ-TRI-FECTA-1-101",
              "type": ["FACILITIES/ROOM"],
              "connections": {"guid-floor": "CONTAINS"},
          },
          "guid-dev": {
              "code": "ZZ-TRI-FECTA:VAV:VAV 1",
              "type": "HVAC/VAV_SD",
              "connections": {
                  "guid-floor": "CONTAINS",
                  "guid-room": "CONTAINS",
              },
          },
      }

      self._merge(tmp_path, site_dir, dbo_config)

      vav1 = json.loads(
          (site_dir / "devices" / "VAV-1" / "metadata.json").read_text(
              encoding="utf-8"
          )
      )
      self.assertEqual(
          vav1["system"]["location"],
          {
              "site": "ZZ-TRI-FECTA",
              "floor": "ZZ-TRI-FECTA-1",
              "room": "ZZ-TRI-FECTA-1-101",
          },
      )

  def test_unreferenced_discovery_csv_ids_are_reserved(self):
    with tempfile.TemporaryDirectory() as tmp:
      tmp_path = Path(tmp)
      site_dir = tmp_path / "site_model"
      site_dir.mkdir(parents=True)
      # Includes whitespace and duplicate device_num_id rows
      (site_dir / "discovery.csv").write_text(
          "device_registry_id,device_id,device_num_id\n"
          "ZZ-TRI-FECTA, FCU-1 , 111111 \n"
          "ZZ-TRI-FECTA,FCU-2,111111\n",
          encoding="utf-8",
      )
      dbo_config = {
          "guid-virt-fcu": {
              "code": "ZZ-TRI-FECTA:FCU:CRAC 1",
              "type": "HVAC/FCU_SD",
          },
      }

      self._merge(tmp_path, site_dir, dbo_config)

      device_dirs = sorted(p.name for p in (site_dir / "devices").iterdir())
      self.assertEqual(device_dirs, ["FCU-3"])

  def test_colliding_and_punctuation_facility_codes_do_not_overwrite(self):
    with tempfile.TemporaryDirectory() as tmp:
      tmp_path = Path(tmp)
      site_dir = tmp_path / "site_model"
      dbo_config = {
          "guid-room-1": {
              "code": "SITE-10-N/A",
              "type": "FACILITIES/ROOM",
          },
          "guid-room-2": {
              "code": "SITE-10-N_A",
              "type": "FACILITIES/ROOM",
          },
          "guid-room-3": {
              "code": "///",
              "type": "FACILITIES/ROOM",
          },
      }

      self._merge(tmp_path, site_dir, dbo_config)

      fac_dir = site_dir / "externals" / "facilities"
      fac_files = sorted(p.name for p in fac_dir.iterdir())
      self.assertEqual(
          fac_files,
          ["SITE-10-N_A.json", "SITE-10-N_A_2.json", "guid-room-3.json"],
      )
      f1 = json.loads(
          (fac_dir / "SITE-10-N_A.json").read_text(encoding="utf-8")
      )
      f2 = json.loads(
          (fac_dir / "SITE-10-N_A_2.json").read_text(encoding="utf-8")
      )
      f3 = json.loads(
          (fac_dir / "guid-room-3.json").read_text(encoding="utf-8")
      )
      self.assertEqual(f1["code"], "SITE-10-N/A")
      self.assertEqual(f2["code"], "SITE-10-N_A")
      self.assertEqual(f3["code"], "///")

  def test_facility_with_csv_cloud_device_id_not_matched_in_priority_1(self):
    with tempfile.TemporaryDirectory() as tmp:
      tmp_path = Path(tmp)
      site_dir = tmp_path / "site_model"
      site_dir.mkdir(parents=True)
      (site_dir / "discovery.csv").write_text(
          "device_registry_id,device_id,device_num_id\n"
          "ZZ-TRI-FECTA,DEV-99,777777\n",
          encoding="utf-8",
      )
      dbo_config = {
          "guid-bldg": {
              "code": "ZZ-TRI-FECTA",
              "type": "FACILITIES/BUILDING",
              "cloud_device_id": "777777",
          },
      }

      self._merge(tmp_path, site_dir, dbo_config)

      self.assertFalse((site_dir / "devices" / "DEV-99").exists())
      self.assertTrue(
          (
              site_dir / "externals" / "facilities" / "ZZ-TRI-FECTA.json"
          ).is_file()
      )

  def test_two_part_colon_code_falls_back_to_dev_prefix(self):
    with tempfile.TemporaryDirectory() as tmp:
      tmp_path = Path(tmp)
      site_dir = tmp_path / "site_model"
      dbo_config = {
          "guid-alarm": {
              "code": "Alarm: Fire",
          },
      }

      self._merge(tmp_path, site_dir, dbo_config)

      device_dirs = sorted(p.name for p in (site_dir / "devices").iterdir())
      self.assertEqual(device_dirs, ["DEV-1"])

  def test_edge_cases_null_system_corrupt_json_and_newline_code(self):
    with tempfile.TemporaryDirectory() as tmp:
      tmp_path = Path(tmp)
      site_dir = tmp_path / "site_model"
      self._write_device(
          site_dir,
          "VAV-1",
          {
              "timestamp": "2026-01-01T00:00:00Z",
              "version": "1.5.3",
              "system": {"guid": "guid-existing"},
          },
      )
      self._write_device(
          site_dir,
          "AHU-1",
          {"timestamp": "2026-01-01T00:00:00Z", "system": None},
      )
      corrupt_dir = site_dir / "devices" / "FCU-1"
      corrupt_dir.mkdir(parents=True, exist_ok=True)
      (corrupt_dir / "metadata.json").write_text("{not-json", encoding="utf-8")

      dbo_config = {
          "guid-other-vav": {"code": "VAV-1", "type": "HVAC/VAV_SD"},
          "guid-newline": {"code": "VAV-9\n", "type": "HVAC/VAV_SD"},
          "guid-fcu": {"code": "FCU-1", "type": "HVAC/FCU_SD"},
      }

      self._merge(tmp_path, site_dir, dbo_config)

      device_dirs = sorted(p.name for p in (site_dir / "devices").iterdir())
      self.assertEqual(
          device_dirs, ["AHU-1", "FCU-1", "FCU-2", "VAV-1", "VAV-2", "VAV-3"]
      )
      for dev_id in device_dirs:
        self.assertRegex(dev_id, BDNS_RE)


if __name__ == "__main__":
  unittest.main()
