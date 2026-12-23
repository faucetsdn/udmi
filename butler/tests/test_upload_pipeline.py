"""Unit tests for Butler decoupled upload ingest, finalizer, worker, and CLI."""

import base64
from concurrent.futures import CancelledError
import contextlib
from datetime import datetime, timedelta, timezone
import hashlib
import importlib.machinery
import importlib.util
import io
import json
import os
import signal
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import MagicMock, patch

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "../.."))
sys.path.insert(0, os.path.join(REPO_ROOT, "common", "src", "main", "python"))
sys.path.insert(0, os.path.join(REPO_ROOT, "gencode", "python"))
sys.path.insert(0, REPO_ROOT)

from butler.src.dispatcher import MessageDispatcher
from butler.src.handlers.upload_finalizer import (
    STREAM_CHUNK_SIZE,
    UploadFinalizer,
    parse_staging_marker_object,
)
from butler.src.handlers.upload_ingest import (
    IncompleteUploadError,
    UploadBackpressureError,
    UploadIdentity,
    UploadIngestHandler,
    UploadIntegrityError,
    build_final_object_name,
    build_staging_prefix,
    record_pcap_capture,
    validate_upload_frame,
)
from butler.src.upload_worker import (
    DEFAULT_FINALIZER_MAX_MESSAGES,
    DEFAULT_INGEST_MAX_MESSAGES,
    UploadPubSubWorker,
    resolve_subscription_path,
)


class FakePreconditionFailed(Exception):
    code = 412


class FakeNotFound(Exception):
    code = 404


class FakeBlob:
    """In-memory GCS Blob double supporting CAS PUT, compose, open, rewrite, delete."""

    def __init__(self, bucket, name: str):
        self._bucket = bucket
        self.name = name
        self.content_type = None

    @property
    def size(self):
        data = self._bucket.objects.get(self.name)
        return len(data) if data is not None else None

    @property
    def time_created(self):
        return self._bucket.timestamps.get(self.name)

    @property
    def updated(self):
        return self._bucket.timestamps.get(self.name)

    def exists(self) -> bool:
        self._bucket.stats["exists"] += 1
        return self.name in self._bucket.objects

    def upload_from_string(self, data, content_type=None, if_generation_match=None):
        self._bucket.stats["puts"] += 1
        raw = data.encode("utf-8") if isinstance(data, str) else bytes(data)
        if if_generation_match == 0 and self.name in self._bucket.objects:
            raise FakePreconditionFailed(f"{self.name} already exists")
        self._bucket.objects[self.name] = raw
        self._bucket.timestamps[self.name] = datetime.now(timezone.utc)
        self._bucket.content_types[self.name] = content_type or self.content_type
        self.content_type = self._bucket.content_types[self.name]

    def download_as_bytes(self) -> bytes:
        self._bucket.stats["reads"] += 1
        if self.name not in self._bucket.objects:
            raise FakeNotFound(f"{self.name} not found")
        return self._bucket.objects[self.name]

    def compose(self, sources, if_generation_match=None):
        self._bucket.stats["composes"] += 1
        self._bucket.compose_if_gen_matches.append(if_generation_match)
        if len(sources) > 32:
            raise ValueError("GCS compose supports at most 32 sources")
        if self._bucket.fail_compose_on_call == self._bucket.stats["composes"]:
            raise RuntimeError("Injected compose error")
        if if_generation_match == 0 and self.name in self._bucket.objects:
            raise FakePreconditionFailed(f"{self.name} already exists")
        parts = []
        for src in sources:
            if src.name not in self._bucket.objects:
                raise FakeNotFound(src.name)
            parts.append(self._bucket.objects[src.name])
        self._bucket.objects[self.name] = b"".join(parts)
        self._bucket.content_types[self.name] = self.content_type

    @contextlib.contextmanager
    def open(self, mode="rb", content_type=None, chunk_size=None):
        if mode == "rb":
            self._bucket.stats["open_rb"] += 1
            self._bucket.open_rb_chunk_sizes.append(chunk_size)
            if self.name not in self._bucket.objects:
                raise FakeNotFound(self.name)
            yield io.BytesIO(self._bucket.objects[self.name])
            return
        if mode == "wb":
            self._bucket.stats["open_wb"] += 1
            self._bucket.open_wb_chunk_sizes.append(chunk_size)
            buf = io.BytesIO()
            yield buf
            self._bucket.objects[self.name] = buf.getvalue()
            self._bucket.content_types[self.name] = content_type or self.content_type
            self.content_type = self._bucket.content_types[self.name]
            return
        raise ValueError(f"Unsupported mode: {mode}")

    def rewrite(self, source, token=None, if_generation_match=None):
        self._bucket.stats["rewrites"] += 1
        if if_generation_match == 0 and self.name in self._bucket.objects:
            raise FakePreconditionFailed(f"{self.name} already exists")
        if self._bucket.rewrite_tokens_remaining > 0:
            self._bucket.rewrite_tokens_remaining -= 1
            return (f"tok-{self._bucket.rewrite_tokens_remaining}", 1, 2)
        if source.name not in self._bucket.objects:
            raise FakeNotFound(source.name)
        self._bucket.objects[self.name] = self._bucket.objects[source.name]
        self._bucket.content_types[self.name] = (
            self.content_type or self._bucket.content_types.get(source.name)
        )
        return (None, len(self._bucket.objects[self.name]), len(self._bucket.objects[self.name]))

    def delete(self):
        self._bucket.stats["deletes"] += 1
        if self.name not in self._bucket.objects:
            raise FakeNotFound(self.name)
        del self._bucket.objects[self.name]
        self._bucket.content_types.pop(self.name, None)


class FakeBucket:
    def __init__(self, name: str = "test-bucket"):
        self.name = name
        self.objects = {}
        self.content_types = {}
        self.timestamps = {}
        self.open_rb_chunk_sizes = []
        self.open_wb_chunk_sizes = []
        self.compose_if_gen_matches = []
        self.rewrite_tokens_remaining = 0
        self.fail_compose_on_call = None
        self.stats = {
            "puts": 0,
            "reads": 0,
            "exists": 0,
            "composes": 0,
            "rewrites": 0,
            "deletes": 0,
            "open_rb": 0,
            "open_wb": 0,
            "lists": 0,
            "batches": 0,
        }

    def blob(self, name: str) -> FakeBlob:
        return FakeBlob(self, name)

    def get_blob(self, name: str):
        self.stats["exists"] += 1
        if name not in self.objects:
            return None
        return FakeBlob(self, name)


class FakeGCSClient:
    def __init__(self, bucket: FakeBucket):
        self._bucket = bucket
        self.batch_sizes = []
        self.batch_raise_flags = []
        self.list_match_globs = []

    def bucket(self, name: str) -> FakeBucket:
        if name != self._bucket.name:
            raise ValueError(f"Unexpected bucket {name}")
        return self._bucket

    def list_blobs(self, bucket_name: str, prefix: str = "", match_glob=None):
        self.bucket(bucket_name)
        self._bucket.stats["lists"] += 1
        self.list_match_globs.append(match_glob)
        return [
            FakeBlob(self._bucket, name)
            for name in sorted(self._bucket.objects.keys())
            if name.startswith(prefix)
        ]

    @contextlib.contextmanager
    def batch(self, raise_exception=True):
        self._bucket.stats["batches"] += 1
        self.batch_raise_flags.append(raise_exception)
        before = self._bucket.stats["deletes"]
        try:
            yield
        except Exception:
            if raise_exception:
                raise
        finally:
            self.batch_sizes.append(self._bucket.stats["deletes"] - before)


class MinimalFakeGCSClient:
    """Fake GCS client without batch() to exercise per-blob delete fallback."""

    def __init__(self, bucket: FakeBucket):
        self._bucket = bucket

    def bucket(self, name: str) -> FakeBucket:
        return self._bucket

    def list_blobs(self, bucket_name: str, prefix: str = ""):
        del bucket_name
        return [
            FakeBlob(self._bucket, name)
            for name in sorted(self._bucket.objects.keys())
            if name.startswith(prefix)
        ]


def _make_envelope(
    site="ZZ-TRI-FECTA",
    device="GAT-1",
    sub_folder="discovery",
    sub_set_key="bacnet_trace",
    sub_type="uploads",
):
    return {
        "deviceRegistryId": site,
        "deviceId": device,
        "subType": sub_type,
        "subFolder": sub_folder,
        "subSetKey": sub_set_key,
    }


