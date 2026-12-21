"""UUFI MCP JSON-RPC Client.

Allows Python components (such as GUMMI web servers, management tools, and automated tests)
to interact with the UUFI messaging fabric via JSON-RPC 2.0 without depending directly on
paho-mqtt, TLS certificates, raw topic paths, or broker connection lifecycles.
"""

import itertools
import json
import os
from typing import Any, Dict, List, Optional
import urllib.error
import urllib.request

from mcp.uufi.errors import UUFIControlError

AUTH_TOKEN_ENV = "UUFI_MCP_AUTH_TOKEN"


class UUFIClient:
    """Client for communicating with the UUFI MCP JSON-RPC service."""

    def __init__(
        self,
        endpoint: Optional[str] = None,
        port: Optional[int] = None,
        timeout: float = 15.0,
        auth_token: Optional[str] = None,
    ):
        if port is not None:
            self.endpoint = f"http://127.0.0.1:{port}/rpc"
        elif endpoint:
            if not endpoint.startswith("http://") and not endpoint.startswith("https://"):
                endpoint = f"http://{endpoint}"
            if not endpoint.rstrip("/").endswith("/rpc"):
                endpoint = f"{endpoint.rstrip('/')}/rpc"
            self.endpoint = endpoint
        else:
            self.endpoint = "http://127.0.0.1:8087/rpc"

        if auth_token is not None:
            if not isinstance(auth_token, str) or not auth_token or any(
                ch.isspace() for ch in auth_token
            ):
                raise ValueError("auth_token must be a non-empty string without whitespace")
            self.auth_token: Optional[str] = auth_token
        else:
            env_token = os.environ.get(AUTH_TOKEN_ENV)
            self.auth_token = env_token if env_token else None

        self.timeout = timeout
        self._id_counter = itertools.count(1)

    def call_rpc(
        self,
        method: str,
        params: Optional[Dict[str, Any]] = None,
        timeout: Optional[float] = None,
    ) -> Any:
        """Execute a JSON-RPC 2.0 call against the UUFI MCP server."""
        req_id = next(self._id_counter)
        payload = {
            "jsonrpc": "2.0",
            "id": req_id,
            "method": method,
            "params": params or {},
        }
        data = json.dumps(payload).encode("utf-8")
        headers = {
            "Content-Type": "application/json",
            "Accept": "application/json",
        }
        if self.auth_token is not None:
            headers["Authorization"] = f"Bearer {self.auth_token}"
        req = urllib.request.Request(self.endpoint, data=data, headers=headers, method="POST")
        effective_timeout = self.timeout if timeout is None else max(self.timeout, timeout)
        try:
            with urllib.request.urlopen(req, timeout=effective_timeout) as resp:
                resp_data = json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            body = e.read().decode("utf-8", errors="replace")
            raise RuntimeError(
                f"JSON-RPC HTTP error ({e.code}) connecting to {self.endpoint}: {body}"
            ) from e
        except Exception as e:
            raise RuntimeError(
                f"Failed to connect to UUFI MCP server at {self.endpoint}: {e}"
            ) from e

        if "error" in resp_data:
            err = resp_data["error"]
            if isinstance(err, dict):
                err_data = err.get("data")
                if isinstance(err_data, dict) and "result" in err_data and "category" in err_data:
                    raise UUFIControlError(
                        operation=err_data.get("operation", method),
                        result=err_data["result"],
                        category=err_data["category"],
                        level=int(err_data.get("level", 500)),
                        message=err_data.get("message", err.get("message", "UUFI control error")),
                        detail=err_data.get("detail"),
                        update_from=err_data.get("update_from"),
                    )
                err_msg = err.get("message", str(err))
                raise RuntimeError(f"JSON-RPC server error [{err.get('code', -1)}]: {err_msg}")
            raise RuntimeError(f"JSON-RPC server error: {err}")

        return resp_data.get("result")

    def call_tool(self, name: str, arguments: Optional[Dict[str, Any]] = None) -> Any:
        """Invoke an MCP tool via standard tools/call JSON-RPC method."""
        res = self.call_rpc("tools/call", {"name": name, "arguments": arguments or {}})
        if isinstance(res, dict) and res.get("isError"):
            content = res.get("content", [{}])[0].get("text", "Unknown tool error")
            raise RuntimeError(f"MCP tool error ({name}): {content}")
        content_items = res.get("content", []) if isinstance(res, dict) else []
        if content_items:
            text = content_items[0].get("text", "")
            try:
                return json.loads(text)
            except Exception:
                return text
        return res

    def health(self) -> Dict[str, Any]:
        """Check connection health, latency, and status of the UUFI broker and session."""
        return self.call_rpc("health")

    def handshake(self, timeout_sec: float = 10.0) -> Dict[str, Any]:
        """Execute single-channel UUFI session/liveness query on /uufi/c/config/udmi."""
        return self.call_rpc(
            "handshake",
            {"timeout_sec": timeout_sec},
            timeout=timeout_sec + 5.0,
        )

    def publish_config(
        self,
        registry_id: str,
        device_id: str,
        sub_folder: str,
        payload: Dict[str, Any],
        wait_for_ack: bool = True,
        timeout_sec: float = 15.0,
        sub_set_key: Optional[str] = None,
        update_from: Optional[str] = None,
    ) -> Dict[str, Any]:
        """Publish a scoped full-replacement config update to the UUFI bus."""
        params: Dict[str, Any] = {
            "registry_id": registry_id,
            "device_id": device_id,
            "sub_folder": sub_folder,
            "payload": payload,
            "wait_for_ack": wait_for_ack,
            "timeout_sec": timeout_sec,
        }
        if sub_set_key is not None:
            params["sub_set_key"] = sub_set_key
        if update_from is not None:
            params["update_from"] = update_from
        return self.call_rpc(
            "publish_config",
            params,
            timeout=(timeout_sec + 5.0) if wait_for_ack else None,
        )

    def delete_config(
        self,
        registry_id: str,
        device_id: str,
        sub_folder: str,
        sub_set_key: Optional[str] = None,
        wait_for_ack: bool = True,
        timeout_sec: float = 15.0,
        update_from: Optional[str] = None,
    ) -> Dict[str, Any]:
        """Delete a scoped subSetKey entry or whole config sub-block on the UUFI bus."""
        params: Dict[str, Any] = {
            "registry_id": registry_id,
            "device_id": device_id,
            "sub_folder": sub_folder,
            "wait_for_ack": wait_for_ack,
            "timeout_sec": timeout_sec,
        }
        if sub_set_key is not None:
            params["sub_set_key"] = sub_set_key
        if update_from is not None:
            params["update_from"] = update_from
        return self.call_rpc(
            "delete_config",
            params,
            timeout=(timeout_sec + 5.0) if wait_for_ack else None,
        )

    def query_config(
        self,
        registry_id: str,
        device_id: str,
        sub_folder: str,
        sub_set_key: Optional[str] = None,
        timeout_sec: float = 15.0,
    ) -> Dict[str, Any]:
        """Query active device configuration on the UUFI bus and wait for correlated reply."""
        params: Dict[str, Any] = {
            "registry_id": registry_id,
            "device_id": device_id,
            "sub_folder": sub_folder,
            "timeout_sec": timeout_sec,
        }
        if sub_set_key is not None:
            params["sub_set_key"] = sub_set_key
        return self.call_rpc(
            "query_config",
            params,
            timeout=timeout_sec + 5.0,
        )

    def query_state(
        self,
        registry_id: str,
        device_id: str,
        sub_folder: str,
        sub_set_key: Optional[str] = None,
        timeout_sec: float = 15.0,
    ) -> Dict[str, Any]:
        """Query cached device state (whole-block or scoped subSetKey) on the UUFI bus."""
        params: Dict[str, Any] = {
            "registry_id": registry_id,
            "device_id": device_id,
            "sub_folder": sub_folder,
            "timeout_sec": timeout_sec,
        }
        if sub_set_key is not None:
            params["sub_set_key"] = sub_set_key
        return self.call_rpc(
            "query_state",
            params,
            timeout=timeout_sec + 5.0,
        )

    def query_system_model(
        self,
        registry_id: str,
        device_id: str,
        timeout_sec: float = 15.0,
    ) -> Dict[str, Any]:
        """Query device system model on the UUFI bus and wait for correlated model response."""
        return self.call_rpc(
            "query_system_model",
            {
                "registry_id": registry_id,
                "device_id": device_id,
                "timeout_sec": timeout_sec,
            },
            timeout=timeout_sec + 5.0,
        )

    def query_cloud_model(
        self,
        registry_id: str,
        device_id: str,
        timeout_sec: float = 15.0,
    ) -> Dict[str, Any]:
        """Query device cloud model on the UUFI bus and wait for correlated model response."""
        return self.call_rpc(
            "query_cloud_model",
            {
                "registry_id": registry_id,
                "device_id": device_id,
                "timeout_sec": timeout_sec,
            },
            timeout=timeout_sec + 5.0,
        )

    def poll_events(
        self,
        cursor: int = 0,
        timeout_sec: float = 0.0,
        sub_types: Optional[List[str]] = None,
        sub_folders: Optional[List[str]] = None,
        registry_id: Optional[str] = None,
        device_id: Optional[str] = None,
        sub_set_keys: Optional[List[str]] = None,
    ) -> Dict[str, Any]:
        """Poll uncorrelated inbound messages delivered over the UUFI bus."""
        params: Dict[str, Any] = {
            "cursor": cursor,
            "timeout_sec": timeout_sec,
            "sub_types": sub_types,
            "sub_folders": sub_folders,
            "registry_id": registry_id,
            "device_id": device_id,
        }
        if sub_set_keys is not None:
            params["sub_set_keys"] = sub_set_keys
        return self.call_rpc(
            "poll_events",
            params,
            timeout=(timeout_sec + 5.0) if timeout_sec > 0 else None,
        )
