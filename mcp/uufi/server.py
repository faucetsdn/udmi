#!/usr/bin/env python3
"""UDMI UUFI MCP Server & RPC Daemon.

Implements the Unified UDMI Functional Interface (UUFI) external-facing messaging
specification (docs/specs/uufi.md) over MCP JSON-RPC 2.0 (stdio and HTTP).
"""

import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import sys
from typing import Any, Dict, Optional, Type
import urllib.parse

from mcp.uufi.errors import UUFIControlError
from mcp.uufi.provider import UUFIProvider

JSONRPC_CONTROL_ERROR_CODE = -32000
JSONRPC_CONTROL_CONFLICT_CODE = -32001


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


class UUFIMcpHttpHandler(BaseHTTPRequestHandler):
    """HTTP handler supporting JSON-RPC 2.0 and health endpoints."""

    server_instance: Optional[UUFIMcpServer] = None

    def log_message(self, fmt: str, *args: Any) -> None:
        pass

    def send_cors_headers(self) -> None:
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS, HEAD")
        self.send_header("Access-Control-Allow-Headers", "*")

    def do_OPTIONS(self) -> None:
        self.send_response(204)
        self.send_cors_headers()
        self.end_headers()

    def do_POST(self) -> None:
        content_len = int(self.headers.get("Content-Length", 0))
        body = self.rfile.read(content_len).decode("utf-8") if content_len > 0 else "{}"
        try:
            req_data = json.loads(body)
            resp = self.server_instance.handle_request(req_data)
            resp_bytes = json.dumps(resp).encode("utf-8") if resp else b""
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(resp_bytes)))
            self.send_cors_headers()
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
            self.send_cors_headers()
            self.end_headers()
            self.wfile.write(err_bytes)

    def do_HEAD(self) -> None:
        self.do_GET(is_head=True)

    def do_GET(self, is_head: bool = False) -> None:
        parsed_url = urllib.parse.urlparse(self.path)
        path = parsed_url.path

        if path == "/health":
            health_data = self.server_instance.provider.health()
            content = json.dumps(health_data).encode("utf-8")
            status = 200 if health_data.get("status") in ("UP", "REACHABLE") else 503
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(content)))
            self.send_cors_headers()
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
            self.send_cors_headers()
            self.end_headers()
            if not is_head:
                self.wfile.write(content)
            return

        self.send_response(404)
        self.send_header("Content-Type", "text/plain")
        self.send_cors_headers()
        self.end_headers()
        if not is_head:
            self.wfile.write(b"Not Found")


def make_http_handler(server: UUFIMcpServer) -> Type[UUFIMcpHttpHandler]:
    """Creates a per-server HTTP handler class bound to the given UUFIMcpServer instance."""
    class BoundUUFIMcpHttpHandler(UUFIMcpHttpHandler):
        server_instance = server

    return BoundUUFIMcpHttpHandler


def run_http_server(
    provider: UUFIProvider,
    port: int = 8087,
    host: str = "127.0.0.1",
) -> None:
    """Starts standalone multi-threaded HTTP JSON-RPC 2.0 daemon."""
    server = UUFIMcpServer(provider)
    handler_cls = make_http_handler(server)

    httpd = ThreadingHTTPServer((host, port), handler_cls)
    print(f"UUFI MCP Server listening on http://{host}:{port}/rpc", file=sys.stderr)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        httpd.server_close()
        provider.disconnect()


def build_arg_parser() -> argparse.ArgumentParser:
    """Constructs the CLI argument parser for mcp.uufi.server."""
    parser = argparse.ArgumentParser(description="UDMI UUFI MCP Server")
    subparsers = parser.add_subparsers(dest="command")

    serve_parser = subparsers.add_parser("serve", help="Start HTTP JSON-RPC 2.0 server daemon")
    serve_parser.add_argument("--port", type=int, default=8087, help="Listen port (default: 8087)")
    serve_parser.add_argument("--host", default="127.0.0.1", help="Listen host (default: 127.0.0.1)")
    serve_parser.add_argument("--project-spec", default=None, help="Target UUFI URI")
    serve_parser.add_argument("--site-model", default=None, help="Site model directory")

    health_parser = subparsers.add_parser("health", help="Check UUFI connection health")
    health_parser.add_argument("--project-spec", default=None, help="Target UUFI URI")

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
        provider = UUFIProvider(
            project_spec=args.project_spec,
            site_model=args.site_model,
            auto_connect=True,
        )
        run_http_server(provider, port=args.port, host=args.host)
        return

    if args.command == "health":
        provider = UUFIProvider(project_spec=args.project_spec, auto_connect=True)
        try:
            print(json.dumps(provider.health(), indent=2))
        finally:
            provider.disconnect()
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
