#!/usr/bin/env python3
"""UDMI UUFI MCP Server & RPC Daemon.

Implements the Unified UDMI Functional Interface (UUFI) external-facing messaging
specification (docs/specs/uufi.md) over MCP JSON-RPC 2.0 (stdio and HTTP).
"""

import argparse
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import ipaddress
import json
import os
import sys
from typing import Any, Dict, FrozenSet, Iterable, Optional, Type
import urllib.error
import urllib.parse
import urllib.request

from mcp.uufi.errors import UUFIControlError
from mcp.uufi.provider import UUFIProvider

JSONRPC_CONTROL_ERROR_CODE = -32000
JSONRPC_CONTROL_CONFLICT_CODE = -32001
AUTH_TOKEN_ENV = "UUFI_MCP_AUTH_TOKEN"
LOOPBACK_HOSTS: FrozenSet[str] = frozenset({"127.0.0.1", "localhost", "::1"})
WILDCARD_HOSTS: FrozenSet[str] = frozenset({"0.0.0.0", "::", ""})


class UnknownToolError(Exception):
    """Raised when a JSON-RPC or MCP client invokes an unrecognized tool/method."""


MCP_TOOLS = [
    {
        "name": "health",
        "description": "Check connection health, latency, and status of the UUFI broker and session.",
        "inputSchema": {
            "type": "object",
            "properties": {},
        },
    },
    {
        "name": "handshake",
        "description": (
            "Execute single-channel UUFI session/liveness query (plane='control', "
            "control.action='query') on /uufi/c/config/udmi and return version and "
            "supported functions_min/functions_max."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "timeout_sec": {
                    "type": "number",
                    "description": "Session query timeout in seconds (default: 10.0)",
                },
            },
        },
    },
    {
        "name": "publish_config",
        "description": (
            "Publish a scoped full-replacement device configuration update (full config, "
            "sub-block, or bare value-only subSetKey entry) with optional opaque update_from "
            "optimistic-concurrency token. Awaits UDMIS Ack by default."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "registry_id": {
                    "type": "string",
                    "description": "Target device registry identifier (e.g. 'ZZ-TRI-FECTA')",
                },
                "device_id": {
                    "type": "string",
                    "description": "Target device identifier (e.g. 'AHU-1')",
                },
                "sub_folder": {
                    "type": "string",
                    "description": (
                        "Configuration subFolder ('update', 'system', 'gateway', 'discovery', "
                        "'localnet', 'blobset', or 'pointset')"
                    ),
                },
                "sub_set_key": {
                    "type": "string",
                    "description": (
                        "Optional subSetKey scoping a single entry replacement "
                        "(point name, scan name, or blob key)"
                    ),
                },
                "update_from": {
                    "type": "string",
                    "description": (
                        "Optional opaque expected updateFrom token for optimistic concurrency "
                        "control (CAS)"
                    ),
                },
                "payload": {
                    "type": "object",
                    "description": (
                        "UDMI-compliant configuration object (whole-block or bare value-only "
                        "entry when sub_set_key is set; control dicts are rejected)"
                    ),
                },
                "wait_for_ack": {
                    "type": "boolean",
                    "description": "Await correlated UDMIS Ack or control reply (default: true)",
                },
                "timeout_sec": {
                    "type": "number",
                    "description": "Ack wait timeout in seconds when wait_for_ack=true (default: 15.0)",
                },
            },
            "required": ["registry_id", "device_id", "sub_folder", "payload"],
        },
    },
    {
        "name": "delete_config",
        "description": (
            "Delete a scoped subSetKey config entry or an entire config sub-block via "
            "plane='control' and control.action='delete' on config/<sub_folder>[/<sub_set_key>]."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "registry_id": {
                    "type": "string",
                    "description": "Target device registry identifier",
                },
                "device_id": {
                    "type": "string",
                    "description": "Target device identifier",
                },
                "sub_folder": {
                    "type": "string",
                    "description": (
                        "Target config subFolder ('system', 'gateway', 'discovery', 'localnet', "
                        "'blobset', or 'pointset')"
                    ),
                },
                "sub_set_key": {
                    "type": "string",
                    "description": (
                        "Optional entry key to delete ('pointset', 'discovery', 'blobset'); "
                        "omit to delete the entire sub-block"
                    ),
                },
                "update_from": {
                    "type": "string",
                    "description": (
                        "Optional opaque expected updateFrom token for optimistic concurrency "
                        "control (CAS)"
                    ),
                },
                "wait_for_ack": {
                    "type": "boolean",
                    "description": (
                        "Await correlated UDMIS deleted/missing/conflict/error reply "
                        "(default: true)"
                    ),
                },
                "timeout_sec": {
                    "type": "number",
                    "description": "Ack wait timeout in seconds (default: 15.0)",
                },
            },
            "required": ["registry_id", "device_id", "sub_folder"],
        },
    },
    {
        "name": "query_config",
        "description": (
            "Query active device configuration via control.action='query' on "
            "config/<sub_folder>[/<sub_set_key>]. Returns {'found': bool, 'data': ..., "
            "'update_from': ...}."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "registry_id": {
                    "type": "string",
                    "description": "Target device registry identifier",
                },
                "device_id": {
                    "type": "string",
                    "description": "Target device identifier",
                },
                "sub_folder": {
                    "type": "string",
                    "description": (
                        "Target config subFolder ('update', 'system', 'gateway', 'discovery', "
                        "'localnet', 'blobset', or 'pointset')"
                    ),
                },
                "sub_set_key": {
                    "type": "string",
                    "description": "Optional subSetKey scoping a single config entry query",
                },
                "timeout_sec": {
                    "type": "number",
                    "description": "Query response timeout in seconds (default: 15.0)",
                },
            },
            "required": ["registry_id", "device_id", "sub_folder"],
        },
    },
    {
        "name": "query_state",
        "description": (
            "Query cached device state via control.action='query' on "
            "state/<sub_folder>[/<sub_set_key>]. Returns {'found': bool, 'data': ...}."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "registry_id": {
                    "type": "string",
                    "description": "Target device registry identifier",
                },
                "device_id": {
                    "type": "string",
                    "description": "Target device identifier",
                },
                "sub_folder": {
                    "type": "string",
                    "description": (
                        "Target state subFolder ('update', 'system', 'gateway', 'discovery', "
                        "'localnet', 'blobset', or 'pointset')"
                    ),
                },
                "sub_set_key": {
                    "type": "string",
                    "description": (
                        "Optional subSetKey scoping a single state entry query "
                        "('pointset', 'discovery', or 'blobset')"
                    ),
                },
                "timeout_sec": {
                    "type": "number",
                    "description": "Query response timeout in seconds (default: 15.0)",
                },
            },
            "required": ["registry_id", "device_id", "sub_folder"],
        },
    },
    {
        "name": "query_system_model",
        "description": (
            "Query device system model via control.action='query' on model/system. "
            "Returns {'found': bool, 'data': ...}."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "registry_id": {
                    "type": "string",
                    "description": "Target device registry identifier",
                },
                "device_id": {
                    "type": "string",
                    "description": "Target device identifier",
                },
                "timeout_sec": {
                    "type": "number",
                    "description": "Query response timeout in seconds (default: 15.0)",
                },
            },
            "required": ["registry_id", "device_id"],
        },
    },
    {
        "name": "query_cloud_model",
        "description": (
            "Query device cloud model via control.action='query' on model/cloud "
            "(credentials scrubbed). Returns {'found': bool, 'data': ...}."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "registry_id": {
                    "type": "string",
                    "description": "Target device registry identifier",
                },
                "device_id": {
                    "type": "string",
                    "description": "Target device identifier",
                },
                "timeout_sec": {
                    "type": "number",
                    "description": "Query response timeout in seconds (default: 15.0)",
                },
            },
            "required": ["registry_id", "device_id"],
        },
    },
    {
        "name": "poll_events",
        "description": (
            "Poll uncorrelated inbound messages (state broadcasts, pointset telemetry, "
            "discovery/validation events, model/system broadcasts) delivered over the UUFI bus."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "cursor": {
                    "type": "integer",
                    "description": "Event ID cursor to read events from (default: 0)",
                },
                "timeout_sec": {
                    "type": "number",
                    "description": "Maximum seconds to wait for new events (default: 0.0)",
                },
                "sub_types": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "Optional filter for subTypes (e.g. ['state', 'events', 'model'])",
                },
                "sub_folders": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": (
                        "Optional filter for subFolders "
                        "(e.g. ['pointset', 'discovery', 'validation', 'system'])"
                    ),
                },
                "sub_set_keys": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "Optional filter for subSetKeys (e.g. ['zone_temp', 'model'])",
                },
                "registry_id": {
                    "type": "string",
                    "description": "Optional filter for registry ID",
                },
                "device_id": {
                    "type": "string",
                    "description": "Optional filter for device ID",
                },
            },
        },
    },
]