def _make_chunk(event_no: int, raw: bytes, generation="2026-09-22T08:00:00Z", family="bacnet"):
    payload = {
        "timestamp": "2026-09-22T08:00:02Z",
        "version": "1.5.7",
        "generation": generation,
        "event_no": event_no,
        "data": base64.b64encode(raw).decode("ascii"),
    }
    if family is not None:
        payload["family"] = family
    return payload


def _make_eof(num_chunks: int, full_bytes: bytes, generation="2026-09-22T08:00:00Z", family="bacnet"):
    payload = {
        "timestamp": "2026-09-22T08:00:30Z",
        "version": "1.5.7",
        "generation": generation,
        "event_no": -(num_chunks + 1),
        "sha256": hashlib.sha256(full_bytes).hexdigest(),
    }
    if family is not None:
        payload["family"] = family
    return payload


def _make_abort(event_no=-2, level=500, message="Capture link down", generation="2026-09-22T08:00:00Z", family="bacnet"):
    payload = {
        "timestamp": "2026-09-22T08:00:12Z",
        "version": "1.5.7",
        "generation": generation,
        "event_no": event_no,
        "status": {"message": message, "category": "discovery.family.scan", "level": level},
    }
    if family is not None:
        payload["family"] = family
    return payload


def _load_butler_cli_module():
    cli_path = os.path.join(REPO_ROOT, "butler", "bin", "butler")
    loader = importlib.machinery.SourceFileLoader("butler_cli_under_test", cli_path)
    spec = importlib.util.spec_from_loader(loader.name, loader)
    assert spec is not None
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)
    return mod


class MissingDriverImportTests(unittest.TestCase):
    """Ensures upload modules import cleanly when psycopg2/influxdb_client are absent."""

    def test_upload_modules_import_without_db_drivers(self):
        script = (
            "import sys\n"
            "class BlockDB:\n"
            "    def find_spec(self, fullname, path, target=None):\n"
            "        if fullname.split('.')[0] in ('psycopg2', 'influxdb_client'):\n"
            "            raise ModuleNotFoundError(f'blocked {fullname}')\n"
            "        return None\n"
            "sys.meta_path.insert(0, BlockDB())\n"
            "import butler.src.topic\n"
            "import butler.src.handlers.upload_ingest\n"
            "import butler.src.handlers.upload_finalizer\n"
            "import butler.src.upload_worker\n"
            "print('IMPORT_OK')\n"
        )
        env = os.environ.copy()
        env["PYTHONPATH"] = f"{REPO_ROOT}:{os.path.join(REPO_ROOT, 'common/src/main/python')}"
        proc = subprocess.run(
            [sys.executable, "-c", script],
            env=env,
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, f"stderr={proc.stderr}")
        self.assertIn("IMPORT_OK", proc.stdout)


class UploadValidationTests(unittest.TestCase):
    """Strict payload and envelope validation tests."""

    def test_rejects_malformed_frames(self):
        valid_b64 = base64.b64encode(b"abc").decode("ascii")
        valid_sha = hashlib.sha256(b"abc").hexdigest()
        bad_cases = [
            (_make_envelope(sub_type="events"), _make_chunk(1, b"a")),
            (_make_envelope(device="empty"), _make_chunk(1, b"a")),
            (_make_envelope(device="unknown"), _make_chunk(1, b"a")),
            (_make_envelope(site=0), _make_chunk(1, b"a")),
            (_make_envelope(site=False), _make_chunk(1, b"a")),
            (_make_envelope(sub_set_key="../escape"), _make_chunk(1, b"a")),
            (_make_envelope(sub_set_key="a" * 129), _make_chunk(1, b"a")),
            (_make_envelope(), {**_make_chunk(1, b"a"), "generation": "../bad"}),
            (_make_envelope(), {**_make_chunk(1, b"a"), "generation": "g" * 65}),
            (_make_envelope(), {**_make_chunk(1, b"a"), "family": "f" * 51}),
            (_make_envelope(sub_folder="discovery"), _make_chunk(1, b"a", family=None)),
            (_make_envelope(sub_folder="discovery"), _make_chunk(1, b"a", family="BACnet")),
            (_make_envelope(sub_folder="discovery"), _make_chunk(1, b"a", family="a__b")),
            (_make_envelope(sub_folder="diagnostics"), _make_chunk(1, b"a", family="bad\x00fam")),
            (_make_envelope(), {**_make_chunk(1, b"a"), "event_no": 0}),
            (_make_envelope(), {**_make_chunk(1, b"a"), "event_no": True}),
            (_make_envelope(), {**_make_chunk(1, b"a"), "event_no": 100_001}),
            (_make_envelope(), {**_make_eof(1, b"a"), "event_no": -100_002}),
            (_make_envelope(), {**_make_chunk(1, b"a"), "data": "not base64!!!"}),
            (_make_envelope(), {**_make_chunk(1, b"a"), "data": f"{valid_b64}\n"}),
            (_make_envelope(), {**_make_chunk(1, b"a"), "sha256": valid_sha}),
            (_make_envelope(), {**_make_chunk(1, b"a"), "status": {"level": 500}}),
            (_make_envelope(), {**_make_eof(1, b"a"), "data": valid_b64}),
            (_make_envelope(), {**_make_eof(1, b"a"), "status": {"level": 500}}),
            (_make_envelope(), {"generation": "2026-09-22T08:00:00Z", "family": "bacnet", "event_no": -2}),
            (_make_envelope(), {**_make_eof(1, b"a"), "sha256": valid_sha.upper()}),
            (_make_envelope(), _make_abort(level=499)),
            (_make_envelope(), _make_abort(level=True)),
            (_make_envelope(), _make_abort(message="bad\x00msg")),
        ]
        for env, payload in bad_cases:
            with self.assertRaises(UploadIntegrityError, msg=f"Should reject {env} / {payload}"):
                validate_upload_frame(env, payload)

    def test_accepts_max_chunks_boundary_eof_and_strips_nul_in_db_adapter(self):
        # N == max_chunks (100_000) -> EOF is -(max_chunks + 1) == -100_001
        frame = validate_upload_frame(
            _make_envelope(),
            _make_eof(100_000, b"payload"),
            max_chunks=100_000,
        )
        self.assertEqual(frame.event_no, -100_001)

        # max_chunks cap at 99_999_999 (8-digit staging filename & Postgres INTEGER bound)
        validate_upload_frame(_make_envelope(), _make_chunk(1, b"a"), max_chunks=99_999_999)
        with self.assertRaises(ValueError):
            validate_upload_frame(_make_envelope(), _make_chunk(1, b"a"), max_chunks=100_000_000)
        with self.assertRaises(ValueError):
            UploadIngestHandler(gcs_bucket="b", max_chunks=100_000_000)
        with self.assertRaises(ValueError):
            UploadFinalizer(gcs_bucket="b", max_chunks=100_000_000)

        pg = MagicMock()
        ident = UploadIdentity("ZZ-TRI-FECTA", "GAT-1", "discovery", "scan", "2026-09-22T08:00:00Z")
        record_pcap_capture(
            pg,
            ident,
            family="bacnet\x00",
            status="FAILED",
            error_message="oops\x00bad",
        )
        params = pg.execute_sql.call_args[0][1]
        self.assertEqual(params[4], "bacnet")
        self.assertEqual(params[10], "oopsbad")

    def test_accepts_generic_subfolder_without_family(self):
        frame = validate_upload_frame(
            _make_envelope(sub_folder="diagnostics", sub_set_key="log_bundle"),
            _make_chunk(1, b"hello", family=None),
        )
        self.assertEqual(frame.identity.sub_folder, "diagnostics")
        self.assertIsNone(frame.family)


