"""Stage 2 decoupled UDMI upload finalizer (GCS compose/flatten, SHA-256, promote, sweep)."""

from datetime import datetime, timezone
import hashlib
import json
import logging
import math
import re
import threading
from typing import Any, Dict, List, Optional, Tuple
import uuid

from butler.src.handlers.upload_ingest import (
    DEFAULT_MAX_CHUNKS,
    IncompleteUploadError,
    SHA256_RE,
    UploadIdentity,
    UploadIntegrityError,
    get_upload_profile,
    is_not_found,
    is_precondition_failed,
    record_pcap_capture,
    sanitize_segment,
    validate_family,
    validate_max_chunks,
)

logger = logging.getLogger(__name__)

COMPOSE_FANIN = 32
MAX_COMPOSE_CHUNKS = COMPOSE_FANIN * COMPOSE_FANIN  # 1,024 chunks (2-level compose)
STREAM_CHUNK_SIZE = 4 * 1024 * 1024  # 4 MiB bounded streaming I/O
BATCH_DELETE_SIZE = 100
DEFAULT_INCOMPLETE_GRACE_SEC = 300.0

_CHUNK_FILENAME_RE = re.compile(r"^(\d{8})\.bin$")


def _staging_root(gcs_prefix: str) -> str:
    clean = (gcs_prefix or "").strip("/")
    return f"{clean}/staging/" if clean else "staging/"


def parse_staging_marker_object(
    object_name: str, gcs_prefix: str = ""
) -> Optional[Tuple[str, str]]:
    """Parses a GCS object name into (staging_prefix, marker_kind) if it is _eof/_abort."""
    root = _staging_root(gcs_prefix)
    if not object_name or not object_name.startswith(root):
        return None
    parts = object_name[len(root) :].split("/")
    if len(parts) != 6 or parts[-1] not in ("_eof.json", "_abort.json"):
        return None
    kind = "eof" if parts[-1] == "_eof.json" else "abort"
    return object_name[: -(len(parts[-1]) + 1)], kind


def _parse_staging_prefix(staging_prefix: str, gcs_prefix: str = "") -> UploadIdentity:
    clean = (staging_prefix or "").strip("/")
    root = _staging_root(gcs_prefix)
    if not clean.startswith(root):
        raise UploadIntegrityError(f"Staging prefix {clean!r} does not start with {root!r}")
    parts = clean[len(root) :].split("/")
    if len(parts) != 5:
        raise UploadIntegrityError(f"Malformed staging prefix structure: {clean!r}")
    return UploadIdentity(
        site=sanitize_segment(parts[1], "site", max_len=255),
        device_id=sanitize_segment(parts[2], "deviceId", max_len=255),
        sub_folder=sanitize_segment(parts[0], "subFolder", max_len=50),
        sub_set_key=sanitize_segment(parts[3], "subSetKey", max_len=128),
        generation=sanitize_segment(parts[4], "generation", max_len=64),
    )


def _open_blob_read(blob: Any) -> Any:
    """Opens a GCS blob for bounded 4 MiB streaming reads with fallback for minimal fakes."""
    try:
        return blob.open("rb", chunk_size=STREAM_CHUNK_SIZE)
    except TypeError:
        return blob.open("rb")


def _safe_family(raw_family: Any, sub_folder: str) -> Optional[str]:
    try:
        return validate_family(raw_family, sub_folder)
    except UploadIntegrityError:
        return None


def _safe_sha256(raw_sha256: Any) -> Optional[str]:
    if isinstance(raw_sha256, str) and SHA256_RE.match(raw_sha256):
        return raw_sha256
    return None


def _safe_nonneg_int(raw_val: Any) -> Optional[int]:
    if not isinstance(raw_val, bool) and isinstance(raw_val, int) and raw_val >= 0:
        return raw_val
    return None