class UUFIMcpServer:
    """UUFI MCP Server handling JSON-RPC 2.0 requests over stdio and HTTP."""

    def __init__(self, provider: Optional[UUFIProvider] = None):
        self.provider = provider or UUFIProvider()

    def handle_request(self, req: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        """Processes a single JSON-RPC 2.0 request dictionary."""
        req_id = req.get("id")
        method = req.get("method")
        params = req.get("params") or {}

        if not method:
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "error": {"code": -32600, "message": "Invalid Request: missing method"},
            }

        if method == "initialize":
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "protocolVersion": "2024-11-05",
                    "capabilities": {"tools": {"listChanged": False}},
                    "serverInfo": {"name": "uufi-mcp", "version": "1.0.0"},
                },
            }

        if method == "notifications/initialized":
            return None

        if method == "tools/list":
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {"tools": MCP_TOOLS},
            }

        if method == "tools/call":
            tool_name = params.get("name")
            tool_args = params.get("arguments") or {}
            try:
                result_data = self._dispatch_tool(tool_name, tool_args)
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "content": [
                            {
                                "type": "text",
                                "text": (
                                    json.dumps(result_data)
                                    if not isinstance(result_data, str)
                                    else result_data
                                ),
                            }
                        ],
                        "isError": False,
                    },
                }
            except UUFIControlError as e:
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "content": [
                            {
                                "type": "text",
                                "text": json.dumps(
                                    {"error": str(e), "control_error": e.to_dict()}
                                ),
                            }
                        ],
                        "isError": True,
                    },
                }
            except Exception as e:
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "content": [
                            {"type": "text", "text": f"Error executing {tool_name}: {str(e)}"}
                        ],
                        "isError": True,
                    },
                }

        try:
            res = self._dispatch_tool(method, params)
            return {"jsonrpc": "2.0", "id": req_id, "result": res}
        except UnknownToolError:
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "error": {"code": -32601, "message": f"Method not found: {method}"},
            }
        except (ValueError, KeyError, TypeError) as e:
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "error": {"code": -32602, "message": f"Invalid params: {str(e)}"},
            }
        except UUFIControlError as e:
            code = (
                JSONRPC_CONTROL_CONFLICT_CODE
                if e.result == "conflict"
                else JSONRPC_CONTROL_ERROR_CODE
            )
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "error": {"code": code, "message": str(e), "data": e.to_dict()},
            }
        except Exception as e:
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "error": {"code": -32603, "message": f"Internal error: {str(e)}"},
            }

    def _dispatch_tool(self, name: str, args: Dict[str, Any]) -> Any:
        """Executes a tool or method against UUFIProvider."""
        if name == "health":
            return self.provider.health()
        if name == "handshake":
            return self.provider.handshake(timeout_sec=float(args.get("timeout_sec", 10.0)))
        if name == "publish_config":
            return self.provider.publish_config(
                registry_id=args["registry_id"],
                device_id=args["device_id"],
                sub_folder=args["sub_folder"],
                payload=args["payload"],
                wait_for_ack=bool(args.get("wait_for_ack", True)),
                timeout_sec=float(args.get("timeout_sec", 15.0)),
                sub_set_key=args.get("sub_set_key"),
                update_from=args.get("update_from"),
            )
        if name == "delete_config":
            return self.provider.delete_config(
                registry_id=args["registry_id"],
                device_id=args["device_id"],
                sub_folder=args["sub_folder"],
                sub_set_key=args.get("sub_set_key"),
                wait_for_ack=bool(args.get("wait_for_ack", True)),
                timeout_sec=float(args.get("timeout_sec", 15.0)),
                update_from=args.get("update_from"),
            )
        if name == "query_config":
            return self.provider.query_config(
                registry_id=args["registry_id"],
                device_id=args["device_id"],
                sub_folder=args["sub_folder"],
                sub_set_key=args.get("sub_set_key"),
                timeout_sec=float(args.get("timeout_sec", 15.0)),
            )
        if name == "query_state":
            return self.provider.query_state(
                registry_id=args["registry_id"],
                device_id=args["device_id"],
                sub_folder=args["sub_folder"],
                sub_set_key=args.get("sub_set_key"),
                timeout_sec=float(args.get("timeout_sec", 15.0)),
            )
        if name == "query_system_model":
            return self.provider.query_system_model(
                registry_id=args["registry_id"],
                device_id=args["device_id"],
                timeout_sec=float(args.get("timeout_sec", 15.0)),
            )
        if name == "query_cloud_model":
            return self.provider.query_cloud_model(
                registry_id=args["registry_id"],
                device_id=args["device_id"],
                timeout_sec=float(args.get("timeout_sec", 15.0)),
            )
        if name == "poll_events":
            return self.provider.poll_events(
                cursor=int(args.get("cursor", 0)),
                timeout_sec=float(args.get("timeout_sec", 0.0)),
                sub_types=args.get("sub_types"),
                sub_folders=args.get("sub_folders"),
                registry_id=args.get("registry_id"),
                device_id=args.get("device_id"),
                sub_set_keys=args.get("sub_set_keys"),
            )
        raise UnknownToolError(f"Unknown tool or method: {name}")

    def run_stdio(self) -> None:
        """Standard MCP stdio loop."""
        for line in sys.stdin:
            line = line.strip()
            if not line:
                continue
            try:
                request = json.loads(line)
                response = self.handle_request(request)
                if response is not None:
                    sys.stdout.write(json.dumps(response) + "\n")
                    sys.stdout.flush()
            except Exception as e:
                err_resp = {
                    "jsonrpc": "2.0",
                    "id": None,
                    "error": {"code": -32603, "message": str(e)},
                }
                sys.stdout.write(json.dumps(err_resp) + "\n")
                sys.stdout.flush()


