"""Unit and integration test suite for UDMI UUFI MCP Server and Client."""

import json
import os
import sys
import threading
import time
import unittest
from unittest.mock import MagicMock, patch
import urllib.error

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
sys.path.insert(0, os.path.join(REPO_ROOT, "common", "src", "main", "python"))
sys.path.insert(0, os.path.join(REPO_ROOT, "gencode", "python"))
sys.path.insert(0, REPO_ROOT)

from mcp.uufi.client import UUFIClient
from mcp.uufi.provider import UUFIProvider
from mcp.uufi.server import UUFIMcpServer, run_http_server


class TestUUFIProvider(unittest.TestCase):
    """Tests core UUFIProvider topic logic, envelope encapsulation, and message handling."""

    def setUp(self):
        self.provider = UUFIProvider(
            project_spec="//mqtt/localhost:18833",
            registry_id="ZZ-TRI-FECTA",
            client_id="test_client",
            prefix="",
            auto_connect=False,
            offline_capture=True,
        )

    def test_topic_formatting(self):
        """Verifies rigid segment and leading slash topic construction per uufi.md §2.2."""
        t1 = self.provider.get_topic("state", "udmi")
        self.assertEqual(t1, "/uufi/c/state/udmi")

        t2 = self.provider.get_topic("config", "pointset", registry_id="ZZ-TRI-FECTA", device_id="AHU-1")
        self.assertEqual(t2, "/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/config/pointset")

        t2_sub = self.provider.get_topic(
            "config",
            "pointset",
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-1",
            sub_set_key="zone_temp",
        )
        self.assertEqual(t2_sub, "/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/config/pointset/zone_temp")

        provider_ns = UUFIProvider(
            project_spec="//mqtt/localhost:18833/my_prefix",
            prefix="my_prefix",
            auto_connect=False,
            offline_capture=True,
        )
        t3 = provider_ns.get_topic("model", "system", registry_id="ZZ-TRI-FECTA", device_id="AHU-1")
        self.assertEqual(t3, "/my_prefix/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/model/system")

        t3_sub = provider_ns.get_topic(
            "config",
            "blobset",
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-1",
            sub_set_key="_iot_endpoint_config",
        )
        self.assertEqual(
            t3_sub,
            "/my_prefix/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/config/blobset/_iot_endpoint_config",
        )

        # Multi-segment MQTT prefix support (uufi.md §2.2)
        provider_multi = UUFIProvider(
            project_spec="//mqtt/localhost:18833",
            prefix="/org/env/team/",
            auto_connect=False,
            offline_capture=True,
        )
        t_multi = provider_multi.get_topic(
            "config", "pointset", registry_id="ZZ-TRI-FECTA", device_id="AHU-1", sub_set_key="zone_temp"
        )
        self.assertEqual(t_multi, "/org/env/team/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/config/pointset/zone_temp")
        self.assertEqual(
            UUFIProvider._parse_uufi_topic_segments(t_multi),
            ("ZZ-TRI-FECTA", "AHU-1", "config", "pointset", "zone_temp"),
        )
        self.assertEqual(
            UUFIProvider._parse_uufi_topic_segments("uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/config/pointset"),
            (None, None, None, None, None),
        )

    def test_pubsub_uri_parsing_and_port_rejection(self):
        """Verifies canonical pubsub:// parsing, :port prohibition, and //pubsub/ rejection."""
        ps = UUFIProvider(project_spec="pubsub://app_ctrl@my-gcp-project/custom_uufi", auto_connect=False)
        self.assertEqual(ps.transport, "pubsub")
        self.assertEqual(ps.project_id, "my-gcp-project")
        self.assertEqual(ps.pubsub_topic, "custom_uufi")
        self.assertEqual(ps.pubsub_subscription, "custom_uufi+app_ctrl")
        self.assertEqual(ps.principal, "app_ctrl@")

        ps_default = UUFIProvider(project_spec="pubsub://my-gcp-project", auto_connect=False)
        self.assertEqual(ps_default.pubsub_topic, "udmi_uufi")
        self.assertEqual(ps_default.pubsub_subscription, "udmi_uufi+unknown")
        self.assertEqual(ps_default.principal, "unknown@")

        with self.assertRaises(ValueError):
            UUFIProvider(project_spec="//pubsub/my-gcp-project/dev_+operator", auto_connect=False)

        with self.assertRaises(ValueError):
            UUFIProvider(project_spec="pubsub://user@my-gcp-project:8085/udmi_uufi", auto_connect=False)

    def test_envelope_creation(self):
        """Verifies mandatory envelope fields, non-dict rejection, and UufiControl payloads."""
        env = self.provider.create_envelope(
            sub_type="config",
            sub_folder="system",
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-1",
            inner_payload={"software": {"system": "2.0.0"}},
        )

        self.assertEqual(env["subType"], "config")
        self.assertEqual(env["subFolder"], "system")
        self.assertEqual(env["deviceRegistryId"], "ZZ-TRI-FECTA")
        self.assertEqual(env["deviceId"], "AHU-1")
        self.assertEqual(env["projectId"], "localhost")
        self.assertEqual(env["principal"], self.provider.principal)
        self.assertTrue(env["transactionId"].startswith("UUFI:"))
        self.assertTrue(env["publishTime"].endswith("Z"))
        self.assertEqual(env["payload"]["version"], "1.5.7")
        self.assertTrue(env["payload"]["timestamp"].endswith("Z"))
        self.assertEqual(env["payload"]["software"]["system"], "2.0.0")

        # UufiControl query payload must inject version/timestamp
        q_env = self.provider.create_envelope(
            sub_type="state",
            sub_folder="pointset",
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-1",
            inner_payload={"control": {"action": "query"}},
        )
        self.assertEqual(q_env["payload"]["control"], {"action": "query"})
        self.assertEqual(q_env["payload"]["version"], "1.5.7")
        self.assertTrue(q_env["payload"]["timestamp"].endswith("Z"))

        # None and bare string payloads must be rejected fail-fast
        with self.assertRaises(TypeError):
            self.provider.create_envelope(
                sub_type="state",
                sub_folder="pointset",
                registry_id="ZZ-TRI-FECTA",
                device_id="AHU-1",
                inner_payload=None,
            )

        # UufiControl payload on sub_set_key config channel MUST inject version/timestamp
        c_env = self.provider.create_envelope(
            sub_type="config",
            sub_folder="pointset",
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-1",
            inner_payload={"control": {"action": "delete"}},
            sub_set_key="zone_temp",
        )
        self.assertEqual(c_env["subSetKey"], "zone_temp")
        self.assertEqual(c_env["payload"]["control"], {"action": "delete"})
        self.assertEqual(c_env["payload"]["version"], "1.5.7")
        self.assertTrue(c_env["payload"]["timestamp"].endswith("Z"))

        # Bare string payload must be rejected fail-fast
        with self.assertRaises(TypeError):
            self.provider.create_envelope(
                sub_type="config",
                sub_folder="pointset",
                registry_id="ZZ-TRI-FECTA",
                device_id="AHU-1",
                inner_payload="delete",
                sub_set_key="zone_temp",
            )

        # Value-only config entry dict with sub_set_key must NOT inject version/timestamp,
        # and MUST stamp schemaVersion and optional configVersion on the envelope.
        v_env = self.provider.create_envelope(
            sub_type="config",
            sub_folder="pointset",
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-1",
            inner_payload={"set_value": 22.5},
            sub_set_key="zone_temp",
            config_version="4",
        )
        self.assertEqual(v_env["subSetKey"], "zone_temp")
        self.assertEqual(v_env["schemaVersion"], "1.5.7")
        self.assertEqual(v_env["configVersion"], "4")
        self.assertEqual(v_env["payload"], {"set_value": 22.5})
        self.assertNotIn("version", v_env["payload"])
        self.assertNotIn("timestamp", v_env["payload"])

        with self.assertRaises(ValueError):
            self.provider.create_envelope(
                sub_type="config",
                sub_folder="pointset",
                registry_id="ZZ-TRI-FECTA",
                device_id="AHU-1",
                inner_payload={"set_value": 22.5},
                sub_set_key="zone_temp",
                config_version="not-a-number",
            )

    def test_disconnected_publish_fails_fast(self):
        """Verifies live provider (offline_capture=False) raises ConnectionError when disconnected."""
        live_mqtt = UUFIProvider(project_spec="//mqtt/localhost:18833", auto_connect=False)
        with self.assertRaises(ConnectionError):
            live_mqtt.publish_config("ZZ-TRI-FECTA", "AHU-1", "pointset", {"points": {}})
        with self.assertRaises(ConnectionError):
            live_mqtt.delete_config("ZZ-TRI-FECTA", "AHU-1", "pointset", "zone_temp")
        with self.assertRaises(ConnectionError):
            live_mqtt.query_config("ZZ-TRI-FECTA", "AHU-1", "pointset")

        live_ps = UUFIProvider(project_spec="pubsub://tester@my-proj/udmi_uufi", auto_connect=False)
        with self.assertRaises(ConnectionError):
            live_ps.publish_config("ZZ-TRI-FECTA", "AHU-1", "pointset", {"points": {}})

    def test_publish_config_records_publication(self):
        """Verifies publish_config constructs compliant message and records it."""
        res = self.provider.publish_config(
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-22",
            sub_folder="blobset",
            payload={"blobs": {}},
        )
        self.assertEqual(res["status"], "DISPATCHED")
        self.assertEqual(res["topic"], "/uufi/r/ZZ-TRI-FECTA/d/AHU-22/c/config/blobset")

        msgs = self.provider.get_published_messages()
        self.assertEqual(len(msgs), 1)
        self.assertEqual(msgs[0]["topic"], "/uufi/r/ZZ-TRI-FECTA/d/AHU-22/c/config/blobset")
        self.assertEqual(msgs[0]["envelope"]["payload"]["version"], "1.5.7")

    def test_publish_config_wait_for_ack_progress_and_success(self):
        """Verifies wait_for_ack ignores self-echo, keeps open on status without result, resolves on Ack."""
        def _simulate_ack_sequence():
            time.sleep(0.05)
            msgs = self.provider.get_published_messages()
            req_env = msgs[-1]["envelope"]
            tx_id = req_env["transactionId"]
            topic = msgs[-1]["topic"]

            # 1. Self-echo (non-udmis source) must be ignored
            self.provider.inject_inbound_message(topic, req_env)

            # 2. Interim progress (no control.result, level 200) must keep waiter open
            self.provider.inject_inbound_message(
                topic,
                {
                    "subType": "config",
                    "subFolder": "pointset",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-22",
                    "transactionId": tx_id,
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "payload": {
                        "version": "1.5.7",
                        "timestamp": "2026-11-24T19:00:01Z",
                        "control": {
                            "status": {
                                "message": "Applying config step 1/2",
                                "category": "system.config.receive",
                                "level": 200,
                                "timestamp": "2026-11-24T19:00:01Z",
                            }
                        },
                    },
                },
            )
            # 2b. Interim status with level 500 but NO control.result must STILL keep waiter open
            self.provider.inject_inbound_message(
                topic,
                {
                    "subType": "config",
                    "subFolder": "pointset",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-22",
                    "transactionId": tx_id,
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "payload": {
                        "version": "1.5.7",
                        "timestamp": "2026-11-24T19:00:01Z",
                        "control": {
                            "status": {
                                "message": "Transient retryable backend error",
                                "category": "system.config.receive",
                                "level": 500,
                                "timestamp": "2026-11-24T19:00:01Z",
                            }
                        },
                    },
                },
            )
            time.sleep(0.05)

            # 3. Final Success Ack clears waiter
            self.provider.inject_inbound_message(
                topic,
                {
                    "subType": "config",
                    "subFolder": "pointset",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-22",
                    "transactionId": tx_id,
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "payload": {
                        "version": "1.5.7",
                        "timestamp": "2026-11-24T19:00:02Z",
                        "points": {"temp": {"set_value": 22.0}},
                    },
                },
            )

        worker = threading.Thread(target=_simulate_ack_sequence)
        worker.start()

        res = self.provider.publish_config(
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-22",
            sub_folder="pointset",
            payload={"points": {"temp": {"set_value": 22.0}}},
            wait_for_ack=True,
            timeout_sec=2.0,
        )
        worker.join()

        self.assertEqual(res["status"], "ACKNOWLEDGED")
        self.assertEqual(len(res["progress"]), 2)
        self.assertEqual(res["progress"][0]["control"]["status"]["level"], 200)
        self.assertEqual(res["progress"][1]["control"]["status"]["level"], 500)
        self.assertEqual(res["ack"]["points"]["temp"]["set_value"], 22.0)

    def test_publish_config_wait_for_ack_control_error_raises(self):
        """Verifies terminal control reply (control.result='error') raises RuntimeError and control smuggling is rejected."""
        with self.assertRaises(ValueError):
            self.provider.publish_config(
                registry_id="ZZ-TRI-FECTA",
                device_id="AHU-22",
                sub_folder="pointset",
                payload={"control": {"action": "delete"}},
            )

        def _simulate_error():
            time.sleep(0.05)
            msgs = self.provider.get_published_messages()
            req_env = msgs[-1]["envelope"]
            self.provider.inject_inbound_message(
                msgs[-1]["topic"],
                {
                    "subType": "config",
                    "subFolder": "pointset",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-22",
                    "transactionId": req_env["transactionId"],
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "payload": {
                        "version": "1.5.7",
                        "timestamp": "2026-11-24T19:00:01Z",
                        "control": {
                            "result": "error",
                            "status": {
                                "message": "Schema validation failed",
                                "category": "validation.device.schema",
                                "level": 500,
                                "timestamp": "2026-11-24T19:00:01Z",
                            },
                        },
                    },
                },
            )

        worker = threading.Thread(target=_simulate_error)
        worker.start()

        with self.assertRaises(RuntimeError) as ctx:
            self.provider.publish_config(
                registry_id="ZZ-TRI-FECTA",
                device_id="AHU-22",
                sub_folder="pointset",
                payload={"points": {"temp": {"set_value": 22}}},
                wait_for_ack=True,
                timeout_sec=2.0,
            )
        worker.join()
        self.assertIn("Schema validation failed", str(ctx.exception))

    def test_pubsub_unwrapped_query_and_control_result_ack(self):
        """Verifies PubSub unwrapped publish/receive, principal filtering, and structured missing result."""
        ps = UUFIProvider(
            project_spec="pubsub://tester@my-proj/udmi_uufi",
            auto_connect=False,
            offline_capture=True,
        )
        missing_reply = {
            "version": "1.5.7",
            "timestamp": "2026-11-24T19:00:01Z",
            "control": {"result": "missing"},
        }

        def _simulate_ps_reply():
            time.sleep(0.05)
            rec = ps.get_published_messages()[-1]
            req_data = json.loads(rec["data"].decode("utf-8"))
            self.assertEqual(req_data["control"], {"action": "query"})
            self.assertEqual(req_data["version"], "1.5.7")
            self.assertEqual(rec["attributes"]["subType"], "state")
            self.assertEqual(rec["attributes"]["subFolder"], "blobset")
            self.assertEqual(rec["attributes"]["principal"], "tester@")
            tx_id = rec["attributes"]["transactionId"]

            # Different principal should be ignored
            ps.inject_inbound_pubsub_message(
                {
                    "subType": "state",
                    "subFolder": "blobset",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-99",
                    "transactionId": tx_id,
                    "source": "udmis",
                    "principal": "other@",
                },
                {"wrong": True},
            )

            # Matching principal with UufiControl result="missing"
            ps.inject_inbound_pubsub_message(
                {
                    "subType": "state",
                    "subFolder": "blobset",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-99",
                    "transactionId": tx_id,
                    "source": "pubsub+udmis",
                    "principal": "tester@",
                },
                missing_reply,
            )

        worker = threading.Thread(target=_simulate_ps_reply)
        worker.start()
        reply = ps.query_state("ZZ-TRI-FECTA", "AHU-99", sub_folder="blobset", timeout_sec=2.0)
        worker.join()
        self.assertEqual(reply, {"found": False, "data": None})

    def test_pubsub_control_error_echoing_invalid_subset_key_not_dropped(self):
        """Verifies _handle_inbound_pubsub delivers control errors even when echoed subSetKey is invalid."""
        ps = UUFIProvider(
            project_spec="pubsub://tester@my-proj/udmi_uufi",
            auto_connect=False,
            offline_capture=True,
        )
        ev = threading.Event()
        tx_id = "UUFI:bad-key-echo"
        ps._pending_responses[tx_id] = {
            "event": ev,
            "response": None,
            "require_system_source": True,
            "require_principal_match": True,
            "expected_registry_id": "ZZ-TRI-FECTA",
            "expected_device_id": "AHU-1",
            "expected_sub_type": "config",
            "expected_sub_folder": "pointset",
            "expected_sub_set_key": "BadKey",
            "progress": [],
        }
        ps.inject_inbound_pubsub_message(
            {
                "subType": "config",
                "subFolder": "pointset",
                "subSetKey": "BadKey",
                "deviceRegistryId": "ZZ-TRI-FECTA",
                "deviceId": "AHU-1",
                "transactionId": tx_id,
                "source": "pubsub+udmis",
                "principal": "tester@",
            },
            {
                "version": "1.5.7",
                "timestamp": "2026-11-24T19:00:01Z",
                "control": {
                    "result": "error",
                    "status": {
                        "message": "Invalid subSetKey: BadKey",
                        "category": "system.config.parse",
                        "level": 500,
                        "timestamp": "2026-11-24T19:00:01Z",
                    },
                },
            },
        )
        self.assertTrue(ev.is_set(), "Inbound PubSub error echoing invalid subSetKey must wake waiter")
        self.assertEqual(ps._pending_responses[tx_id]["error"]["message"], "Invalid subSetKey: BadKey")

    def test_query_cloud_model_correlated_response(self):
        """Verifies query_cloud_model publishes UufiControl action='query' on model/cloud."""
        def _simulate_cloud_response():
            time.sleep(0.05)
            msgs = self.provider.get_published_messages()
            req_rec = msgs[-1]
            self.assertEqual(
                req_rec["topic"], "/uufi/r/ZZ-TRI-FECTA/d/AHU-22/c/model/cloud"
            )
            req_env = req_rec["envelope"]
            self.assertEqual(req_env["payload"]["control"], {"action": "query"})
            self.provider.inject_inbound_message(
                req_rec["topic"],
                {
                    "subType": "model",
                    "subFolder": "cloud",
                    "transactionId": req_env["transactionId"],
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-22",
                    "payload": {
                        "version": "1.5.7",
                        "num_id": "987654321",
                        "auth_type": "ES256",
                    },
                },
            )

        worker = threading.Thread(target=_simulate_cloud_response)
        worker.start()
        reply = self.provider.query_cloud_model(
            registry_id="ZZ-TRI-FECTA", device_id="AHU-22", timeout_sec=2.0
        )
        worker.join()
        self.assertTrue(reply["found"])
        self.assertEqual(reply["data"]["num_id"], "987654321")

    def test_inbound_event_buffering_and_polling(self):
        """Verifies event ring buffer, cursor incrementation, and filtering."""
        self.provider.inject_inbound_message(
            "/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/state/system",
            {
                "subType": "state",
                "subFolder": "system",
                "deviceRegistryId": "ZZ-TRI-FECTA",
                "deviceId": "AHU-1",
                "payload": {"make": "Acme", "model": "Ctrl"},
            },
        )
        self.provider.inject_inbound_message(
            "/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/events/status",
            {
                "subType": "events",
                "subFolder": "status",
                "deviceRegistryId": "ZZ-TRI-FECTA",
                "deviceId": "AHU-1",
                "payload": {"level": 500, "message": "High temp"},
            },
        )

        poll1 = self.provider.poll_events(cursor=0)
        self.assertEqual(len(poll1["events"]), 2)
        self.assertEqual(poll1["cursor"], 2)

        poll_status = self.provider.poll_events(cursor=0, sub_folders=["status"])
        self.assertEqual(len(poll_status["events"]), 1)
        self.assertEqual(poll_status["events"][0]["subFolder"], "status")

        poll2 = self.provider.poll_events(cursor=2)
        self.assertEqual(len(poll2["events"]), 0)

    def test_handshake_layer1_flow(self):
        """Simulates Layer 1 handshake request-reply sequence with symmetric transactionId."""
        def _simulate_server_reply():
            time.sleep(0.05)
            msgs = self.provider.get_published_messages()
            if msgs:
                hs_req = msgs[0]["envelope"]
                tx_id = hs_req["transactionId"]
                reply_msg = {
                    "subType": "config",
                    "subFolder": "udmi",
                    "transactionId": tx_id,
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "payload": {
                        "version": "1.5.7",
                        "setup": {
                            "deviceRegistryId": "DISCOVERED-REG",
                            "functions_ver": 9,
                        },
                        "reply": {
                            "transaction_id": tx_id,
                        },
                    },
                }
                self.provider.inject_inbound_message("/uufi/c/config/udmi", reply_msg)

        worker = threading.Thread(target=_simulate_server_reply)
        worker.start()

        res = self.provider.handshake(functions_ver=9, timeout_sec=2.0)
        worker.join()

        self.assertEqual(res["status"], "ACTIVE")
        self.assertEqual(res["deviceRegistryId"], "DISCOVERED-REG")
        self.assertEqual(self.provider.active_registry, "DISCOVERED-REG")
        self.assertEqual(self.provider.handshake_status, "ACTIVE")

    def test_query_state_correlated_response(self):
        """Verifies query_state publishes UufiControl action='query' on state/<subFolder>."""
        def _simulate_state_response():
            time.sleep(0.05)
            msgs = self.provider.get_published_messages()
            if msgs:
                req_rec = msgs[-1]
                self.assertEqual(
                    req_rec["topic"], "/uufi/r/ZZ-TRI-FECTA/d/AHU-22/c/state/blobset"
                )
                req_env = req_rec["envelope"]
                self.assertEqual(req_env["subType"], "state")
                self.assertEqual(req_env["subFolder"], "blobset")
                self.assertEqual(req_env["payload"]["control"], {"action": "query"})
                self.assertEqual(req_env["payload"]["version"], "1.5.7")
                tx_id = req_env["transactionId"]
                state_reply = {
                    "subType": "state",
                    "subFolder": "blobset",
                    "transactionId": tx_id,
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-22",
                    "payload": {
                        "version": "1.5.7",
                        "blobs": {"system": {"phase": "applied"}},
                    },
                }
                self.provider.inject_inbound_message(
                    "/uufi/r/ZZ-TRI-FECTA/d/AHU-22/c/state/blobset", state_reply
                )

        worker = threading.Thread(target=_simulate_state_response)
        worker.start()

        reply = self.provider.query_state(
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-22",
            sub_folder="blobset",
            timeout_sec=2.0,
        )
        worker.join()

        self.assertTrue(reply["found"])
        self.assertEqual(reply["data"]["blobs"]["system"]["phase"], "applied")

    def test_query_system_model_correlated_response(self):
        """Verifies query_system_model publishes UufiControl action='query' on model/system."""
        def _simulate_model_response():
            time.sleep(0.05)
            msgs = self.provider.get_published_messages()
            if msgs:
                req_rec = msgs[-1]
                self.assertEqual(
                    req_rec["topic"], "/uufi/r/ZZ-TRI-FECTA/d/AHU-22/c/model/system"
                )
                req_env = req_rec["envelope"]
                self.assertEqual(req_env["subType"], "model")
                self.assertEqual(req_env["subFolder"], "system")
                self.assertEqual(req_env["payload"]["control"], {"action": "query"})
                self.assertEqual(req_env["payload"]["version"], "1.5.7")
                tx_id = req_env["transactionId"]
                model_reply = {
                    "subType": "model",
                    "subFolder": "system",
                    "transactionId": tx_id,
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-22",
                    "payload": {
                        "version": "1.5.7",
                        "hardware": {"make": "Bosch", "model": "Ctrl-X"},
                    },
                }
                self.provider.inject_inbound_message(
                    "/uufi/r/ZZ-TRI-FECTA/d/AHU-22/c/model/system", model_reply
                )

        worker = threading.Thread(target=_simulate_model_response)
        worker.start()

        reply = self.provider.query_system_model(
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-22",
            timeout_sec=2.0,
        )
        worker.join()

        self.assertTrue(reply["found"])
        self.assertEqual(reply["data"]["hardware"]["make"], "Bosch")

    def test_mqtt_inbound_filters_other_principal(self):
        """Verifies MQTT inbound messages addressed to another principal are ignored."""
        self.provider.inject_inbound_message(
            "/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/config/pointset",
            {
                "subType": "config",
                "subFolder": "pointset",
                "deviceRegistryId": "ZZ-TRI-FECTA",
                "deviceId": "AHU-1",
                "source": "udmis",
                "principal": "other-client",
                "transactionId": "UUFI:other-tx",
                "payload": {"points": {"temp": {"set_value": 10}}},
            },
        )
        polled = self.provider.poll_events(cursor=0)
        self.assertEqual(
            len(polled["events"]),
            0,
            "MQTT inbound messages for a different principal must not be buffered",
        )

    def test_wait_for_ack_ignores_wrong_channel_same_transaction_id(self):
        """Verifies pending Ack waiter requires matching subType/subFolder channel."""
        def _simulate_cross_channel_then_ack():
            time.sleep(0.05)
            rec = self.provider.get_published_messages()[-1]
            tx_id = rec["envelope"]["transactionId"]

            # Unrelated channel carrying same transactionId must not resolve config/pointset waiter
            self.provider.inject_inbound_message(
                "/uufi/r/ZZ-TRI-FECTA/d/AHU-22/c/events/system",
                {
                    "subType": "events",
                    "subFolder": "system",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-22",
                    "transactionId": tx_id,
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "payload": {"wrong_channel": True},
                },
            )
            time.sleep(0.05)

            # Matching config/pointset Ack
            self.provider.inject_inbound_message(
                rec["topic"],
                {
                    "subType": "config",
                    "subFolder": "pointset",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-22",
                    "transactionId": tx_id,
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "payload": {"points": {"temp": {"set_value": 24.0}}},
                },
            )

        worker = threading.Thread(target=_simulate_cross_channel_then_ack)
        worker.start()
        res = self.provider.publish_config(
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-22",
            sub_folder="pointset",
            payload={"points": {"temp": {"set_value": 24.0}}},
            wait_for_ack=True,
            timeout_sec=1.0,
        )
        worker.join()
        self.assertNotIn("wrong_channel", res["ack"])
        self.assertEqual(res["ack"]["points"]["temp"]["set_value"], 24.0)

    def test_control_reply_with_null_level_or_missing_status_raises_runtime_error(self):
        """Verifies control.result='error' with level=None or omitted status fails cleanly."""
        worker_exc = []

        def _simulate_null_level():
            try:
                time.sleep(0.05)
                rec = self.provider.get_published_messages()[-1]
                self.provider.inject_inbound_message(
                    rec["topic"],
                    {
                        "subType": "config",
                        "subFolder": "pointset",
                        "deviceRegistryId": "ZZ-TRI-FECTA",
                        "deviceId": "AHU-22",
                        "transactionId": rec["envelope"]["transactionId"],
                        "source": "udmis",
                        "principal": self.provider.principal,
                        "payload": {
                            "version": "1.5.7",
                            "timestamp": "2026-11-24T19:00:01Z",
                            "control": {
                                "result": "error",
                                "status": {
                                    "message": "Null level control reply",
                                    "category": "system.config.parse",
                                    "level": None,
                                },
                            },
                        },
                    },
                )
            except Exception as ex:
                worker_exc.append(ex)

        worker = threading.Thread(target=_simulate_null_level)
        worker.start()
        with self.assertRaises(RuntimeError):
            self.provider.publish_config(
                registry_id="ZZ-TRI-FECTA",
                device_id="AHU-22",
                sub_folder="pointset",
                payload={"points": {}},
                wait_for_ack=True,
                timeout_sec=0.5,
            )
        worker.join()
        self.assertEqual(worker_exc, [], f"Inbound handler raised unexpected error: {worker_exc}")

        def _simulate_statusless_error():
            try:
                time.sleep(0.05)
                rec = self.provider.get_published_messages()[-1]
                self.provider.inject_inbound_message(
                    rec["topic"],
                    {
                        "subType": "config",
                        "subFolder": "pointset",
                        "deviceRegistryId": "ZZ-TRI-FECTA",
                        "deviceId": "AHU-22",
                        "transactionId": rec["envelope"]["transactionId"],
                        "source": "udmis",
                        "principal": self.provider.principal,
                        "payload": {
                            "version": "1.5.7",
                            "timestamp": "2026-11-24T19:00:01Z",
                            "control": {"result": "error"},
                        },
                    },
                )
            except Exception as ex:
                worker_exc.append(ex)

        worker2 = threading.Thread(target=_simulate_statusless_error)
        worker2.start()
        with self.assertRaises(RuntimeError):
            self.provider.publish_config(
                registry_id="ZZ-TRI-FECTA",
                device_id="AHU-22",
                sub_folder="pointset",
                payload={"points": {}},
                wait_for_ack=True,
                timeout_sec=0.5,
            )
        worker2.join()
        self.assertEqual(worker_exc, [], f"Inbound handler raised unexpected error: {worker_exc}")

    def test_inbound_null_payload_not_buffered(self):
        """Verifies inbound messages with null payload are dropped rather than buffered as events."""
        self.provider.inject_inbound_message(
            "/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/state/pointset",
            {
                "subType": "state",
                "subFolder": "pointset",
                "deviceRegistryId": "ZZ-TRI-FECTA",
                "deviceId": "AHU-1",
                "source": "udmis",
                "payload": None,
            },
        )
        polled = self.provider.poll_events(cursor=0)
        self.assertEqual(len(polled["events"]), 0, "Null-payload messages must not be buffered")

    def test_published_messages_history_is_bounded(self):
        """Verifies outgoing publication history is bounded in long-running server sessions."""
        for i in range(2100):
            self.provider.publish_config(
                registry_id="ZZ-TRI-FECTA",
                device_id="AHU-1",
                sub_folder="pointset",
                payload={"points": {"temp": {"set_value": i}}},
            )
        self.assertLessEqual(
            len(self.provider.get_published_messages()),
            2000,
            "_published_messages must be bounded to prevent unbounded memory growth",
        )

    def test_subset_key_publish_delete_query_and_event_filtering(self):
        """Verifies value-only sub_set_key writes, UufiControl delete/missing, query_config, and sub_set_keys filter."""
        # 1. Value-only write with wait_for_ack
        def _sim_replace_ack():
            time.sleep(0.05)
            rec = self.provider.get_published_messages()[-1]
            self.assertEqual(
                rec["topic"],
                "/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/config/pointset/zone_temp",
            )
            env = rec["envelope"]
            self.assertEqual(env["subSetKey"], "zone_temp")
            self.assertEqual(env["payload"], {"set_value": 22.5})
            self.provider.inject_inbound_message(
                rec["topic"],
                {
                    "subType": "config",
                    "subFolder": "pointset",
                    "subSetKey": "zone_temp",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-1",
                    "transactionId": env["transactionId"],
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "payload": {"set_value": 22.5},
                },
            )

        w1 = threading.Thread(target=_sim_replace_ack)
        w1.start()
        res_set = self.provider.publish_config(
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-1",
            sub_folder="pointset",
            sub_set_key="zone_temp",
            payload={"set_value": 22.5},
            wait_for_ack=True,
            timeout_sec=2.0,
        )
        w1.join()
        self.assertEqual(res_set["status"], "ACKNOWLEDGED")
        self.assertEqual(res_set["sub_set_key"], "zone_temp")
        self.assertEqual(res_set["ack"], {"set_value": 22.5})

        # 2. First-class delete_config -> control.result="deleted" Ack with configVersion
        deleted_reply = {
            "version": "1.5.7",
            "timestamp": "2026-11-24T19:00:01Z",
            "control": {"result": "deleted"},
        }

        def _sim_delete_ack():
            time.sleep(0.05)
            rec = self.provider.get_published_messages()[-1]
            env = rec["envelope"]
            self.assertEqual(env["payload"]["control"], {"action": "delete"})
            self.assertEqual(env["payload"]["version"], "1.5.7")
            self.assertEqual(env["configVersion"], "5")
            self.assertTrue(env["payload"]["timestamp"].endswith("Z"))
            self.provider.inject_inbound_message(
                rec["topic"],
                {
                    "subType": "config",
                    "subFolder": "pointset",
                    "subSetKey": "zone_temp",
                    "configVersion": "6",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-1",
                    "transactionId": env["transactionId"],
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "payload": deleted_reply,
                },
            )

        w2 = threading.Thread(target=_sim_delete_ack)
        w2.start()
        res_del = self.provider.delete_config(
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-1",
            sub_folder="pointset",
            sub_set_key="zone_temp",
            config_version="5",
            wait_for_ack=True,
            timeout_sec=2.0,
        )
        w2.join()
        self.assertEqual(res_del["status"], "ACKNOWLEDGED")
        self.assertEqual(res_del["result"], "deleted")
        self.assertEqual(res_del["configVersion"], "6")

        # 3. query_config with sub_set_key -> structured {"found": False, "data": None}
        ps = UUFIProvider(
            project_spec="pubsub://tester@my-proj/udmi_uufi",
            auto_connect=False,
            offline_capture=True,
        )
        missing_reply = {
            "version": "1.5.7",
            "timestamp": "2026-11-24T19:00:01Z",
            "control": {"result": "missing"},
        }

        def _sim_ps_query():
            time.sleep(0.05)
            rec = ps.get_published_messages()[-1]
            req_data = json.loads(rec["data"].decode("utf-8"))
            self.assertEqual(req_data["control"], {"action": "query"})
            self.assertEqual(req_data["version"], "1.5.7")
            self.assertEqual(rec["attributes"]["subType"], "config")
            self.assertEqual(rec["attributes"]["subFolder"], "pointset")
            self.assertEqual(rec["attributes"]["subSetKey"], "zone_temp")
            ps.inject_inbound_pubsub_message(
                {
                    "subType": "config",
                    "subFolder": "pointset",
                    "subSetKey": "zone_temp",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-1",
                    "transactionId": rec["attributes"]["transactionId"],
                    "source": "udmis",
                    "principal": "tester@",
                },
                missing_reply,
            )

        w3 = threading.Thread(target=_sim_ps_query)
        w3.start()
        q_res = ps.query_config(
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-1",
            sub_folder="pointset",
            sub_set_key="zone_temp",
            timeout_sec=2.0,
        )
        w3.join()
        self.assertEqual(q_res, {"found": False, "data": None})

        # 4. MQTT inbound carrying subSetKey in envelope and poll_events filtering
        self.provider.inject_inbound_message(
            "/uufi/r/ZZ-TRI-FECTA/c/events/discovery/model",
            {
                "subType": "events",
                "subFolder": "discovery",
                "subSetKey": "model",
                "deviceRegistryId": "ZZ-TRI-FECTA",
                "payload": {"event_no": 0},
            },
        )
        polled = self.provider.poll_events(cursor=0, sub_set_keys=["model"])
        self.assertEqual(len(polled["events"]), 1)
        self.assertEqual(polled["events"][0]["subSetKey"], "model")
        self.assertEqual(polled["events"][0]["envelope"]["subSetKey"], "model")

    def test_subset_key_validation_strict_mqtt_headers_and_invalid_control_result(self):
        """Verifies per-folder sub_set_key rules, missing MQTT envelope rejection, and unknown control.result."""
        for bad_key in ("", "bad/key", "BadKey", "-leading", "_leading_point"):
            with self.assertRaises(ValueError):
                self.provider.get_topic("config", "pointset", "reg", "dev", sub_set_key=bad_key)
            with self.assertRaises(ValueError):
                self.provider.create_envelope(
                    "config", "pointset", "reg", "dev", inner_payload={}, sub_set_key=bad_key
                )
            with self.assertRaises(ValueError):
                self.provider.publish_config("reg", "dev", "pointset", {}, sub_set_key=bad_key)
            with self.assertRaises(ValueError):
                self.provider.query_config("reg", "dev", "pointset", sub_set_key=bad_key)
            with self.assertRaises(ValueError):
                self.provider.delete_config("reg", "dev", "pointset", bad_key)

        # Unsupported config sub_folder with sub_set_key rejected fail-fast
        with self.assertRaises(ValueError):
            self.provider.publish_config("reg", "dev", "system", {}, sub_set_key="foo")

        # MQTT message missing mandatory subType/subFolder headers must be rejected (no silent backfill)
        self.provider.inject_inbound_message(
            "/c/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/config/pointset/zone_temp",
            {
                "payload": {"set_value": 19.5},
            },
        )
        self.assertEqual(len(self.provider.poll_events(cursor=0)["events"]), 0)

        # Unrecognized control.result (e.g., "" or deprecated "ok") raises RuntimeError cleanly
        def _sim_unknown_result():
            time.sleep(0.05)
            rec = self.provider.get_published_messages()[-1]
            env = rec["envelope"]
            self.provider.inject_inbound_message(
                rec["topic"],
                {
                    "subType": "config",
                    "subFolder": "pointset",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-1",
                    "transactionId": env["transactionId"],
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "payload": {"version": "1.5.7", "timestamp": "2026-11-24T19:00:01Z", "control": {"result": "ok"}},
                },
            )

        w = threading.Thread(target=_sim_unknown_result)
        w.start()
        with self.assertRaises(RuntimeError) as ctx:
            self.provider.publish_config(
                "ZZ-TRI-FECTA", "AHU-1", "pointset", {"points": {}}, wait_for_ack=True, timeout_sec=2.0
            )
        w.join()
        self.assertIn("Unexpected control.result", str(ctx.exception))


