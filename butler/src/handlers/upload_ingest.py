"""Stage 1 stateless UDMI upload ingest (GCS 1-PUT/chunk) and bounded local reassembler."""

import base64
import binascii
from dataclasses import dataclass, field
import hashlib
import json
import logging
import os
import re
import tempfile
import threading
import time
from typing import Any, Dict, List, Optional, Tuple

logger = logging.getLogger(__name__)

DEFAULT_MAX_CHUNKS = 100_000
MAX_ALLOWED_CHUNKS = 99_999_999
DEFAULT_MAX_LOCAL_BUFFER_BYTES = 64 * 1024 * 1024
DEFAULT_MAX_ACTIVE_SESSIONS = 256
DEFAULT_SESSION_TTL_SEC = 3600.0
MAX_TERMINAL_SESSIONS = 1024
MAX_GENERATION_LEN = 64
MAX_FAMILY_LEN = 50
MAX_SUBSET_KEY_LEN = 128

SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
FAMILY_RE = re.compile(r"^[a-z][a-z0-9]*(_[a-z0-9]+)*$")

_PCAP_UPSERT_SQL = """
INSERT INTO udmi_pcap_captures (
    site, device_id, scan, generation, family, status,
    gcs_uri, sha256, byte_size, chunk_count, error_message, updated_at
) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, CURRENT_TIMESTAMP)
ON CONFLICT (site, device_id, scan, generation) DO UPDATE SET
    family = COALESCE(EXCLUDED.family, udmi_pcap_captures.family),
    status = EXCLUDED.status,
    gcs_uri = COALESCE(EXCLUDED.gcs_uri, udmi_pcap_captures.gcs_uri),
    sha256 = COALESCE(EXCLUDED.sha256, udmi_pcap_captures.sha256),
    byte_size = COALESCE(EXCLUDED.byte_size, udmi_pcap_captures.byte_size),
    chunk_count = COALESCE(EXCLUDED.chunk_count, udmi_pcap_captures.chunk_count),
    error_message = EXCLUDED.error_message,
    updated_at = CURRENT_TIMESTAMP
WHERE udmi_pcap_captures.status NOT IN ('COMPLETED', 'ABORTED', 'FAILED')
"""


class UploadIntegrityError(ValueError):
    """Permanent malformed or conflicting upload payload/state (ACK and log)."""


class IncompleteUploadError(RuntimeError):
    """Retryable condition when _eof.json arrived before all chunks landed."""


class UploadBackpressureError(RuntimeError):
    """Retryable local buffer/session capacity backpressure (NACK for retry)."""


@dataclass(frozen=True)
class UploadProfile:
    """Output file extension and MIME content type for a UDMI uploads subFolder."""

    extension: str
    content_type: str


UPLOAD_PROFILES: Dict[str, UploadProfile] = {
    "discovery": UploadProfile(".pcap", "application/vnd.tcpdump.pcap"),
}
DEFAULT_UPLOAD_PROFILE = UploadProfile(".bin", "application/octet-stream")


def get_upload_profile(sub_folder: str) -> UploadProfile:
    """Returns the storage profile for a given uploads subFolder."""
    return UPLOAD_PROFILES.get(sub_folder, DEFAULT_UPLOAD_PROFILE)


def is_precondition_failed(exc: BaseException) -> bool:
    """Returns True if exc represents a GCS 412 PreconditionFailed error."""
    return getattr(exc, "code", None) == 412 or exc.__class__.__name__ == "PreconditionFailed"


def is_not_found(exc: BaseException) -> bool:
    """Returns True if exc represents a GCS 404 NotFound error."""
    return getattr(exc, "code", None) == 404 or exc.__class__.__name__ == "NotFound"


def _strip_nul(value: Optional[str]) -> Optional[str]:
    if value is None:
        return None
    return value.replace("\x00", "")


def sanitize_segment(value: Any, label: str, max_len: Optional[int] = None) -> str:
    """Validates a single non-empty, traversal-safe path/key segment."""
    if not isinstance(value, str) or not value:
        raise UploadIntegrityError(f"Invalid or missing {label}: expected non-empty string")
    if max_len is not None and len(value) > max_len:
        raise UploadIntegrityError(f"{label} exceeds maximum length {max_len}")
    if (
        value in (".", "..")
        or ".." in value
        or "/" in value
        or "\\" in value
        or "\x00" in value
        or any(ch.isspace() for ch in value)
    ):
        raise UploadIntegrityError(f"Unsafe characters in {label}: {value!r}")
    return value