def _validate_auth_token(auth_token: Optional[str]) -> str:
    """Validates that the configured HTTP bearer token is non-empty and whitespace-free."""
    if not isinstance(auth_token, str) or not auth_token:
        raise ValueError(f"Missing required bearer token; set {AUTH_TOKEN_ENV}")
    if any(ch.isspace() for ch in auth_token):
        raise ValueError("Bearer token must not contain whitespace")
    return auth_token


def _normalize_allowed_host(host: str) -> str:
    """Normalizes a configured hostname or IP literal (without port) for Host validation."""
    if not isinstance(host, str) or not host or host != host.strip():
        raise ValueError(f"Invalid allowed host: {host!r}")
    if any(ch in host for ch in ("/", "\\", "?", "#", "@")) or any(ch.isspace() for ch in host):
        raise ValueError(f"Invalid allowed host: {host!r}")
    if host.startswith("["):
        candidate = host
    elif host.count(":") >= 2:
        try:
            ipaddress.IPv6Address(host)
        except ValueError as e:
            raise ValueError(f"Invalid allowed host: {host!r}") from e
        candidate = f"[{host}]"
    else:
        if ":" in host:
            raise ValueError(
                f"Invalid allowed host {host!r}: expected a hostname or IP without port"
            )
        candidate = host
    parsed = urllib.parse.urlsplit(f"//{candidate}")
    try:
        port = parsed.port
    except ValueError as e:
        raise ValueError(f"Invalid allowed host: {host!r}") from e
    if (
        not parsed.hostname
        or port is not None
        or candidate.endswith(":")
        or parsed.hostname in WILDCARD_HOSTS
    ):
        raise ValueError(
            f"Invalid allowed host {host!r}: expected a non-wildcard hostname or IP without port"
        )
    if candidate.startswith("["):
        try:
            return str(ipaddress.IPv6Address(parsed.hostname))
        except ValueError as e:
            raise ValueError(f"Invalid allowed host: {host!r}") from e
    return parsed.hostname


