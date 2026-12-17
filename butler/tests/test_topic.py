"""Unit tests for structural MQTT topic parsing in butler/src/topic.py."""

import os
import sys
import unittest

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "../.."))
sys.path.insert(0, os.path.join(REPO_ROOT, "common", "src", "main", "python"))
sys.path.insert(0, os.path.join(REPO_ROOT, "gencode", "python"))
sys.path.insert(0, REPO_ROOT)

from butler.src.topic import parse_mqtt_topic


class TopicParserTests(unittest.TestCase):
    """Verifies structural parsing across UUFI, implicit, legacy, and bare topics."""

    def test_uufi_topics_and_single_letter_subset_keys(self):
        for key in ("bacnet_trace", "c", "d", "r", "uufi"):
            for prefix in ("", "/ns1", "/a/b"):
                topic = f"{prefix}/uufi/r/ZZ-TRI-FECTA/d/GAT-1/c/uploads/discovery/{key}"
                env = parse_mqtt_topic(topic)
                self.assertEqual(env["deviceRegistryId"], "ZZ-TRI-FECTA", topic)
                self.assertEqual(env["deviceId"], "GAT-1", topic)
                self.assertEqual(env["subType"], "uploads", topic)
                self.assertEqual(env["subFolder"], "discovery", topic)
                self.assertEqual(env["subSetKey"], key, topic)

    def test_uufi_allows_subset_key_on_non_transfer_subtypes(self):
        env = parse_mqtt_topic("/uufi/r/REG-1/d/DEV-1/c/events/pointset/subset_a")
        self.assertEqual(env["deviceRegistryId"], "REG-1")
        self.assertEqual(env["deviceId"], "DEV-1")
        self.assertEqual(env["subType"], "events")
        self.assertEqual(env["subFolder"], "pointset")
        self.assertEqual(env["subSetKey"], "subset_a")

    def test_uufi_without_registry_or_device(self):
        env = parse_mqtt_topic("/uufi/c/events/discovery")
        self.assertIsNone(env["deviceRegistryId"])
        self.assertEqual(env["deviceId"], "empty")
        self.assertEqual(env["subType"], "events")
        self.assertEqual(env["subFolder"], "discovery")
        self.assertIsNone(env["subSetKey"])

    def test_implicit_topics_with_and_without_channel(self):
        for key in ("bacnet_trace", "c", "d", "r", "uufi"):
            env = parse_mqtt_topic(f"/r/ZZ-TRI-FECTA/d/GAT-1/uploads/discovery/{key}")
            self.assertEqual(env["deviceRegistryId"], "ZZ-TRI-FECTA")
            self.assertEqual(env["deviceId"], "GAT-1")
            self.assertEqual(env["subType"], "uploads")
            self.assertEqual(env["subFolder"], "discovery")
            self.assertEqual(env["subSetKey"], key)

            chan_env = parse_mqtt_topic(
                f"/r/ZZ-TRI-FECTA/d/GAT-1/c/control/uploads/discovery/{key}"
            )
            self.assertEqual(chan_env["deviceRegistryId"], "ZZ-TRI-FECTA")
            self.assertEqual(chan_env["deviceId"], "GAT-1")
            self.assertEqual(chan_env["subType"], "uploads")
            self.assertEqual(chan_env["subFolder"], "discovery")
            self.assertEqual(chan_env["subSetKey"], key)

        ctrl_env = parse_mqtt_topic("/r/ZZ-TRI-FECTA/d/GAT-1/c/control/config/update")
        self.assertEqual(ctrl_env["subType"], "config")
        self.assertEqual(ctrl_env["subFolder"], "update")
        self.assertIsNone(ctrl_env["subSetKey"])

    def test_prefixed_implicit_not_misclassified_as_uufi(self):
        env = parse_mqtt_topic("/ns1/r/ZZ-TRI-FECTA/d/GAT-1/uploads/discovery/uufi")
        self.assertEqual(env["deviceRegistryId"], "ZZ-TRI-FECTA")
        self.assertEqual(env["deviceId"], "GAT-1")
        self.assertEqual(env["subType"], "uploads")
        self.assertEqual(env["subFolder"], "discovery")
        self.assertEqual(env["subSetKey"], "uufi")

    def test_non_uufi_gates_subset_key_on_uploads_and_downloads(self):
        for topic in (
            "/r/REG-1/d/DEV-1/events/pointset/GAT-1",
            "/r/REG-1/d/DEV-1/c/control/events/pointset/GAT-1",
            "/devices/DEV-1/events/pointset/GAT-1",
            "events/pointset/GAT-1",
        ):
            env = parse_mqtt_topic(topic)
            self.assertEqual(env["subType"], "events", topic)
            self.assertEqual(env["subFolder"], "pointset", topic)
            self.assertIsNone(env["subSetKey"], topic)

        dl_env = parse_mqtt_topic("/r/REG-1/d/DEV-1/downloads/blobset/tls_client_key")
        self.assertEqual(dl_env["subType"], "downloads")
        self.assertEqual(dl_env["subFolder"], "blobset")
        self.assertEqual(dl_env["subSetKey"], "tls_client_key")

    def test_legacy_devices_topics(self):
        for key in ("bacnet_trace", "c", "d", "r", "uufi"):
            env = parse_mqtt_topic(f"/devices/GAT-1/uploads/discovery/{key}")
            self.assertIsNone(env["deviceRegistryId"])
            self.assertEqual(env["deviceId"], "GAT-1")
            self.assertEqual(env["subType"], "uploads")
            self.assertEqual(env["subFolder"], "discovery")
            self.assertEqual(env["subSetKey"], key)

    def test_bare_topics(self):
        env = parse_mqtt_topic("uploads/discovery/uufi")
        self.assertIsNone(env["deviceRegistryId"])
        self.assertEqual(env["deviceId"], "empty")
        self.assertEqual(env["subType"], "uploads")
        self.assertEqual(env["subFolder"], "discovery")
        self.assertEqual(env["subSetKey"], "uufi")

        bare_dl = parse_mqtt_topic("downloads/blobset/c")
        self.assertEqual(bare_dl["subType"], "downloads")
        self.assertEqual(bare_dl["subFolder"], "blobset")
        self.assertEqual(bare_dl["subSetKey"], "c")

    def test_malformed_transfer_topics_reject_subset_key_extraction(self):
        prefixes = (
            "/uufi/r/ZZ-TRI-FECTA/d/GAT-1/c/",
            "/r/ZZ-TRI-FECTA/d/GAT-1/",
            "/r/ZZ-TRI-FECTA/d/GAT-1/c/control/",
            "/devices/GAT-1/",
            "",
        )
        for sub_type in ("uploads", "downloads"):
            for prefix in prefixes:
                # 1. Empty subfolder must not shift subSetKey into subFolder
                empty_sf = parse_mqtt_topic(f"{prefix}{sub_type}//bacnet_trace")
                self.assertEqual(empty_sf["subType"], sub_type)
                self.assertEqual(empty_sf["subFolder"], "update")
                self.assertIsNone(empty_sf["subSetKey"])

                # 2. Trailing slash after subSetKey
                trailing = parse_mqtt_topic(f"{prefix}{sub_type}/discovery/bacnet_trace/")
                self.assertEqual(trailing["subType"], sub_type)
                self.assertEqual(trailing["subFolder"], "discovery")
                self.assertIsNone(trailing["subSetKey"])

                # 3. Extra 4th segment after subSetKey
                extra = parse_mqtt_topic(f"{prefix}{sub_type}/discovery/bacnet_trace/extra")
                self.assertEqual(extra["subType"], sub_type)
                self.assertEqual(extra["subFolder"], "discovery")
                self.assertIsNone(extra["subSetKey"])

                # 4. Missing 3rd segment or trailing slash with empty subSetKey
                short = parse_mqtt_topic(f"{prefix}{sub_type}/discovery")
                self.assertIsNone(short["subSetKey"])
                empty_key = parse_mqtt_topic(f"{prefix}{sub_type}/discovery/")
                self.assertIsNone(empty_key["subSetKey"])

    def test_non_transfer_topics_remain_backwards_compatible_with_trailing_slash(self):
        env = parse_mqtt_topic("/r/REG-1/d/DEV-1/events/pointset/")
        self.assertEqual(env["deviceRegistryId"], "REG-1")
        self.assertEqual(env["deviceId"], "DEV-1")
        self.assertEqual(env["subType"], "events")
        self.assertEqual(env["subFolder"], "pointset")
        self.assertIsNone(env["subSetKey"])

        empty_env = parse_mqtt_topic("/")
        self.assertIsNone(empty_env["deviceRegistryId"])
        self.assertEqual(empty_env["deviceId"], "empty")
        self.assertEqual(empty_env["subType"], "events")
        self.assertEqual(empty_env["subFolder"], "update")
        self.assertIsNone(empty_env["subSetKey"])


if __name__ == "__main__":
    unittest.main()