class Stage1GCSIngestTests(unittest.TestCase):
    """Tests Stage 1 stateless 1-PUT/chunk GCS ingest and 412 conflict handling."""

    def setUp(self):
        self.bucket = FakeBucket("my-bucket")
        self.client = FakeGCSClient(self.bucket)
        self.handler = UploadIngestHandler(gcs_bucket="my-bucket", gcs_client=self.client)

    def test_hot_path_is_single_put_zero_reads_zero_lists(self):
        env = _make_envelope()
        res1 = self.handler.handle_upload(env, _make_chunk(1, b"chunk-1"))
        res2 = self.handler.handle_upload(env, _make_eof(1, b"chunk-1"))

        self.assertEqual(res1["status"], "staged")
        self.assertEqual(res2["status"], "staged")
        self.assertEqual(self.bucket.stats["puts"], 2)
        self.assertEqual(self.bucket.stats["reads"], 0)
        self.assertEqual(self.bucket.stats["lists"], 0)
        self.assertEqual(self.bucket.stats["exists"], 0)

    def test_duplicate_412_idempotent_vs_conflict(self):
        env = _make_envelope()
        self.handler.handle_upload(env, _make_chunk(1, b"same-bytes"))
        dup = self.handler.handle_upload(env, _make_chunk(1, b"same-bytes"))
        self.assertEqual(dup["status"], "duplicate")

        with self.assertRaises(UploadIntegrityError):
            self.handler.handle_upload(env, _make_chunk(1, b"DIFFERENT"))

        self.handler.handle_upload(env, _make_eof(1, b"same-bytes"))
        dup_eof = self.handler.handle_upload(env, _make_eof(1, b"same-bytes"))
        self.assertEqual(dup_eof["status"], "duplicate")

        with self.assertRaises(UploadIntegrityError):
            self.handler.handle_upload(env, _make_eof(2, b"same-bytes"))

        self.handler.handle_upload(env, _make_abort(event_no=-2))
        dup_abort = self.handler.handle_upload(env, _make_abort(event_no=-2))
        self.assertEqual(dup_abort["status"], "duplicate")

        with self.assertRaises(UploadIntegrityError):
            self.handler.handle_upload(env, _make_abort(event_no=-3, message="Other"))

    def test_412_followed_by_404_when_final_object_exists(self):
        env = _make_envelope()
        final_name = build_final_object_name(
            "",
            sub_folder="discovery",
            site="ZZ-TRI-FECTA",
            device_id="GAT-1",
            sub_set_key="bacnet_trace",
            generation="2026-09-22T08:00:00Z",
        )
        self.bucket.objects[final_name] = b"done"

        orig_blob = self.bucket.blob

        def _racy_blob(name):
            blob = orig_blob(name)
            if name.endswith("00000001.bin"):
                blob.upload_from_string = MagicMock(side_effect=FakePreconditionFailed("412"))
                blob.download_as_bytes = MagicMock(side_effect=FakeNotFound("404"))
            return blob

        with patch.object(self.bucket, "blob", side_effect=_racy_blob):
            res = self.handler.handle_upload(env, _make_chunk(1, b"late"))
        self.assertEqual(res["status"], "already_completed")


