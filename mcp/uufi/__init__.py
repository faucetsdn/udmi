"""UDMI Unified UDMI Functional Interface (UUFI) MCP Server Package.

Encapsulates external-facing messaging transport (MQTT/UUFI and PubSub/UUFI), session liveness
queries, scoped device configuration mutations, model and state queries, and broadcast event
ingress according to the authoritative UUFI specification (docs/specs/uufi.md).
"""

__all__ = ["UUFIControlError", "UUFIProvider", "UUFIClient", "UUFIMcpServer"]


def __getattr__(name):
    if name == "UUFIControlError":
        from mcp.uufi.provider import UUFIControlError
        return UUFIControlError
    if name == "UUFIClient":
        from mcp.uufi.client import UUFIClient
        return UUFIClient
    if name == "UUFIProvider":
        from mcp.uufi.provider import UUFIProvider
        return UUFIProvider
    if name == "UUFIMcpServer":
        from mcp.uufi.server import UUFIMcpServer
        return UUFIMcpServer
    raise AttributeError(f"module {__name__!r} has no attribute {name!r}")