class UploadFinalizer:
    """Finalizes staged UDMI uploads in GCS outside the chunk-ingest hot path."""

    def __init__(
        self,
        gcs_bucket: str,
        *,
        gcs_client: Any = None,
        gcs_prefix: str = "",
        postgres_manager: Any = None,
        max_chunks: int = DEFAULT_MAX_CHUNKS,
        incomplete_grace_sec: float = DEFAULT_INCOMPLETE_GRACE_SEC,
    ):
        if not math.isfinite(incomplete_grace_sec) or incomplete_grace_sec < 0:
            raise ValueError("incomplete_grace_sec must be a finite non-negative number")
        self.gcs_bucket = gcs_bucket
        self._gcs_client = gcs_client
        self._client_lock = threading.Lock()
        self.gcs_prefix = gcs_prefix
        self.postgres_manager = postgres_manager
        self.max_chunks = validate_max_chunks(max_chunks)
        self.incomplete_grace_sec = incomplete_grace_sec

    def _get_client_and_bucket(self) -> Tuple[Any, Any]:
        if self._gcs_client is None:
            with self._client_lock:
                if self._gcs_client is None:
                    from google.cloud import storage  # pylint: disable=import-outside-toplevel

                    self._gcs_client = storage.Client()
        return self._gcs_client, self._gcs_client.bucket(self.gcs_bucket)

    def _get_optional_blob(self, bucket: Any, object_name: str) -> Optional[Any]:
        if hasattr(bucket, "get_blob"):
            return bucket.get_blob(object_name)
        blob = bucket.blob(object_name)
        return blob if blob.exists() else None

    def _read_optional_json_with_blob(
        self, bucket: Any, object_name: str
    ) -> Tuple[Optional[Dict[str, Any]], Optional[Any]]:
        blob = self._get_optional_blob(bucket, object_name)
        if blob is None:
            return None, None
        try:
            raw = blob.download_as_bytes()
        except Exception as exc:
            if is_not_found(exc):
                return None, None
            raise
        try:
            data = json.loads(raw.decode("utf-8"))
        except Exception as exc:
            raise UploadIntegrityError(f"Corrupt marker JSON in {object_name}: {exc}") from exc
        if not isinstance(data, dict):
            raise UploadIntegrityError(f"Marker {object_name} must be a JSON object")
        return data, blob

    def _delete_blobs(self, client: Any, blobs: List[Any]) -> None:
        if not blobs:
            return
        if hasattr(client, "batch"):
            for start in range(0, len(blobs), BATCH_DELETE_SIZE):
                with client.batch(raise_exception=False):
                    for blob in blobs[start : start + BATCH_DELETE_SIZE]:
                        blob.delete()
            return
        for blob in blobs:
            try:
                blob.delete()
            except Exception as exc:  # pylint: disable=broad-exception-caught
                if not is_not_found(exc):
                    logger.warning("Failed deleting blob %s: %s", getattr(blob, "name", blob), exc)

    def _cleanup_prefix(self, client: Any, staging_prefix: str) -> None:
        blobs = list(client.list_blobs(self.gcs_bucket, prefix=f"{staging_prefix}/"))
        self._delete_blobs(client, blobs)

    def _fail_staging(
        self,
        client: Any,
        staging_prefix: str,
        identity: UploadIdentity,
        family: Any,
        reason: str,
    ) -> None:
        record_pcap_capture(
            self.postgres_manager,
            identity,
            family=_safe_family(family, identity.sub_folder),
            status="FAILED",
            error_message=reason,
        )
        self._cleanup_prefix(client, staging_prefix)
        raise UploadIntegrityError(reason)

    def _compose_blob(self, dest: Any, sources: List[Any]) -> None:
        """Composes sources into a unique per-run temp target with if_generation_match=0."""
        try:
            dest.compose(sources, if_generation_match=0)
        except TypeError:
            dest.compose(sources)

    def _compose_hierarchical(
        self,
        bucket: Any,
        *,
        staging_prefix: str,
        run_id: str,
        ordered_blobs: List[Any],
        content_type: str,
        temp_blobs: List[Any],
    ) -> Any:
        """Composes up to 1,024 chunks using 32-way hierarchical Blob.compose()."""
        current = list(ordered_blobs)
        level = 0
        while len(current) > 1:
            if len(current) <= COMPOSE_FANIN:
                dest = bucket.blob(f"{staging_prefix}/_tmp/{run_id}/assembled")
                dest.content_type = content_type
                self._compose_blob(dest, current)
                temp_blobs.append(dest)
                return dest
            next_level: List[Any] = []
            for idx, start in enumerate(range(0, len(current), COMPOSE_FANIN)):
                group = current[start : start + COMPOSE_FANIN]
                if len(group) == 1:
                    next_level.append(group[0])
                    continue
                part = bucket.blob(f"{staging_prefix}/_tmp/{run_id}/lvl{level}_{idx:04d}")
                part.content_type = content_type
                self._compose_blob(part, group)
                temp_blobs.append(part)
                next_level.append(part)
            current = next_level
            level += 1
        return current[0]

    def _stream_sha256(self, blob: Any) -> Tuple[str, int]:
        """Computes SHA-256 and byte size using bounded 4 MiB streaming reads."""
        hasher = hashlib.sha256()
        byte_size = 0
        if hasattr(blob, "open"):
            with _open_blob_read(blob) as stream:
                while buf := stream.read(STREAM_CHUNK_SIZE):
                    hasher.update(buf)
                    byte_size += len(buf)
        else:
            data = blob.download_as_bytes()
            hasher.update(data)
            byte_size = len(data)
        return hasher.hexdigest(), byte_size

    def _stream_flatten_with_sha256(
        self,
        bucket: Any,
        *,
        staging_prefix: str,
        run_id: str,
        ordered_blobs: List[Any],
        content_type: str,
        temp_blobs: List[Any],
    ) -> Tuple[Any, str, int]:
        """Flattens >1,024 chunks via bounded 4 MiB streaming with inline SHA-256."""
        dest = bucket.blob(f"{staging_prefix}/_tmp/{run_id}/assembled")
        temp_blobs.append(dest)
        hasher = hashlib.sha256()
        byte_size = 0
        with dest.open("wb", content_type=content_type, chunk_size=STREAM_CHUNK_SIZE) as out:
            for chunk_blob in ordered_blobs:
                size_hint = _safe_nonneg_int(getattr(chunk_blob, "size", None))
                if (
                    size_hint is not None and size_hint <= STREAM_CHUNK_SIZE
                ) or not hasattr(chunk_blob, "open"):
                    buf = chunk_blob.download_as_bytes()
                    out.write(buf)
                    hasher.update(buf)
                    byte_size += len(buf)
                else:
                    with _open_blob_read(chunk_blob) as inp:
                        while buf := inp.read(STREAM_CHUNK_SIZE):
                            out.write(buf)
                            hasher.update(buf)
                            byte_size += len(buf)
        return dest, hasher.hexdigest(), byte_size

    def _promote_via_rewrite(
        self, source_blob: Any, final_blob: Any, content_type: str
    ) -> None:
        """Promotes assembled object to final_blob via rewrite() token loop with CAS."""
        final_blob.content_type = content_type
        token = None
        try:
            while True:
                token, _, _ = final_blob.rewrite(
                    source_blob, token=token, if_generation_match=0
                )
                if token is None:
                    break
        except Exception as exc:  # pylint: disable=broad-exception-caught
            if not is_precondition_failed(exc):
                raise

    def _validate_marker_identity(self, marker: Dict[str, Any], identity: UploadIdentity) -> None:
        expected = {
            "sub_folder": identity.sub_folder,
            "site": identity.site,
            "device_id": identity.device_id,
            "sub_set_key": identity.sub_set_key,
            "generation": identity.generation,
        }
        for field_name, expected_val in expected.items():
            actual = marker.get(field_name)
            if actual is not None and actual != expected_val:
                raise UploadIntegrityError(
                    f"Marker {field_name}={actual!r} does not match staging prefix {expected_val!r}"
                )

    def _eof_marker_age_sec(self, eof_blob: Any) -> Optional[float]:
        marker_ts = getattr(eof_blob, "updated", None) or getattr(eof_blob, "time_created", None)
        if not isinstance(marker_ts, datetime):
            return None
        if marker_ts.tzinfo is None:
            marker_ts = marker_ts.replace(tzinfo=timezone.utc)
        return (datetime.now(timezone.utc) - marker_ts).total_seconds()

    def _list_ordered_chunks(
        self,
        client: Any,
        *,
        clean_prefix: str,
        identity: UploadIdentity,
        family: Optional[str],
        expected_chunks: int,
        eof_blob: Any,
    ) -> List[Any]:
        chunk_prefix = f"{clean_prefix}/chunks/"
        chunk_blobs: Dict[int, Any] = {}
        for blob in client.list_blobs(self.gcs_bucket, prefix=chunk_prefix):
            rel_name = blob.name[len(chunk_prefix) :]
            match = _CHUNK_FILENAME_RE.match(rel_name)
            if not match:
                self._fail_staging(
                    client, clean_prefix, identity, family, f"Unexpected staging chunk: {rel_name}"
                )
            chunk_no = int(match.group(1))
            if chunk_no < 1 or chunk_no > expected_chunks:
                self._fail_staging(
                    client,
                    clean_prefix,
                    identity,
                    family,
                    f"Out-of-range chunk {chunk_no} > expected_chunks={expected_chunks}",
                )
            chunk_blobs[chunk_no] = blob

        if len(chunk_blobs) < expected_chunks:
            age_sec = self._eof_marker_age_sec(eof_blob)
            if age_sec is not None and age_sec >= self.incomplete_grace_sec:
                self._fail_staging(
                    client,
                    clean_prefix,
                    identity,
                    family,
                    f"Incomplete upload timed out after {age_sec:.1f}s "
                    f"({len(chunk_blobs)}/{expected_chunks} chunks present)",
                )
            raise IncompleteUploadError(
                f"Incomplete upload under {clean_prefix}: "
                f"found {len(chunk_blobs)}/{expected_chunks} chunks"
            )
        return [chunk_blobs[i] for i in range(1, expected_chunks + 1)]

    def finalize_staging_prefix(self, staging_prefix: str) -> Dict[str, Any]:
        """Finalizes one staged upload prefix: validate, assemble, hash-check, promote, clean."""
        clean_prefix = (staging_prefix or "").strip("/")
        identity = _parse_staging_prefix(clean_prefix, self.gcs_prefix)
        client, bucket = self._get_client_and_bucket()
        profile = get_upload_profile(identity.sub_folder)
        final_object = identity.final_object(self.gcs_prefix)
        final_blob = bucket.blob(final_object)
        gcs_uri = f"gs://{self.gcs_bucket}/{final_object}"

        existing_final = self._get_optional_blob(bucket, final_object)
        if existing_final is not None:
            if self.postgres_manager is not None and identity.sub_folder == "discovery":
                try:
                    eof_peek, _ = self._read_optional_json_with_blob(
                        bucket, f"{clean_prefix}/_eof.json"
                    )
                except UploadIntegrityError:
                    eof_peek = None
                record_pcap_capture(
                    self.postgres_manager,
                    identity,
                    family=(
                        _safe_family(eof_peek.get("family"), identity.sub_folder)
                        if eof_peek
                        else None
                    ),
                    status="COMPLETED",
                    gcs_uri=gcs_uri,
                    sha256=_safe_sha256(eof_peek.get("sha256")) if eof_peek else None,
                    byte_size=_safe_nonneg_int(getattr(existing_final, "size", None)),
                    chunk_count=(
                        _safe_nonneg_int(eof_peek.get("expected_chunks")) if eof_peek else None
                    ),
                )
            self._cleanup_prefix(client, clean_prefix)
            return {"status": "COMPLETED", "gcs_uri": gcs_uri, "already_existed": True}

        try:
            eof_meta, eof_blob = self._read_optional_json_with_blob(
                bucket, f"{clean_prefix}/_eof.json"
            )
            abort_meta, _ = self._read_optional_json_with_blob(
                bucket, f"{clean_prefix}/_abort.json"
            )
        except UploadIntegrityError as exc:
            self._fail_staging(client, clean_prefix, identity, None, str(exc))

        if eof_meta is None and abort_meta is None:
            return {"status": "NOOP", "staging_prefix": clean_prefix}

        raw_family = (eof_meta or abort_meta).get("family")
        if eof_meta is not None and abort_meta is not None:
            self._fail_staging(
                client,
                clean_prefix,
                identity,
                raw_family,
                f"Conflicting _eof.json and _abort.json under {clean_prefix}",
            )

        if abort_meta is not None:
            try:
                self._validate_marker_identity(abort_meta, identity)
                family = validate_family(abort_meta.get("family"), identity.sub_folder)
            except UploadIntegrityError as exc:
                self._fail_staging(client, clean_prefix, identity, raw_family, str(exc))
            status_obj = abort_meta.get("status")
            err_msg = (
                str(status_obj.get("message") or "Aborted")
                if isinstance(status_obj, dict)
                else "Aborted"
            )
            record_pcap_capture(
                self.postgres_manager,
                identity,
                family=family,
                status="ABORTED",
                error_message=err_msg,
            )
            self._cleanup_prefix(client, clean_prefix)
            return {"status": "ABORTED", "staging_prefix": clean_prefix}

        assert eof_meta is not None
        try:
            self._validate_marker_identity(eof_meta, identity)
            family = validate_family(eof_meta.get("family"), identity.sub_folder)
            expected_chunks = eof_meta.get("expected_chunks")
            if (
                isinstance(expected_chunks, bool)
                or not isinstance(expected_chunks, int)
                or expected_chunks < 0
                or expected_chunks > self.max_chunks
            ):
                raise UploadIntegrityError(
                    f"Invalid expected_chunks={expected_chunks!r} in _eof.json"
                )
            expected_sha256 = eof_meta.get("sha256")
            if not isinstance(expected_sha256, str) or not SHA256_RE.match(expected_sha256):
                raise UploadIntegrityError("Invalid sha256 in _eof.json")
            event_no = eof_meta.get("event_no")
            if event_no is not None and (
                isinstance(event_no, bool) or event_no != -(expected_chunks + 1)
            ):
                raise UploadIntegrityError("Inconsistent event_no and expected_chunks in _eof.json")
        except UploadIntegrityError as exc:
            self._fail_staging(client, clean_prefix, identity, raw_family, str(exc))

        ordered_blobs = self._list_ordered_chunks(
            client,
            clean_prefix=clean_prefix,
            identity=identity,
            family=family,
            expected_chunks=expected_chunks,
            eof_blob=eof_blob,
        )
        run_id = uuid.uuid4().hex[:12]
        temp_blobs: List[Any] = []
        try:
            if expected_chunks == 0:
                actual_sha256, byte_size = hashlib.sha256(b"").hexdigest(), 0
                if actual_sha256 != expected_sha256:
                    self._fail_staging(
                        client,
                        clean_prefix,
                        identity,
                        family,
                        f"SHA-256 mismatch for {clean_prefix}",
                    )
                final_blob.content_type = profile.content_type
                try:
                    final_blob.upload_from_string(
                        b"", content_type=profile.content_type, if_generation_match=0
                    )
                except Exception as exc:  # pylint: disable=broad-exception-caught
                    if not is_precondition_failed(exc):
                        raise
            else:
                if expected_chunks <= MAX_COMPOSE_CHUNKS:
                    assembled_blob = (
                        ordered_blobs[0]
                        if expected_chunks == 1
                        else self._compose_hierarchical(
                            bucket,
                            staging_prefix=clean_prefix,
                            run_id=run_id,
                            ordered_blobs=ordered_blobs,
                            content_type=profile.content_type,
                            temp_blobs=temp_blobs,
                        )
                    )
                    actual_sha256, byte_size = self._stream_sha256(assembled_blob)
                else:
                    assembled_blob, actual_sha256, byte_size = self._stream_flatten_with_sha256(
                        bucket,
                        staging_prefix=clean_prefix,
                        run_id=run_id,
                        ordered_blobs=ordered_blobs,
                        content_type=profile.content_type,
                        temp_blobs=temp_blobs,
                    )
                if actual_sha256 != expected_sha256:
                    self._fail_staging(
                        client,
                        clean_prefix,
                        identity,
                        family,
                        f"SHA-256 mismatch for {clean_prefix}: "
                        f"expected {expected_sha256}, got {actual_sha256}",
                    )
                self._promote_via_rewrite(assembled_blob, final_blob, profile.content_type)
        finally:
            self._delete_blobs(client, temp_blobs)

        record_pcap_capture(
            self.postgres_manager,
            identity,
            family=family,
            status="COMPLETED",
            gcs_uri=gcs_uri,
            sha256=actual_sha256,
            byte_size=byte_size,
            chunk_count=expected_chunks,
        )
        self._cleanup_prefix(client, clean_prefix)
        return {
            "status": "COMPLETED",
            "gcs_uri": gcs_uri,
            "sha256": actual_sha256,
            "byte_size": byte_size,
            "chunk_count": expected_chunks,
        }

    def finalize_notification(
        self, gcs_object_name: str, bucket_name: Optional[str] = None
    ) -> Dict[str, Any]:
        """Handles a single GCS Object Finalize notification event."""
        if bucket_name and bucket_name != self.gcs_bucket:
            return {"status": "IGNORED", "reason": "bucket_mismatch"}
        parsed = parse_staging_marker_object(gcs_object_name, self.gcs_prefix)
        if parsed is None:
            return {"status": "IGNORED", "object_name": gcs_object_name}
        return self.finalize_staging_prefix(parsed[0])

    def sweep(self) -> Dict[str, int]:
        """Scans staging/**/_eof.json and _abort.json and finalizes ready transfers."""
        client, _ = self._get_client_and_bucket()
        root = _staging_root(self.gcs_prefix)
        try:
            blobs = client.list_blobs(
                self.gcs_bucket, prefix=root, match_glob="**/{_eof,_abort}.json"
            )
        except TypeError:
            blobs = client.list_blobs(self.gcs_bucket, prefix=root)
        prefixes = {
            parsed[0]
            for blob in blobs
            if (parsed := parse_staging_marker_object(blob.name, self.gcs_prefix)) is not None
        }
        counts = {
            "completed": 0,
            "aborted": 0,
            "incomplete": 0,
            "failed": 0,
            "noop": 0,
            "errors": 0,
        }
        for staging_prefix in sorted(prefixes):
            try:
                status = self.finalize_staging_prefix(staging_prefix).get("status", "NOOP")
                bucket_key = (
                    "completed"
                    if status == "COMPLETED"
                    else "aborted" if status == "ABORTED" else "noop"
                )
                counts[bucket_key] += 1
            except IncompleteUploadError as exc:
                logger.info("Deferring incomplete upload %s: %s", staging_prefix, exc)
                counts["incomplete"] += 1
            except UploadIntegrityError as exc:
                logger.error("Upload integrity failure for %s: %s", staging_prefix, exc)
                counts["failed"] += 1
            except Exception:  # pylint: disable=broad-except
                logger.exception("Transient error finalizing %s during sweep", staging_prefix)
                counts["errors"] += 1
        return counts