class TestUUFIJsonRpcProtocol(unittest.TestCase):
    """Verifies JSON-RPC 2.0 protocol handling in UUFIMcpServer."""

    def setUp(self):
        self.provider = UUFIProvider(auto_connect=False, offline_capture=True)
        self.server = UUFIMcpServer(self.provider)

    def test_initialize(self):
        resp = self.server.handle_request({
            "jsonrpc": "2.0",
            "id": 1,
            "method": "initialize",
            "params": {},
        })
        self.assertEqual(resp["result"]["serverInfo"]["name"], "uufi-mcp")
        self.assertEqual(resp["result"]["protocolVersion"], "2024-11-05")

    def test_tools_list(self):
        resp = self.server.handle_request({
            "jsonrpc": "2.0",
            "id": 2,
            "method": "tools/list",
            "params": {},
        })
        tools = resp["result"]["tools"]
        names = [t["name"] for t in tools]
        self.assertIn("health", names)
        self.assertIn("handshake", names)
        self.assertIn("publish_config", names)
        self.assertIn("delete_config", names)
        self.assertIn("query_config", names)
        self.assertIn("query_state", names)
        self.assertIn("query_system_model", names)
        self.assertIn("query_cloud_model", names)
        self.assertNotIn("update_system_model", names)
        self.assertIn("poll_events", names)

    def test_direct_jsonrpc_distinguishes_unknown_method_from_invalid_params(self):
        """Verifies unknown methods return -32601 while parameter validation errors return -32602."""
        unknown = self.server.handle_request({
            "jsonrpc": "2.0",
            "id": 10,
            "method": "update_system_model",
            "params": {},
        })
        self.assertEqual(unknown["error"]["code"], -32601)

        bad_key = self.server.handle_request({
            "jsonrpc": "2.0",
            "id": 11,
            "method": "publish_config",
            "params": {
                "registry_id": "ZZ-TRI-FECTA",
                "device_id": "AHU-1",
                "sub_folder": "pointset",
                "sub_set_key": "BadKey",
                "payload": {"set_value": 1},
            },
        })
        self.assertEqual(bad_key["error"]["code"], -32602)

        missing_state_folder = self.server.handle_request({
            "jsonrpc": "2.0",
            "id": 12,
            "method": "query_state",
            "params": {"registry_id": "ZZ-TRI-FECTA", "device_id": "AHU-1"},
        })
        self.assertEqual(missing_state_folder["error"]["code"], -32602)

    def test_tool_call_health(self):
        resp = self.server.handle_request({
            "jsonrpc": "2.0",
            "id": 3,
            "method": "tools/call",
            "params": {
                "name": "health",
                "arguments": {},
            },
        })
        self.assertFalse(resp["result"]["isError"])
        content_text = resp["result"]["content"][0]["text"]
        health = json.loads(content_text)
        self.assertIn("status", health)
        self.assertIn("broker", health)

    def test_tool_call_publish_config(self):
        resp = self.server.handle_request({
            "jsonrpc": "2.0",
            "id": 4,
            "method": "tools/call",
            "params": {
                "name": "publish_config",
                "arguments": {
                    "registry_id": "REG-1",
                    "device_id": "DEV-1",
                    "sub_folder": "system",
                    "payload": {"software": {"system": "1.0.0"}},
                },
            },
        })
        self.assertFalse(resp["result"]["isError"])
        content = json.loads(resp["result"]["content"][0]["text"])
        self.assertEqual(content["status"], "DISPATCHED")
        self.assertEqual(content["topic"], "/uufi/r/REG-1/d/DEV-1/c/config/system")