class Stage2FinalizerTests(unittest.TestCase):
    """Tests Stage 2 decoupled GCS finalizer, compose/stream, batch cleanup, and sweep."""

    def setUp(self):
        self.bucket = FakeBucket("my-bucket")
        self.client = FakeGCSClient(self.bucket)
        self.pg = MagicMock()
        self.ingest = UploadIngestHandler(gcs_bucket="my-bucket", gcs_client=self.client)
        self.finalizer = UploadFinalizer(
            gcs_bucket="my-bucket", gcs_client=self.client, postgres_manager=self.pg
        )

    def _staging_prefix(self, sub_folder="discovery", key="bacnet_trace", gen="2026-09-22T08:00:00Z"):
        return build_staging_prefix(
            "",
            sub_folder=sub_folder,
            site="ZZ-TRI-FECTA",
            device_id="GAT-1",
            sub_set_key=key,
            generation=gen,
        )

    def test_happy_path_hierarchical_compose_and_rewrite_token_loop(self):
        env = _make_envelope()
        chunks = [f"chunk-{i:04d}-".encode("ascii") for i in range(1, 41)]
        full = b"".join(chunks)
        for i, data in enumerate(chunks, start=1):
            self.ingest.handle_upload(env, _make_chunk(i, data))
        self.ingest.handle_upload(env, _make_eof(len(chunks), full))

        self.bucket.rewrite_tokens_remaining = 2
        prefix = self._staging_prefix()
        res = self.finalizer.finalize_notification(f"{prefix}/_eof.json", bucket_name="my-bucket")

        self.assertEqual(res["status"], "COMPLETED")
        self.assertEqual(res["byte_size"], len(full))
        self.assertEqual(res["chunk_count"], 40)
        self.assertGreaterEqual(self.bucket.stats["composes"], 2)
        self.assertTrue(all(m == 0 for m in self.bucket.compose_if_gen_matches))
        self.assertEqual(self.bucket.stats["rewrites"], 3)

        final_name = build_final_object_name(
            "",
            sub_folder="discovery",
            site="ZZ-TRI-FECTA",
            device_id="GAT-1",
            sub_set_key="bacnet_trace",
            generation="2026-09-22T08:00:00Z",
        )
        self.assertTrue(final_name.endswith(".pcap"))
        self.assertEqual(self.bucket.objects[final_name], full)
        self.assertEqual(self.bucket.content_types[final_name], "application/vnd.tcpdump.pcap")
        # Staging cleaned up
        self.assertEqual(
            [k for k in self.bucket.objects if k.startswith(prefix)], []
        )
        # PCAP metadata adapter called with terminal-state upsert guard
        self.pg.execute_sql.assert_called_once()
        sql, params = self.pg.execute_sql.call_args[0]
        self.assertIn("ON CONFLICT (site, device_id, scan, generation)", sql)
        self.assertIn("NOT IN ('COMPLETED', 'ABORTED', 'FAILED')", sql)
        self.assertEqual(params[5], "COMPLETED")

    def test_generic_subfolder_uses_bin_extension_and_skips_pcap_table(self):
        env = _make_envelope(sub_folder="diagnostics", sub_set_key="sys_dump")
        self.ingest.handle_upload(env, _make_chunk(1, b"payload", family=None))
        self.ingest.handle_upload(env, _make_eof(1, b"payload", family=None))

        prefix = self._staging_prefix(sub_folder="diagnostics", key="sys_dump")
        res = self.finalizer.finalize_staging_prefix(prefix)
        self.assertEqual(res["status"], "COMPLETED")
        self.assertTrue(res["gcs_uri"].endswith(".bin"))
        final_name = build_final_object_name(
            "",
            sub_folder="diagnostics",
            site="ZZ-TRI-FECTA",
            device_id="GAT-1",
            sub_set_key="sys_dump",
            generation="2026-09-22T08:00:00Z",
        )
        self.assertEqual(self.bucket.content_types[final_name], "application/octet-stream")
        self.pg.execute_sql.assert_not_called()

    def test_zero_chunk_empty_upload(self):
        env = _make_envelope()
        self.ingest.handle_upload(env, _make_eof(0, b""))
        prefix = self._staging_prefix()
        res = self.finalizer.finalize_staging_prefix(prefix)
        self.assertEqual(res["status"], "COMPLETED")
        self.assertEqual(res["byte_size"], 0)
        final_name = build_final_object_name(
            "",
            sub_folder="discovery",
            site="ZZ-TRI-FECTA",
            device_id="GAT-1",
            sub_set_key="bacnet_trace",
            generation="2026-09-22T08:00:00Z",
        )
        self.assertEqual(self.bucket.objects[final_name], b"")

    def test_early_eof_raises_retryable_incomplete_and_preserves_staging(self):
        env = _make_envelope()
        self.ingest.handle_upload(env, _make_chunk(1, b"part1"))
        self.ingest.handle_upload(env, _make_eof(2, b"part1part2"))

        prefix = self._staging_prefix()
        with self.assertRaises(IncompleteUploadError):
            self.finalizer.finalize_staging_prefix(prefix)
        # Staging preserved and DB not marked FAILED
        self.assertIn(f"{prefix}/_eof.json", self.bucket.objects)
        self.assertIn(f"{prefix}/chunks/00000001.bin", self.bucket.objects)
        self.pg.execute_sql.assert_not_called()

        # Missing chunk arrives -> retry succeeds!
        self.ingest.handle_upload(env, _make_chunk(2, b"part2"))
        res = self.finalizer.finalize_staging_prefix(prefix)
        self.assertEqual(res["status"], "COMPLETED")

    def test_abort_and_eof_conflict_marks_failed_and_cleans_staging(self):
        env = _make_envelope()
        self.ingest.handle_upload(env, _make_chunk(1, b"data"))
        self.ingest.handle_upload(env, _make_eof(1, b"data"))
        self.ingest.handle_upload(env, _make_abort(event_no=-2))

        prefix = self._staging_prefix()
        with self.assertRaises(UploadIntegrityError):
            self.finalizer.finalize_staging_prefix(prefix)
        self.assertEqual([k for k in self.bucket.objects if k.startswith(prefix)], [])
        self.assertEqual(self.pg.execute_sql.call_args[0][1][5], "FAILED")

    def test_abort_only_records_aborted_and_cleans_staging(self):
        env = _make_envelope()
        self.ingest.handle_upload(env, _make_chunk(1, b"data"))
        self.ingest.handle_upload(env, _make_abort(event_no=-2, message="eth0 down"))

        prefix = self._staging_prefix()
        res = self.finalizer.finalize_notification(f"{prefix}/_abort.json")
        self.assertEqual(res["status"], "ABORTED")
        self.assertEqual([k for k in self.bucket.objects if k.startswith(prefix)], [])
        self.assertEqual(self.pg.execute_sql.call_args[0][1][5], "ABORTED")

        # Explicit null message in _abort.json renders as "Aborted" (not "None")
        self.pg.reset_mock()
        env_null = _make_envelope(sub_set_key="scan_null_msg")
        self.ingest.handle_upload(env_null, _make_abort(event_no=-1, message=None))
        prefix_null = self._staging_prefix(key="scan_null_msg")
        res_null = self.finalizer.finalize_staging_prefix(prefix_null)
        self.assertEqual(res_null["status"], "ABORTED")
        self.assertEqual(self.pg.execute_sql.call_args[0][1][10], "Aborted")

    def test_sha256_mismatch_cleans_temps_and_staging(self):
        env = _make_envelope()
        self.ingest.handle_upload(env, _make_chunk(1, b"part1"))
        self.ingest.handle_upload(env, _make_chunk(2, b"part2"))
        self.ingest.handle_upload(env, _make_eof(2, b"wrong-content"))

        prefix = self._staging_prefix()
        with self.assertRaises(UploadIntegrityError):
            self.finalizer.finalize_staging_prefix(prefix)
        self.assertEqual([k for k in self.bucket.objects if k.startswith(prefix)], [])
        self.assertEqual(self.pg.execute_sql.call_args[0][1][5], "FAILED")

    def test_partial_compose_error_cleans_temp_blobs_but_keeps_chunks(self):
        env = _make_envelope()
        chunks = [b"x"] * 40
        for i, data in enumerate(chunks, start=1):
            self.ingest.handle_upload(env, _make_chunk(i, data))
        self.ingest.handle_upload(env, _make_eof(40, b"".join(chunks)))

        self.bucket.fail_compose_on_call = 2
        prefix = self._staging_prefix()
        with self.assertRaises(RuntimeError):
            self.finalizer.finalize_staging_prefix(prefix)
        # Temp blobs cleaned up, chunks + _eof preserved for retry
        self.assertEqual(
            [k for k in self.bucket.objects if "/_tmp/" in k], []
        )
        self.assertIn(f"{prefix}/_eof.json", self.bucket.objects)
        self.assertIn(f"{prefix}/chunks/00000001.bin", self.bucket.objects)

    def test_over_1024_chunks_uses_streaming_flatten_and_batch_cleanup(self):
        env = _make_envelope()
        num_chunks = 1026
        prefix = self._staging_prefix()
        hasher = hashlib.sha256()
        for i in range(1, num_chunks + 1):
            data = f"{i:04d}".encode("ascii")
            hasher.update(data)
            self.bucket.objects[f"{prefix}/chunks/{i:08d}.bin"] = data
        self.bucket.objects[f"{prefix}/_eof.json"] = json.dumps(
            {
                "device_id": "GAT-1",
                "event_no": -(num_chunks + 1),
                "expected_chunks": num_chunks,
                "family": "bacnet",
                "generation": "2026-09-22T08:00:00Z",
                "sha256": hasher.hexdigest(),
                "site": "ZZ-TRI-FECTA",
                "sub_folder": "discovery",
                "sub_set_key": "bacnet_trace",
            }
        ).encode("utf-8")

        res = self.finalizer.finalize_staging_prefix(prefix)
        self.assertEqual(res["status"], "COMPLETED")
        self.assertEqual(res["chunk_count"], num_chunks)
        self.assertEqual(self.bucket.stats["composes"], 0)
        self.assertEqual(self.bucket.stats["open_wb"], 1)
        self.assertEqual(self.bucket.open_wb_chunk_sizes, [STREAM_CHUNK_SIZE])
        # Small chunks (size <= 4 MiB) use download_as_bytes() directly (1 RPC, no open("rb"))
        self.assertEqual(self.bucket.stats["open_rb"], 0)
        self.assertGreaterEqual(self.bucket.stats["reads"], num_chunks)
        # Batch cleanup in 100-object batches with raise_exception=False
        self.assertGreaterEqual(self.bucket.stats["batches"], 11)
        self.assertTrue(all(flag is False for flag in self.client.batch_raise_flags))
        self.assertTrue(all(size <= 100 for size in self.client.batch_sizes))
        self.assertEqual([k for k in self.bucket.objects if k.startswith(prefix)], [])

    def test_minimal_fake_client_without_batch_cleans_up_staging(self):
        minimal_client = MinimalFakeGCSClient(self.bucket)
        ingest = UploadIngestHandler(gcs_bucket="my-bucket", gcs_client=minimal_client)
        finalizer = UploadFinalizer(gcs_bucket="my-bucket", gcs_client=minimal_client)

        env = _make_envelope()
        ingest.handle_upload(env, _make_chunk(1, b"abc"))
        ingest.handle_upload(env, _make_eof(1, b"abc"))
        prefix = self._staging_prefix()
        res = finalizer.finalize_staging_prefix(prefix)
        self.assertEqual(res["status"], "COMPLETED")
        self.assertEqual([k for k in self.bucket.objects if k.startswith(prefix)], [])

    def test_already_finalized_crash_recovery_populates_byte_size_and_sanitizes_peek(self):
        prefix = self._staging_prefix()
        final_name = build_final_object_name(
            "",
            sub_folder="discovery",
            site="ZZ-TRI-FECTA",
            device_id="GAT-1",
            sub_set_key="bacnet_trace",
            generation="2026-09-22T08:00:00Z",
        )
        self.bucket.objects[final_name] = b"abcdef"
        # Corrupt eof_peek with bad family, bad sha256, bool expected_chunks
        self.bucket.objects[f"{prefix}/_eof.json"] = json.dumps(
            {
                "family": "BAD\x00FAMILY",
                "sha256": "not-hex",
                "expected_chunks": True,
            }
        ).encode("utf-8")

        res = self.finalizer.finalize_staging_prefix(prefix)
        self.assertEqual(res["status"], "COMPLETED")
        self.assertTrue(res.get("already_existed"))
        self.assertEqual([k for k in self.bucket.objects if k.startswith(prefix)], [])
        params = self.pg.execute_sql.call_args[0][1]
        self.assertIsNone(params[4])  # invalid family substituted with None
        self.assertIsNone(params[7])  # invalid sha256 substituted with None
        self.assertEqual(params[8], 6)  # byte_size populated from get_blob().size
        self.assertIsNone(params[9])  # bool expected_chunks substituted with None

    def test_incomplete_grace_window_fails_and_cleans_after_timeout(self):
        env = _make_envelope()
        self.ingest.handle_upload(env, _make_chunk(1, b"part1"))
        self.ingest.handle_upload(env, _make_eof(2, b"part1part2"))
        prefix = self._staging_prefix()

        # Within grace window -> retryable IncompleteUploadError
        self.bucket.timestamps[f"{prefix}/_eof.json"] = datetime.now(timezone.utc) - timedelta(
            seconds=10
        )
        with self.assertRaises(IncompleteUploadError):
            self.finalizer.finalize_staging_prefix(prefix)
        self.assertIn(f"{prefix}/_eof.json", self.bucket.objects)

        # Past grace window -> permanent UploadIntegrityError, FAILED recorded, staging cleaned
        self.bucket.timestamps[f"{prefix}/_eof.json"] = datetime.now(timezone.utc) - timedelta(
            seconds=600
        )
        with self.assertRaises(UploadIntegrityError):
            self.finalizer.finalize_staging_prefix(prefix)
        self.assertEqual([k for k in self.bucket.objects if k.startswith(prefix)], [])
        self.assertEqual(self.pg.execute_sql.call_args[0][1][5], "FAILED")

    def test_corrupt_family_in_staged_marker_fails_cleanly(self):
        prefix = self._staging_prefix()
        self.bucket.objects[f"{prefix}/_eof.json"] = json.dumps(
            {
                "site": "ZZ-TRI-FECTA",
                "device_id": "GAT-1",
                "sub_folder": "discovery",
                "sub_set_key": "bacnet_trace",
                "generation": "2026-09-22T08:00:00Z",
                "family": "INVALID_UPPER\x00",
                "expected_chunks": 0,
                "sha256": hashlib.sha256(b"").hexdigest(),
            }
        ).encode("utf-8")
        with self.assertRaises(UploadIntegrityError):
            self.finalizer.finalize_staging_prefix(prefix)
        self.assertEqual([k for k in self.bucket.objects if k.startswith(prefix)], [])
        params = self.pg.execute_sql.call_args[0][1]
        self.assertIsNone(params[4])
        self.assertEqual(params[5], "FAILED")

    def test_sweep_uses_match_glob_and_lazy_client_init_is_threadsafe(self):
        summary = self.finalizer.sweep()
        self.assertEqual(summary["completed"], 0)
        self.assertIn("**/{_eof,_abort}.json", self.client.list_match_globs)

        # Minimal client without match_glob kwarg still works via TypeError fallback
        min_fin = UploadFinalizer(
            gcs_bucket="my-bucket", gcs_client=MinimalFakeGCSClient(self.bucket)
        )
        self.assertEqual(min_fin.sweep()["completed"], 0)

        # Double-checked locking initializes storage.Client() only once across threads
        created = []

        def _make_client():
            created.append(1)
            return self.client

        fake_storage = MagicMock()
        fake_storage.Client.side_effect = _make_client
        lazy_fin = UploadFinalizer(gcs_bucket="my-bucket")
        lazy_ing = UploadIngestHandler(gcs_bucket="my-bucket")
        with patch.dict(sys.modules, {"google.cloud": MagicMock(storage=fake_storage)}):
            threads = [
                threading.Thread(target=lazy_fin._get_client_and_bucket) for _ in range(8)
            ] + [threading.Thread(target=lazy_ing._get_gcs_bucket) for _ in range(8)]
            for t in threads:
                t.start()
            for t in threads:
                t.join()
        self.assertEqual(len(created), 2)  # exactly 1 for finalizer + 1 for ingest

    def test_notification_filtering_and_cli_sweep(self):
        self.assertEqual(
            self.finalizer.finalize_notification("staging/discovery/S/D/k/g/chunks/00000001.bin")[
                "status"
            ],
            "IGNORED",
        )
        self.assertEqual(
            self.finalizer.finalize_notification(
                "staging/discovery/S/D/k/g/_eof.json", bucket_name="other-bucket"
            )["status"],
            "IGNORED",
        )
        self.assertIsNone(parse_staging_marker_object("uploads/discovery/S/D/k/g.pcap"))

        # Stage 1 completed, 1 aborted, 1 incomplete, 1 corrupt (conflict)
        e1 = _make_envelope(sub_set_key="s_ok")
        self.ingest.handle_upload(e1, _make_chunk(1, b"ok"))
        self.ingest.handle_upload(e1, _make_eof(1, b"ok"))

        e2 = _make_envelope(sub_set_key="s_abort")
        self.ingest.handle_upload(e2, _make_abort(event_no=-1))

        e3 = _make_envelope(sub_set_key="s_inc")
        self.ingest.handle_upload(e3, _make_eof(2, b"missing"))

        e4 = _make_envelope(sub_set_key="s_conflict")
        self.ingest.handle_upload(e4, _make_eof(0, b""))
        self.ingest.handle_upload(e4, _make_abort(event_no=-1))

        summary = self.finalizer.sweep()
        self.assertEqual(
            summary,
            {
                "completed": 1,
                "aborted": 1,
                "incomplete": 1,
                "failed": 1,
                "noop": 0,
                "errors": 0,
            },
        )

    def test_sweep_isolates_transient_prefix_errors_and_rejects_nonfinite_grace(self):
        with self.assertRaises(ValueError):
            UploadFinalizer(gcs_bucket="my-bucket", incomplete_grace_sec=float("nan"))
        with self.assertRaises(ValueError):
            UploadFinalizer(gcs_bucket="my-bucket", incomplete_grace_sec=float("inf"))

        e1 = _make_envelope(sub_set_key="s_boom")
        self.ingest.handle_upload(e1, _make_chunk(1, b"a"))
        self.ingest.handle_upload(e1, _make_eof(1, b"a"))
        e2 = _make_envelope(sub_set_key="s_good")
        self.ingest.handle_upload(e2, _make_chunk(1, b"b"))
        self.ingest.handle_upload(e2, _make_eof(1, b"b"))

        orig_finalize = self.finalizer.finalize_staging_prefix

        def _flaky(prefix):
            if "s_boom" in prefix:
                raise RuntimeError("transient 503")
            return orig_finalize(prefix)

        with patch.object(self.finalizer, "finalize_staging_prefix", side_effect=_flaky):
            summary = self.finalizer.sweep()
        self.assertEqual(summary["errors"], 1)
        self.assertEqual(summary["completed"], 1)