def resolve_allowed_hosts(
    bind_host: str,
    allowed_hosts: Optional[Iterable[str]] = None,
) -> FrozenSet[str]:
    """Resolves the strict set of allowed HTTP Host header hostnames for a bind address."""
    if allowed_hosts is not None:
        normalized = frozenset(_normalize_allowed_host(h) for h in allowed_hosts)
        if not normalized:
            raise ValueError("allowed_hosts must not be empty")
        return normalized
    clean_bind = bind_host.strip().lower().strip("[]") if isinstance(bind_host, str) else ""
    if clean_bind in WILDCARD_HOSTS:
        raise ValueError(
            f"Binding to wildcard host {bind_host!r} requires explicit --allowed-host values"
        )
    if clean_bind in LOOPBACK_HOSTS:
        return LOOPBACK_HOSTS
    return frozenset({_normalize_allowed_host(bind_host)})


class UUFIMcpHttpHandler(BaseHTTPRequestHandler):
    """HTTP handler supporting authenticated JSON-RPC 2.0 and health endpoints."""

    server_instance: Optional[UUFIMcpServer] = None
    auth_token: Optional[str] = None
    allowed_hosts: FrozenSet[str] = frozenset()

    def log_message(self, fmt: str, *args: Any) -> None:
        pass

    def _send_json_error(
        self,
        status: int,
        message: str,
        is_head: bool = False,
        extra_headers: Optional[Dict[str, str]] = None,
    ) -> None:
        body = json.dumps({"error": message}).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        if extra_headers:
            for key, value in extra_headers.items():
                self.send_header(key, value)
        self.end_headers()
        if not is_head:
            self.wfile.write(body)

    def _validated_host(self) -> Optional[str]:
        host_headers = self.headers.get_all("Host")
        if not host_headers or len(host_headers) != 1:
            return None
        raw_host = host_headers[0]
        if (
            not raw_host
            or raw_host != raw_host.strip()
            or raw_host.endswith(":")
            or any(ch in raw_host for ch in ("/", "\\", "?", "#", "@"))
            or any(ch.isspace() for ch in raw_host)
        ):
            return None
        parsed = urllib.parse.urlsplit(f"//{raw_host}")
        try:
            port = parsed.port
        except ValueError:
            return None
        hostname = parsed.hostname
        if not hostname or hostname not in self.allowed_hosts:
            return None
        effective_port = port if port is not None else 80
        if effective_port != self.server.server_port:
            return None
        return hostname

    def _is_valid_origin(self, request_hostname: str) -> bool:
        origin_headers = self.headers.get_all("Origin")
        if origin_headers is None:
            return True
        if len(origin_headers) != 1:
            return False
        raw_origin = origin_headers[0]
        if (
            not raw_origin
            or raw_origin == "null"
            or raw_origin != raw_origin.strip()
            or any(ch.isspace() for ch in raw_origin)
        ):
            return False
        parsed = urllib.parse.urlsplit(raw_origin)
        if (
            parsed.scheme != "http"
            or parsed.path
            or parsed.query
            or parsed.fragment
            or parsed.netloc.endswith(":")
            or "@" in parsed.netloc
            or "\\" in parsed.netloc
        ):
            return False
        try:
            port = parsed.port
        except ValueError:
            return False
        effective_port = port if port is not None else 80
        return parsed.hostname == request_hostname and effective_port == self.server.server_port

    def _is_authenticated(self) -> bool:
        if not self.auth_token:
            return False
        auth_headers = self.headers.get_all("Authorization")
        if not auth_headers or len(auth_headers) != 1:
            return False
        header = auth_headers[0]
        if not header.startswith("Bearer "):
            return False
        candidate = header[len("Bearer "):]
        return hmac.compare_digest(candidate.encode("utf-8"), self.auth_token.encode("utf-8"))

    def _authorize_request(self, is_head: bool = False) -> bool:
        request_hostname = self._validated_host()
        if request_hostname is None:
            self._send_json_error(403, "Forbidden: invalid Host header", is_head=is_head)
            return False
        if not self._is_valid_origin(request_hostname):
            self._send_json_error(403, "Forbidden: invalid Origin header", is_head=is_head)
            return False
        if not self._is_authenticated():
            self._send_json_error(
                401,
                "Unauthorized: valid Bearer token required",
                is_head=is_head,
                extra_headers={"WWW-Authenticate": "Bearer"},
            )
            return False
        return True

    def do_OPTIONS(self) -> None:
        if not self._authorize_request():
            return
        self.send_response(204)
        self.send_header("Allow", "GET, POST, HEAD, OPTIONS")
        self.end_headers()

    def do_POST(self) -> None:
        if not self._authorize_request():
            return
        try:
            content_len = int(self.headers.get("Content-Length", 0))
            if content_len < 0:
                raise ValueError("Invalid negative Content-Length")
            body = self.rfile.read(content_len).decode("utf-8") if content_len > 0 else "{}"
            req_data = json.loads(body)
            resp = self.server_instance.handle_request(req_data)
            resp_bytes = json.dumps(resp).encode("utf-8") if resp else b""
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(resp_bytes)))
            self.end_headers()
            if resp_bytes:
                self.wfile.write(resp_bytes)
        except Exception as e:
            err_bytes = json.dumps(
                {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": str(e)}}
            ).encode("utf-8")
            self.send_response(500)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(err_bytes)))
            self.end_headers()
            self.wfile.write(err_bytes)

    def do_HEAD(self) -> None:
        self.do_GET(is_head=True)

    def do_GET(self, is_head: bool = False) -> None:
        if not self._authorize_request(is_head=is_head):
            return
        parsed_url = urllib.parse.urlparse(self.path)
        path = parsed_url.path

        if path == "/health":
            health_data = self.server_instance.provider.health()
            content = json.dumps(health_data).encode("utf-8")
            status = 200 if health_data.get("status") in ("UP", "REACHABLE") else 503
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(content)))
            self.end_headers()
            if not is_head:
                self.wfile.write(content)
            return

        if path == "/api/events":
            query = urllib.parse.parse_qs(parsed_url.query)
            cursor = int(query.get("cursor", ["0"])[0])
            events_data = self.server_instance.provider.poll_events(cursor=cursor)
            content = json.dumps(events_data).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(content)))
            self.end_headers()
            if not is_head:
                self.wfile.write(content)
            return

        self.send_response(404)
        self.send_header("Content-Type", "text/plain")
        self.end_headers()
        if not is_head:
            self.wfile.write(b"Not Found")


