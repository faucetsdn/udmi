"""Unit and integration test suite for UDMI UUFI MCP Server, Provider, and Client (v3 contract)."""

import http.client
import json
import os
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import MagicMock, patch

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
sys.path.insert(0, os.path.join(REPO_ROOT, "common", "src", "main", "python"))
sys.path.insert(0, os.path.join(REPO_ROOT, "gencode", "python"))
sys.path.insert(0, REPO_ROOT)

from mcp.uufi.client import UUFIClient
from mcp.uufi.errors import UUFIControlError
from mcp.uufi.provider import UUFIProvider
from mcp.uufi.server import (
    AUTH_TOKEN_ENV,
    JSONRPC_CONTROL_CONFLICT_CODE,
    JSONRPC_CONTROL_ERROR_CODE,
    MCP_TOOLS,
    UUFIMcpServer,
    build_arg_parser,
    check_http_health,
    make_http_handler,
    resolve_allowed_hosts,
    run_http_server,
)
from http.server import ThreadingHTTPServer


class TestUUFIProvider(unittest.TestCase):
    """Tests RFC 3986 URI parsing, TLS verification, envelope framing, session query, and CRUD."""

    def setUp(self):
        self.provider = UUFIProvider(
            project_spec="mqtt://localhost:18833",
            registry_id="ZZ-TRI-FECTA",
            client_id="test_client",
            prefix="",
            auto_connect=False,
            offline_capture=True,
        )

    def test_uri_parsing_and_canonical_rejection(self):
        """Verifies RFC 3986 parsing for mqtt://, mqtts://, pubsub:// and rejects // specs."""
        p_mqtt = UUFIProvider(
            project_spec="mqtt://alice:s%40cret@broker.example.com:1884/org/env",
            auto_connect=False,
        )
        self.assertEqual(p_mqtt.transport, "mqtt")
        self.assertFalse(p_mqtt.use_tls)
        self.assertEqual(p_mqtt.host, "broker.example.com")
        self.assertEqual(p_mqtt.port, 1884)
        self.assertEqual(p_mqtt.mqtt_username, "alice")
        self.assertEqual(p_mqtt.mqtt_password, "s@cret")
        self.assertEqual(p_mqtt.prefix, "org/env")
        self.assertIsNone(p_mqtt.project_id)

        p_mqtts = UUFIProvider(project_spec="mqtts://broker.example.com", auto_connect=False)
        self.assertTrue(p_mqtts.use_tls)
        self.assertEqual(p_mqtts.port, 8883)

        p_ps = UUFIProvider(
            project_spec="pubsub://app-ctrl%40my-gcp-project.iam.gserviceaccount.com@my-gcp-project/custom_uufi",
            auto_connect=False,
        )
        self.assertEqual(p_ps.transport, "pubsub")
        self.assertEqual(p_ps.project_id, "my-gcp-project")
        self.assertEqual(p_ps.pubsub_topic, "custom_uufi")
        self.assertEqual(
            p_ps.pubsub_subscription,
            "custom_uufi+app-ctrl~my-gcp-project.iam.gserviceaccount.com",
        )
        self.assertEqual(p_ps.principal, "app-ctrl@my-gcp-project.iam.gserviceaccount.com")
        self.assertEqual(p_ps.audience, "uufi://my-gcp-project/custom_uufi")

        p_ps_sa = UUFIProvider(
            project_spec="pubsub://app%40proj.iam.gserviceaccount.com@my-gcp-project/udmi_uufi",
            auto_connect=False,
        )
        self.assertEqual(p_ps_sa.principal, "app@proj.iam.gserviceaccount.com")
        self.assertEqual(p_ps_sa.principal_slug, "app~proj.iam.gserviceaccount.com")
        self.assertEqual(
            p_ps_sa.pubsub_subscription, "udmi_uufi+app~proj.iam.gserviceaccount.com"
        )

        for bad_spec in (
            "//mqtt/localhost:18833",
            "//pubsub/my-gcp-project/dev_+operator",
            "pubsub://app_ctrl@my-gcp-project/custom_uufi",
            "pubsub://user%40example.com@my-gcp-project/udmi_uufi",
            "pubsub://my-gcp-project/udmi_uufi",
            "pubsub://user@my-gcp-project:8085/udmi_uufi",
            "pubsub://my-gcp-project/topic/extra",
            "http://localhost:1883",
            "mqtt://",
        ):
            with self.subTest(bad_spec=bad_spec):
                with self.assertRaises(ValueError):
                    UUFIProvider(project_spec=bad_spec, auto_connect=False)

    def test_tls_enforces_cert_required_without_insecure(self):
        """Verifies _configure_mqtt_tls always sets ssl.CERT_REQUIRED and never calls tls_insecure_set."""
        mock_client = MagicMock()
        with tempfile.NamedTemporaryFile(suffix=".crt") as ca_file:
            p = UUFIProvider(project_spec="mqtts://localhost:8883", auto_connect=False)
            with patch("mcp.uufi.provider.find_ca_file", return_value=ca_file.name), patch(
                "mcp.uufi.provider.find_cert_file", return_value=None
            ):
                p._configure_mqtt_tls(mock_client)
        mock_client.tls_set.assert_called_once_with(
            ca_certs=ca_file.name, cert_reqs=ssl.CERT_REQUIRED
        )
        mock_client.tls_insecure_set.assert_not_called()

    def test_plaintext_mqtt_does_not_force_tls_when_ca_exists(self):
        """Verifies explicit mqtt:// stays plaintext even when ca.crt exists on disk."""
        with tempfile.NamedTemporaryFile(suffix=".crt") as ca_file:
            with patch("mcp.uufi.provider.find_ca_file", return_value=ca_file.name), patch(
                "mcp.uufi.provider.find_cert_file", return_value=None
            ):
                plain_client = MagicMock()
                p_plain = UUFIProvider(project_spec="mqtt://localhost:1883", auto_connect=False)
                p_plain._configure_mqtt_tls(plain_client)
                plain_client.tls_set.assert_not_called()

                port8883_client = MagicMock()
                p_8883 = UUFIProvider(project_spec="mqtt://localhost:8883", auto_connect=False)
                p_8883._configure_mqtt_tls(port8883_client)
                port8883_client.tls_set.assert_called_once_with(
                    ca_certs=ca_file.name, cert_reqs=ssl.CERT_REQUIRED
                )

                mqtts_dyn_client = MagicMock()
                p_mqtts = UUFIProvider(project_spec="mqtts://localhost:46432", auto_connect=False)
                p_mqtts._configure_mqtt_tls(mqtts_dyn_client)
                mqtts_dyn_client.tls_set.assert_called_once_with(
                    ca_certs=ca_file.name, cert_reqs=ssl.CERT_REQUIRED
                )

    def test_topic_formatting_and_subfolder_allowlist(self):
        """Verifies canonical topic formatting and rejection of nonexistent 'status' subFolder."""
        self.assertEqual(
            self.provider.get_topic("config", "udmi"), "/uufi/p/test_client/c/config/udmi"
        )
        self.assertEqual(
            self.provider.get_topic("config", "udmi", private=False), "/uufi/c/config/udmi"
        )
        self.assertEqual(
            self.provider.get_topic(
                "config", "pointset", registry_id="ZZ-TRI-FECTA", device_id="AHU-1", sub_set_key="zone_temp"
            ),
            "/uufi/p/test_client/r/ZZ-TRI-FECTA/d/AHU-1/c/config/pointset/zone_temp",
        )
        self.assertEqual(
            self.provider.get_topic(
                "state", "blobset", registry_id="ZZ-TRI-FECTA", device_id="AHU-1", sub_set_key="_iot_endpoint_config"
            ),
            "/uufi/p/test_client/r/ZZ-TRI-FECTA/d/AHU-1/c/state/blobset/_iot_endpoint_config",
        )
        with self.assertRaises(ValueError):
            self.provider.get_topic("events", "status", registry_id="ZZ-TRI-FECTA", device_id="AHU-1")
        with self.assertRaises(ValueError):
            self.provider.get_topic("events", "streams", registry_id="ZZ-TRI-FECTA", device_id="AHU-1")
        with self.assertRaises(ValueError):
            self.provider.get_topic(
                "state", "system", registry_id="ZZ-TRI-FECTA", device_id="AHU-1", sub_set_key="foo"
            )

        p_multi = UUFIProvider(
            project_spec="mqtt://localhost:18833/org/env/team/",
            client_id="multi_client",
            auto_connect=False,
        )
        t_multi = p_multi.get_topic(
            "config", "pointset", registry_id="ZZ-TRI-FECTA", device_id="AHU-1", sub_set_key="zone_temp"
        )
        self.assertEqual(
            t_multi,
            "/org/env/team/uufi/p/multi_client/r/ZZ-TRI-FECTA/d/AHU-1/c/config/pointset/zone_temp",
        )
        self.assertEqual(
            UUFIProvider._parse_uufi_topic_segments(t_multi),
            ("ZZ-TRI-FECTA", "AHU-1", "config", "pointset", "zone_temp"),
        )

    def test_registry_and_device_id_segment_validation(self):
        """Rejects unsafe topic segments, empty/non-string IDs, and device_id without registry_id."""
        bad_segments = (
            "",
            "   ",
            "REG/sub",
            "REG\\sub",
            "+",
            "REG+1",
            "#",
            "REG#1",
            "REG 1",
            "REG\t1",
            "REG\n",
            "REG\r",
            "REG\x001",
            123,
        )
        for bad in bad_segments:
            with self.subTest(bad_registry=bad):
                with self.assertRaises(ValueError):
                    self.provider.get_topic("config", "pointset", registry_id=bad, device_id="AHU-1")
                with self.assertRaises(ValueError):
                    self.provider.create_envelope(
                        "config", "pointset", registry_id=bad, device_id="AHU-1", inner_payload={}
                    )
            with self.subTest(bad_device=bad):
                with self.assertRaises(ValueError):
                    self.provider.get_topic(
                        "config", "pointset", registry_id="ZZ-TRI-FECTA", device_id=bad
                    )
                with self.assertRaises(ValueError):
                    self.provider.create_envelope(
                        "config",
                        "pointset",
                        registry_id="ZZ-TRI-FECTA",
                        device_id=bad,
                        inner_payload={},
                    )

        # device_id without registry_id must fail fast instead of silently dropping device_id.
        with self.assertRaises(ValueError):
            self.provider.get_topic("config", "pointset", registry_id=None, device_id="AHU-1")
        with self.assertRaises(ValueError):
            self.provider.create_envelope(
                "config", "pointset", registry_id=None, device_id="AHU-1", inner_payload={}
            )

        # Registry-only and global topics remain valid.
        self.assertEqual(
            self.provider.get_topic("config", "udmi", registry_id="ZZ-TRI-FECTA"),
            "/uufi/r/ZZ-TRI-FECTA/c/config/udmi",
        )
        self.assertEqual(self.provider.get_topic("config", "udmi"), "/uufi/c/config/udmi")

    def test_sub_set_key_rejects_trailing_newline(self):
        """Verifies SUBSET_KEY_PATTERN and SUBSET_KEY_STRICT_PATTERN reject trailing newlines."""
        cases = (
            ("config", "pointset", "zone_temp\n"),
            ("state", "pointset", "zone_temp\n"),
            ("config", "discovery", "ether\n"),
            ("config", "blobset", "_iot_endpoint_config\n"),
            ("state", "blobset", "firmware\n"),
            ("events", "pointset", "zone_temp\n"),
            ("events", "blobset", "_iot_endpoint_config\n"),
            ("config", "pointset", "zone_temp\r\n"),
        )
        for sub_type, sub_folder, key in cases:
            with self.subTest(sub_type=sub_type, sub_folder=sub_folder, key=key):
                with self.assertRaises(ValueError):
                    self.provider.get_topic(
                        sub_type,
                        sub_folder,
                        registry_id="ZZ-TRI-FECTA",
                        device_id="AHU-1",
                        sub_set_key=key,
                    )
                with self.assertRaises(ValueError):
                    self.provider.create_envelope(
                        sub_type,
                        sub_folder,
                        registry_id="ZZ-TRI-FECTA",
                        device_id="AHU-1",
                        sub_set_key=key,
                        inner_payload={},
                    )

    def test_envelope_creation_content_plane_and_opaque_update_from(self):
        """Verifies content/plane framing, omitted projectId on MQTT, and opaque updateFrom."""
        env = self.provider.create_envelope(
            sub_type="config",
            sub_folder="system",
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-1",
            inner_payload={"min_loglevel": 300},
            plane="data",
        )
        self.assertEqual(env["plane"], "data")
        self.assertIn("content", env)
        self.assertNotIn("payload", env)
        self.assertNotIn("projectId", env)
        self.assertNotIn("schemaVersion", env)
        self.assertNotIn("configVersion", env)
        self.assertEqual(env["content"]["version"], "1.5.7")
        self.assertTrue(env["content"]["timestamp"].endswith("Z"))

        # Scoped entry data fragment omits version/timestamp and accepts opaque updateFrom
        scoped = self.provider.create_envelope(
            sub_type="config",
            sub_folder="pointset",
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-1",
            inner_payload={"set_value": 22.5},
            sub_set_key="zone_temp",
            update_from="etag-v4",
            plane="data",
        )
        self.assertEqual(scoped["updateFrom"], "etag-v4")
        self.assertEqual(scoped["content"], {"set_value": 22.5})
        self.assertNotIn("schemaVersion", scoped)
        self.assertNotIn("configVersion", scoped)

        with self.assertRaises(ValueError):
            self.provider.create_envelope(
                sub_type="config", sub_folder="system", inner_payload={}, plane="bogus"
            )
        with self.assertRaises(TypeError):
            self.provider.create_envelope(
                sub_type="config", sub_folder="system", inner_payload=None, plane="data"
            )
        with self.assertRaises(ValueError):
            self.provider.create_envelope(
                sub_type="config", sub_folder="system", inner_payload={}, update_from=""
            )

    def test_single_channel_session_query_handshake(self):
        """Verifies single-channel control query on /uufi/c/config/udmi returning config_udmi."""
        def _reply():
            time.sleep(0.05)
            sent = self.provider.get_published_messages()[-1]
            self.assertEqual(sent["topic"], "/uufi/p/test_client/c/config/udmi")
            req = sent["envelope"]
            self.assertEqual(req["plane"], "control")
            self.assertEqual(req["subType"], "config")
            self.assertEqual(req["subFolder"], "udmi")
            self.assertEqual(req["content"]["control"], {"action": "query"})
            self.assertNotIn("deviceRegistryId", req)
            # Self-echo must be ignored and not buffered
            self.provider.inject_inbound_message(sent["topic"], req)
            # Valid UdmiConfig (config_udmi.json) reply
            self.provider.inject_inbound_message(
                sent["topic"],
                {
                    "plane": "data",
                    "subType": "config",
                    "subFolder": "udmi",
                    "transactionId": req["transactionId"],
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "publishTime": "2026-12-05T00:00:00Z",
                    "content": {
                        "timestamp": "2026-12-05T00:00:00Z",
                        "version": "1.5.7",
                        "setup": {
                            "functions_min": 9,
                            "functions_max": 12,
                        },
                    },
                },
            )

        t = threading.Thread(target=_reply)
        t.start()
        res = self.provider.handshake(timeout_sec=2.0)
        t.join()

        self.assertEqual(res["status"], "ACTIVE")
        self.assertEqual(res["version"], "1.5.7")
        self.assertNotIn("uufi_version", res)
        self.assertEqual(res["functions_min"], 9)
        self.assertEqual(res["functions_max"], 12)
        self.assertEqual(self.provider.health()["version"], "1.5.7")
        self.assertNotIn("uufi_version", self.provider.health())
        self.assertEqual(res["reply_topic"], "/uufi/p/test_client/c/config/udmi")
        self.assertNotIn("auth_expires_at", res)
        self.assertNotIn("token", res)
        self.assertNotIn("authToken", res)
        self.assertIn("transaction_id", res)
        self.assertEqual(self.provider.poll_events()["events"], [])

    def test_uufi_auth_rs256_jwk_cache_and_gcp_iam(self):
        """Verifies RS256 local signing, JWK validation, 50%+jitter caching, and IAM signJwt."""
        import base64
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import padding, rsa
        from udmi.common.uufi_auth import (
            CachedUufiJwtProvider,
            MAX_TOKEN_LENGTH,
            generate_rsa_keypair,
            public_key_pem_to_jwk,
            remove_jwks_kid,
            sign_jwt_gcp_iam,
            sign_jwt_local,
            slug_to_principal,
            validate_principal,
            write_jwks_key,
        )

        self.assertEqual(
            slug_to_principal("app~proj.iam.gserviceaccount.com"),
            "app@proj.iam.gserviceaccount.com",
        )
        for bad_slug in ("", "app@proj.iam.gserviceaccount.com", "Bad-Slug"):
            with self.assertRaises(ValueError):
                slug_to_principal(bad_slug)

        with tempfile.TemporaryDirectory() as td:
            jwk1 = generate_rsa_keypair(td, "svc")
            priv_path = os.path.join(td, "svc.key")
            self.assertEqual(os.stat(priv_path).st_mode & 0o777, 0o600)
            with self.assertRaises(FileExistsError):
                generate_rsa_keypair(td, "svc")
            self.assertEqual(generate_rsa_keypair(td, "svc", reuse_existing=True)["kid"], jwk1["kid"])
            jwk2 = generate_rsa_keypair(td, "svc2")
            jwks_path = os.path.join(td, "jwks", "svc.jwks.json")
            write_jwks_key(jwks_path, jwk1)
            write_jwks_key(jwks_path, jwk2)
            write_jwks_key(jwks_path, jwk1)
            self.assertEqual(os.stat(jwks_path).st_mode & 0o777, 0o644)
            with open(jwks_path, "r", encoding="utf-8") as fh:
                self.assertEqual([k["kid"] for k in json.load(fh)["keys"]], [jwk2["kid"], jwk1["kid"]])
            remove_jwks_kid(jwks_path, jwk2["kid"])
            with self.assertRaises(ValueError):
                remove_jwks_kid(jwks_path, jwk2["kid"])
            write_jwks_key(jwks_path, jwk2, replace=True)
            with open(jwks_path, "r", encoding="utf-8") as fh:
                self.assertEqual([k["kid"] for k in json.load(fh)["keys"]], [jwk2["kid"]])

        with self.assertRaises(ValueError):
            validate_principal("test_client\n")
        with self.assertRaises(ValueError):
            validate_principal("test_client", pubsub_only=True)
        with self.assertRaises(ValueError):
            validate_principal("user@example.com")

        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        priv_pem = key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
        pub_pem = key.public_key().public_bytes(
            serialization.Encoding.PEM,
            serialization.PublicFormat.SubjectPublicKeyInfo,
        )
        jwk = public_key_pem_to_jwk(pub_pem)
        self.assertEqual(jwk["kty"], "RSA")
        self.assertEqual(jwk["alg"], "RS256")
        self.assertEqual(len(jwk["kid"]), 40)
        self.assertNotIn("d", jwk)

        with self.assertRaises(ValueError):
            public_key_pem_to_jwk(priv_pem)
        small_key = rsa.generate_private_key(public_exponent=65537, key_size=1024)
        small_pub = small_key.public_key().public_bytes(
            serialization.Encoding.PEM,
            serialization.PublicFormat.SubjectPublicKeyInfo,
        )
        with self.assertRaises(ValueError):
            public_key_pem_to_jwk(small_pub)

        tok = sign_jwt_local("test_client", "uufi://local", key, ttl_sec=300, now=1700000000)
        self.assertLessEqual(len(tok), MAX_TOKEN_LENGTH)
        h_b64, p_b64, s_b64 = tok.split(".")
        pad = lambda s: s + "=" * (-len(s) % 4)
        header = json.loads(base64.urlsafe_b64decode(pad(h_b64)))
        claims = json.loads(base64.urlsafe_b64decode(pad(p_b64)))
        self.assertEqual(header, {"alg": "RS256", "typ": "JWT", "kid": jwk["kid"]})
        self.assertEqual(
            claims,
            {"iss": "test_client", "aud": "uufi://local", "iat": 1700000000, "exp": 1700000300},
        )
        key.public_key().verify(
            base64.urlsafe_b64decode(pad(s_b64)),
            f"{h_b64}.{p_b64}".encode("ascii"),
            padding.PKCS1v15(),
            hashes.SHA256(),
        )

        # CachedUufiJwtProvider refreshes at 50% + jitter (here 0.02 -> 156s of 300s)
        now_box = [1000.0]
        calls = []

        def _fake_signer(p, a, ttl, iat):
            calls.append((p, a, ttl, iat))
            return f"hdr.pay.{len(calls)}"

        cache = CachedUufiJwtProvider(
            "test_client",
            "uufi://local",
            ttl_sec=300,
            signer=_fake_signer,
            clock=lambda: now_box[0],
            jitter_fn=lambda: 0.02,
        )
        self.assertEqual(cache.get_token(), "hdr.pay.1")
        now_box[0] = 1155.0
        self.assertFalse(cache.needs_refresh())
        self.assertEqual(cache.get_token(), "hdr.pay.1")
        now_box[0] = 1156.0
        self.assertTrue(cache.needs_refresh())
        self.assertEqual(cache.get_token(), "hdr.pay.2")
        self.assertEqual(len(calls), 2)

        with self.assertRaises(ValueError):
            CachedUufiJwtProvider("test_client", "uufi://local")
        with self.assertRaises(ValueError):
            CachedUufiJwtProvider(
                "app@proj.iam.gserviceaccount.com", "uufi://local", signing_key=key
            )

        # Mocked GCP IAM signJwt REST call (must call :signJwt, not :signBlob)
        mock_session = MagicMock()
        mock_resp = MagicMock(status_code=200)
        mock_resp.json.return_value = {"keyId": "k1", "signedJwt": "a.b.c"}
        mock_session.post.return_value = mock_resp
        sa = "app@proj.iam.gserviceaccount.com"
        signed = sign_jwt_gcp_iam(
            sa, "uufi://proj/udmi_uufi", ttl_sec=300, now=1700000000, session=mock_session
        )
        self.assertEqual(signed, "a.b.c")
        called_url = mock_session.post.call_args.args[0]
        self.assertTrue(called_url.endswith(f"/serviceAccounts/{sa}:signJwt"))
        sent_payload = json.loads(mock_session.post.call_args.kwargs["json"]["payload"])
        self.assertEqual(sent_payload["iss"], sa)
        self.assertEqual(sent_payload["aud"], "uufi://proj/udmi_uufi")

        # UUFIProvider attaches authToken to BOTH config/udmi and resource requests
        with tempfile.NamedTemporaryFile(suffix=".pem") as kf:
            kf.write(priv_pem)
            kf.flush()
            authed = UUFIProvider(
                project_spec="mqtt://localhost:18833",
                client_id="test_client",
                auto_connect=False,
                offline_capture=True,
                signing_key=kf.name,
            )
            hs_env = authed.create_envelope(
                sub_type="config",
                sub_folder="udmi",
                inner_payload={"control": {"action": "query"}},
                plane="control",
            )
            l2_env = authed.create_envelope(
                sub_type="config",
                sub_folder="pointset",
                registry_id="ZZ-TRI-FECTA",
                device_id="AHU-1",
                inner_payload={"control": {"action": "query"}},
                plane="control",
            )
            self.assertIn("authToken", hs_env)
            self.assertEqual(hs_env["authToken"], l2_env["authToken"])

    def test_handshake_rejects_flat_session_payload_without_setup(self):
        """Verifies handshake fails fast if functions_min/max are not nested under setup."""
        def _reply():
            time.sleep(0.05)
            sent = self.provider.get_published_messages()[-1]
            req = sent["envelope"]
            self.provider.inject_inbound_message(
                sent["topic"],
                {
                    "plane": "data",
                    "subType": "config",
                    "subFolder": "udmi",
                    "transactionId": req["transactionId"],
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "publishTime": "2026-12-05T00:00:00Z",
                    "content": {
                        "timestamp": "2026-12-05T00:00:00Z",
                        "version": "1.5.7",
                        "functions_min": 9,
                        "functions_max": 12,
                    },
                },
            )

        t = threading.Thread(target=_reply)
        t.start()
        with self.assertRaises(RuntimeError):
            self.provider.handshake(timeout_sec=2.0)
        t.join()

    def test_publish_config_defaults_wait_for_ack_and_excludes_rpc_from_buffer(self):
        """Verifies wait_for_ack=True default, snake_case keys, and clean _event_buffer."""
        def _reply():
            time.sleep(0.05)
            sent = self.provider.get_published_messages()[-1]
            req = sent["envelope"]
            # Self-echo ignored
            self.provider.inject_inbound_message(sent["topic"], req)
            # Progress control frame (level <= 499, no result) kept open and not buffered
            self.provider.inject_inbound_message(
                sent["topic"],
                {
                    "plane": "control",
                    "subType": "config",
                    "subFolder": "pointset",
                    "subSetKey": "zone_temp",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-1",
                    "transactionId": req["transactionId"],
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "publishTime": "2026-12-05T00:00:01Z",
                    "content": {
                        "version": "1.5.7",
                        "timestamp": "2026-12-05T00:00:01Z",
                        "control": {
                            "status": {
                                "level": 200,
                                "category": "system.config.receive",
                                "message": "applying",
                                "timestamp": "2026-12-05T00:00:01Z",
                            }
                        },
                    },
                },
            )
            # Legacy pubsub+udmis source must NOT be accepted as system source
            self.provider.inject_inbound_message(
                sent["topic"],
                {
                    "plane": "data",
                    "subType": "config",
                    "subFolder": "pointset",
                    "subSetKey": "zone_temp",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-1",
                    "transactionId": req["transactionId"],
                    "source": "pubsub+udmis",
                    "principal": self.provider.principal,
                    "publishTime": "2026-12-05T00:00:01Z",
                    "content": {"set_value": 999},
                },
            )
            # Authoritative udmis data Ack
            self.provider.inject_inbound_message(
                sent["topic"],
                {
                    "plane": "data",
                    "subType": "config",
                    "subFolder": "pointset",
                    "subSetKey": "zone_temp",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-1",
                    "transactionId": req["transactionId"],
                    "updateFrom": "12",
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "publishTime": "2026-12-05T00:00:02Z",
                    "content": {"set_value": 21.5},
                },
            )

        t = threading.Thread(target=_reply)
        t.start()
        res = self.provider.publish_config(
            registry_id="ZZ-TRI-FECTA",
            device_id="AHU-1",
            sub_folder="pointset",
            payload={"set_value": 21.5},
            sub_set_key="zone_temp",
            update_from="11",
            timeout_sec=2.0,
        )
        t.join()

        self.assertEqual(res["status"], "ACKNOWLEDGED")
        self.assertEqual(res["update_from"], "12")
        self.assertEqual(res["ack"], {"set_value": 21.5})
        self.assertEqual(len(res["progress"]), 1)
        self.assertIn("transaction_id", res)
        self.assertIn("publish_time", res)
        self.assertNotIn("transactionId", res)
        self.assertNotIn("configVersion", res)
        # Only the spoofed pubsub+udmis frame was uncorrelated; self-echo, progress, and Ack excluded
        buffered = self.provider.poll_events()["events"]
        self.assertEqual(len(buffered), 1)
        self.assertEqual(buffered[0]["source"], "pubsub+udmis")

    def test_conflict_raises_structured_uufi_control_error(self):
        """Verifies control.result='conflict' raises UUFIControlError carrying update_from."""
        def _reply():
            time.sleep(0.05)
            sent = self.provider.get_published_messages()[-1]
            req = sent["envelope"]
            self.provider.inject_inbound_message(
                sent["topic"],
                {
                    "plane": "control",
                    "subType": "config",
                    "subFolder": "pointset",
                    "subSetKey": "zone_temp",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-1",
                    "transactionId": req["transactionId"],
                    "updateFrom": "19",
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "publishTime": "2026-12-05T00:00:02Z",
                    "content": {
                        "version": "1.5.7",
                        "timestamp": "2026-12-05T00:00:02Z",
                        "control": {
                            "result": "conflict",
                            "status": {
                                "level": 400,
                                "category": "system.config.apply",
                                "message": "Config updateFrom conflict",
                                "detail": "expected 11, actual 19",
                                "timestamp": "2026-12-05T00:00:02Z",
                            },
                        },
                    },
                },
            )

        t = threading.Thread(target=_reply)
        t.start()
        with self.assertRaises(UUFIControlError) as ctx:
            self.provider.publish_config(
                "ZZ-TRI-FECTA",
                "AHU-1",
                "pointset",
                {"set_value": 23.0},
                sub_set_key="zone_temp",
                update_from="11",
                timeout_sec=2.0,
            )
        t.join()

        err = ctx.exception
        self.assertEqual(err.result, "conflict")
        self.assertEqual(err.level, 400)
        self.assertEqual(err.category, "system.config.apply")
        self.assertEqual(err.update_from, "19")

    def test_whole_block_delete_and_scoped_state_query(self):
        """Verifies whole sub-block config delete and scoped state/<subFolder>/<subSetKey> query."""
        def _reply_delete():
            time.sleep(0.05)
            sent = self.provider.get_published_messages()[-1]
            req = sent["envelope"]
            self.assertEqual(
                sent["topic"], "/uufi/p/test_client/r/ZZ-TRI-FECTA/d/AHU-1/c/config/localnet"
            )
            self.assertEqual(req["plane"], "control")
            self.assertNotIn("subSetKey", req)
            self.provider.inject_inbound_message(
                sent["topic"],
                {
                    "plane": "control",
                    "subType": "config",
                    "subFolder": "localnet",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-1",
                    "transactionId": req["transactionId"],
                    "updateFrom": "8",
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "publishTime": "2026-12-05T00:00:03Z",
                    "content": {
                        "version": "1.5.7",
                        "timestamp": "2026-12-05T00:00:03Z",
                        "control": {"result": "deleted"},
                    },
                },
            )

        t1 = threading.Thread(target=_reply_delete)
        t1.start()
        del_res = self.provider.delete_config("ZZ-TRI-FECTA", "AHU-1", "localnet", timeout_sec=2.0)
        t1.join()
        self.assertEqual(del_res["result"], "deleted")
        self.assertEqual(del_res["update_from"], "8")
        self.assertNotIn("sub_set_key", del_res)

        with self.assertRaises(ValueError):
            self.provider.delete_config("ZZ-TRI-FECTA", "AHU-1", "update")

        def _reply_state():
            time.sleep(0.05)
            sent = self.provider.get_published_messages()[-1]
            req = sent["envelope"]
            self.assertEqual(
                sent["topic"],
                "/uufi/p/test_client/r/ZZ-TRI-FECTA/d/AHU-1/c/state/pointset/zone_temp",
            )
            self.provider.inject_inbound_message(
                sent["topic"],
                {
                    "plane": "data",
                    "subType": "state",
                    "subFolder": "pointset",
                    "subSetKey": "zone_temp",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-1",
                    "transactionId": req["transactionId"],
                    "source": "udmis",
                    "principal": self.provider.principal,
                    "publishTime": "2026-12-05T00:00:04Z",
                    "content": {"value_state": "applied"},
                },
            )

        t2 = threading.Thread(target=_reply_state)
        t2.start()
        st_res = self.provider.query_state(
            "ZZ-TRI-FECTA", "AHU-1", "pointset", sub_set_key="zone_temp", timeout_sec=2.0
        )
        t2.join()
        self.assertEqual(st_res, {"found": True, "data": {"value_state": "applied"}})

    def test_pubsub_missing_config_query_preserves_update_from(self):
        """Verifies PubSub attributes omit 'content' and missing config query returns update_from."""
        ps = UUFIProvider(
            project_spec="pubsub://app%40my-proj.iam.gserviceaccount.com@my-proj/udmi_uufi",
            auto_connect=False,
            offline_capture=True,
        )

        def _reply():
            time.sleep(0.05)
            sent = ps.get_published_messages()[-1]
            attrs = sent["attributes"]
            self.assertEqual(attrs["plane"], "control")
            self.assertNotIn("content", attrs)
            self.assertNotIn("payload", attrs)
            ps.inject_inbound_pubsub_message(
                {
                    "plane": "control",
                    "subType": "config",
                    "subFolder": "pointset",
                    "subSetKey": "zone_temp",
                    "deviceRegistryId": "ZZ-TRI-FECTA",
                    "deviceId": "AHU-1",
                    "transactionId": attrs["transactionId"],
                    "updateFrom": "0",
                    "source": "udmis",
                    "principal": "app@my-proj.iam.gserviceaccount.com",
                    "publishTime": "2026-12-05T00:00:05Z",
                },
                {
                    "version": "1.5.7",
                    "timestamp": "2026-12-05T00:00:05Z",
                    "control": {"result": "missing"},
                },
            )

        t = threading.Thread(target=_reply)
        t.start()
        res = ps.query_config(
            "ZZ-TRI-FECTA", "AHU-1", "pointset", sub_set_key="zone_temp", timeout_sec=2.0
        )
        t.join()
        self.assertEqual(res, {"found": False, "data": None, "update_from": "0"})

    def test_disconnected_publish_fails_fast(self):
        """Verifies live disconnected providers fail fast on missing key or disconnected broker."""
        with patch.dict(os.environ, {}, clear=False):
            os.environ.pop("UUFI_SIGNING_KEY", None)
            no_key = UUFIProvider(project_spec="mqtt://localhost:18833", auto_connect=False)
            with self.assertRaises(ValueError):
                no_key.publish_config("ZZ-TRI-FECTA", "AHU-1", "pointset", {"points": {}})
        live = UUFIProvider(
            project_spec="mqtt://localhost:18833",
            auto_connect=False,
            token_signer=lambda _p, _a, _ttl, _iat: "a.b.c",
        )
        with self.assertRaises(ConnectionError):
            live.publish_config("ZZ-TRI-FECTA", "AHU-1", "pointset", {"points": {}})
        with self.assertRaises(ConnectionError):
            live.delete_config("ZZ-TRI-FECTA", "AHU-1", "pointset")

    def test_broadcast_event_polling_snake_case_and_legacy_payload_rejected(self):
        """Verifies unsolicited broadcasts buffer with snake_case keys and legacy payload dropped."""
        # Legacy 'payload' wrapper rejected
        self.provider.inject_inbound_message(
            "/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/events/pointset",
            {
                "plane": "data",
                "subType": "events",
                "subFolder": "pointset",
                "deviceRegistryId": "ZZ-TRI-FECTA",
                "deviceId": "AHU-1",
                "source": "udmis",
                "payload": {"points": {}},
            },
        )
        self.assertEqual(self.provider.poll_events()["events"], [])

        # Canonical v3 broadcast accepted
        self.provider.inject_inbound_message(
            "/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/model/system",
            {
                "plane": "data",
                "subType": "model",
                "subFolder": "system",
                "deviceRegistryId": "ZZ-TRI-FECTA",
                "deviceId": "AHU-1",
                "source": "udmis",
                "publishTime": "2026-12-05T00:00:06Z",
                "content": {"version": "1.5.7", "timestamp": "2026-12-05T00:00:06Z"},
            },
        )
        polled = self.provider.poll_events(sub_types=["model"], sub_folders=["system"])
        self.assertEqual(len(polled["events"]), 1)
        ev = polled["events"][0]
        self.assertEqual(ev["plane"], "data")
        self.assertEqual(ev["sub_type"], "model")
        self.assertEqual(ev["sub_folder"], "system")
        self.assertEqual(ev["registry_id"], "ZZ-TRI-FECTA")
        self.assertEqual(ev["device_id"], "AHU-1")
        self.assertIn("content", ev)

    def test_publish_config_rejects_control_plane_deleted_and_missing_replies(self):
        """Verifies publish_config raises UUFIControlError on control deleted/missing replies."""
        for unexpected_result in ("deleted", "missing"):
            with self.subTest(control_result=unexpected_result):
                def _reply(res_val=unexpected_result):
                    time.sleep(0.05)
                    sent = self.provider.get_published_messages()[-1]
                    req = sent["envelope"]
                    self.provider.inject_inbound_message(
                        sent["topic"],
                        {
                            "plane": "control",
                            "subType": "config",
                            "subFolder": "pointset",
                            "subSetKey": "zone_temp",
                            "deviceRegistryId": "ZZ-TRI-FECTA",
                            "deviceId": "AHU-1",
                            "transactionId": req["transactionId"],
                            "updateFrom": "7",
                            "source": "udmis",
                            "principal": self.provider.principal,
                            "publishTime": "2026-12-06T00:00:00Z",
                            "content": {
                                "version": "1.5.7",
                                "timestamp": "2026-12-06T00:00:00Z",
                                "control": {"result": res_val},
                            },
                        },
                    )

                t = threading.Thread(target=_reply)
                t.start()
                with self.assertRaises(UUFIControlError) as ctx:
                    self.provider.publish_config(
                        "ZZ-TRI-FECTA",
                        "AHU-1",
                        "pointset",
                        {"set_value": 21.0},
                        sub_set_key="zone_temp",
                        timeout_sec=2.0,
                    )
                t.join()
                err = ctx.exception
                self.assertEqual(err.result, unexpected_result)
                self.assertEqual(err.category, "validation.device.schema")
                self.assertEqual(err.level, 500)
                self.assertEqual(err.update_from, "7")

    def test_delete_config_rejects_data_plane_reply(self):
        """Verifies delete_config raises UUFIControlError if a correlated reply is on data plane."""
        for body in ({"families": {}}, {"control": {"result": "deleted"}}):
            with self.subTest(body=body):
                def _reply(reply_body=body):
                    time.sleep(0.05)
                    sent = self.provider.get_published_messages()[-1]
                    req = sent["envelope"]
                    self.provider.inject_inbound_message(
                        sent["topic"],
                        {
                            "plane": "data",
                            "subType": "config",
                            "subFolder": "localnet",
                            "deviceRegistryId": "ZZ-TRI-FECTA",
                            "deviceId": "AHU-1",
                            "transactionId": req["transactionId"],
                            "source": "udmis",
                            "principal": self.provider.principal,
                            "publishTime": "2026-12-06T00:00:01Z",
                            "content": reply_body,
                        },
                    )

                t = threading.Thread(target=_reply)
                t.start()
                with self.assertRaises(UUFIControlError) as ctx:
                    self.provider.delete_config(
                        "ZZ-TRI-FECTA", "AHU-1", "localnet", timeout_sec=2.0
                    )
                t.join()
                self.assertEqual(ctx.exception.category, "validation.device.schema")
                self.assertEqual(ctx.exception.level, 500)

    def test_malformed_progress_control_frames_dropped(self):
        """Verifies non-terminal control frames with action, missing status, or level>=500 drop."""
        def _reply():
            time.sleep(0.05)
            sent = self.provider.get_published_messages()[-1]
            req = sent["envelope"]
            base_env = {
                "plane": "control",
                "subType": "config",
                "subFolder": "pointset",
                "subSetKey": "zone_temp",
                "deviceRegistryId": "ZZ-TRI-FECTA",
                "deviceId": "AHU-1",
                "transactionId": req["transactionId"],
                "source": "udmis",
                "principal": self.provider.principal,
                "publishTime": "2026-12-06T00:00:02Z",
            }
            malformed_controls = [
                {"action": "query", "status": {"level": 200, "message": "has action"}},
                {},
                {"status": {"level": 500, "message": "too high"}},
                {"status": {"level": True, "message": "bool level"}},
                "not-a-dict",
            ]
            for ctrl in malformed_controls:
                self.provider.inject_inbound_message(
                    sent["topic"],
                    {
                        **base_env,
                        "content": {
                            "version": "1.5.7",
                            "timestamp": "2026-12-06T00:00:02Z",
                            "control": ctrl,
                        },
                    },
                )
            self.provider.inject_inbound_message(
                sent["topic"],
                {
                    **base_env,
                    "content": {
                        "version": "1.5.7",
                        "timestamp": "2026-12-06T00:00:02Z",
                        "control": {
                            "status": {
                                "level": 499,
                                "category": "system.config.receive",
                                "message": "valid boundary progress",
                            }
                        },
                    },
                },
            )
            self.provider.inject_inbound_message(
                sent["topic"],
                {
                    **base_env,
                    "plane": "data",
                    "content": {"set_value": 20.5},
                },
            )

        t = threading.Thread(target=_reply)
        t.start()
        res = self.provider.publish_config(
            "ZZ-TRI-FECTA",
            "AHU-1",
            "pointset",
            {"set_value": 20.5},
            sub_set_key="zone_temp",
            timeout_sec=2.0,
        )
        t.join()
        self.assertEqual(len(res["progress"]), 1)
        self.assertEqual(res["progress"][0]["control"]["status"]["level"], 499)
        self.assertEqual(self.provider.poll_events()["events"], [])

    def test_pubsub_inbound_rejects_payload_attribute(self):
        """Verifies PubSub inbound rejects messages carrying legacy 'payload' attribute."""
        ps = UUFIProvider(
            project_spec="pubsub://app%40my-proj.iam.gserviceaccount.com@my-proj/udmi_uufi",
            auto_connect=False,
            offline_capture=True,
        )
        base_attrs = {
            "plane": "data",
            "subType": "events",
            "subFolder": "pointset",
            "deviceRegistryId": "ZZ-TRI-FECTA",
            "deviceId": "AHU-1",
            "source": "udmis",
            "publishTime": "2026-12-06T00:00:03Z",
        }
        ps.inject_inbound_pubsub_message(
            {**base_attrs, "payload": "{}"},
            {"version": "1.5.7", "points": {}},
        )
        self.assertEqual(ps.poll_events()["events"], [])

        ps.inject_inbound_pubsub_message(base_attrs, {"version": "1.5.7", "points": {}})
        self.assertEqual(len(ps.poll_events()["events"]), 1)

    def test_mqtt_inbound_drops_topic_envelope_mismatch_and_wrong_prefix(self):
        """Verifies MQTT inbound drops wrong topic prefix and topic/envelope coordinate mismatches."""
        valid_env = {
            "plane": "data",
            "subType": "model",
            "subFolder": "system",
            "deviceRegistryId": "ZZ-TRI-FECTA",
            "deviceId": "AHU-1",
            "source": "udmis",
            "publishTime": "2026-12-06T00:00:04Z",
            "content": {"version": "1.5.7", "timestamp": "2026-12-06T00:00:04Z"},
        }
        invalid_cases = [
            ("/other/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/model/system", valid_env),
            ("/uufi/r/OTHER-REG/d/AHU-1/c/model/system", valid_env),
            ("/uufi/r/ZZ-TRI-FECTA/d/AHU-2/c/model/system", valid_env),
            ("/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/state/system", valid_env),
            ("/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/model/pointset", valid_env),
            ("/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/model/system/zone_temp", valid_env),
            (
                "/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/model/system",
                {**valid_env, "subSetKey": "zone_temp"},
            ),
            (
                "/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/model/system/zone_temp/extra",
                {**valid_env, "subSetKey": "zone_temp"},
            ),
        ]
        for topic, env in invalid_cases:
            self.provider.inject_inbound_message(topic, env)
        self.assertEqual(self.provider.poll_events()["events"], [])

        self.provider.inject_inbound_message(
            "/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/model/system", valid_env
        )
        self.assertEqual(len(self.provider.poll_events()["events"]), 1)

        prefixed = UUFIProvider(
            project_spec="mqtt://localhost:18833/org/env",
            registry_id="ZZ-TRI-FECTA",
            client_id="prefixed_client",
            auto_connect=False,
            offline_capture=True,
        )
        prefixed.inject_inbound_message("/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/model/system", valid_env)
        prefixed.inject_inbound_message(
            "/org/other/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/model/system", valid_env
        )
        self.assertEqual(prefixed.poll_events()["events"], [])

        prefixed.inject_inbound_message(
            "/org/env/uufi/r/ZZ-TRI-FECTA/d/AHU-1/c/model/system", valid_env
        )
        prefixed.inject_inbound_message(
            "/org/env/uufi/c/config/udmi",
            {
                "plane": "data",
                "subType": "config",
                "subFolder": "udmi",
                "source": "udmis",
                "publishTime": "2026-12-06T00:00:04Z",
                "content": {
                    "version": "1.5.7",
                    "setup": {"functions_min": 9, "functions_max": 12},
                },
            },
        )
        self.assertEqual(len(prefixed.poll_events()["events"]), 2)