def validate_family(raw_family: Any, sub_folder: str) -> Optional[str]:
    """Validates protocol family string per uploads_discovery.json and generic bounds."""
    if raw_family is None:
        if sub_folder == "discovery":
            raise UploadIntegrityError("Missing required 'family' for uploads/discovery")
        return None
    if (
        not isinstance(raw_family, str)
        or not raw_family
        or len(raw_family) > MAX_FAMILY_LEN
        or "\x00" in raw_family
    ):
        raise UploadIntegrityError(
            f"Invalid 'family': expected non-empty str <= {MAX_FAMILY_LEN} without NUL"
        )
    if sub_folder == "discovery" and not FAMILY_RE.match(raw_family):
        raise UploadIntegrityError(
            f"Invalid discovery 'family' {raw_family!r}: must match {FAMILY_RE.pattern}"
        )
    return raw_family


@dataclass(frozen=True)
class UploadIdentity:
    """Canonical identity tuple for a single UDMI upload transfer."""

    site: str
    device_id: str
    sub_folder: str
    sub_set_key: str
    generation: str

    def key(self) -> Tuple[str, str, str, str, str]:
        return (self.site, self.device_id, self.sub_folder, self.sub_set_key, self.generation)

    def staging_prefix(self, gcs_prefix: str = "") -> str:
        base = (gcs_prefix or "").strip("/")
        rel = (
            f"staging/{self.sub_folder}/{self.site}/{self.device_id}/"
            f"{self.sub_set_key}/{self.generation}"
        )
        return f"{base}/{rel}" if base else rel

    def final_object(self, gcs_prefix: str = "") -> str:
        base = (gcs_prefix or "").strip("/")
        ext = get_upload_profile(self.sub_folder).extension
        rel = (
            f"uploads/{self.sub_folder}/{self.site}/{self.device_id}/"
            f"{self.sub_set_key}/{self.generation}{ext}"
        )
        return f"{base}/{rel}" if base else rel


def build_staging_prefix(
    gcs_prefix: str,
    *,
    sub_folder: str,
    site: str,
    device_id: str,
    sub_set_key: str,
    generation: str,
) -> str:
    """Builds the GCS staging prefix for an upload session."""
    return UploadIdentity(site, device_id, sub_folder, sub_set_key, generation).staging_prefix(
        gcs_prefix
    )


def build_final_object_name(
    gcs_prefix: str,
    *,
    sub_folder: str,
    site: str,
    device_id: str,
    sub_set_key: str,
    generation: str,
) -> str:
    """Builds the finalized GCS object name for an upload session."""
    return UploadIdentity(site, device_id, sub_folder, sub_set_key, generation).final_object(
        gcs_prefix
    )


def record_pcap_capture(
    postgres_manager: Any,
    identity: UploadIdentity,
    *,
    family: Optional[str],
    status: str,
    gcs_uri: Optional[str] = None,
    sha256: Optional[str] = None,
    byte_size: Optional[int] = None,
    chunk_count: Optional[int] = None,
    error_message: Optional[str] = None,
) -> None:
    """Thin PCAP metadata adapter writing udmi_pcap_captures with terminal-state guard."""
    if postgres_manager is None or identity.sub_folder != "discovery":
        return
    postgres_manager.execute_sql(
        _PCAP_UPSERT_SQL,
        (
            _strip_nul(identity.site),
            _strip_nul(identity.device_id),
            _strip_nul(identity.sub_set_key),
            _strip_nul(identity.generation),
            _strip_nul(family),
            _strip_nul(status),
            _strip_nul(gcs_uri),
            _strip_nul(sha256),
            byte_size,
            chunk_count,
            _strip_nul(error_message),
        ),
    )


@dataclass(frozen=True)
class ValidatedUploadFrame:
    """Validated UDMI upload chunk or terminal marker."""

    identity: UploadIdentity
    family: Optional[str]
    event_no: int
    chunk_bytes: Optional[bytes] = None
    sha256: Optional[str] = None
    status: Optional[Dict[str, Any]] = None


