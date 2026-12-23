"""Structural MQTT topic parser for UDMI Butler."""

from typing import Dict, List, Optional, Tuple

BARE_SUBTYPES = frozenset(
    {"events", "state", "commands", "config", "uploads", "downloads"}
)
TRANSFER_SUBTYPES = frozenset({"uploads", "downloads"})
RESERVED_PREFIX_ROOTS = frozenset({"r", "d", "c", "devices"}) | BARE_SUBTYPES


def _find_uufi_index(parts: List[str]) -> int:
    """Returns the index of the 'uufi' root segment, or -1 if not a UUFI topic."""
    for idx, part in enumerate(parts):
        if part == "uufi":
            return idx
        if not part or part in RESERVED_PREFIX_ROOTS:
            return -1
    return -1


def _extract_tail(
    tail: List[str], *, allow_non_transfer_subset_key: bool
) -> Tuple[Optional[str], Optional[str], Optional[str]]:
    """Extracts (subType, subFolder, subSetKey) with strict 3-segment transfer validation."""
    if not tail:
        return None, None, None
    first = tail[0] or None
    if first in TRANSFER_SUBTYPES:
        # Strict 3-segment contract: <subType>/<subFolder>/<subSetKey> with non-empty segments
        # and no trailing slash or extra 4th segment.
        if len(tail) == 3 and tail[1] and tail[2]:
            return first, tail[1], tail[2]
        sub_folder = tail[1] if len(tail) > 1 and tail[1] else None
        return first, sub_folder, None

    compact = [segment for segment in tail if segment]
    sub_type = compact[0] if compact else None
    sub_folder = compact[1] if len(compact) > 1 else None
    sub_set_key = (
        compact[2] if allow_non_transfer_subset_key and len(compact) > 2 else None
    )
    return sub_type, sub_folder, sub_set_key


def parse_mqtt_topic(topic: str) -> Dict[str, Optional[str]]:
    """Extracts envelope fields structurally from standard, legacy, bare, or UUFI topics."""
    raw = topic or ""
    trimmed = raw[1:] if raw.startswith("/") else raw
    parts = trimmed.split("/") if trimmed else []

    registry_id: Optional[str] = None
    device_id: Optional[str] = None
    sub_type: Optional[str] = None
    sub_folder: Optional[str] = None
    sub_set_key: Optional[str] = None

    uufi_idx = _find_uufi_index(parts)
    if uufi_idx >= 0:
        idx = uufi_idx + 1
        if idx + 1 < len(parts) and parts[idx] == "r":
            registry_id = parts[idx + 1] or None
            idx += 2
        if idx + 1 < len(parts) and parts[idx] == "d":
            device_id = parts[idx + 1] or None
            idx += 2
        if idx < len(parts) and parts[idx] == "c":
            idx += 1
        sub_type, sub_folder, sub_set_key = _extract_tail(
            parts[idx:], allow_non_transfer_subset_key=True
        )
    elif parts and (
        parts[0] == "r"
        or (
            len(parts) >= 3
            and parts[1] == "r"
            and parts[0]
            and parts[0] not in RESERVED_PREFIX_ROOTS
        )
    ):
        idx = 0 if parts[0] == "r" else 1
        if idx + 1 < len(parts):
            registry_id = parts[idx + 1] or None
            idx += 2
        if idx + 1 < len(parts) and parts[idx] == "d":
            device_id = parts[idx + 1] or None
            idx += 2
        if idx + 2 < len(parts) and parts[idx] == "c":
            # Implicit channel designator: /r/<reg>/d/<dev>/c/<channel>/<subType>/...
            idx += 2
        sub_type, sub_folder, sub_set_key = _extract_tail(
            parts[idx:], allow_non_transfer_subset_key=False
        )
    elif len(parts) >= 2 and parts[0] == "devices":
        device_id = parts[1] or None
        sub_type, sub_folder, sub_set_key = _extract_tail(
            parts[2:], allow_non_transfer_subset_key=False
        )
    elif parts and parts[0] in BARE_SUBTYPES:
        sub_type, sub_folder, sub_set_key = _extract_tail(
            parts, allow_non_transfer_subset_key=False
        )

    return {
        "deviceRegistryId": registry_id,
        "deviceId": device_id or "empty",
        "subType": sub_type or "events",
        "subFolder": sub_folder or "update",
        "subSetKey": sub_set_key,
    }
