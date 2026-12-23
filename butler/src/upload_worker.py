"""Lightweight Cloud Pub/Sub worker for Butler upload ingest and GCS finalization."""

from concurrent.futures import CancelledError
import json
import logging
import os
import re
import signal
import threading
from types import SimpleNamespace
from typing import Any, Dict, Optional, Tuple

from butler.src.handlers.upload_finalizer import UploadFinalizer
from butler.src.handlers.upload_ingest import (
    IncompleteUploadError,
    UploadBackpressureError,
    UploadIngestHandler,
    UploadIntegrityError,
)
from butler.src.topic import parse_mqtt_topic

logger = logging.getLogger(__name__)

DEFAULT_INGEST_MAX_MESSAGES = 100
DEFAULT_FINALIZER_MAX_MESSAGES = 10

_FULL_SUB_RE = re.compile(r"^projects/[^/\s]+/subscriptions/[^/\s]+$")
_SEGMENT_RE = re.compile(r"^[^/\s]+$")
_PLACEHOLDER_IDENTITY_FIELDS = frozenset({"deviceId", "deviceRegistryId"})


def resolve_subscription_path(
    subscription: str, project_id: Optional[str] = None
) -> str:
    """Validates and normalizes a Pub/Sub subscription name into a full resource path."""
    if not isinstance(subscription, str) or not subscription.strip():
        raise ValueError("Pub/Sub subscription must be a non-empty string")
    sub = subscription.strip()
    if sub.startswith("projects/"):
        if not _FULL_SUB_RE.match(sub):
            raise ValueError(
                f"Invalid full Pub/Sub subscription path: {sub!r} "
                "(expected 'projects/<project>/subscriptions/<name>')"
            )
        return sub
    if not _SEGMENT_RE.match(sub):
        raise ValueError(f"Invalid Pub/Sub subscription name: {sub!r}")
    proj = (project_id or os.environ.get("GOOGLE_CLOUD_PROJECT") or "").strip()
    if not proj or not _SEGMENT_RE.match(proj):
        raise ValueError(
            "Valid --project-id (or GOOGLE_CLOUD_PROJECT) is required when "
            "--subscription is not a full projects/.../subscriptions/... path"
        )
    return f"projects/{proj}/subscriptions/{sub}"


def _merge_envelope_layers(*layers: Dict[str, Any]) -> Dict[str, Any]:
    """Merges envelope dicts without letting None, '', or 'unknown' clobber real fields."""
    merged: Dict[str, Any] = {}
    for layer in layers:
        for key, val in layer.items():
            if val is None or val == "":
                continue
            if key in _PLACEHOLDER_IDENTITY_FIELDS and val == "unknown":
                continue
            merged[key] = val
    return merged


def _extract_ingest_message(message: Any) -> Tuple[Dict[str, Any], Dict[str, Any]]:
    """Extracts UDMI (envelope, payload) from a Pub/Sub message."""
    raw = getattr(message, "data", b"")
    if isinstance(raw, bytes):
        raw_text = raw.decode("utf-8")
    elif isinstance(raw, str):
        raw_text = raw
    else:
        raise UploadIntegrityError("Pub/Sub message data must be bytes or str")

    body = json.loads(raw_text) if raw_text.strip() else {}
    if not isinstance(body, dict):
        raise UploadIntegrityError("Upload message body must be a JSON object")

    attrs = dict(getattr(message, "attributes", None) or {})
    raw_topic = attrs.get("topic") or attrs.get("mqttTopic")
    topic_env = parse_mqtt_topic(raw_topic) if isinstance(raw_topic, str) and raw_topic else {}

    if isinstance(body.get("envelope"), dict) and isinstance(body.get("payload"), dict):
        envelope = _merge_envelope_layers(topic_env, attrs, body["envelope"])
        payload = body["payload"]
    elif "plane" in body and isinstance(body.get("content"), dict):
        uufi_headers = {k: v for k, v in body.items() if k != "content"}
        envelope = _merge_envelope_layers(topic_env, attrs, uufi_headers)
        payload = body["content"]
    else:
        envelope = _merge_envelope_layers(topic_env, attrs)
        payload = body

    return envelope, payload