def validate_max_chunks(max_chunks: int) -> int:
    """Validates max_chunks fits the 8-digit staging filename and Postgres INTEGER bounds."""
    if (
        isinstance(max_chunks, bool)
        or not isinstance(max_chunks, int)
        or max_chunks <= 0
        or max_chunks > MAX_ALLOWED_CHUNKS
    ):
        raise ValueError(f"max_chunks must be an integer in 1..{MAX_ALLOWED_CHUNKS}")
    return max_chunks


def validate_upload_frame(
    envelope: Dict[str, Any],
    payload: Dict[str, Any],
    max_chunks: int = DEFAULT_MAX_CHUNKS,
) -> ValidatedUploadFrame:
    """Strictly validates a UDMI uploads envelope and payload."""
    validate_max_chunks(max_chunks)
    if not isinstance(envelope, dict) or not isinstance(payload, dict):
        raise UploadIntegrityError("Upload envelope and payload must be JSON objects")
    if envelope.get("subType") != "uploads":
        sub_type = envelope.get("subType")
        raise UploadIntegrityError(f"Unexpected subType for upload: {sub_type!r}")

    sub_folder = sanitize_segment(envelope.get("subFolder"), "subFolder", max_len=50)
    sub_set_key = sanitize_segment(
        envelope.get("subSetKey"), "subSetKey", max_len=MAX_SUBSET_KEY_LEN
    )
    raw_site = envelope.get("deviceRegistryId")
    if raw_site is None or raw_site == "":
        site = "default"
    else:
        site = sanitize_segment(raw_site, "deviceRegistryId", max_len=255)
    raw_device = envelope.get("deviceId")
    if raw_device in ("empty", "unknown"):
        raise UploadIntegrityError(f"Missing or placeholder deviceId: {raw_device!r}")
    device_id = sanitize_segment(raw_device, "deviceId", max_len=255)
    generation = sanitize_segment(
        payload.get("generation"), "generation", max_len=MAX_GENERATION_LEN
    )
    identity = UploadIdentity(site, device_id, sub_folder, sub_set_key, generation)
    family = validate_family(payload.get("family"), sub_folder)

    event_no = payload.get("event_no")
    if isinstance(event_no, bool) or not isinstance(event_no, int) or event_no == 0:
        raise UploadIntegrityError("event_no must be a non-zero, non-boolean integer")
    if (event_no > 0 and event_no > max_chunks) or (
        event_no < 0 and (-event_no - 1) > max_chunks
    ):
        raise UploadIntegrityError(f"event_no={event_no} exceeds max_chunks={max_chunks}")

    if event_no > 0:
        if "sha256" in payload or "status" in payload:
            raise UploadIntegrityError(
                "Data chunk (event_no > 0) must not include sha256 or status"
            )
        raw_data = payload.get("data")
        if not isinstance(raw_data, str) or not raw_data or any(ch.isspace() for ch in raw_data):
            raise UploadIntegrityError(
                "Data chunk requires non-empty whitespace-free base64 'data'"
            )
        try:
            chunk_bytes = base64.b64decode(raw_data.encode("ascii"), validate=True)
        except (ValueError, binascii.Error, UnicodeEncodeError) as exc:
            raise UploadIntegrityError(f"Invalid RFC 4648 base64 payload: {exc}") from exc
        if not chunk_bytes:
            raise UploadIntegrityError("Decoded chunk data must be non-empty")
        return ValidatedUploadFrame(identity, family, event_no, chunk_bytes=chunk_bytes)

    if "data" in payload:
        raise UploadIntegrityError("Terminal marker (event_no < 0) must not include 'data'")
    has_sha, has_status = "sha256" in payload, "status" in payload
    if has_sha == has_status:
        raise UploadIntegrityError("Terminal marker requires exactly one of 'sha256' or 'status'")
    if has_status:
        status = payload["status"]
        level = status.get("level") if isinstance(status, dict) else None
        if (
            not isinstance(status, dict)
            or isinstance(level, bool)
            or not isinstance(level, int)
            or level < 500
        ):
            raise UploadIntegrityError("Abort 'status' must be a dict with integer level >= 500")
        msg = status.get("message")
        if isinstance(msg, str) and "\x00" in msg:
            raise UploadIntegrityError("Abort 'status.message' must not contain NUL bytes")
        return ValidatedUploadFrame(identity, family, event_no, status=status)

    sha256 = payload["sha256"]
    if not isinstance(sha256, str) or not SHA256_RE.match(sha256):
        raise UploadIntegrityError("EOF 'sha256' must be a 64-character lowercase hex digest")
    return ValidatedUploadFrame(identity, family, event_no, sha256=sha256)