class LocalArchiveTests(unittest.TestCase):
    """Tests bounded local archive reassembly, caps, traversal, and error preservation."""

    def test_out_of_order_reassembly_and_late_drop(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            pg = MagicMock()
            handler = UploadIngestHandler(archive_dir=tmpdir, postgres_manager=pg)
            env = _make_envelope()
            full = b"hello-world"
            # Chunk 2, then EOF, then Chunk 1 -> completes on Chunk 1
            r1 = handler.handle_upload(env, _make_chunk(2, b"world"))
            r2 = handler.handle_upload(env, _make_eof(2, full))
            r3 = handler.handle_upload(env, _make_chunk(1, b"hello-"))
            self.assertEqual(r1["status"], "buffered")
            self.assertEqual(r2["status"], "buffered")
            self.assertEqual(r3["status"], "COMPLETED")
            with open(r3["path"], "rb") as f:
                self.assertEqual(f.read(), full)
            pg.execute_sql.assert_called_once()

            # Late stray frame dropped cleanly
            late = handler.handle_upload(env, _make_chunk(1, b"hello-"))
            self.assertEqual(late["status"], "dropped_late")

    def test_buffer_and_session_limits_distinguish_backpressure_vs_integrity(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            pg = MagicMock()
            handler = UploadIngestHandler(
                archive_dir=tmpdir,
                postgres_manager=pg,
                max_local_buffer_bytes=10,
                max_active_sessions=1,
            )
            e1 = _make_envelope(sub_set_key="scan_a")
            e2 = _make_envelope(sub_set_key="scan_b")
            handler.handle_upload(e1, _make_chunk(1, b"123456"))
            # Session cap exceeded -> retryable UploadBackpressureError (not UploadIntegrityError)
            with self.assertRaises(UploadBackpressureError):
                handler.handle_upload(e2, _make_chunk(1, b"a"))
            self.assertNotIsInstance(UploadBackpressureError("x"), UploadIntegrityError)
            # Single session itself exceeds max_local_buffer_bytes -> permanent UploadIntegrityError
            # routed through _fail_local_io (records FAILED in Postgres)
            with self.assertRaises(UploadIntegrityError):
                handler.handle_upload(e1, _make_chunk(2, b"78901"))
            self.assertEqual(pg.execute_sql.call_args[0][1][5], "FAILED")

            # Out-of-order EOF (total_bytes == 0) is NOT deleted when global backpressure hits
            handler2 = UploadIngestHandler(
                archive_dir=tmpdir, max_local_buffer_bytes=10, max_active_sessions=2
            )
            ea = _make_envelope(sub_set_key="scan_a")
            eb = _make_envelope(sub_set_key="scan_b")
            handler2.handle_upload(ea, _make_chunk(1, b"12345678"))  # 8 bytes
            handler2.handle_upload(eb, _make_eof(1, b"abcd"))  # 0 bytes buffered, EOF stored
            with self.assertRaises(UploadBackpressureError):
                handler2.handle_upload(eb, _make_chunk(1, b"abcd"))
            # Session eb still exists with its EOF intact!
            self.assertEqual(len(handler2._sessions), 2)
            # Free ea via abort -> eb now completes on chunk 1 retry!
            handler2.handle_upload(ea, _make_abort(event_no=-2))
            res = handler2.handle_upload(eb, _make_chunk(1, b"abcd"))
            self.assertEqual(res["status"], "COMPLETED")

    def test_abort_after_eof_and_local_integrity_failures_record_failed_in_db(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            pg = MagicMock()
            handler = UploadIngestHandler(archive_dir=tmpdir, postgres_manager=pg)
            e1 = _make_envelope(sub_set_key="scan_abort_after_eof")
            handler.handle_upload(e1, _make_eof(2, b"part1part2"))
            with self.assertRaises(UploadIntegrityError):
                handler.handle_upload(e1, _make_abort(event_no=-2))
            self.assertEqual(pg.execute_sql.call_args[0][1][5], "FAILED")

            # Conflicting family also records FAILED via _fail_local_io
            pg.reset_mock()
            e2 = _make_envelope(sub_set_key="scan_bad_fam")
            handler.handle_upload(e2, _make_chunk(1, b"a", family="bacnet"))
            with self.assertRaises(UploadIntegrityError):
                handler.handle_upload(e2, _make_chunk(2, b"b", family="ipv4"))
            self.assertEqual(pg.execute_sql.call_args[0][1][5], "FAILED")

            # Explicit null abort message in local mode renders as "Aborted" (not "None")
            pg.reset_mock()
            e3 = _make_envelope(sub_set_key="scan_null_abort")
            res_abort = handler.handle_upload(e3, _make_abort(event_no=-1, message=None))
            self.assertEqual(res_abort["status"], "ABORTED")
            self.assertEqual(pg.execute_sql.call_args[0][1][10], "Aborted")

    def test_transient_fs_and_db_errors_preserve_session_for_retry(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            pg = MagicMock()
            handler = UploadIngestHandler(archive_dir=tmpdir, postgres_manager=pg)
            env = _make_envelope()
            handler.handle_upload(env, _make_chunk(1, b"abc"))

            # Inject transient OSError on os.replace
            with patch("butler.src.handlers.upload_ingest.os.replace", side_effect=OSError("disk full")):
                with self.assertRaises(OSError):
                    handler.handle_upload(env, _make_eof(1, b"abc"))

            # Inject transient DB error on retry -> session still preserved
            pg.execute_sql.side_effect = RuntimeError("db unavailable")
            with self.assertRaises(RuntimeError):
                handler.handle_upload(env, _make_eof(1, b"abc"))

            # Clear transient DB error -> retry completes cleanly!
            pg.execute_sql.side_effect = None
            res = handler.handle_upload(env, _make_eof(1, b"abc"))
            self.assertEqual(res["status"], "COMPLETED")
            with open(res["path"], "rb") as f:
                self.assertEqual(f.read(), b"abc")

    def test_out_of_order_final_chunk_transient_error_retries_instead_of_duplicate(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            pg = MagicMock()
            handler = UploadIngestHandler(archive_dir=tmpdir, postgres_manager=pg)
            env = _make_envelope()
            full = b"part1part2"
            # Chunk 1 and EOF arrive BEFORE missing Chunk 2
            handler.handle_upload(env, _make_chunk(1, b"part1"))
            handler.handle_upload(env, _make_eof(2, full))

            # Final Chunk 2 hits transient OSError on os.replace
            with patch(
                "butler.src.handlers.upload_ingest.os.replace", side_effect=OSError("io err")
            ):
                with self.assertRaises(OSError):
                    handler.handle_upload(env, _make_chunk(2, b"part2"))

            # Redelivery of Chunk 2 hits transient DB error
            pg.execute_sql.side_effect = RuntimeError("db err")
            with self.assertRaises(RuntimeError):
                handler.handle_upload(env, _make_chunk(2, b"part2"))

            # Next redelivery of Chunk 2 must finalize (NOT return duplicate!)
            pg.execute_sql.side_effect = None
            res = handler.handle_upload(env, _make_chunk(2, b"part2"))
            self.assertEqual(res["status"], "COMPLETED")
            with open(res["path"], "rb") as f:
                self.assertEqual(f.read(), full)

    def test_sha256_mismatch_records_db_before_dropping_session(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            pg = MagicMock()
            pg.execute_sql.side_effect = RuntimeError("db down")
            handler = UploadIngestHandler(archive_dir=tmpdir, postgres_manager=pg)
            env = _make_envelope()
            handler.handle_upload(env, _make_chunk(1, b"actual"))
            with self.assertRaises(RuntimeError):
                handler.handle_upload(env, _make_eof(1, b"wrong"))
            # Session preserved because FAILED DB write failed transiently
            self.assertEqual(len(handler._sessions), 1)
            self.assertEqual(len(handler._terminal_sessions), 0)

            pg.execute_sql.side_effect = None
            with self.assertRaises(UploadIntegrityError):
                handler.handle_upload(env, _make_eof(1, b"wrong"))
            self.assertEqual(len(handler._sessions), 0)
            self.assertEqual(len(handler._terminal_sessions), 1)

    def test_idle_session_ttl_and_innocent_session_not_blacklisted_and_lock_released(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            now_val = [100.0]
            with patch("butler.src.handlers.upload_ingest.time.monotonic", side_effect=lambda: now_val[0]):
                handler = UploadIngestHandler(
                    archive_dir=tmpdir,
                    max_local_buffer_bytes=10,
                    max_active_sessions=2,
                    session_ttl_sec=60.0,
                )
                e1 = _make_envelope(sub_set_key="scan_a")
                e2 = _make_envelope(sub_set_key="scan_b")
                handler.handle_upload(e1, _make_chunk(1, b"12345678"))  # 8 bytes

                # Session B hits global buffer cap held by Session A -> retryable backpressure
                with self.assertRaises(UploadBackpressureError):
                    handler.handle_upload(e2, _make_chunk(1, b"abcd"))
                self.assertEqual(len(handler._terminal_sessions), 0)

                # Advance clock past TTL -> Session A reaped, Session B now succeeds!
                now_val[0] = 200.0
                res = handler.handle_upload(e2, _make_chunk(1, b"abcd"))
                self.assertEqual(res["status"], "buffered")

            # Verify self._lock is released during disk/DB I/O so unrelated session progresses
            entered_db = threading.Event()
            release_db = threading.Event()

            def _slow_sql(*args, **kwargs):
                del args, kwargs
                entered_db.set()
                release_db.wait(timeout=5)

            pg = MagicMock()
            pg.execute_sql.side_effect = _slow_sql
            concurrent_handler = UploadIngestHandler(archive_dir=tmpdir, postgres_manager=pg)
            ea = _make_envelope(sub_set_key="slow_scan")
            eb = _make_envelope(sub_set_key="fast_scan")
            concurrent_handler.handle_upload(ea, _make_chunk(1, b"aaa"))

            fin_result = {}

            def _run_slow_eof():
                fin_result["res"] = concurrent_handler.handle_upload(ea, _make_eof(1, b"aaa"))

            t = threading.Thread(target=_run_slow_eof)
            t.start()
            self.assertTrue(entered_db.wait(timeout=5))
            # While Thread 1 is blocked inside record_pcap_capture, Session B ingests immediately!
            fast_res = concurrent_handler.handle_upload(eb, _make_chunk(1, b"bbb"))
            self.assertEqual(fast_res["status"], "buffered")
            release_db.set()
            t.join(timeout=5)
            self.assertEqual(fin_result["res"]["status"], "COMPLETED")


class UploadWorkerAndDispatcherTests(unittest.TestCase):
    """Tests Pub/Sub worker lifecycle, ACK/NACK semantics, and MessageDispatcher routing."""

    def test_subscription_path_validated_before_get_subscriber(self):
        handler = UploadIngestHandler(gcs_bucket="b", gcs_client=FakeGCSClient(FakeBucket("b")))
        worker = UploadPubSubWorker(subscription="bad/sub/path", mode="ingest", handler=handler)
        with patch.object(worker, "_get_subscriber") as mock_get:
            with self.assertRaises(ValueError):
                worker.run()
            mock_get.assert_not_called()

        self.assertEqual(
            resolve_subscription_path("my-sub", "my-proj"),
            "projects/my-proj/subscriptions/my-sub",
        )
        self.assertEqual(
            resolve_subscription_path("projects/p/subscriptions/s"),
            "projects/p/subscriptions/s",
        )

    def test_subscriber_closed_in_finally(self):
        handler = UploadIngestHandler(gcs_bucket="b", gcs_client=FakeGCSClient(FakeBucket("b")))
        fake_sub = MagicMock()
        fake_future = MagicMock()
        fake_future.result.side_effect = [KeyboardInterrupt(), None]
        fake_sub.subscribe.return_value = fake_future

        worker = UploadPubSubWorker(
            subscription="projects/p/subscriptions/s",
            mode="ingest",
            handler=handler,
            subscriber=fake_sub,
        )
        worker.run()
        fake_future.cancel.assert_called_once()
        fake_sub.close.assert_called_once()
        # Bounded flow control passed to subscribe()
        fc = fake_sub.subscribe.call_args.kwargs.get("flow_control")
        self.assertIsNotNone(fc)
        self.assertEqual(fc.max_messages, DEFAULT_INGEST_MAX_MESSAGES)

        # Finalizer defaults to lower max_messages bound
        fin_worker = UploadPubSubWorker(
            subscription="projects/p/subscriptions/s",
            mode="finalizer",
            finalizer=UploadFinalizer(gcs_bucket="b", gcs_client=FakeGCSClient(FakeBucket("b"))),
        )
        self.assertEqual(fin_worker.max_messages, DEFAULT_FINALIZER_MAX_MESSAGES)

        # SIGTERM handler triggers stop() and restores previous handler in finally
        prev_handler = signal.getsignal(signal.SIGTERM)
        fake_sub_sig = MagicMock()
        fake_future_sig = MagicMock()

        calls = [0]

        def _trigger_sigterm(*args, **kwargs):
            del args, kwargs
            calls[0] += 1
            if calls[0] == 1:
                current_sig = signal.getsignal(signal.SIGTERM)
                current_sig(signal.SIGTERM, None)
                raise CancelledError()
            return None

        fake_future_sig.result.side_effect = _trigger_sigterm
        fake_sub_sig.subscribe.return_value = fake_future_sig
        worker_sig = UploadPubSubWorker(
            subscription="projects/p/subscriptions/s",
            mode="ingest",
            handler=handler,
            subscriber=fake_sub_sig,
        )
        worker_sig.run()
        self.assertGreaterEqual(fake_future_sig.cancel.call_count, 1)
        fake_sub_sig.close.assert_called_once()
        self.assertEqual(signal.getsignal(signal.SIGTERM), prev_handler)

        # SIGTERM arriving during subscriber.subscribe() startup cancels future immediately
        fake_sub_race = MagicMock()
        fake_future_race = MagicMock()
        fake_future_race.result.side_effect = [CancelledError(), None]

        def _subscribe_with_sigterm(*args, **kwargs):
            del args, kwargs
            signal.getsignal(signal.SIGTERM)(signal.SIGTERM, None)
            return fake_future_race

        fake_sub_race.subscribe.side_effect = _subscribe_with_sigterm
        worker_race = UploadPubSubWorker(
            subscription="projects/p/subscriptions/s",
            mode="ingest",
            handler=handler,
            subscriber=fake_sub_race,
        )
        with patch("butler.src.upload_worker.logger") as mock_worker_log:
            worker_race.run()
            # Ensure _on_sigterm did not emit a signal-unsafe "Received SIGTERM" log
            for call in mock_worker_log.info.call_args_list:
                self.assertNotIn("Received SIGTERM", str(call))
        self.assertGreaterEqual(fake_future_race.cancel.call_count, 1)
        fake_sub_race.close.assert_called_once()
        self.assertEqual(signal.getsignal(signal.SIGTERM), prev_handler)

        # Also closes subscriber when streaming pull fails with an exception
        fake_sub_err = MagicMock()
        fake_sub_err.subscribe.return_value.result.side_effect = RuntimeError("broken stream")
        worker_err = UploadPubSubWorker(
            subscription="projects/p/subscriptions/s",
            mode="ingest",
            handler=handler,
            subscriber=fake_sub_err,
        )
        with self.assertRaises(RuntimeError):
            worker_err.run()
        fake_sub_err.close.assert_called_once()

    def test_worker_ingest_and_finalizer_ack_nack_semantics(self):
        bucket = FakeBucket("my-bucket")
        client = FakeGCSClient(bucket)
        ingest_handler = UploadIngestHandler(gcs_bucket="my-bucket", gcs_client=client)
        finalizer = UploadFinalizer(gcs_bucket="my-bucket", gcs_client=client)

        ingest_worker = UploadPubSubWorker(
            subscription="projects/p/subscriptions/in", mode="ingest", handler=ingest_handler
        )
        # Valid chunk -> ACK
        msg_ok = MagicMock()
        msg_ok.attributes = {"topic": "/r/ZZ-TRI-FECTA/d/GAT-1/uploads/discovery/scan1"}
        msg_ok.data = json.dumps(_make_chunk(1, b"abc")).encode("utf-8")
        ingest_worker.handle_message(msg_ok)
        msg_ok.ack.assert_called_once()
        msg_ok.nack.assert_not_called()

        # Malformed payload (UploadIntegrityError) -> ACK (no poison loop!)
        msg_bad = MagicMock()
        msg_bad.attributes = {"topic": "/r/ZZ-TRI-FECTA/d/GAT-1/uploads/discovery/scan1"}
        msg_bad.data = json.dumps({"event_no": 0}).encode("utf-8")
        ingest_worker.handle_message(msg_bad)
        msg_bad.ack.assert_called_once()
        msg_bad.nack.assert_not_called()

        # Transient error -> NACK
        msg_err = MagicMock()
        msg_err.attributes = {"topic": "/r/ZZ-TRI-FECTA/d/GAT-1/uploads/discovery/scan1"}
        msg_err.data = json.dumps(_make_chunk(2, b"def")).encode("utf-8")
        with patch.object(ingest_handler, "handle_upload", side_effect=RuntimeError("503")):
            ingest_worker.handle_message(msg_err)
        msg_err.nack.assert_called_once()

        # UploadBackpressureError -> NACK (retryable, never silently ACKed!)
        msg_bp = MagicMock()
        msg_bp.attributes = {"topic": "/r/ZZ-TRI-FECTA/d/GAT-1/uploads/discovery/scan1"}
        msg_bp.data = json.dumps(_make_chunk(2, b"def")).encode("utf-8")
        with patch.object(
            ingest_handler, "handle_upload", side_effect=UploadBackpressureError("full")
        ):
            ingest_worker.handle_message(msg_bp)
        msg_bp.nack.assert_called_once()
        msg_bp.ack.assert_not_called()

        # Finalizer worker: early EOF -> IncompleteUploadError -> NACK
        ingest_handler.handle_upload(
            _make_envelope(sub_set_key="scan1"), _make_eof(2, b"abcdef")
        )
        prefix = build_staging_prefix(
            "",
            sub_folder="discovery",
            site="ZZ-TRI-FECTA",
            device_id="GAT-1",
            sub_set_key="scan1",
            generation="2026-09-22T08:00:00Z",
        )
        fin_worker = UploadPubSubWorker(
            subscription="projects/p/subscriptions/fin", mode="finalizer", finalizer=finalizer
        )
        msg_inc = MagicMock()
        msg_inc.attributes = {
            "eventType": "OBJECT_FINALIZE",
            "bucketId": "my-bucket",
            "objectId": f"{prefix}/_eof.json",
        }
        msg_inc.data = b""
        fin_worker.handle_message(msg_inc)
        msg_inc.nack.assert_called_once()
        msg_inc.ack.assert_not_called()

        # Non-finalize event -> ACK
        msg_del = MagicMock()
        msg_del.attributes = {
            "eventType": "OBJECT_DELETE",
            "bucketId": "my-bucket",
            "objectId": f"{prefix}/_eof.json",
        }
        fin_worker.handle_message(msg_del)
        msg_del.ack.assert_called_once()

        # Non-string objectId in GCS notification JSON body -> ACK (not NACK/AttributeError!)
        msg_bad_obj = MagicMock()
        msg_bad_obj.attributes = {"eventType": "OBJECT_FINALIZE", "bucketId": "my-bucket"}
        msg_bad_obj.data = json.dumps({"bucket": "my-bucket", "name": ["not-a-string"]}).encode("utf-8")
        fin_worker.handle_message(msg_bad_obj)
        msg_bad_obj.ack.assert_called_once()
        msg_bad_obj.nack.assert_not_called()

    def test_zanzara_mqtt_topic_attribute_and_unknown_placeholder_merging(self):
        bucket = FakeBucket("my-bucket")
        client = FakeGCSClient(bucket)
        ingest_handler = UploadIngestHandler(gcs_bucket="my-bucket", gcs_client=client)
        worker = UploadPubSubWorker(
            subscription="projects/p/subscriptions/in", mode="ingest", handler=ingest_handler
        )

        # Exact MqttToPubSubBridge attributes: mqttTopic (no 'topic', no 'subSetKey')
        msg_bridge = MagicMock()
        msg_bridge.attributes = {
            "mqttTopic": "/r/ZZ-TRI-FECTA/d/GAT-1/uploads/discovery/bacnet_trace",
            "deviceRegistryId": "ZZ-TRI-FECTA",
            "deviceId": "GAT-1",
            "subType": "uploads",
            "subFolder": "discovery",
        }
        msg_bridge.data = json.dumps(_make_chunk(1, b"bridge-bytes")).encode("utf-8")
        worker.handle_message(msg_bridge)
        msg_bridge.ack.assert_called_once()
        msg_bridge.nack.assert_not_called()
        expected_prefix = build_staging_prefix(
            "",
            sub_folder="discovery",
            site="ZZ-TRI-FECTA",
            device_id="GAT-1",
            sub_set_key="bacnet_trace",
            generation="2026-09-22T08:00:00Z",
        )
        self.assertEqual(bucket.objects[f"{expected_prefix}/chunks/00000001.bin"], b"bridge-bytes")

        # Bridge with 'unknown' placeholders & blank strings must NOT clobber parsed mqttTopic
        msg_unknown = MagicMock()
        msg_unknown.attributes = {
            "mqttTopic": "/r/REAL-REG/d/GAT-9/uploads/discovery/scan_x",
            "deviceRegistryId": "unknown",
            "deviceId": "unknown",
            "subSetKey": "",
            "subType": "",
        }
        msg_unknown.data = json.dumps(_make_chunk(1, b"u-bytes")).encode("utf-8")
        worker.handle_message(msg_unknown)
        msg_unknown.ack.assert_called_once()
        expected_u = build_staging_prefix(
            "",
            sub_folder="discovery",
            site="REAL-REG",
            device_id="GAT-9",
            sub_set_key="scan_x",
            generation="2026-09-22T08:00:00Z",
        )
        self.assertEqual(bucket.objects[f"{expected_u}/chunks/00000001.bin"], b"u-bytes")

        # Bridged /devices/<dev>/... with deviceRegistryId='unknown' falls back to 'default' site
        msg_legacy = MagicMock()
        msg_legacy.attributes = {
            "mqttTopic": "/devices/GAT-5/uploads/discovery/scan_leg",
            "deviceRegistryId": "unknown",
            "deviceId": "unknown",
        }
        msg_legacy.data = json.dumps(_make_chunk(1, b"leg-bytes")).encode("utf-8")
        worker.handle_message(msg_legacy)
        msg_legacy.ack.assert_called_once()
        expected_leg = build_staging_prefix(
            "",
            sub_folder="discovery",
            site="default",
            device_id="GAT-5",
            sub_set_key="scan_leg",
            generation="2026-09-22T08:00:00Z",
        )
        self.assertEqual(bucket.objects[f"{expected_leg}/chunks/00000001.bin"], b"leg-bytes")

        # Bare topic with deviceId='unknown' is rejected as permanent integrity error (ACKed, not staged)
        msg_bare_unknown = MagicMock()
        msg_bare_unknown.attributes = {
            "mqttTopic": "uploads/discovery/scan_bare",
            "deviceId": "unknown",
        }
        msg_bare_unknown.data = json.dumps(_make_chunk(1, b"nope")).encode("utf-8")
        worker.handle_message(msg_bare_unknown)
        msg_bare_unknown.ack.assert_called_once()
        self.assertFalse(any("scan_bare" in k for k in bucket.objects))

    def test_dispatcher_routes_uploads_before_discovery_and_skips_raw_fallback(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            pg = MagicMock()
            influx = MagicMock()
            upload_handler = UploadIngestHandler(archive_dir=tmpdir, postgres_manager=pg)
            dispatcher = MessageDispatcher(
                postgres_manager=pg,
                influx_manager=influx,
                always_save_raw=True,
                upload_handler=upload_handler,
            )
            env = _make_envelope()
            res = dispatcher.dispatch(env, _make_chunk(1, b"pcap-bytes"))
            self.assertEqual(res["target"], "local")
            self.assertEqual(res["status"], "buffered")
            # Neither udmi_discovery nor udmi_messages was written!
            pg.insert_row.assert_not_called()


class ButlerCLIFlagValidationTests(unittest.TestCase):
    """Tests butler/bin/butler flag parsing, mode isolation, and logging setup."""

    @classmethod
    def setUpClass(cls):
        cls.cli = _load_butler_cli_module()

    def test_upload_modes_excluded_from_mapping_detection(self):
        self.assertFalse(
            self.cli._is_mapping_command(
                ["--upload-only", "--subscription", "map", "--gcs-bucket", "discover"]
            )
        )
        self.assertFalse(
            self.cli._is_mapping_command(
                ["--upload-finalizer", "--subscription", "provision", "--gcs-bucket", "b"]
            )
        )
        self.assertFalse(
            self.cli._is_mapping_command(
                ["--finalize-uploads", "--gcs-bucket", "map"]
            )
        )
        self.assertFalse(
            self.cli._is_mapping_command(["--archive-dir", "map", "--stdin"])
        )
        self.assertTrue(
            self.cli._is_mapping_command(
                ["sites/udmi_site_model", "//mqtt/localhost:9001", "GAT-1", "discover", "bacnet"]
            )
        )

    def test_rejects_misplaced_or_conflicting_upload_flags(self):
        invalid_argvs = [
            ["--upload-only", "--gcs-bucket", "b"],  # missing --subscription
            ["--upload-only", "--subscription", "s"],  # missing bucket/archive-dir
            ["--upload-only", "--subscription", "s", "--gcs-bucket", "b", "--archive-dir", "/tmp"],
            ["--upload-only", "--subscription", "s", "--gcs-bucket", "b", "--enable-postgres"],
            ["--upload-finalizer", "--subscription", "s"],  # missing --gcs-bucket
            ["--upload-finalizer", "--gcs-bucket", "b"],  # missing --subscription
            ["--upload-finalizer", "--subscription", "s", "--gcs-bucket", "b", "--archive-dir", "/tmp"],
            ["--finalize-uploads"],  # missing --gcs-bucket
            ["--finalize-uploads", "--gcs-bucket", "b", "--subscription", "s"],
            ["--upload-only", "--finalize-uploads", "--gcs-bucket", "b"],
            ["--finalize-uploads", "--gcs-bucket", "b", "--max-chunks", "0"],
            ["--finalize-uploads", "--gcs-bucket", "b", "--max-chunks", "100000000"],
            ["--finalize-uploads", "--gcs-bucket", "b", "--incomplete-grace-sec", "-1"],
            ["--finalize-uploads", "--gcs-bucket", "b", "--incomplete-grace-sec", "nan"],
            ["--finalize-uploads", "--gcs-bucket", "b", "--incomplete-grace-sec", "inf"],
            ["--upload-only", "--subscription", "s", "--gcs-bucket", "b", "--incomplete-grace-sec", "10"],
        ]
        for argv in invalid_argvs:
            with contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit, msg=f"Should fail fast for {argv}") as ctx:
                    self.cli._parse_upload_args(argv)
            self.assertEqual(ctx.exception.code, 2, f"argv={argv}")

    def test_importing_butler_cli_does_not_execv(self):
        with patch("os.execv") as mock_execv, patch("os.path.exists", return_value=True):
            _load_butler_cli_module()
            mock_execv.assert_not_called()

    def test_upload_cli_configures_logging_and_runs_sweep(self):
        fake_summary = {
            "completed": 1,
            "aborted": 0,
            "incomplete": 0,
            "failed": 0,
            "noop": 0,
            "errors": 0,
        }
        with patch("logging.basicConfig") as mock_log, patch(
            "butler.src.handlers.upload_finalizer.UploadFinalizer.sweep",
            return_value=fake_summary,
        ) as mock_sweep:
            self.cli.main(
                ["--finalize-uploads", "--gcs-bucket", "my-bucket", "--incomplete-grace-sec", "60"]
            )
            mock_log.assert_called_once()
            self.assertEqual(mock_log.call_args.kwargs.get("level"), 20)
            mock_sweep.assert_called_once()

        # Exits non-zero when sweep encounters transient errors
        err_summary = {**fake_summary, "errors": 1}
        with patch("logging.basicConfig"), patch(
            "butler.src.handlers.upload_finalizer.UploadFinalizer.sweep",
            return_value=err_summary,
        ):
            with self.assertRaises(SystemExit) as ctx:
                self.cli.main(["--finalize-uploads", "--gcs-bucket", "my-bucket"])
            self.assertEqual(ctx.exception.code, 1)


if __name__ == "__main__":
    unittest.main()