def _extract_gcs_notification(message: Any) -> Tuple[Optional[str], Optional[str], Optional[str]]:
    """Extracts and type-checks (event_type, bucket_id, object_id) from a GCS notification."""
    attrs = dict(getattr(message, "attributes", None) or {})
    event_type = attrs.get("eventType")
    bucket_id = attrs.get("bucketId")
    object_id = attrs.get("objectId")

    if not object_id or not bucket_id:
        raw = getattr(message, "data", b"")
        if raw:
            try:
                text = raw.decode("utf-8") if isinstance(raw, bytes) else str(raw)
                body = json.loads(text) if text.strip() else {}
                if isinstance(body, dict):
                    bucket_id = bucket_id or body.get("bucket")
                    object_id = object_id or body.get("name")
            except (UnicodeDecodeError, json.JSONDecodeError):
                pass

    if event_type is not None and not isinstance(event_type, str):
        raise UploadIntegrityError("GCS notification 'eventType' must be a string")
    if bucket_id is not None and not isinstance(bucket_id, str):
        raise UploadIntegrityError("GCS notification 'bucketId' must be a string")
    if object_id is not None and not isinstance(object_id, str):
        raise UploadIntegrityError("GCS notification 'objectId' must be a string")
    return event_type, bucket_id, object_id


