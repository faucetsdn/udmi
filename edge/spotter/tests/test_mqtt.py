#!/usr/bin/env python3
"""Unit tests for Spotter MQTT connection-failure public key logging."""

import logging
import os
import socket
import tempfile
import threading
import time
from typing import List
import unittest
from unittest.mock import MagicMock, patch

import paho.mqtt.client as paho_mqtt

from edge.spotter.src.mqtt import (
    DEFAULT_PUBLIC_KEY_PRINT_INTERVAL_SEC,
    MAX_PUBLIC_KEY_BYTES,
    PublicKeyLogger,
    attach_public_key_logger,
)
from udmi.core.auth.no_auth_provider import NoAuthProvider
from udmi.core.device import Device
from udmi.core.messaging.message_dispatcher import MessageDispatcher
from udmi.core.messaging.mqtt_messaging_client import (
    MqttMessagingClient,
    ReconnectConfig,
    TlsConfig,
)
from udmi.core.persistence import DevicePersistence
from udmi.core.persistence.file_backend import FilePersistenceBackend
from udmi.schema import EndpointConfiguration

SAMPLE_PUBLIC_KEY = (
    "-----BEGIN PUBLIC KEY-----\n"
    "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA\n"
    "-----END PUBLIC KEY-----\n"
)

AGENT_LOG_FORMAT = (
    "%(asctime)s|%(levelname)s|%(module)s:%(funcName)s %(message)s"
)


class _ConnackServer:
  """Minimal loopback TCP server that replies to MQTT CONNECT with CONNACK."""

  def __init__(
      self, connack_rc: int, max_connections: int = 1, hold_sec: float = 0.2
  ):
    self._connack_rc = connack_rc
    self._max_connections = max_connections
    self._hold_sec = hold_sec
    self._stop = threading.Event()
    self._sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    self._sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    self._sock.bind(("127.0.0.1", 0))
    self._sock.listen(5)
    self._sock.settimeout(0.2)
    self.port = self._sock.getsockname()[1]
    self.accepted = 0
    self._thread = threading.Thread(target=self._serve, daemon=True)

  def start(self) -> None:
    self._thread.start()

  def _serve(self) -> None:
    try:
      while not self._stop.is_set() and self.accepted < self._max_connections:
        try:
          conn, _ = self._sock.accept()
        except socket.timeout:
          continue
        except OSError:
          break
        self.accepted += 1
        with conn:
          conn.settimeout(1.0)
          try:
            conn.recv(1024)
            conn.sendall(bytes([0x20, 0x02, 0x00, self._connack_rc]))
          except OSError:
            continue
          self._stop.wait(timeout=self._hold_sec)
    finally:
      self._sock.close()

  def stop(self) -> None:
    self._stop.set()
    try:
      self._sock.close()
    except OSError:
      pass
    self._thread.join(timeout=2.0)


def _format_records(records: List[logging.LogRecord]) -> List[str]:
  formatter = logging.Formatter(AGENT_LOG_FORMAT)
  return [formatter.format(record) for record in records]


class _RecordCollector(logging.Handler):
  """Thread-safe logging handler collecting emitted LogRecords."""

  def __init__(self) -> None:
    super().__init__()
    self._records: List[logging.LogRecord] = []
    self._lock = threading.Lock()

  def emit(self, record: logging.LogRecord) -> None:
    with self._lock:
      self._records.append(record)

  def snapshot(self) -> List[logging.LogRecord]:
    with self._lock:
      return list(self._records)

  def clear(self) -> None:
    with self._lock:
      self._records.clear()


