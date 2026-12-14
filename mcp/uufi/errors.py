"""Structured exception types for the UDMI UUFI MCP package."""

from typing import Any, Dict, Optional


class UUFIControlError(RuntimeError):
    """Structured exception raised on terminal UUFI control error or CAS conflict replies."""

    def __init__(
        self,
        operation: str,
        result: str,
        category: str,
        level: int,
        message: str,
        detail: Optional[str] = None,
        update_from: Optional[str] = None,
    ):
        self.operation = operation
        self.result = result
        self.category = category
        self.level = level
        self.control_message = message
        self.detail = detail
        self.update_from = update_from
        suffix = f" ({detail})" if detail else ""
        ver_suffix = f" [update_from={update_from}]" if update_from is not None else ""
        super().__init__(
            f"UUFI {operation} {result} [{category}, level={level}]: "
            f"{message}{suffix}{ver_suffix}"
        )

    def to_dict(self) -> Dict[str, Any]:
        """Serializes structured error attributes for JSON-RPC error data."""
        data: Dict[str, Any] = {
            "operation": self.operation,
            "result": self.result,
            "category": self.category,
            "level": self.level,
            "message": self.control_message,
        }
        if self.detail is not None:
            data["detail"] = self.detail
        if self.update_from is not None:
            data["update_from"] = self.update_from
        return data
