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


if __name__ == "__main__":
    unittest.main()
