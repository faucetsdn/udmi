"""MQTT connection-failure helpers for UDMI Spotter."""

import logging
import os
import re
import stat
import threading
import time
from typing import Any, Callable, Optional

LOGGER = logging.getLogger("mqtt")
DEFAULT_PUBLIC_KEY_PRINT_INTERVAL_SEC = 3600
MAX_PUBLIC_KEY_BYTES = 16 * 1024
# MQTT v3.1.1 (4 = bad user/pass, 5 = not authorized) and
# MQTT v5 (134 = bad user/pass, 135 = not authorized).
AUTH_FAILURE_RETURN_CODES = frozenset({4, 5, 134, 135})
_PUBLIC_KEY_PEM_RE = re.compile(
    r"-----BEGIN PUBLIC KEY-----\n"
    r"(?:[A-Za-z0-9+/=]+\n)+"
    r"-----END PUBLIC KEY-----"
)


class PublicKeyLogger:
  """Rate-limited logger for the configured public key on refused connects."""

  def __init__(
      self,
      public_key_file: Optional[str],
      registry_id: str,
      device_id: str,
      interval_sec: float = DEFAULT_PUBLIC_KEY_PRINT_INTERVAL_SEC,
      clock: Callable[[], float] = time.monotonic,
  ) -> None:
    self._public_key_file = (
        public_key_file.strip()
        if isinstance(public_key_file, str) and public_key_file.strip()
        else None
    )
    self._registry_id = registry_id or "unknown"
    self._device_id = device_id or "unknown"
    self._interval_sec = interval_sec
    self._clock = clock
    self._last_printed_at: Optional[float] = None
    self._last_error_at: Optional[float] = None
    self._lock = threading.Lock()

  def _within_window(self, last_at: Optional[float], now: float) -> bool:
    return last_at is not None and (now - last_at) < self._interval_sec

  def _warn_read_failure(self, now: float, message: str, *args: Any) -> None:
    if not self._within_window(self._last_error_at, now):
      LOGGER.warning(message, *args)
      self._last_error_at = now

  def _read_bounded_bytes(self, now: float) -> Optional[bytes]:
    if not self._public_key_file:
      return None
    try:
      fd = os.open(self._public_key_file, os.O_RDONLY | os.O_NONBLOCK)
    except (OSError, ValueError) as err:
      self._warn_read_failure(
          now,
          "Unable to read public key file %r: %s",
          self._public_key_file,
          err,
      )
      return None

    try:
      if not stat.S_ISREG(os.fstat(fd).st_mode):
        self._warn_read_failure(
            now,
            "Refusing to read non-regular public key file %r.",
            self._public_key_file,
        )
        return None
      with os.fdopen(fd, "rb") as f:
        fd = -1  # Ownership transferred to the file object.
        raw = f.read(MAX_PUBLIC_KEY_BYTES + 1)
    except OSError as err:
      self._warn_read_failure(
          now,
          "Unable to read public key file %r: %s",
          self._public_key_file,
          err,
      )
      return None
    finally:
      if fd >= 0:
        try:
          os.close(fd)
        except OSError:
          pass

    if len(raw) > MAX_PUBLIC_KEY_BYTES:
      self._warn_read_failure(
          now,
          "Public key file %r exceeds %d-byte limit.",
          self._public_key_file,
          MAX_PUBLIC_KEY_BYTES,
      )
      return None
    return raw

  def _read_public_key(self, now: float) -> Optional[str]:
    raw = self._read_bounded_bytes(now)
    if raw is None:
      return None
    try:
      content = raw.decode("utf-8", errors="strict")
    except UnicodeDecodeError as err:
      self._warn_read_failure(
          now,
          "Unable to decode public key file %r: %s",
          self._public_key_file,
          err,
      )
      return None
    content = content.replace("\r\n", "\n").replace("\r", "\n")
    stripped = content.strip()
    if not stripped:
      self._warn_read_failure(
          now, "Public key file %r is empty.", self._public_key_file
      )
      return None
    if "PRIVATE KEY" in content.upper():
      self._warn_read_failure(
          now,
          "Refusing to log %r because it appears to contain a private key.",
          self._public_key_file,
      )
      return None
    if _PUBLIC_KEY_PEM_RE.fullmatch(stripped) is None:
      self._warn_read_failure(
          now,
          "Refusing to log %r because it is not a single PEM PUBLIC KEY block.",
          self._public_key_file,
      )
      return None
    return f"{stripped}\n"

  def print_public_key(self) -> bool:
    """Logs the public key at WARNING level at most once per interval.

    Kept in module `mqtt` with function name `print_public_key` so formatted
    lines retain the `mqtt:print_public_key` marker and single-line bytes
    representation emitted by the legacy discovery node.

    Returns:
      True if the public key was logged, False otherwise.
    """
    with self._lock:
      if not self._public_key_file:
        return False
      now = self._clock()
      if self._within_window(self._last_printed_at, now):
        return False
      public_key = self._read_public_key(now)
      if public_key is None:
        return False
      LOGGER.warning(
          "%s/%s not authenticated. Public key: %r",
          self._registry_id,
          self._device_id,
          public_key.encode("utf-8"),
      )
      self._last_printed_at = now
      return True


def attach_public_key_logger(
    device: Any, public_key_logger: Optional[PublicKeyLogger]
) -> None:
  """Registers a connect-failure hook to log the public key on auth failure."""
  if not public_key_logger:
    return

  def on_connect_failure(rc: int) -> None:
    if rc in AUTH_FAILURE_RETURN_CODES:
      public_key_logger.print_public_key()

  device.register_connect_failure_handler(on_connect_failure)