def make_http_handler(
    server: UUFIMcpServer,
    auth_token: str,
    allowed_hosts: Iterable[str] = LOOPBACK_HOSTS,
) -> Type[UUFIMcpHttpHandler]:
    """Creates a per-server HTTP handler class bound to the server, bearer token, and host list."""
    validated_token = _validate_auth_token(auth_token)
    validated_hosts = frozenset(_normalize_allowed_host(h) for h in allowed_hosts)
    if not validated_hosts:
        raise ValueError("allowed_hosts must not be empty")

    class BoundUUFIMcpHttpHandler(UUFIMcpHttpHandler):
        server_instance = server
        auth_token = validated_token
        allowed_hosts = validated_hosts

    return BoundUUFIMcpHttpHandler


def run_http_server(
    provider: UUFIProvider,
    port: int = 8087,
    host: str = "127.0.0.1",
    auth_token: Optional[str] = None,
    allowed_hosts: Optional[Iterable[str]] = None,
) -> None:
    """Starts standalone multi-threaded HTTP JSON-RPC 2.0 daemon."""
    resolved_token = _validate_auth_token(
        auth_token if auth_token is not None else os.environ.get(AUTH_TOKEN_ENV)
    )
    resolved_hosts = resolve_allowed_hosts(host, allowed_hosts)
    server = UUFIMcpServer(provider)
    handler_cls = make_http_handler(
        server,
        auth_token=resolved_token,
        allowed_hosts=resolved_hosts,
    )

    httpd = ThreadingHTTPServer((host, port), handler_cls)
    print(f"UUFI MCP Server listening on http://{host}:{port}/rpc", file=sys.stderr)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        httpd.server_close()
        provider.disconnect()