@dataclass
class _LocalSession:
    """In-memory state for a bounded local archive upload session."""

    family: Optional[str]
    chunks: Dict[int, bytes] = field(default_factory=dict)
    total_bytes: int = 0
    eof_expected_chunks: Optional[int] = None
    eof_sha256: Optional[str] = None
    last_activity: float = field(default_factory=time.monotonic)
    active_io_count: int = 0
    io_lock: threading.Lock = field(default_factory=threading.Lock)


class UploadIngestHandler:
    """Handles UDMI uploads via stateless 1-PUT/chunk GCS staging or local archive."""

    def __init__(
        self,
        *,
        gcs_bucket: Optional[str] = None,
        gcs_client: Any = None,
        gcs_prefix: str = "",
        archive_dir: Optional[str] = None,
        postgres_manager: Any = None,
        max_chunks: int = DEFAULT_MAX_CHUNKS,
        max_local_buffer_bytes: int = DEFAULT_MAX_LOCAL_BUFFER_BYTES,
        max_active_sessions: int = DEFAULT_MAX_ACTIVE_SESSIONS,
        session_ttl_sec: float = DEFAULT_SESSION_TTL_SEC,
    ):
        self.gcs_bucket = gcs_bucket
        self._gcs_client = gcs_client
        self.gcs_prefix = gcs_prefix
        self.archive_dir = os.path.abspath(archive_dir) if archive_dir else None
        self.postgres_manager = postgres_manager
        self.max_chunks = validate_max_chunks(max_chunks)
        self.max_local_buffer_bytes = max_local_buffer_bytes
        self.max_active_sessions = max_active_sessions
        self.session_ttl_sec = session_ttl_sec

        self._lock = threading.Lock()
        self._sessions: Dict[Tuple[str, str, str, str, str], _LocalSession] = {}
        self._terminal_sessions: Dict[Tuple[str, str, str, str, str], str] = {}
        self._total_buffered_bytes = 0

    def _get_gcs_bucket(self) -> Any:
        if self._gcs_client is None:
            with self._lock:
                if self._gcs_client is None:
                    from google.cloud import storage  # pylint: disable=import-outside-toplevel

                    self._gcs_client = storage.Client()
        return self._gcs_client.bucket(self.gcs_bucket)

    def can_handle(
        self, sub_folder: Optional[str], sub_type: Optional[str], payload: Dict[str, Any]
    ) -> bool:
        """Returns True for all UDMI uploads/<subFolder>/<subSetKey> messages."""
        del sub_folder, payload
        return sub_type == "uploads"

    def process_message(
        self,
        envelope: Dict[str, Any],
        payload: Dict[str, Any],
        postgres_manager: Any = None,
        influx_manager: Any = None,
    ) -> Dict[str, Any]:
        """MessageDispatcher entry point for ButlerService."""
        del influx_manager
        return self.handle_upload(
            envelope, payload, postgres_manager=postgres_manager or self.postgres_manager
        )

    def handle_upload(
        self, envelope: Dict[str, Any], payload: Dict[str, Any], postgres_manager: Any = None
    ) -> Dict[str, Any]:
        """Validates and ingests a single upload chunk or terminal marker."""
        frame = validate_upload_frame(envelope, payload, max_chunks=self.max_chunks)
        if self.gcs_bucket:
            return self._ingest_gcs(frame)
        if self.archive_dir:
            return self._ingest_local(frame, postgres_manager or self.postgres_manager)
        logger.warning(
            "Ignoring upload %s/%s/%s: neither gcs_bucket nor archive_dir configured",
            frame.identity.sub_folder,
            frame.identity.device_id,
            frame.identity.sub_set_key,
        )
        return {"target": "uploads", "status": "unconfigured", "count": 0}

    def _ingest_gcs(self, frame: ValidatedUploadFrame) -> Dict[str, Any]:
        """Stage 1 GCS hot path: 1 conditional PUT per message, zero reads, zero locks."""
        bucket = self._get_gcs_bucket()
        ident = frame.identity
        staging_prefix = ident.staging_prefix(self.gcs_prefix)
        base_meta = {
            "device_id": ident.device_id,
            "event_no": frame.event_no,
            "family": frame.family,
            "generation": ident.generation,
            "site": ident.site,
            "sub_folder": ident.sub_folder,
            "sub_set_key": ident.sub_set_key,
        }
        if frame.event_no > 0:
            object_name = f"{staging_prefix}/chunks/{frame.event_no:08d}.bin"
            body_bytes, content_type, kind = frame.chunk_bytes, "application/octet-stream", "chunk"
        elif frame.status is not None:
            object_name = f"{staging_prefix}/_abort.json"
            marker = {**base_meta, "status": frame.status}
            body_bytes = json.dumps(marker, sort_keys=True, separators=(",", ":")).encode("utf-8")
            content_type, kind = "application/json", "abort"
        else:
            object_name = f"{staging_prefix}/_eof.json"
            marker = {**base_meta, "expected_chunks": -frame.event_no - 1, "sha256": frame.sha256}
            body_bytes = json.dumps(marker, sort_keys=True, separators=(",", ":")).encode("utf-8")
            content_type, kind = "application/json", "eof"

        blob = bucket.blob(object_name)
        try:
            blob.upload_from_string(body_bytes, content_type=content_type, if_generation_match=0)
            return {
                "target": "gcs",
                "status": "staged",
                "kind": kind,
                "object": object_name,
                "count": 1,
            }
        except Exception as exc:
            if not is_precondition_failed(exc):
                raise
            try:
                existing = blob.download_as_bytes()
            except Exception as dl_exc:
                final_blob = bucket.blob(ident.final_object(self.gcs_prefix))
                if is_not_found(dl_exc) and final_blob.exists():
                    return {
                        "target": "gcs",
                        "status": "already_completed",
                        "kind": kind,
                        "object": object_name,
                        "count": 0,
                    }
                raise
            if existing == body_bytes:
                return {
                    "target": "gcs",
                    "status": "duplicate",
                    "kind": kind,
                    "object": object_name,
                    "count": 0,
                }
            raise UploadIntegrityError(f"Conflicting duplicate {kind} for {object_name}") from exc

    def _reap_expired_sessions_locked(self, now: float) -> None:
        if self.session_ttl_sec <= 0:
            return
        expired = [
            key
            for key, sess in self._sessions.items()
            if sess.active_io_count == 0 and (now - sess.last_activity) > self.session_ttl_sec
        ]
        for key in expired:
            sess = self._sessions.pop(key, None)
            if sess is not None:
                self._total_buffered_bytes = max(0, self._total_buffered_bytes - sess.total_bytes)

    def _drop_local_session_locked(
        self, key: Tuple[str, str, str, str, str], terminal_status: str
    ) -> None:
        session = self._sessions.pop(key, None)
        if session is not None:
            self._total_buffered_bytes = max(0, self._total_buffered_bytes - session.total_bytes)
        if len(self._terminal_sessions) >= MAX_TERMINAL_SESSIONS:
            self._terminal_sessions.pop(next(iter(self._terminal_sessions)))
        self._terminal_sessions[key] = terminal_status

    def _fail_local_io(
        self,
        ident: UploadIdentity,
        *,
        family: Optional[str],
        reason: str,
        session: _LocalSession,
        postgres_manager: Any,
    ) -> Dict[str, Any]:
        """Records FAILED metadata outside self._lock, drops session, and raises integrity error."""
        key = ident.key()
        try:
            with session.io_lock:
                with self._lock:
                    if key in self._terminal_sessions:
                        return {"target": "local", "status": "dropped_late", "count": 0}
                record_pcap_capture(
                    postgres_manager,
                    ident,
                    family=family,
                    status="FAILED",
                    error_message=reason,
                )
                with self._lock:
                    self._drop_local_session_locked(key, "FAILED")
                raise UploadIntegrityError(reason)
        finally:
            with self._lock:
                session.active_io_count = max(0, session.active_io_count - 1)

    def _finalize_local_io(
        self,
        ident: UploadIdentity,
        *,
        ordered_chunks: List[bytes],
        eof_sha256: str,
        family: Optional[str],
        session: _LocalSession,
        postgres_manager: Any,
    ) -> Dict[str, Any]:
        """Executes hash verification, atomic file write, and DB record without holding _lock."""
        assert self.archive_dir is not None
        key = ident.key()
        expected = len(ordered_chunks)

        try:
            with session.io_lock:
                with self._lock:
                    if key in self._terminal_sessions:
                        return {"target": "local", "status": "dropped_late", "count": 0}
                hasher = hashlib.sha256()
                byte_size = 0
                for chunk in ordered_chunks:
                    hasher.update(chunk)
                    byte_size += len(chunk)
                actual_sha256 = hasher.hexdigest()
                if actual_sha256 != eof_sha256:
                    record_pcap_capture(
                        postgres_manager,
                        ident,
                        family=family,
                        status="FAILED",
                        error_message="SHA-256 mismatch",
                    )
                    with self._lock:
                        self._drop_local_session_locked(key, "FAILED")
                    raise UploadIntegrityError(
                        f"SHA-256 mismatch for {ident.device_id}/{ident.sub_set_key}"
                    )

                ext = get_upload_profile(ident.sub_folder).extension
                target_path = os.path.abspath(
                    os.path.join(
                        self.archive_dir,
                        ident.sub_folder,
                        ident.site,
                        ident.device_id,
                        ident.sub_set_key,
                        f"{ident.generation}{ext}",
                    )
                )
                if os.path.commonpath([self.archive_dir, target_path]) != self.archive_dir:
                    raise UploadIntegrityError(f"Resolved archive path escapes root: {target_path}")

                os.makedirs(os.path.dirname(target_path), exist_ok=True)
                tmp_path = None
                try:
                    with tempfile.NamedTemporaryFile(
                        dir=os.path.dirname(target_path),
                        prefix=".upload_",
                        suffix=".tmp",
                        delete=False,
                    ) as tmp_file:
                        tmp_path = tmp_file.name
                        for chunk in ordered_chunks:
                            tmp_file.write(chunk)
                    os.replace(tmp_path, target_path)
                    tmp_path = None
                except Exception:
                    if tmp_path and os.path.exists(tmp_path):
                        try:
                            os.unlink(tmp_path)
                        except OSError:
                            pass
                    raise

                record_pcap_capture(
                    postgres_manager,
                    ident,
                    family=family,
                    status="COMPLETED",
                    gcs_uri=f"file://{target_path}",
                    sha256=actual_sha256,
                    byte_size=byte_size,
                    chunk_count=expected,
                )
                with self._lock:
                    self._drop_local_session_locked(key, "COMPLETED")
                return {
                    "target": "local",
                    "status": "COMPLETED",
                    "path": target_path,
                    "sha256": actual_sha256,
                    "byte_size": byte_size,
                    "count": 1,
                }
        finally:
            with self._lock:
                session.active_io_count = max(0, session.active_io_count - 1)

    def _abort_local_io(
        self,
        ident: UploadIdentity,
        *,
        family: Optional[str],
        error_message: str,
        session: _LocalSession,
        postgres_manager: Any,
    ) -> Dict[str, Any]:
        """Records ABORTED metadata outside self._lock and cleans up session."""
        key = ident.key()
        try:
            with session.io_lock:
                with self._lock:
                    if key in self._terminal_sessions:
                        return {"target": "local", "status": "dropped_late", "count": 0}
                record_pcap_capture(
                    postgres_manager,
                    ident,
                    family=family,
                    status="ABORTED",
                    error_message=error_message,
                )
                with self._lock:
                    self._drop_local_session_locked(key, "ABORTED")
                return {"target": "local", "status": "ABORTED", "count": 1}
        finally:
            with self._lock:
                session.active_io_count = max(0, session.active_io_count - 1)

    def _ingest_local(self, frame: ValidatedUploadFrame, postgres_manager: Any) -> Dict[str, Any]:
        """Bounded local archive mode with TTL reaper, O(1) completion, and lock-free I/O."""
        ident = frame.identity
        key = ident.key()
        now = time.monotonic()
        ordered_snapshot: Optional[List[bytes]] = None
        eof_sha256: Optional[str] = None
        abort_message: Optional[str] = None
        fail_reason: Optional[str] = None

        with self._lock:
            self._reap_expired_sessions_locked(now)
            if key in self._terminal_sessions:
                return {"target": "local", "status": "dropped_late", "count": 0}
            session = self._sessions.get(key)
            created_now = session is None
            if session is None:
                if len(self._sessions) >= self.max_active_sessions:
                    raise UploadBackpressureError(
                        f"Max active sessions ({self.max_active_sessions}) exceeded"
                    )
                session = _LocalSession(family=frame.family, last_activity=now)
                self._sessions[key] = session
            else:
                session.last_activity = now

            family = session.family
            if session.family != frame.family:
                fail_reason = "Conflicting 'family' within upload session"
            elif frame.status is not None:
                if session.eof_sha256 is not None:
                    fail_reason = "Conflicting abort marker after normal EOF"
                else:
                    abort_message = str(frame.status.get("message") or "Aborted")
            elif frame.event_no > 0:
                assert frame.chunk_bytes is not None
                if (
                    session.eof_expected_chunks is not None
                    and frame.event_no > session.eof_expected_chunks
                ):
                    fail_reason = f"Chunk {frame.event_no} exceeds EOF expected_chunks"
                else:
                    existing = session.chunks.get(frame.event_no)
                    if existing is not None:
                        if existing != frame.chunk_bytes:
                            fail_reason = f"Conflicting duplicate chunk {frame.event_no}"
                        elif (
                            session.eof_expected_chunks is None
                            or len(session.chunks) < session.eof_expected_chunks
                        ):
                            return {"target": "local", "status": "duplicate", "count": 0}
                    else:
                        chunk_len = len(frame.chunk_bytes)
                        if self._total_buffered_bytes + chunk_len > self.max_local_buffer_bytes:
                            if session.total_bytes + chunk_len > self.max_local_buffer_bytes:
                                fail_reason = (
                                    f"Local buffer limit ({self.max_local_buffer_bytes} bytes) "
                                    "exceeded"
                                )
                            else:
                                if created_now:
                                    self._sessions.pop(key, None)
                                raise UploadBackpressureError(
                                    f"Global local buffer limit "
                                    f"({self.max_local_buffer_bytes} bytes) reached"
                                )
                        else:
                            session.chunks[frame.event_no] = frame.chunk_bytes
                            session.total_bytes += chunk_len
                            self._total_buffered_bytes += chunk_len
            else:
                expected = -frame.event_no - 1
                if session.eof_sha256 is not None:
                    if (
                        session.eof_expected_chunks != expected
                        or session.eof_sha256 != frame.sha256
                    ):
                        fail_reason = "Conflicting duplicate EOF marker"
                elif any(idx > expected for idx in session.chunks):
                    fail_reason = f"Buffered chunks exceed expected_chunks={expected}"
                else:
                    session.eof_expected_chunks = expected
                    session.eof_sha256 = frame.sha256

            if fail_reason is not None or abort_message is not None:
                session.active_io_count += 1
            elif (
                session.eof_expected_chunks is not None
                and len(session.chunks) == session.eof_expected_chunks
            ):
                assert session.eof_sha256 is not None
                session.active_io_count += 1
                ordered_snapshot = [
                    session.chunks[i] for i in range(1, session.eof_expected_chunks + 1)
                ]
                eof_sha256 = session.eof_sha256

        if fail_reason is not None:
            return self._fail_local_io(
                ident,
                family=family,
                reason=fail_reason,
                session=session,
                postgres_manager=postgres_manager,
            )
        if abort_message is not None:
            return self._abort_local_io(
                ident,
                family=family,
                error_message=abort_message,
                session=session,
                postgres_manager=postgres_manager,
            )
        if ordered_snapshot is not None and eof_sha256 is not None:
            return self._finalize_local_io(
                ident,
                ordered_chunks=ordered_snapshot,
                eof_sha256=eof_sha256,
                family=family,
                session=session,
                postgres_manager=postgres_manager,
            )
        return {"target": "local", "status": "buffered", "count": 1}