class TestPublicKeyLogger(unittest.TestCase):
  """Tests formatting, throttling, and error handling of PublicKeyLogger."""

  def setUp(self) -> None:
    # pylint: disable=consider-using-with
    self.test_dir = tempfile.TemporaryDirectory()
    self.pub_key_path = os.path.join(self.test_dir.name, "rsa_public.pem")
    with open(self.pub_key_path, "w", encoding="utf-8") as f:
      f.write(SAMPLE_PUBLIC_KEY)

  def tearDown(self) -> None:
    self.test_dir.cleanup()

  def test_emits_formatted_warning_even_at_low_monotonic_uptime(self) -> None:
    """Emits a single-line mqtt:print_public_key WARNING even at t < 3600."""
    logger = PublicKeyLogger(
        public_key_file=self.pub_key_path,
        registry_id="US-TST-1",
        device_id="DSN-9",
        clock=lambda: 5.0,
    )
    with self.assertLogs("mqtt", level="WARNING") as captured:
      emitted = logger.print_public_key()

    self.assertTrue(emitted)
    self.assertEqual(len(captured.records), 1)
    record = captured.records[0]
    self.assertEqual(record.module, "mqtt")
    self.assertEqual(record.funcName, "print_public_key")
    self.assertEqual(record.levelname, "WARNING")
    formatted = _format_records(captured.records)[0]
    self.assertNotIn("\n", formatted)
    expected_key = repr(SAMPLE_PUBLIC_KEY.encode("utf-8"))
    self.assertIn(
        "|WARNING|mqtt:print_public_key US-TST-1/DSN-9 not authenticated. "
        f"Public key: {expected_key}",
        formatted,
    )

  def test_throttles_within_3600s_and_rereads_after_window(self) -> None:
    """Suppresses repeats inside the 3600s window and re-reads after expiry."""
    now = [100.0]
    logger = PublicKeyLogger(
        public_key_file=self.pub_key_path,
        registry_id="REG-1",
        device_id="DSN-1",
        clock=lambda: now[0],
    )
    self.assertEqual(DEFAULT_PUBLIC_KEY_PRINT_INTERVAL_SEC, 3600)

    with self.assertLogs("mqtt", level="WARNING") as first:
      self.assertTrue(logger.print_public_key())
      self.assertFalse(logger.print_public_key())
      now[0] = 3699.9
      self.assertFalse(logger.print_public_key())
    self.assertEqual(len(first.records), 1)

    rotated_key = (
        "-----BEGIN PUBLIC KEY-----\nROTATEDKEY\n-----END PUBLIC KEY-----\n"
    )
    with open(self.pub_key_path, "w", encoding="utf-8") as f:
      f.write(rotated_key)

    now[0] = 3700.0
    with self.assertLogs("mqtt", level="WARNING") as second:
      self.assertTrue(logger.print_public_key())
    self.assertEqual(len(second.records), 1)
    self.assertIn("ROTATEDKEY", second.records[0].getMessage())

  def test_unset_or_blank_path_is_silent_noop(self) -> None:
    """Does not log or raise when public_key_file is omitted or whitespace."""
    for raw_path in (None, "", "   "):
      logger = PublicKeyLogger(
          public_key_file=raw_path, registry_id="REG-1", device_id="DSN-1"
      )
      with self.assertNoLogs("mqtt", level="WARNING"):
        self.assertFalse(logger.print_public_key())

  def test_missing_file_warns_outside_print_public_key_and_recovers(
      self,
  ) -> None:
    """Handles missing files gracefully and emits once the file appears."""
    missing_path = os.path.join(self.test_dir.name, "missing.pem")
    now = [10.0]
    logger = PublicKeyLogger(
        public_key_file=missing_path,
        registry_id="REG-1",
        device_id="DSN-1",
        clock=lambda: now[0],
    )
    with self.assertLogs("mqtt", level="WARNING") as captured:
      self.assertFalse(logger.print_public_key())
      now[0] = 11.0
      self.assertFalse(logger.print_public_key())
    self.assertEqual(len(captured.records), 1)
    self.assertNotIn(
        "mqtt:print_public_key", _format_records(captured.records)[0]
    )

    with open(missing_path, "w", encoding="utf-8") as f:
      f.write(SAMPLE_PUBLIC_KEY)
    now[0] = 12.0
    with self.assertLogs("mqtt", level="WARNING") as recovered:
      self.assertTrue(logger.print_public_key())
    self.assertIn(
        "mqtt:print_public_key", _format_records(recovered.records)[0]
    )

  def _assert_rejected(self, path: str, secret: str = "") -> None:
    logger = PublicKeyLogger(
        public_key_file=path, registry_id="REG-1", device_id="DSN-1"
    )
    with self.assertLogs("mqtt", level="WARNING") as captured:
      self.assertFalse(logger.print_public_key())
    joined = "\n".join(_format_records(captured.records))
    self.assertNotIn("mqtt:print_public_key", joined)
    if secret:
      self.assertNotIn(secret, joined)

  def test_empty_invalid_utf8_and_private_key_files_are_rejected(self) -> None:
    """Rejects empty, undecodable, non-PEM, oversized, and private keys."""
    secret_body = "SUPERSECRETPRIVATEKEYMATERIAL"
    cases = {
        "empty.pem": b"   \n",
        "binary.pem": b"\xff\xfe\x00",
        "rsa_private.pem": (
            f"-----BEGIN RSA PRIVATE KEY-----\n{secret_body}\n"
            "-----END RSA PRIVATE KEY-----\n"
        ).encode("utf-8"),
        "ec_private.pem": (
            f"-----BEGIN EC PRIVATE KEY-----\n{secret_body}\n"
            "-----END EC PRIVATE KEY-----\n"
        ).encode("utf-8"),
        "openssh_private.pem": (
            f"-----BEGIN OPENSSH PRIVATE KEY-----\n{secret_body}\n"
            "-----END OPENSSH PRIVATE KEY-----\n"
        ).encode("utf-8"),
        "encrypted_private.pem": (
            f"-----BEGIN ENCRYPTED PRIVATE KEY-----\n{secret_body}\n"
            "-----END ENCRYPTED PRIVATE KEY-----\n"
        ).encode("utf-8"),
        "lowercase_private.pem": (
            f"-----BEGIN PUBLIC KEY-----\nprivate key {secret_body}\n"
            "-----END PUBLIC KEY-----\n"
        ).encode("utf-8"),
        "combined_bundle.pem": (
            f"{SAMPLE_PUBLIC_KEY}"
            "-----BEGIN CERTIFICATE-----\nCERT\n-----END CERTIFICATE-----\n"
            f"-----BEGIN PRIVATE KEY-----\n{secret_body}\n"
            "-----END PRIVATE KEY-----\n"
        ).encode("utf-8"),
        "config.json": f'{{"secret": "{secret_body}"}}\n'.encode("utf-8"),
        "reversed.pem": (
            "-----END PUBLIC KEY-----\nBODY\n-----BEGIN PUBLIC KEY-----\n"
        ).encode("utf-8"),
        "unclosed.pem": (
            f"-----BEGIN PUBLIC KEY-----\n{secret_body}\n"
        ).encode("utf-8"),
        "empty_body.pem": (
            b"-----BEGIN PUBLIC KEY-----\n\n-----END PUBLIC KEY-----\n"
        ),
        "whitespace_body.pem": (
            b"-----BEGIN PUBLIC KEY-----\n   \n-----END PUBLIC KEY-----\n"
        ),
        "adjacent_markers.pem": (
            b"-----BEGIN PUBLIC KEY----------END PUBLIC KEY-----"
        ),
        "multi_block.pem": (SAMPLE_PUBLIC_KEY + SAMPLE_PUBLIC_KEY).encode(
            "utf-8"
        ),
        "json_wrapped.pem": (
            f'{{"password":"{secret_body}","public_key":"'
            '-----BEGIN PUBLIC KEY-----\\nMIIBIjAN\\n-----END PUBLIC KEY-----"}'
        ).encode("utf-8"),
        "json_wrapped_raw.pem": (
            f'{{"password":"{secret_body}","public_key":"'
            "-----BEGIN PUBLIC KEY-----\nMIIBIjAN\n"
            '-----END PUBLIC KEY-----"}'
        ).encode("utf-8"),
    }
    for name, payload in cases.items():
      path = os.path.join(self.test_dir.name, name)
      with open(path, "wb") as f:
        f.write(payload)
      with self.subTest(case=name):
        self._assert_rejected(path, secret_body)

    header = "-----BEGIN PUBLIC KEY-----\n"
    footer = "\n-----END PUBLIC KEY-----\n"
    exact_body = "A" * (MAX_PUBLIC_KEY_BYTES - len(header) - len(footer))
    exact_path = os.path.join(self.test_dir.name, "exact.pem")
    with open(exact_path, "wb") as f:
      f.write((header + exact_body + footer).encode("utf-8"))
    exact_logger = PublicKeyLogger(exact_path, "REG-1", "DSN-1")
    with self.assertLogs("mqtt", level="WARNING"):
      self.assertTrue(exact_logger.print_public_key())

    oversized_path = os.path.join(self.test_dir.name, "oversized.pem")
    with open(oversized_path, "wb") as f:
      f.write((header + exact_body + "A" + footer).encode("utf-8"))
    self._assert_rejected(oversized_path)

    unreadable_dir = os.path.join(self.test_dir.name, "dir.pem")
    os.mkdir(unreadable_dir)
    self._assert_rejected(unreadable_dir)

  def test_nul_path_is_rejected_and_escaped_in_warning(self) -> None:
    """Rejects NUL-byte paths and escapes control bytes via %r in logs."""
    nul_path = os.path.join(self.test_dir.name, "bad\x00.pem")
    logger = PublicKeyLogger(
        public_key_file=nul_path, registry_id="REG-1", device_id="DSN-1"
    )
    with self.assertLogs("mqtt", level="WARNING") as captured:
      self.assertFalse(logger.print_public_key())
    joined = "\n".join(_format_records(captured.records))
    self.assertNotIn("mqtt:print_public_key", joined)
    self.assertNotIn("\x00", joined)
    self.assertIn("\\x00", joined)

  @unittest.skipUnless(hasattr(os, "mkfifo"), "mkfifo unavailable")
  def test_fifo_is_rejected_without_blocking(self) -> None:
    """Rejects FIFOs immediately instead of blocking on open()."""
    fifo_path = os.path.join(self.test_dir.name, "key.fifo")
    os.mkfifo(fifo_path)
    start = time.monotonic()
    self._assert_rejected(fifo_path)
    self.assertLess(time.monotonic() - start, 2.0)

  def test_normalizes_crlf_line_endings(self) -> None:
    """Normalizes CRLF newlines to LF before logging bytes repr."""
    crlf_path = os.path.join(self.test_dir.name, "crlf.pem")
    with open(crlf_path, "wb") as f:
      f.write(SAMPLE_PUBLIC_KEY.replace("\n", "\r\n").encode("utf-8"))
    logger = PublicKeyLogger(crlf_path, "REG-1", "DSN-1")
    with self.assertLogs("mqtt", level="WARNING") as captured:
      self.assertTrue(logger.print_public_key())
    msg = captured.records[0].getMessage()
    self.assertIn(repr(SAMPLE_PUBLIC_KEY.encode("utf-8")), msg)
    self.assertNotIn("\\r", msg)

  def test_strips_leading_and_trailing_blank_lines(self) -> None:
    """Strips stray outer blank lines while preserving a single trailing LF."""
    padded_path = os.path.join(self.test_dir.name, "padded.pem")
    with open(padded_path, "wb") as f:
      f.write(f"\n  \n{SAMPLE_PUBLIC_KEY}\n\n".encode("utf-8"))
    logger = PublicKeyLogger(padded_path, "REG-1", "DSN-1")
    with self.assertLogs("mqtt", level="WARNING") as captured:
      self.assertTrue(logger.print_public_key())
    self.assertIn(
        repr(SAMPLE_PUBLIC_KEY.encode("utf-8")),
        captured.records[0].getMessage(),
    )

  def test_defaults_empty_identity_to_unknown(self) -> None:
    """Substitutes 'unknown' when registry_id or device_id is empty."""
    logger = PublicKeyLogger(
        public_key_file=self.pub_key_path, registry_id="", device_id=""
    )
    with self.assertLogs("mqtt", level="WARNING") as captured:
      self.assertTrue(logger.print_public_key())
    self.assertIn(
        "unknown/unknown not authenticated.", captured.records[0].getMessage()
    )