class TestUUFIHttpServerAndClient(unittest.TestCase):
    """Verifies UUFIClient communicating with UUFIMcpServer over HTTP JSON-RPC 2.0."""

    @classmethod
    def setUpClass(cls):
        cls.test_port = 28097
        cls.provider = UUFIProvider(auto_connect=False, offline_capture=True)
        cls.server_thread = threading.Thread(
            target=run_http_server,
            args=(cls.provider, cls.test_port),
            daemon=True,
        )
        cls.server_thread.start()

        cls.client = UUFIClient(port=cls.test_port)
        for _ in range(30):
            try:
                h = cls.client.health()
                if h:
                    break
            except (urllib.error.URLError, ConnectionError, OSError, RuntimeError):
                time.sleep(0.05)

    def test_client_health_call(self):
        health = self.client.health()
        self.assertIn("status", health)
        self.assertIn("broker", health)

    def test_client_publish_config_call(self):
        res = self.client.publish_config(
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-99",
            sub_folder="pointset",
            payload={"points": {"temp": {"set_value": 72.0}}},
        )
        self.assertEqual(res["status"], "DISPATCHED")
        self.assertEqual(res["registry_id"], "ZZ-TRI-FECTA")
        self.assertEqual(res["device_id"], "AHU-99")

    def test_client_poll_events_call(self):
        self.provider.inject_inbound_message(
            "/uufi/r/ZZ-TRI-FECTA/d/AHU-99/c/events/pointset",
            {
                "subType": "events",
                "subFolder": "pointset",
                "deviceRegistryId": "ZZ-TRI-FECTA",
                "deviceId": "AHU-99",
                "payload": {"points": {"temp": {"present_value": 71.8}}},
            },
        )
        events_resp = self.client.poll_events(cursor=0)
        self.assertIn("events", events_resp)
        self.assertTrue(len(events_resp["events"]) >= 1)

    def test_client_http_timeout_accommodates_wait_for_ack_timeout(self):
        """Verifies UUFIClient HTTP timeout does not prematurely abort wait_for_ack calls."""
        client = UUFIClient(port=self.test_port, timeout=5.0)
        fake_resp = MagicMock()
        fake_resp.read.return_value = json.dumps(
            {"jsonrpc": "2.0", "id": 1, "result": {"status": "ACKNOWLEDGED"}}
        ).encode("utf-8")
        fake_resp.__enter__.return_value = fake_resp

        with patch("urllib.request.urlopen", return_value=fake_resp) as mock_open:
            client.publish_config(
                registry_id="ZZ-TRI-FECTA",
                device_id="AHU-99",
                sub_folder="pointset",
                payload={"points": {}},
                wait_for_ack=True,
                timeout_sec=20.0,
            )
            self.assertGreaterEqual(
                mock_open.call_args.kwargs.get("timeout", 0.0),
                20.0,
                "HTTP socket timeout must exceed wait_for_ack timeout_sec",
            )

    def test_cli_publish_config_disconnects_on_ack_error(self):
        """Verifies CLI publish-config disconnects provider even when wait_for_ack raises."""
        import mcp.uufi.server as uufi_server

        mock_provider = MagicMock()
        mock_provider.publish_config.side_effect = TimeoutError("Config ack timed out")
        argv = [
            "server.py",
            "publish-config",
            "ZZ-TRI-FECTA",
            "AHU-1",
            "pointset",
            '{"points": {}}',
            "--wait-for-ack",
        ]
        with patch.object(sys, "argv", argv), patch.object(
            uufi_server, "UUFIProvider", return_value=mock_provider
        ):
            with self.assertRaises((TimeoutError, SystemExit)):
                uufi_server.main()
        mock_provider.disconnect.assert_called_once()

    def test_cli_publish_config_passes_sub_set_key(self):
        """Verifies CLI publish-config forwards --sub-set-key to provider.publish_config."""
        import mcp.uufi.server as uufi_server

        mock_provider = MagicMock()
        mock_provider.publish_config.return_value = {"status": "DISPATCHED"}
        argv = [
            "server.py",
            "publish-config",
            "ZZ-TRI-FECTA",
            "AHU-1",
            "pointset",
            '{"set_value": 22.5}',
            "--sub-set-key",
            "zone_temp",
        ]
        with patch.object(sys, "argv", argv), patch.object(
            uufi_server, "UUFIProvider", return_value=mock_provider
        ):
            uufi_server.main()
        mock_provider.publish_config.assert_called_once_with(
            "ZZ-TRI-FECTA",
            "AHU-1",
            "pointset",
            {"set_value": 22.5},
            wait_for_ack=False,
            timeout_sec=15.0,
            sub_set_key="zone_temp",
            config_version=None,
        )
        mock_provider.disconnect.assert_called_once()

    def test_cli_delete_config_passes_config_version(self):
        """Verifies CLI delete-config forwards sub_set_key, config_version, and wait_for_ack."""
        import mcp.uufi.server as uufi_server

        mock_provider = MagicMock()
        mock_provider.delete_config.return_value = {"status": "ACKNOWLEDGED", "result": "deleted"}
        argv = [
            "server.py",
            "delete-config",
            "ZZ-TRI-FECTA",
            "AHU-1",
            "pointset",
            "zone_temp",
            "--config-version",
            "5",
            "--timeout",
            "8.0",
        ]
        with patch.object(sys, "argv", argv), patch.object(
            uufi_server, "UUFIProvider", return_value=mock_provider
        ):
            uufi_server.main()
        mock_provider.delete_config.assert_called_once_with(
            "ZZ-TRI-FECTA",
            "AHU-1",
            "pointset",
            "zone_temp",
            wait_for_ack=True,
            timeout_sec=8.0,
            config_version="5",
        )
        mock_provider.disconnect.assert_called_once()

    def test_http_server_is_concurrent_during_blocking_rpc(self):
        """Verifies ThreadingHTTPServer answers /health concurrently while a slow query blocks."""
        slow_done = threading.Event()
        slow_client = UUFIClient(port=self.test_port, timeout=5.0)

        def _slow_query():
            try:
                slow_client.query_config("ZZ-TRI-FECTA", "AHU-1", "pointset", timeout_sec=0.8)
            except Exception:
                pass
            finally:
                slow_done.set()

        t = threading.Thread(target=_slow_query)
        t.start()
        time.sleep(0.1)
        start = time.time()
        health = self.client.health()
        elapsed = time.time() - start
        self.assertIn("status", health)
        self.assertLess(elapsed, 0.5, "ThreadingHTTPServer must not block /health during slow RPC")
        t.join(timeout=3.0)
        self.assertTrue(slow_done.is_set())

    def test_cli_query_config_passes_sub_set_key(self):
        """Verifies CLI query-config forwards --sub-set-key and --timeout to provider.query_config."""
        import mcp.uufi.server as uufi_server

        mock_provider = MagicMock()
        mock_provider.query_config.return_value = {"set_value": 22.5}
        argv = [
            "server.py",
            "query-config",
            "ZZ-TRI-FECTA",
            "AHU-1",
            "pointset",
            "--sub-set-key",
            "zone_temp",
            "--timeout",
            "7.5",
        ]
        with patch.object(sys, "argv", argv), patch.object(
            uufi_server, "UUFIProvider", return_value=mock_provider
        ):
            uufi_server.main()
        mock_provider.query_config.assert_called_once_with(
            "ZZ-TRI-FECTA",
            "AHU-1",
            "pointset",
            sub_set_key="zone_temp",
            timeout_sec=7.5,
        )
        mock_provider.disconnect.assert_called_once()


if __name__ == "__main__":
    unittest.main()