def check_http_health(
    host: str = "127.0.0.1",
    port: int = 8087,
    auth_token: Optional[str] = None,
    timeout: float = 3.0,
) -> Dict[str, Any]:
    """Probes a running UUFI MCP HTTP server's authenticated /health endpoint."""
    resolved_token = _validate_auth_token(
        auth_token if auth_token is not None else os.environ.get(AUTH_TOKEN_ENV)
    )
    normalized_host = _normalize_allowed_host(host)
    if isinstance(port, bool) or not isinstance(port, int) or not (1 <= port <= 65535):
        raise ValueError(f"Invalid port: {port!r}")
    if isinstance(timeout, bool) or not isinstance(timeout, (int, float)) or timeout <= 0:
        raise ValueError(f"Invalid timeout: {timeout!r}")
    host_part = f"[{normalized_host}]" if ":" in normalized_host else normalized_host
    url = f"http://{host_part}:{port}/health"
    req = urllib.request.Request(
        url,
        headers={"Authorization": f"Bearer {resolved_token}"},
        method="GET",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status != 200:
                raise RuntimeError(f"Health check failed for {url}: HTTP {resp.status}")
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        raise RuntimeError(f"Health check failed for {url}: HTTP {e.code}") from e
    except (urllib.error.URLError, OSError, json.JSONDecodeError) as e:
        raise RuntimeError(f"Health check failed for {url}: {e}") from e


def build_arg_parser() -> argparse.ArgumentParser:
    """Constructs the CLI argument parser for mcp.uufi.server."""
    parser = argparse.ArgumentParser(description="UDMI UUFI MCP Server")
    subparsers = parser.add_subparsers(dest="command")

    serve_parser = subparsers.add_parser("serve", help="Start HTTP JSON-RPC 2.0 server daemon")
    serve_parser.add_argument("--port", type=int, default=8087, help="Listen port (default: 8087)")
    serve_parser.add_argument("--host", default="127.0.0.1", help="Listen host (default: 127.0.0.1)")
    serve_parser.add_argument(
        "--allowed-host",
        action="append",
        dest="allowed_hosts",
        default=None,
        help=(
            "Allowed HTTP Host header hostname or IP without port (repeatable; defaults to "
            "loopback hosts when bound to loopback, required for wildcard bind hosts)"
        ),
    )
    serve_parser.add_argument("--project-spec", default=None, help="Target UUFI URI")
    serve_parser.add_argument("--site-model", default=None, help="Site model directory")

    health_parser = subparsers.add_parser("health", help="Check UUFI connection health")
    health_parser.add_argument("--project-spec", default=None, help="Target UUFI URI")

    healthcheck_parser = subparsers.add_parser(
        "healthcheck", help="Probe a running HTTP server's authenticated /health endpoint"
    )
    healthcheck_parser.add_argument(
        "--host", default="127.0.0.1", help="Target host (default: 127.0.0.1)"
    )
    healthcheck_parser.add_argument(
        "--port", type=int, default=8087, help="Target port (default: 8087)"
    )
    healthcheck_parser.add_argument(
        "--timeout", type=float, default=3.0, help="Request timeout seconds (default: 3.0)"
    )

    hs_parser = subparsers.add_parser("handshake", help="Execute single-channel session query")
    hs_parser.add_argument("--project-spec", default=None, help="Target UUFI URI")
    hs_parser.add_argument("--timeout", type=float, default=10.0, help="Query timeout seconds")

    pub_parser = subparsers.add_parser("publish-config", help="Publish scoped device configuration")
    pub_parser.add_argument("registry_id", help="Device registry ID")
    pub_parser.add_argument("device_id", help="Device ID")
    pub_parser.add_argument("sub_folder", help="Configuration subFolder (e.g. system, pointset)")
    pub_parser.add_argument("payload", help="JSON payload or filepath")
    pub_parser.add_argument("--sub-set-key", default=None, help="Optional scoped subSetKey")
    pub_parser.add_argument(
        "--update-from", default=None, help="Optional expected opaque updateFrom token for CAS"
    )
    pub_parser.add_argument("--project-spec", default=None, help="Target UUFI URI")
    pub_parser.add_argument(
        "--no-wait-for-ack", action="store_true", help="Return immediately without awaiting Ack"
    )
    pub_parser.add_argument("--timeout", type=float, default=15.0, help="Ack wait timeout seconds")

    del_parser = subparsers.add_parser(
        "delete-config", help="Delete a scoped subSetKey entry or whole config sub-block"
    )
    del_parser.add_argument("registry_id", help="Device registry ID")
    del_parser.add_argument("device_id", help="Device ID")
    del_parser.add_argument("sub_folder", help="Configuration subFolder (e.g. pointset, localnet)")
    del_parser.add_argument(
        "--sub-set-key", default=None, help="Optional entry key; omit to delete whole sub-block"
    )
    del_parser.add_argument(
        "--update-from", default=None, help="Optional expected opaque updateFrom token for CAS"
    )
    del_parser.add_argument("--project-spec", default=None, help="Target UUFI URI")
    del_parser.add_argument(
        "--no-wait-for-ack", action="store_true", help="Return immediately without awaiting Ack"
    )
    del_parser.add_argument("--timeout", type=float, default=15.0, help="Ack wait timeout seconds")

    qry_parser = subparsers.add_parser("query-config", help="Query active device configuration")
    qry_parser.add_argument("registry_id", help="Device registry ID")
    qry_parser.add_argument("device_id", help="Device ID")
    qry_parser.add_argument("sub_folder", help="Configuration subFolder (e.g. pointset, blobset)")
    qry_parser.add_argument("--sub-set-key", default=None, help="Optional scoped subSetKey")
    qry_parser.add_argument("--project-spec", default=None, help="Target UUFI URI")
    qry_parser.add_argument("--timeout", type=float, default=15.0, help="Query timeout seconds")

    qs_parser = subparsers.add_parser("query-state", help="Query cached device state")
    qs_parser.add_argument("registry_id", help="Device registry ID")
    qs_parser.add_argument("device_id", help="Device ID")
    qs_parser.add_argument("sub_folder", help="State subFolder (e.g. pointset, system, blobset)")
    qs_parser.add_argument("--sub-set-key", default=None, help="Optional scoped subSetKey")
    qs_parser.add_argument("--project-spec", default=None, help="Target UUFI URI")
    qs_parser.add_argument("--timeout", type=float, default=15.0, help="Query timeout seconds")

    qsm_parser = subparsers.add_parser("query-system-model", help="Query device system model")
    qsm_parser.add_argument("registry_id", help="Device registry ID")
    qsm_parser.add_argument("device_id", help="Device ID")
    qsm_parser.add_argument("--project-spec", default=None, help="Target UUFI URI")
    qsm_parser.add_argument("--timeout", type=float, default=15.0, help="Query timeout seconds")

    qcm_parser = subparsers.add_parser("query-cloud-model", help="Query device cloud model")
    qcm_parser.add_argument("registry_id", help="Device registry ID")
    qcm_parser.add_argument("device_id", help="Device ID")
    qcm_parser.add_argument("--project-spec", default=None, help="Target UUFI URI")
    qcm_parser.add_argument("--timeout", type=float, default=15.0, help="Query timeout seconds")

    poll_parser = subparsers.add_parser("poll-events", help="Poll inbound messages from bus")
    poll_parser.add_argument("--cursor", type=int, default=0, help="Starting event cursor")
    poll_parser.add_argument("--timeout", type=float, default=2.0, help="Wait timeout seconds")
    poll_parser.add_argument("--project-spec", default=None, help="Target UUFI URI")

    return parser


def main():
    args = build_arg_parser().parse_args()

    if args.command == "serve":
        try:
            auth_token = _validate_auth_token(os.environ.get(AUTH_TOKEN_ENV))
            allowed_hosts = resolve_allowed_hosts(args.host, args.allowed_hosts)
        except ValueError as e:
            print(f"Error: {e}", file=sys.stderr)
            sys.exit(1)
        provider = UUFIProvider(
            project_spec=args.project_spec,
            site_model=args.site_model,
            auto_connect=True,
        )
        run_http_server(
            provider,
            port=args.port,
            host=args.host,
            auth_token=auth_token,
            allowed_hosts=allowed_hosts,
        )
        return

    if args.command == "health":
        provider = UUFIProvider(project_spec=args.project_spec, auto_connect=True)
        try:
            print(json.dumps(provider.health(), indent=2))
        finally:
            provider.disconnect()
        return

    if args.command == "healthcheck":
        try:
            check_http_health(
                host=args.host,
                port=args.port,
                timeout=args.timeout,
            )
        except (ValueError, RuntimeError) as e:
            print(f"Error: {e}", file=sys.stderr)
            sys.exit(1)
        return

    if args.command == "handshake":
        provider = UUFIProvider(project_spec=args.project_spec, auto_connect=True)
        try:
            res = provider.handshake(timeout_sec=args.timeout)
            print(json.dumps(res, indent=2))
        except Exception as e:
            print(f"Session query failed: {e}", file=sys.stderr)
            sys.exit(1)
        finally:
            provider.disconnect()
        return

    if args.command == "publish-config":
        provider = UUFIProvider(project_spec=args.project_spec, auto_connect=True)
        try:
            try:
                payload_data = json.loads(args.payload)
            except Exception:
                try:
                    with open(args.payload, "r", encoding="utf-8") as f:
                        payload_data = json.load(f)
                except OSError:
                    print("Error: payload must be valid JSON or file path", file=sys.stderr)
                    sys.exit(1)
            res = provider.publish_config(
                args.registry_id,
                args.device_id,
                args.sub_folder,
                payload_data,
                wait_for_ack=not args.no_wait_for_ack,
                timeout_sec=args.timeout,
                sub_set_key=args.sub_set_key,
                update_from=args.update_from,
            )
            print(json.dumps(res, indent=2))
        finally:
            provider.disconnect()
        return

    if args.command == "delete-config":
        provider = UUFIProvider(project_spec=args.project_spec, auto_connect=True)
        try:
            res = provider.delete_config(
                args.registry_id,
                args.device_id,
                args.sub_folder,
                sub_set_key=args.sub_set_key,
                wait_for_ack=not args.no_wait_for_ack,
                timeout_sec=args.timeout,
                update_from=args.update_from,
            )
            print(json.dumps(res, indent=2))
        finally:
            provider.disconnect()
        return

    if args.command == "query-config":
        provider = UUFIProvider(project_spec=args.project_spec, auto_connect=True)
        try:
            res = provider.query_config(
                args.registry_id,
                args.device_id,
                args.sub_folder,
                sub_set_key=args.sub_set_key,
                timeout_sec=args.timeout,
            )
            print(json.dumps(res, indent=2))
        finally:
            provider.disconnect()
        return

    if args.command == "query-state":
        provider = UUFIProvider(project_spec=args.project_spec, auto_connect=True)
        try:
            res = provider.query_state(
                args.registry_id,
                args.device_id,
                args.sub_folder,
                sub_set_key=args.sub_set_key,
                timeout_sec=args.timeout,
            )
            print(json.dumps(res, indent=2))
        finally:
            provider.disconnect()
        return

    if args.command == "query-system-model":
        provider = UUFIProvider(project_spec=args.project_spec, auto_connect=True)
        try:
            res = provider.query_system_model(
                args.registry_id,
                args.device_id,
                timeout_sec=args.timeout,
            )
            print(json.dumps(res, indent=2))
        finally:
            provider.disconnect()
        return

    if args.command == "query-cloud-model":
        provider = UUFIProvider(project_spec=args.project_spec, auto_connect=True)
        try:
            res = provider.query_cloud_model(
                args.registry_id,
                args.device_id,
                timeout_sec=args.timeout,
            )
            print(json.dumps(res, indent=2))
        finally:
            provider.disconnect()
        return

    if args.command == "poll-events":
        provider = UUFIProvider(project_spec=args.project_spec, auto_connect=True)
        try:
            res = provider.poll_events(cursor=args.cursor, timeout_sec=args.timeout)
            print(json.dumps(res, indent=2))
        finally:
            provider.disconnect()
        return

    provider = UUFIProvider(auto_connect=True)
    try:
        UUFIMcpServer(provider).run_stdio()
    finally:
        provider.disconnect()


if __name__ == "__main__":
    main()