class TestAttachPublicKeyLogger(unittest.TestCase):
  """Tests MQTT client/device integration against loopback CONNACK replies."""

  def setUp(self) -> None:
    # pylint: disable=consider-using-with
    self.test_dir = tempfile.TemporaryDirectory()
    self.pub_key_path = os.path.join(self.test_dir.name, "rsa_public.pem")
    with open(self.pub_key_path, "w", encoding="utf-8") as f:
      f.write(SAMPLE_PUBLIC_KEY)
    self.collector = _RecordCollector()
    self.mqtt_logger = logging.getLogger("mqtt")
    self.prev_level = self.mqtt_logger.level
    self.mqtt_logger.setLevel(logging.WARNING)
    self.mqtt_logger.addHandler(self.collector)

  def tearDown(self) -> None:
    self.mqtt_logger.removeHandler(self.collector)
    self.mqtt_logger.setLevel(self.prev_level)
    self.test_dir.cleanup()

  def _make_device(
      self, port: int, reconnect_sec: int = 1, on_disconnect=None
  ) -> Device:
    endpoint = EndpointConfiguration(
        client_id="projects/p/locations/r/registries/US-TST-1/devices/DSN-1",
        hostname="127.0.0.1",
        port=port,
    )
    persistence = DevicePersistence(
        FilePersistenceBackend(os.path.join(self.test_dir.name, "state.json")),
        endpoint,
    )

    def build_client() -> MqttMessagingClient:
      return MqttMessagingClient(
          endpoint,
          auth_provider=NoAuthProvider(),
          tls_config=TlsConfig(enable_tls=False),
          reconnect_config=ReconnectConfig(
              min_delay_sec=reconnect_sec, max_delay_sec=reconnect_sec
          ),
      )

    device = Device(
        managers=[],
        endpoint_config=endpoint,
        persistence_manager=persistence,
        connection_factory=lambda _ep, on_ready, on_disc: MessageDispatcher(
            client=build_client(),
            on_ready_callback=on_ready,
            on_disconnect_callback=on_disc,
        ),
    )
    if on_disconnect is not None:
      orig_on_disc = device.on_disconnect

      def wrapped_on_disc(rc: int) -> None:
        on_disconnect(rc)
        orig_on_disc(rc)

      device.on_disconnect = wrapped_on_disc
    dispatcher = MessageDispatcher(
        client=build_client(),
        on_ready_callback=device.on_ready,
        on_disconnect_callback=device.on_disconnect,
    )
    device.wire_up_dispatcher(dispatcher)
    return device

  def _pubkey_lines(self) -> List[str]:
    return [
        line
        for line in _format_records(self.collector.snapshot())
        if "mqtt:print_public_key" in line
    ]

  def test_no_log_on_successful_connect_or_tcp_drop(self) -> None:
    """Does not log public key on CONNACK rc=0 or subsequent TCP disconnect."""
    server = _ConnackServer(connack_rc=0, max_connections=1, hold_sec=0.1)
    server.start()
    disconnected = threading.Event()
    device = self._make_device(
        server.port,
        on_disconnect=lambda rc: (
            disconnected.set() if rc == paho_mqtt.MQTT_ERR_CONN_LOST else None
        ),
    )
    attach_public_key_logger(
        device, PublicKeyLogger(self.pub_key_path, "US-TST-1", "DSN-1")
    )
    connected = threading.Event()
    device.register_connection_handler(lambda _ep: connected.set())
    try:
      device.dispatcher.connect()
      device.dispatcher.start_loop()
      self.assertTrue(connected.wait(timeout=5.0))
      self.assertTrue(disconnected.wait(timeout=5.0))
    finally:
      device.dispatcher.close()
      server.stop()

    self.assertEqual(self._pubkey_lines(), [])

  def _run_connack_failure_case(
      self, connack_rc: int, expect_logged: bool
  ) -> None:
    self.collector.clear()
    server = _ConnackServer(
        connack_rc=connack_rc, max_connections=1, hold_sec=0.1
    )
    server.start()
    disconnected = threading.Event()
    device = self._make_device(
        server.port, on_disconnect=lambda _rc: disconnected.set()
    )
    seen_rcs: List[int] = []
    attach_public_key_logger(
        device, PublicKeyLogger(self.pub_key_path, "US-TST-1", "DSN-1")
    )
    device.register_connect_failure_handler(seen_rcs.append)
    try:
      device.dispatcher.connect()
      device.dispatcher.start_loop()
      self.assertTrue(disconnected.wait(timeout=3.0))
    finally:
      device.dispatcher.close()
      server.stop()

    self.assertIn(connack_rc, seen_rcs)
    lines = self._pubkey_lines()
    if expect_logged:
      self.assertEqual(len(lines), 1)
      self.assertIn("-----BEGIN PUBLIC KEY-----", lines[0])
    else:
      self.assertEqual(lines, [])

  def test_logs_only_on_auth_failure_connack_codes(self) -> None:
    """Logs public key on rc=4/5 and skips non-auth rc=2/3 refusals."""
    for connack_rc, expect_logged in (
        (4, True),
        (5, True),
        (2, False),
        (3, False),
    ):
      with self.subTest(connack_rc=connack_rc):
        self._run_connack_failure_case(connack_rc, expect_logged)

  def test_logs_on_mqttv5_auth_failure_reason_codes(self) -> None:
    """Logs on MQTT v5 ReasonCode 134/135 and ignores non-auth 136."""
    from paho.mqtt.packettypes import PacketTypes  # pylint: disable=import-outside-toplevel
    from paho.mqtt.reasoncodes import ReasonCode  # pylint: disable=import-outside-toplevel

    for rc, expect_logged in ((134, True), (135, True), (136, False)):
      with self.subTest(rc=rc):
        self.collector.clear()
        device = self._make_device(port=1)
        attach_public_key_logger(
            device, PublicKeyLogger(self.pub_key_path, "US-TST-1", "DSN-1")
        )
        reason = ReasonCode(PacketTypes.CONNACK, identifier=rc)
        device.dispatcher.client._on_connect(None, None, None, reason)  # pylint: disable=protected-access
        expected_count = 1 if expect_logged else 0
        self.assertEqual(len(self._pubkey_lines()), expected_count)

  def test_initial_dispatcher_on_disconnect_not_bypassed(self) -> None:
    """Attaching the logger preserves MessageDispatcher._on_disconnect logs."""
    server = _ConnackServer(connack_rc=4, max_connections=1, hold_sec=0.1)
    server.start()
    done = threading.Event()
    device = self._make_device(
        server.port, on_disconnect=lambda _rc: done.set()
    )
    attach_public_key_logger(
        device, PublicKeyLogger(self.pub_key_path, "US-TST-1", "DSN-1")
    )
    try:
      with self.assertLogs(
          "udmi.core.messaging.message_dispatcher", level="WARNING"
      ) as captured:
        device.dispatcher.connect()
        device.dispatcher.start_loop()
        self.assertTrue(done.wait(timeout=5.0))
    finally:
      device.dispatcher.close()
      server.stop()

    self.assertTrue(
        any(
            "Dispatcher: Client disconnected" in r.getMessage()
            for r in captured.records
        )
    )

  def test_hook_survives_connection_factory_rebuild(self) -> None:
    """Dispatchers wired after a reset still log on CONNACK auth refusal."""
    server = _ConnackServer(connack_rc=4, max_connections=1, hold_sec=0.1)
    server.start()
    done = threading.Event()
    device = self._make_device(port=server.port)
    attach_public_key_logger(
        device, PublicKeyLogger(self.pub_key_path, "US-TST-1", "DSN-1")
    )
    device.register_connect_failure_handler(lambda _rc: done.set())
    rebuilt = device.connection_factory(
        device.current_endpoint, device.on_ready, device.on_disconnect
    )
    self.assertIsNot(rebuilt, device.dispatcher)
    device.wire_up_dispatcher(rebuilt)
    try:
      rebuilt.connect()
      rebuilt.start_loop()
      self.assertTrue(done.wait(timeout=5.0))
    finally:
      rebuilt.close()
      server.stop()

    self.assertEqual(len(self._pubkey_lines()), 1)

  def test_exception_in_print_public_key_is_isolated(self) -> None:
    """Exceptions in print_public_key do not block other failure handlers."""
    device = self._make_device(port=1)
    failing_logger = MagicMock()
    failing_logger.print_public_key.side_effect = RuntimeError("boom")
    seen: List[int] = []
    attach_public_key_logger(device, failing_logger)
    device.register_connect_failure_handler(seen.append)

    with self.assertLogs("udmi.core.device", level="ERROR"):
      device.dispatcher.client._on_connect(None, None, None, 4)  # pylint: disable=protected-access

    self.assertEqual(seen, [4])

  def test_startup_retries_log_public_key_once_before_device_run_exits(
      self,
  ) -> None:
    """Logs public key once before Device.run() exits after 3 refusals."""
    server = _ConnackServer(connack_rc=4, max_connections=5, hold_sec=0.05)
    server.start()
    device = self._make_device(server.port, reconnect_sec=1)
    attach_public_key_logger(
        device, PublicKeyLogger(self.pub_key_path, "US-TST-1", "DSN-1")
    )
    try:
      with patch("udmi.core.device.CONFIG_SYNC_TIMEOUT_SEC", 0.05):
        run_thread = threading.Thread(target=device.run, daemon=True)
        run_thread.start()
        run_thread.join(timeout=10.0)
        self.assertFalse(run_thread.is_alive(), "Device.run() did not exit")
    finally:
      device.stop()
      server.stop()

    self.assertGreaterEqual(server.accepted, 3)
    self.assertEqual(len(self._pubkey_lines()), 1)


if __name__ == "__main__":
  unittest.main()
