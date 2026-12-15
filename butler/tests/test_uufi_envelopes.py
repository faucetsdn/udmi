"""Unit tests for v3 UUFI envelope formatting and parsing in Butler."""

import json
import os
import sys
import tempfile
import unittest
from unittest.mock import MagicMock, patch

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "../.."))
sys.path.insert(0, os.path.join(REPO_ROOT, "common", "src", "main", "python"))
sys.path.insert(0, os.path.join(REPO_ROOT, "gencode", "python"))
sys.path.insert(0, REPO_ROOT)

from butler.src.discovery import run_discovery
from butler.src.mapping import run_mapping
from butler.src.service import ButlerService


class ButlerUufiEnvelopeTests(unittest.TestCase):
    """Verifies Butler emits and unwraps v3 UUFI envelopes (plane + content)."""

    @patch("butler.src.discovery.ButlerConnection")
    def test_run_discovery_emits_v3_uufi_envelope(self, mock_conn_cls):
        conn = mock_conn_cls.return_value
        conn.actual_registry = "ZZ-TRI-FECTA"
        conn.project = "localhost"
        conn.get_discovery_topics.return_value = [
            "/uufi/r/ZZ-TRI-FECTA/d/GAT-123/c/config/discovery"
        ]

        run_discovery("//mqtt/localhost:9001", "ZZ-TRI-FECTA", "GAT-123", ["vendor"])

        conn.publish_messages.assert_called_once()
        pairs = conn.publish_messages.call_args[0][0]
        self.assertEqual(len(pairs), 1)
        topic, msg = pairs[0]
        self.assertEqual(topic, "/uufi/r/ZZ-TRI-FECTA/d/GAT-123/c/config/discovery")
        self.assertEqual(msg.get("plane"), "data")
        self.assertIn("content", msg)
        self.assertNotIn("payload", msg)
        self.assertEqual(msg["subType"], "config")
        self.assertEqual(msg["subFolder"], "discovery")
        self.assertEqual(msg["principal"], "butler")
        self.assertEqual(msg["source"], "butler")
        self.assertIn("vendor", msg["content"]["families"])

    @patch("butler.src.discovery.ButlerConnection")
    def test_run_discovery_omits_project_id_when_unset(self, mock_conn_cls):
        conn = mock_conn_cls.return_value
        conn.actual_registry = "ZZ-TRI-FECTA"
        conn.project = None
        conn.get_discovery_topics.return_value = [
            "/uufi/r/ZZ-TRI-FECTA/d/GAT-123/c/config/discovery"
        ]

        run_discovery("//mqtt/localhost:9001", "ZZ-TRI-FECTA", "GAT-123", ["vendor"])

        _, msg = conn.publish_messages.call_args[0][0][0]
        self.assertNotIn("projectId", msg)

    @patch("butler.src.mapping.ButlerConnection")
    def test_run_mapping_emits_v3_uufi_propose_envelopes(self, mock_conn_cls):
        conn = mock_conn_cls.return_value
        conn.actual_registry = "ZZ-TRI-FECTA"
        conn.project = None
        conn.get_propose_topics.side_effect = (
            lambda dev, sf: [f"/uufi/r/ZZ-TRI-FECTA/d/{dev}/c/propose/{sf}"]
        )

        with tempfile.TemporaryDirectory() as tmpdir:
            dev_dir = os.path.join(tmpdir, "devices", "AHU-1")
            os.makedirs(dev_dir)
            with open(os.path.join(dev_dir, "metadata.json"), "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "version": "1.5.7",
                        "timestamp": "2026-01-01T00:00:00Z",
                        "localnet": {"families": {"vendor": {"addr": "100"}}},
                    },
                    f,
                )

            mock_butler = MagicMock()
            mock_butler.get_discovered_devices.return_value = []

            run_mapping(
                "//mqtt/localhost:9001",
                "ZZ-TRI-FECTA",
                site_model=tmpdir,
                butler_client=mock_butler,
            )

        conn.publish_messages.assert_called_once()
        pairs = conn.publish_messages.call_args[0][0]
        self.assertTrue(len(pairs) >= 1)
        _, msg = pairs[0]
        self.assertEqual(msg.get("plane"), "data")
        self.assertIn("content", msg)
        self.assertNotIn("payload", msg)
        self.assertNotIn("projectId", msg)
        self.assertEqual(msg["subType"], "propose")
        self.assertEqual(msg["principal"], "butler")
        self.assertEqual(msg["updateFrom"], "2026-01-01T00:00:00Z")

    @patch("butler.src.discovery.ButlerConnection")
    def test_run_discovery_sends_bare_payload_on_non_uufi_topics(self, mock_conn_cls):
        conn = mock_conn_cls.return_value
        conn.actual_registry = "ZZ-TRI-FECTA"
        conn.project = "my-proj"
        conn.get_discovery_topics.return_value = [
            "/devices/GAT-123/commands/discovery",
            "/uufi/r/ZZ-TRI-FECTA/d/GAT-123/c/config/discovery",
            "/ns1/uufi/r/ZZ-TRI-FECTA/d/GAT-123/c/config/discovery",
            "/devices/GAT-123/config",
        ]

        run_discovery("//gbos/my-proj", "ZZ-TRI-FECTA", "GAT-123", ["vendor"])

        conn.publish_messages.assert_called_once()
        by_topic = dict(conn.publish_messages.call_args[0][0])
        self.assertEqual(len(by_topic), 4)

        for uufi_topic in (
            "/uufi/r/ZZ-TRI-FECTA/d/GAT-123/c/config/discovery",
            "/ns1/uufi/r/ZZ-TRI-FECTA/d/GAT-123/c/config/discovery",
        ):
            env = by_topic[uufi_topic]
            self.assertEqual(env.get("plane"), "data")
            self.assertEqual(env.get("principal"), "butler")
            self.assertIn("content", env)
            self.assertIn("vendor", env["content"]["families"])

        for dev_topic in (
            "/devices/GAT-123/commands/discovery",
            "/devices/GAT-123/config",
        ):
            payload = by_topic[dev_topic]
            self.assertNotIn("plane", payload)
            self.assertNotIn("principal", payload)
            self.assertNotIn("content", payload)
            self.assertEqual(payload["version"], "1.5.2")
            self.assertIn("vendor", payload["families"])

    @patch("butler.src.mapping.ButlerConnection")
    def test_run_mapping_sends_bare_payload_on_non_uufi_topics(self, mock_conn_cls):
        conn = mock_conn_cls.return_value
        conn.actual_registry = "ZZ-TRI-FECTA"
        conn.project = "my-proj"
        conn.get_propose_topics.side_effect = lambda dev, sf: [
            f"/uufi/r/ZZ-TRI-FECTA/d/{dev}/c/propose/{sf}",
            f"/ns1/uufi/r/ZZ-TRI-FECTA/d/{dev}/c/propose/{sf}",
            f"/devices/{dev}/propose",
        ]

        with tempfile.TemporaryDirectory() as tmpdir:
            dev_dir = os.path.join(tmpdir, "devices", "AHU-1")
            os.makedirs(dev_dir)
            with open(os.path.join(dev_dir, "metadata.json"), "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "version": "1.5.7",
                        "timestamp": "2026-01-01T00:00:00Z",
                        "localnet": {"families": {"vendor": {"addr": "100"}}},
                    },
                    f,
                )

            mock_butler = MagicMock()
            mock_butler.get_discovered_devices.return_value = []

            run_mapping(
                "//gbos/my-proj",
                "ZZ-TRI-FECTA",
                site_model=tmpdir,
                butler_client=mock_butler,
            )

        conn.publish_messages.assert_called_once()
        by_topic = dict(conn.publish_messages.call_args[0][0])
        self.assertEqual(len(by_topic), 3)

        for uufi_topic in (
            "/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/propose/localnet",
            "/ns1/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/propose/localnet",
        ):
            env = by_topic[uufi_topic]
            self.assertEqual(env.get("plane"), "data")
            self.assertEqual(env.get("principal"), "butler")
            self.assertIn("content", env)
            self.assertEqual(env["content"]["families"], {"vendor": {"addr": "100"}})

        dev_payload = by_topic["/devices/AHU-1/propose"]
        self.assertNotIn("plane", dev_payload)
        self.assertNotIn("principal", dev_payload)
        self.assertNotIn("content", dev_payload)
        self.assertEqual(dev_payload["version"], "1.5.7")
        self.assertEqual(dev_payload["families"], {"vendor": {"addr": "100"}})

    def test_service_unwraps_v3_uufi_mqtt_frame(self):
        service = ButlerService.__new__(ButlerService)
        service.spec_info = {"project": "localhost"}
        service.dispatcher = MagicMock()
        service.dispatcher.dispatch.return_value = {"target": "postgres", "count": 1}
        service.rollout_manager = MagicMock()

        raw_frame = json.dumps(
            {
                "plane": "data",
                "subType": "events",
                "subFolder": "discovery",
                "deviceRegistryId": "ZZ-TRI-FECTA",
                "deviceId": "GAT-123",
                "source": "udmis",
                "publishTime": "2026-12-05T16:48:00Z",
                "content": {"family": "vendor", "addr": "20231"},
            }
        )
        service.process_raw_message(
            "/uufi/r/ZZ-TRI-FECTA/d/GAT-123/c/events/discovery", raw_frame
        )

        service.dispatcher.dispatch.assert_called_once()
        env, payload = service.dispatcher.dispatch.call_args[0]
        self.assertEqual(env["plane"], "data")
        self.assertEqual(env["deviceRegistryId"], "ZZ-TRI-FECTA")
        self.assertEqual(env["deviceId"], "GAT-123")
        self.assertEqual(env["subType"], "events")
        self.assertEqual(env["subFolder"], "discovery")
        self.assertEqual(payload, {"family": "vendor", "addr": "20231"})

    def test_service_skips_control_plane_frames(self):
        service = ButlerService.__new__(ButlerService)
        service.spec_info = {"project": "localhost"}
        service.dispatcher = MagicMock()
        service.rollout_manager = MagicMock()

        mqtt_control_frame = json.dumps(
            {
                "plane": "control",
                "subType": "state",
                "subFolder": "pointset",
                "deviceRegistryId": "ZZ-TRI-FECTA",
                "deviceId": "AHU-1",
                "source": "udmis",
                "publishTime": "2026-12-06T00:00:00Z",
                "content": {"control": {"action": "query"}},
            }
        )
        service.process_raw_message(
            "/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/state/pointset", mqtt_control_frame
        )

        stdin_control_frame = json.dumps(
            {
                "envelope": {
                    "plane": "control",
                    "subType": "state",
                    "subFolder": "pointset",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-1",
                    "source": "udmis",
                },
                "payload": {"control": {"result": "missing"}},
            }
        )
        service.process_raw_message("stdin", stdin_control_frame)

        service.dispatcher.dispatch.assert_not_called()
        service.rollout_manager.evaluate_convergence.assert_not_called()

    @patch("butler.src.discovery.ButlerConnection")
    def test_run_discovery_sets_project_id_only_for_pubsub(self, mock_conn_cls):
        conn = mock_conn_cls.return_value
        conn.actual_registry = "ZZ-TRI-FECTA"
        conn.get_discovery_topics.return_value = [
            "/uufi/r/ZZ-TRI-FECTA/d/GAT-123/c/config/discovery"
        ]

        for host in ("10.0.0.1", "localhost"):
            conn.provider = "mqtt"
            conn.project = host
            conn.publish_messages.reset_mock()
            run_discovery(f"//mqtt/{host}:1883", "ZZ-TRI-FECTA", "GAT-123", ["vendor"])
            _, msg = conn.publish_messages.call_args[0][0][0]
            self.assertNotIn("projectId", msg)

        conn.provider = "pubsub"
        conn.project = "my-gcp-project"
        conn.publish_messages.reset_mock()
        run_discovery("//pubsub/my-gcp-project", "ZZ-TRI-FECTA", "GAT-123", ["vendor"])
        _, msg = conn.publish_messages.call_args[0][0][0]
        self.assertEqual(msg.get("projectId"), "my-gcp-project")

    @patch("butler.src.mapping.ButlerConnection")
    def test_run_mapping_sets_project_id_only_for_pubsub(self, mock_conn_cls):
        conn = mock_conn_cls.return_value
        conn.actual_registry = "ZZ-TRI-FECTA"
        conn.get_propose_topics.side_effect = (
            lambda dev, sf: [f"/uufi/r/ZZ-TRI-FECTA/d/{dev}/c/propose/{sf}"]
        )

        with tempfile.TemporaryDirectory() as tmpdir:
            dev_dir = os.path.join(tmpdir, "devices", "AHU-1")
            os.makedirs(dev_dir)
            with open(os.path.join(dev_dir, "metadata.json"), "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "version": "1.5.7",
                        "timestamp": "2026-01-01T00:00:00Z",
                        "localnet": {"families": {"vendor": {"addr": "100"}}},
                    },
                    f,
                )

            mock_butler = MagicMock()
            mock_butler.get_discovered_devices.return_value = []

            conn.provider = "mqtt"
            conn.project = "10.0.0.1"
            run_mapping(
                "//mqtt/10.0.0.1:1883",
                "ZZ-TRI-FECTA",
                site_model=tmpdir,
                butler_client=mock_butler,
            )
            _, mqtt_msg = conn.publish_messages.call_args[0][0][0]
            self.assertNotIn("projectId", mqtt_msg)

            conn.provider = "pubsub"
            conn.project = "my-gcp-project"
            conn.publish_messages.reset_mock()
            run_mapping(
                "//pubsub/my-gcp-project",
                "ZZ-TRI-FECTA",
                site_model=tmpdir,
                butler_client=mock_butler,
            )
            _, ps_msg = conn.publish_messages.call_args[0][0][0]
            self.assertEqual(ps_msg.get("projectId"), "my-gcp-project")

    @patch("butler.src.mapping.ButlerConnection")
    def test_run_mapping_emits_distinct_transaction_id_per_subfolder(self, mock_conn_cls):
        conn = mock_conn_cls.return_value
        conn.actual_registry = "ZZ-TRI-FECTA"
        conn.provider = "mqtt"
        conn.project = "localhost"
        conn.get_propose_topics.side_effect = (
            lambda dev, sf: [f"/uufi/r/ZZ-TRI-FECTA/d/{dev}/c/propose/{sf}"]
        )

        with tempfile.TemporaryDirectory() as tmpdir:
            dev_dir = os.path.join(tmpdir, "devices", "AHU-1")
            os.makedirs(dev_dir)
            with open(os.path.join(dev_dir, "metadata.json"), "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "version": "1.5.7",
                        "timestamp": "2026-01-01T00:00:00Z",
                        "localnet": {"families": {"vendor": {"addr": "100"}}},
                        "pointset": {"points": {"zone_temp": {"units": "Celsius"}}},
                        "system": {"location": {"site": "TEST"}},
                    },
                    f,
                )

            mock_butler = MagicMock()
            mock_butler.get_discovered_devices.return_value = []

            run_mapping(
                "//mqtt/localhost:9001",
                "ZZ-TRI-FECTA",
                site_model=tmpdir,
                butler_client=mock_butler,
            )

        pairs = conn.publish_messages.call_args[0][0]
        self.assertEqual(len(pairs), 3)
        tx_ids = [msg["transactionId"] for _, msg in pairs]
        self.assertEqual(len(set(tx_ids)), 3)


if __name__ == "__main__":
    unittest.main()