class TestUUFIMcpServerAndClient(unittest.TestCase):
    """Tests MCP tool definitions, CLI subcommands, and structured JSON-RPC error round-trip."""

    def test_client_and_control_error_import_without_paho(self):
        """Verifies UUFIClient and UUFIControlError import without paho-mqtt or mcp.uufi.provider."""
        code = (
            "import sys\n"
            "for mod in ('paho', 'paho.mqtt', 'paho.mqtt.client'):\n"
            "    sys.modules[mod] = None\n"
            f"sys.path.insert(0, {REPO_ROOT!r})\n"
            "from mcp.uufi import UUFIControlError\n"
            "from mcp.uufi.client import UUFIClient\n"
            "from mcp.uufi.errors import UUFIControlError as DirectControlError\n"
            "assert UUFIControlError is DirectControlError\n"
            "assert 'mcp.uufi.provider' not in sys.modules\n"
            "assert UUFIClient is not None\n"
        )
        result = subprocess.run(
            [sys.executable, "-c", code],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        self.assertEqual(
            result.returncode,
            0,
            f"Import without paho failed:\nstdout:\n{result.stdout}\nstderr:\n{result.stderr}",
        )

    def test_cli_includes_query_state_and_query_system_model(self):
        parser = build_arg_parser()
        qs = parser.parse_args(
            ["query-state", "ZZ-TRI-FECTA", "AHU-1", "pointset", "--sub-set-key", "zone_temp"]
        )
        self.assertEqual(qs.command, "query-state")
        self.assertEqual(qs.sub_set_key, "zone_temp")

        qsm = parser.parse_args(["query-system-model", "ZZ-TRI-FECTA", "AHU-1"])
        self.assertEqual(qsm.command, "query-system-model")

        dc = parser.parse_args(
            ["delete-config", "ZZ-TRI-FECTA", "AHU-1", "localnet", "--update-from", "3"]
        )
        self.assertIsNone(dc.sub_set_key)
        self.assertEqual(dc.update_from, "3")
        self.assertFalse(dc.no_wait_for_ack)

    def test_mcp_tool_schemas_v3(self):
        by_name = {t["name"]: t for t in MCP_TOOLS}
        self.assertNotIn("functions_ver", by_name["handshake"]["inputSchema"]["properties"])
        pub_props = by_name["publish_config"]["inputSchema"]["properties"]
        self.assertIn("update_from", pub_props)
        self.assertNotIn("config_version", pub_props)
        self.assertNotIn("sub_set_key", by_name["delete_config"]["inputSchema"]["required"])
        self.assertIn("sub_set_key", by_name["query_state"]["inputSchema"]["properties"])
        self.assertNotIn(
            "'status'", by_name["poll_events"]["inputSchema"]["properties"]["sub_folders"]["description"]
        )

    def test_http_jsonrpc_propagates_structured_control_error(self):
        provider = UUFIProvider(
            project_spec="mqtt://localhost:18833",
            auto_connect=False,
            offline_capture=True,
        )
        server = UUFIMcpServer(provider)
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
        sock.close()

        token = "test-bearer-token"
        httpd = ThreadingHTTPServer(
            ("127.0.0.1", port), make_http_handler(server, auth_token=token)
        )
        srv_thread = threading.Thread(target=httpd.serve_forever, daemon=True)
        srv_thread.start()
        try:
            client = UUFIClient(port=port, timeout=5.0, auth_token=token)
            with patch.object(
                provider,
                "publish_config",
                side_effect=UUFIControlError(
                    "config/pointset",
                    "conflict",
                    "system.config.apply",
                    400,
                    "stale token",
                    update_from="42",
                ),
            ):
                with self.assertRaises(UUFIControlError) as ctx:
                    client.publish_config("ZZ-TRI-FECTA", "AHU-1", "pointset", {"points": {}})
                self.assertEqual(ctx.exception.result, "conflict")
                self.assertEqual(ctx.exception.update_from, "42")

                raw_resp = server.handle_request(
                    {
                        "jsonrpc": "2.0",
                        "id": 9,
                        "method": "publish_config",
                        "params": {
                            "registry_id": "ZZ-TRI-FECTA",
                            "device_id": "AHU-1",
                            "sub_folder": "pointset",
                            "payload": {"points": {}},
                        },
                    }
                )
                self.assertEqual(raw_resp["error"]["code"], JSONRPC_CONTROL_CONFLICT_CODE)
                self.assertEqual(raw_resp["error"]["data"]["update_from"], "42")

            with patch.object(
                provider,
                "query_config",
                side_effect=UUFIControlError(
                    "config/pointset query",
                    "error",
                    "validation.device.schema",
                    500,
                    "bad schema",
                ),
            ):
                raw_err = server.handle_request(
                    {
                        "jsonrpc": "2.0",
                        "id": 10,
                        "method": "query_config",
                        "params": {
                            "registry_id": "ZZ-TRI-FECTA",
                            "device_id": "AHU-1",
                            "sub_folder": "pointset",
                        },
                    }
                )
                self.assertEqual(raw_err["error"]["code"], JSONRPC_CONTROL_ERROR_CODE)
                self.assertEqual(raw_err["error"]["data"]["category"], "validation.device.schema")
        finally:
            httpd.shutdown()
            httpd.server_close()

    def test_http_security_cors_host_origin_and_bearer_auth(self):
        """Verifies no CORS headers, strict Host/Origin validation, and required Bearer auth."""
        provider = UUFIProvider(
            project_spec="mqtt://localhost:18833",
            auto_connect=False,
            offline_capture=True,
        )
        server = UUFIMcpServer(provider)
        token = "s3cr3t-uufi-token"
        httpd = ThreadingHTTPServer(
            ("127.0.0.1", 0), make_http_handler(server, auth_token=token)
        )
        port = httpd.server_port
        srv_thread = threading.Thread(target=httpd.serve_forever, daemon=True)
        srv_thread.start()

        def _req(method, path, headers, body=None):
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
            try:
                conn.request(method, path, body=body, headers=headers)
                resp = conn.getresponse()
                return resp.status, dict(resp.getheaders()), resp.read()
            finally:
                conn.close()

        delete_body = json.dumps(
            {
                "jsonrpc": "2.0",
                "id": 1,
                "method": "delete_config",
                "params": {
                    "registry_id": "ZZ-TRI-FECTA",
                    "device_id": "AHU-1",
                    "sub_folder": "localnet",
                    "wait_for_ack": False,
                },
            }
        )
        valid_host = f"127.0.0.1:{port}"
        auth_header = f"Bearer {token}"

        try:
            # Invalid Host headers are rejected with 403 even with a valid token.
            for bad_host in (
                "evil.example",
                f"evil.example:{port}",
                "127.0.0.1",
                f"127.0.0.1:{port + 1}",
                f"user@127.0.0.1:{port}",
                "127.0.0.1:",
            ):
                with self.subTest(bad_host=bad_host):
                    status, hdrs, _ = _req(
                        "POST",
                        "/rpc",
                        {
                            "Host": bad_host,
                            "Authorization": auth_header,
                            "Content-Type": "application/json",
                        },
                        body=delete_body,
                    )
                    self.assertEqual(status, 403)
                    self.assertNotIn("Access-Control-Allow-Origin", hdrs)

            # Cross-origin and malformed Origin headers are rejected with 403 even with a valid token.
            for bad_origin in (
                "https://evil.example",
                "http://evil.example",
                f"http://localhost:{port}",
                f"https://127.0.0.1:{port}",
                f"http://127.0.0.1:{port + 1}",
                f"http://127.0.0.1:{port}/extra",
                "null",
                "",
            ):
                with self.subTest(bad_origin=bad_origin):
                    status, hdrs, _ = _req(
                        "POST",
                        "/rpc",
                        {
                            "Host": valid_host,
                            "Origin": bad_origin,
                            "Authorization": auth_header,
                            "Content-Type": "application/json",
                        },
                        body=delete_body,
                    )
                    self.assertEqual(status, 403)
                    self.assertNotIn("Access-Control-Allow-Origin", hdrs)

            # Missing or invalid Bearer tokens are rejected with 401 on all endpoints.
            for method, path, body in (
                ("POST", "/rpc", delete_body),
                ("GET", "/api/events", None),
                ("GET", "/health", None),
                ("HEAD", "/health", None),
                ("OPTIONS", "/rpc", None),
            ):
                for bad_auth in (None, "", "Basic abc", f"bearer {token}", "Bearer wrong", f"Bearer  {token}"):
                    with self.subTest(method=method, path=path, bad_auth=bad_auth):
                        headers = {"Host": valid_host}
                        if bad_auth is not None:
                            headers["Authorization"] = bad_auth
                        if body is not None:
                            headers["Content-Type"] = "application/json"
                        status, hdrs, resp_body = _req(method, path, headers, body=body)
                        self.assertEqual(status, 401)
                        self.assertEqual(hdrs.get("WWW-Authenticate"), "Bearer")
                        self.assertNotIn("Access-Control-Allow-Origin", hdrs)
                        if method == "HEAD":
                            self.assertEqual(resp_body, b"")

            # None of the rejected requests may have dispatched delete_config.
            self.assertEqual(provider.get_published_messages(), [])

            # Authenticated same-origin POST, localhost Host, GET, and OPTIONS succeed without CORS.
            status, hdrs, _ = _req(
                "POST",
                "/rpc",
                {
                    "Host": valid_host,
                    "Origin": f"http://{valid_host}",
                    "Authorization": auth_header,
                    "Content-Type": "application/json",
                },
                body=delete_body,
            )
            self.assertEqual(status, 200)
            self.assertNotIn("Access-Control-Allow-Origin", hdrs)
            self.assertEqual(len(provider.get_published_messages()), 1)

            status, hdrs, _ = _req(
                "GET",
                "/api/events",
                {"Host": f"localhost:{port}", "Authorization": auth_header},
            )
            self.assertEqual(status, 200)
            self.assertNotIn("Access-Control-Allow-Origin", hdrs)

            status, hdrs, _ = _req(
                "OPTIONS",
                "/rpc",
                {"Host": valid_host, "Authorization": auth_header},
            )
            self.assertEqual(status, 204)
            self.assertNotIn("Access-Control-Allow-Origin", hdrs)

            # UUFIClient reads UUFI_MCP_AUTH_TOKEN from the environment when auth_token is omitted.
            with patch.dict(os.environ, {AUTH_TOKEN_ENV: token}):
                env_client = UUFIClient(port=port, timeout=5.0)
                events = env_client.poll_events()
                self.assertEqual(events["events"], [])
        finally:
            httpd.shutdown()
            httpd.server_close()

    def test_http_server_config_fails_fast(self):
        """Verifies missing/invalid auth token and wildcard bind without --allowed-host fail fast."""
        provider = UUFIProvider(
            project_spec="mqtt://localhost:18833",
            auto_connect=False,
            offline_capture=True,
        )
        server = UUFIMcpServer(provider)

        for bad_token in (None, "", "   ", "has space", "trailing\n"):
            with self.subTest(bad_token=bad_token):
                with self.assertRaises(ValueError):
                    make_http_handler(server, auth_token=bad_token)

        with self.assertRaises(ValueError):
            UUFIClient(port=8087, auth_token="")
        with self.assertRaises(ValueError):
            UUFIClient(port=8087, auth_token="bad token")

        with patch.dict(os.environ, {}, clear=False):
            os.environ.pop(AUTH_TOKEN_ENV, None)
            with self.assertRaises(ValueError):
                run_http_server(provider, port=0, host="127.0.0.1")

        for wildcard in ("0.0.0.0", "::", ""):
            with self.assertRaises(ValueError):
                resolve_allowed_hosts(wildcard)
        for bad_allowed in ("0.0.0.0", "::", "uufi-mcp:8087", "[::1]:8087", "bad/host", ""):
            with self.assertRaises(ValueError):
                resolve_allowed_hosts("0.0.0.0", [bad_allowed])
        with self.assertRaises(ValueError):
            resolve_allowed_hosts("0.0.0.0", [])

        self.assertEqual(
            resolve_allowed_hosts("0.0.0.0", ["UUFI-MCP", "127.0.0.1", "[::1]"]),
            frozenset({"uufi-mcp", "127.0.0.1", "::1"}),
        )
        self.assertEqual(
            resolve_allowed_hosts("127.0.0.1"),
            frozenset({"127.0.0.1", "localhost", "::1"}),
        )
        self.assertEqual(resolve_allowed_hosts("uufi-mcp"), frozenset({"uufi-mcp"}))

        # CLI `serve` exits non-zero when UUFI_MCP_AUTH_TOKEN is unset.
        env = {k: v for k, v in os.environ.items() if k != AUTH_TOKEN_ENV}
        env["PYTHONPATH"] = f"{os.path.join(REPO_ROOT, 'common', 'src', 'main', 'python')}:{REPO_ROOT}"
        proc = subprocess.run(
            [sys.executable, "-m", "mcp.uufi.server", "serve", "--port", "0"],
            cwd=REPO_ROOT,
            env=env,
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn(AUTH_TOKEN_ENV, proc.stderr)

    def test_http_healthcheck_helper_and_cli(self):
        """Verifies check_http_health and the `healthcheck` CLI subcommand against /health."""
        provider = UUFIProvider(
            project_spec="mqtt://localhost:18833",
            auto_connect=False,
            offline_capture=True,
        )
        server = UUFIMcpServer(provider)
        token = "healthcheck-token"
        httpd = ThreadingHTTPServer(
            ("127.0.0.1", 0), make_http_handler(server, auth_token=token)
        )
        port = httpd.server_port
        srv_thread = threading.Thread(target=httpd.serve_forever, daemon=True)
        srv_thread.start()

        base_env = {k: v for k, v in os.environ.items() if k != AUTH_TOKEN_ENV}
        base_env["PYTHONPATH"] = (
            f"{os.path.join(REPO_ROOT, 'common', 'src', 'main', 'python')}:{REPO_ROOT}"
        )
        cmd = [
            sys.executable,
            "-m",
            "mcp.uufi.server",
            "healthcheck",
            "--host",
            "127.0.0.1",
            "--port",
            str(port),
            "--timeout",
            "3",
        ]

        try:
            with patch.object(provider, "health", return_value={"status": "UP"}):
                self.assertEqual(
                    check_http_health(host="127.0.0.1", port=port, auth_token=token, timeout=3.0),
                    {"status": "UP"},
                )

                ok = subprocess.run(
                    cmd,
                    cwd=REPO_ROOT,
                    env={**base_env, AUTH_TOKEN_ENV: token},
                    capture_output=True,
                    text=True,
                    timeout=15,
                    check=False,
                )
                self.assertEqual(ok.returncode, 0, ok.stderr)

                missing = subprocess.run(
                    cmd,
                    cwd=REPO_ROOT,
                    env=base_env,
                    capture_output=True,
                    text=True,
                    timeout=15,
                    check=False,
                )
                self.assertNotEqual(missing.returncode, 0)
                self.assertIn(AUTH_TOKEN_ENV, missing.stderr)

                wrong = subprocess.run(
                    cmd,
                    cwd=REPO_ROOT,
                    env={**base_env, AUTH_TOKEN_ENV: "wrong-token"},
                    capture_output=True,
                    text=True,
                    timeout=15,
                    check=False,
                )
                self.assertNotEqual(wrong.returncode, 0)
                self.assertIn("HTTP 401", wrong.stderr)

            with patch.object(provider, "health", return_value={"status": "DOWN"}):
                with self.assertRaisesRegex(RuntimeError, "HTTP 503"):
                    check_http_health(host="127.0.0.1", port=port, auth_token=token, timeout=3.0)

                unhealthy = subprocess.run(
                    cmd,
                    cwd=REPO_ROOT,
                    env={**base_env, AUTH_TOKEN_ENV: token},
                    capture_output=True,
                    text=True,
                    timeout=15,
                    check=False,
                )
                self.assertNotEqual(unhealthy.returncode, 0)
                self.assertIn("HTTP 503", unhealthy.stderr)

            with self.assertRaises(ValueError):
                check_http_health(host="127.0.0.1", port=port, auth_token="")
            with self.assertRaises(ValueError):
                check_http_health(host="0.0.0.0", port=port, auth_token=token)
            with self.assertRaises(ValueError):
                check_http_health(host="127.0.0.1", port=0, auth_token=token)
            with self.assertRaises(ValueError):
                check_http_health(host="127.0.0.1", port=port, auth_token=token, timeout=0)
        finally:
            httpd.shutdown()
            httpd.server_close()

        with self.assertRaises(RuntimeError):
            check_http_health(host="127.0.0.1", port=port, auth_token=token, timeout=1.0)


if __name__ == "__main__":
    unittest.main()