class UploadPubSubWorker:
    """Pub/Sub worker supporting Stage 1 ingest (--upload-only) and Stage 2 finalizer."""

    def __init__(
        self,
        subscription: str,
        *,
        project_id: Optional[str] = None,
        mode: str = "ingest",
        handler: Optional[UploadIngestHandler] = None,
        finalizer: Optional[UploadFinalizer] = None,
        subscriber: Any = None,
        max_messages: Optional[int] = None,
    ):
        if mode not in ("ingest", "finalizer"):
            raise ValueError(f"Unsupported worker mode: {mode!r}")
        if mode == "ingest" and handler is None:
            raise ValueError("mode='ingest' requires an UploadIngestHandler")
        if mode == "finalizer" and finalizer is None:
            raise ValueError("mode='finalizer' requires an UploadFinalizer")
        if max_messages is not None and max_messages <= 0:
            raise ValueError("max_messages must be a positive integer")
        self.subscription = subscription
        self.project_id = project_id
        self.mode = mode
        self.handler = handler
        self.finalizer = finalizer
        self._subscriber = subscriber
        self._future: Any = None
        self._stop_requested = False
        self.max_messages = (
            max_messages
            if max_messages is not None
            else (
                DEFAULT_INGEST_MAX_MESSAGES
                if mode == "ingest"
                else DEFAULT_FINALIZER_MAX_MESSAGES
            )
        )

    def subscription_path(self) -> str:
        """Returns the validated full Pub/Sub subscription resource path."""
        return resolve_subscription_path(self.subscription, self.project_id)

    def _get_subscriber(self) -> Any:
        if self._subscriber is not None:
            return self._subscriber
        from google.cloud import pubsub_v1  # pylint: disable=import-outside-toplevel

        return pubsub_v1.SubscriberClient()

    def _build_flow_control(self) -> Any:
        try:
            from google.cloud.pubsub_v1.types import FlowControl  # pylint: disable=import-outside-toplevel

            return FlowControl(max_messages=self.max_messages)
        except Exception:  # pylint: disable=broad-exception-caught
            return SimpleNamespace(max_messages=self.max_messages)

    def handle_message(self, message: Any) -> None:
        """Processes one Pub/Sub message, ACKing permanent errors and NACKing retries."""
        if self.mode == "ingest":
            self._handle_ingest_message(message)
        else:
            self._handle_finalizer_message(message)

    def _handle_ingest_message(self, message: Any) -> None:
        assert self.handler is not None
        try:
            envelope, payload = _extract_ingest_message(message)
        except (UnicodeDecodeError, json.JSONDecodeError, UploadIntegrityError) as exc:
            logger.error("Dropping malformed upload message: %s", exc)
            message.ack()
            return

        if envelope.get("plane") == "control":
            message.ack()
            return

        try:
            self.handler.handle_upload(envelope, payload)
        except UploadIntegrityError as exc:
            logger.error("Permanent upload integrity error (ACKing): %s", exc)
            message.ack()
        except UploadBackpressureError as exc:
            logger.warning("Upload backpressure (NACKing for retry): %s", exc)
            message.nack()
        except Exception:  # pylint: disable=broad-except
            logger.exception("Transient error during upload ingest (NACKing)")
            message.nack()
        else:
            message.ack()

    def _handle_finalizer_message(self, message: Any) -> None:
        assert self.finalizer is not None
        try:
            event_type, bucket_id, object_id = _extract_gcs_notification(message)
        except UploadIntegrityError as exc:
            logger.error("Dropping malformed GCS notification (ACKing): %s", exc)
            message.ack()
            return

        if event_type and event_type != "OBJECT_FINALIZE":
            message.ack()
            return
        if not object_id:
            logger.warning("Ignoring GCS notification without objectId")
            message.ack()
            return

        try:
            self.finalizer.finalize_notification(object_id, bucket_name=bucket_id)
        except UploadIntegrityError as exc:
            logger.error("Permanent finalizer integrity error for %s (ACKing): %s", object_id, exc)
            message.ack()
        except IncompleteUploadError as exc:
            logger.info("Deferring incomplete upload %s (NACKing for retry): %s", object_id, exc)
            message.nack()
        except Exception:  # pylint: disable=broad-except
            logger.exception("Transient error finalizing %s (NACKing)", object_id)
            message.nack()
        else:
            message.ack()

    def stop(self) -> None:
        """Signals the streaming pull future to cancel cleanly."""
        self._stop_requested = True
        future = self._future
        if future is not None:
            future.cancel()

    def run(self) -> None:
        """Validates subscription path before creating subscriber, streams until interrupted."""
        sub_path = self.subscription_path()
        subscriber = self._get_subscriber()
        flow_control = self._build_flow_control()
        self._stop_requested = False
        self._future = None
        prev_sigterm = None
        is_main = threading.current_thread() is threading.main_thread()

        def _on_sigterm(unused_signum: int, unused_frame: Any) -> None:
            # Keep signal handler async-signal-safe (no logging lock acquisition).
            self.stop()

        if is_main:
            prev_sigterm = signal.signal(signal.SIGTERM, _on_sigterm)

        try:
            if self._stop_requested:
                logger.info("Stop requested before subscribing Butler upload %s worker", self.mode)
                return
            logger.info(
                "Starting Butler upload %s worker on %s (max_messages=%d)",
                self.mode,
                sub_path,
                self.max_messages,
            )
            try:
                self._future = subscriber.subscribe(
                    sub_path, callback=self.handle_message, flow_control=flow_control
                )
            except TypeError:
                self._future = subscriber.subscribe(sub_path, callback=self.handle_message)
            if self._stop_requested:
                self._future.cancel()
            self._future.result()
        except (KeyboardInterrupt, CancelledError):
            logger.info("Shutting down Butler upload %s worker", self.mode)
            if self._future is not None:
                self._future.cancel()
                try:
                    self._future.result(timeout=5)
                except Exception:  # pylint: disable=broad-except
                    pass
        finally:
            self._future = None
            if is_main and prev_sigterm is not None:
                signal.signal(signal.SIGTERM, prev_sigterm)
            if hasattr(subscriber, "close"):
                subscriber.close()
