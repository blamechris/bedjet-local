"""An MCP server over stdio, in front of the running HTTP daemon (ADR-0006).

This is the first caller ADR-0005 decision 2 waited for: an MCP client (Claude Code, Codex,
Chroxy) starts ``bedjet mcp`` as a child process and talks JSON-RPC to it over stdin and
stdout. Every tool call becomes one request to the ``bedjet serve`` daemon's HTTP API.

Three properties matter more than the rest, and each is tested:

- **It never touches the radio.** The daemon is the sole authority over the BLE link and the
  only thing that holds it. This process holds an HTTP client and nothing else, so running
  it cannot take the heater away from the owner, and two agents cannot fight over the slot.
- **It is generated from the contract, not written beside it.** Tool names, descriptions,
  parameters and the session instructions all come from :func:`agent_contract`, and the
  routes from the HTTP adapter's own ``ROUTES`` table — the same two sources the daemon
  serves at ``GET /api/v1/contract``. There is no second statement of the semantics to
  drift.
- **It does not widen reachability.** It binds nothing. The daemon it calls must be on
  loopback or on the tailnet (ADR-0005 decision 4); a LAN address is refused before any
  request is made, and so is a non-loopback address without a token, so the bearer token is
  never sent across a network segment the fleet does not own.

Only the subset of MCP a tool server needs is implemented: ``initialize``, ``ping``,
``tools/list`` and ``tools/call``. Writing that subset here rather than depending on an SDK
keeps the lockfile — and with it the hardware-verified BLE stack — unchanged.
"""

from __future__ import annotations

import asyncio
import ipaddress
import json
import logging
import sys
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from typing import Any, Protocol
from urllib.parse import urlsplit

import aiohttp

from ..api import CONTRACT_VERSION, agent_contract
from .http_ws import ROUTES

log = logging.getLogger(__name__)

#: Any listed version a client asks for is echoed back: initialize, ping, tools/list and
#: tools/call have the same shape in all of them. A client asking for a version not listed
#: is answered with LATEST_PROTOCOL_VERSION, the one this module was written against.
SUPPORTED_PROTOCOL_VERSIONS = ("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")
LATEST_PROTOCOL_VERSION = "2025-06-18"

#: Operations in the contract that are not request/response, or are not useful to an agent
#: as a tool: ``stream_state`` is a WebSocket, and ``health`` describes this process's peer
#: rather than the device.
EXCLUDED_OPERATIONS = frozenset({"health", "stream_state"})

#: Long enough for a command plus the daemon's verification read-back (settle defaults to
#: 10 s); short enough that an agent is not left waiting on a hung socket.
DEFAULT_TIMEOUT_S = 30.0

#: The daemon's largest answer (the contract) is a few kilobytes. Anything past this is not
#: an answer from it, and is not read into memory.
MAX_RESPONSE_BYTES = 1 << 20

#: Status codes the daemon (or aiohttp in front of its handlers) answers before any command
#: is sent: malformed request, auth, Host/Origin, no such route or method, body too large,
#: and refused. See the status table in docs/API.md.
REJECTED_BEFORE_SENDING = frozenset({400, 401, 403, 404, 405, 409, 413})

MIN_TOKEN_LENGTH = 16

_TAILNET_V4 = ipaddress.ip_network("100.64.0.0/10")
_TAILNET_V6 = ipaddress.ip_network("fd7a:115c:a1e0::/48")
_LOOPBACK_NAMES = frozenset({"localhost"})

# JSON-RPC error codes.
PARSE_ERROR = -32700
INVALID_REQUEST = -32600
METHOD_NOT_FOUND = -32601
INVALID_PARAMS = -32602
INTERNAL_ERROR = -32603


class EndpointRefused(Exception):
    """A daemon address this client will not send requests (or a token) to."""


def _host_kind(host: str) -> str:
    """``"loopback"``, ``"tailnet"`` or ``"other"`` for a URL's hostname."""
    lowered = host.lower().rstrip(".")
    if lowered in _LOOPBACK_NAMES:
        return "loopback"
    try:
        address = ipaddress.ip_address(lowered)
    except ValueError:
        # MagicDNS names. Anything else by name is a LAN or internet host.
        return "tailnet" if lowered.endswith(".ts.net") else "other"
    if address.is_loopback:
        return "loopback"
    if address in _TAILNET_V4 or address in _TAILNET_V6:
        return "tailnet"
    return "other"


@dataclass(frozen=True, slots=True)
class DaemonEndpoint:
    """Where the daemon is, and the credential for it. Refuses unsafe combinations.

    Args:
        url: the daemon's base URL, e.g. ``http://127.0.0.1:8787``. Scheme, host and port
            only — no path, query, fragment or credentials.
        token: the daemon's bearer token, or ``None`` for an unauthenticated loopback daemon.
    """

    url: str = "http://127.0.0.1:8787"
    token: str | None = None

    def __post_init__(self) -> None:
        parts = urlsplit(self.url)
        if parts.scheme not in {"http", "https"}:
            raise EndpointRefused(f"the daemon URL must be http:// or https://, not {self.url!r}")
        if parts.username is not None or parts.password is not None:
            raise EndpointRefused(
                "the daemon URL must not carry credentials; the token comes from "
                "BEDJET_TOKEN and travels in a header"
            )
        if parts.path not in {"", "/"} or parts.query or parts.fragment:
            raise EndpointRefused(
                f"the daemon URL is scheme, host and port only (got {self.url!r}); the "
                "API paths come from the contract"
            )
        host = parts.hostname
        if not host:
            raise EndpointRefused(f"the daemon URL has no host: {self.url!r}")
        try:
            _ = parts.port
        except ValueError as exc:
            raise EndpointRefused(f"the daemon URL has an invalid port: {self.url!r}") from exc

        kind = _host_kind(host)
        if kind == "other":
            raise EndpointRefused(
                f"refusing to call a daemon at {host}: it is neither loopback nor a tailnet "
                "address. This API switches on a heater, and ADR-0005 decision 4 keeps it "
                "off the LAN — reach it by its tailnet address (100.64.0.0/10, "
                "fd7a:115c:a1e0::/48) or its *.ts.net name."
            )
        if kind != "loopback" and self.token is None:
            raise EndpointRefused(
                f"refusing to call a daemon at {host} without a token: off loopback the "
                "daemon requires one, so set BEDJET_TOKEN to the token it was started with"
            )
        if self.token is not None and len(self.token) < MIN_TOKEN_LENGTH:
            raise EndpointRefused(
                f"the token is shorter than {MIN_TOKEN_LENGTH} characters, which the daemon "
                "itself refuses; check BEDJET_TOKEN"
            )

    @property
    def base(self) -> str:
        return self.url.rstrip("/")

    def __repr__(self) -> str:
        # The token must never reach a log line or a traceback.
        return f"DaemonEndpoint(url={self.url!r}, token={'<set>' if self.token else None})"


@dataclass(frozen=True, slots=True)
class DaemonReply:
    """What came back from one HTTP request, or why nothing did."""

    status: int | None  # None: no HTTP answer at all
    body: Any
    sent: bool  # whether the request may have reached the daemon
    failure: str | None = None  # transport-level failure, when status is None
    malformed: bool = False  # an HTTP answer arrived, but not a JSON object


class DaemonClient:
    """One HTTP session to the daemon. The only thing in this module that does I/O."""

    def __init__(self, endpoint: DaemonEndpoint, *, timeout: float = DEFAULT_TIMEOUT_S) -> None:
        self._endpoint = endpoint
        self._timeout = aiohttp.ClientTimeout(total=timeout)
        self._session: aiohttp.ClientSession | None = None

    @property
    def endpoint(self) -> DaemonEndpoint:
        return self._endpoint

    async def close(self) -> None:
        if self._session is not None:
            await self._session.close()
            self._session = None

    def _headers(self) -> dict[str, str]:
        headers = {"Accept": "application/json"}
        if self._endpoint.token is not None:
            headers["Authorization"] = f"Bearer {self._endpoint.token}"
        return headers

    async def request(self, method: str, path: str, body: Mapping[str, Any] | None) -> DaemonReply:
        if self._session is None:
            self._session = aiohttp.ClientSession(timeout=self._timeout)
        url = f"{self._endpoint.base}{path}"
        try:
            async with self._session.request(
                method,
                url,
                json=dict(body) if body is not None else None,
                headers=self._headers(),
                # A redirect would carry the request somewhere the endpoint check never
                # saw. The daemon never redirects, so one is an anomaly, not a hint.
                allow_redirects=False,
            ) as response:
                raw = bytearray()
                while len(raw) <= MAX_RESPONSE_BYTES:
                    chunk = await response.content.read(64 * 1024)
                    if not chunk:
                        break
                    raw += chunk
                if len(raw) > MAX_RESPONSE_BYTES:
                    return DaemonReply(
                        status=response.status,
                        body={"detail": f"answer larger than {MAX_RESPONSE_BYTES} bytes"},
                        sent=True,
                        malformed=True,
                    )
                text = bytes(raw).decode("utf-8", errors="replace")
                try:
                    parsed: Any = json.loads(text) if text else {}
                except json.JSONDecodeError:
                    parsed = None
                if not isinstance(parsed, dict):
                    return DaemonReply(
                        status=response.status,
                        body={"detail": text[:500]},
                        sent=True,
                        malformed=True,
                    )
                return DaemonReply(status=response.status, body=parsed, sent=True)
        except aiohttp.ClientConnectorError as exc:
            # The connection was never established, so the request never left this host.
            return DaemonReply(status=None, body=None, sent=False, failure=str(exc))
        except Exception as exc:
            # Anything else — a timeout, a dropped connection, a malformed answer — may
            # have happened after the request reached the daemon, and from there the device.
            # (CancelledError is not an Exception, so cancellation still propagates.)
            reason = "timed out" if isinstance(exc, TimeoutError) else str(exc)
            return DaemonReply(
                status=None, body=None, sent=True, failure=reason or type(exc).__name__
            )


# ── tools, generated from the contract ──────────────────────────────────────────────────


@dataclass(frozen=True, slots=True)
class Tool:
    name: str
    method: str
    path: str
    physical: bool
    params: tuple[str, ...]
    definition: dict[str, Any]


def _input_schema(params: list[dict[str, Any]]) -> dict[str, Any]:
    properties: dict[str, Any] = {}
    required: list[str] = []
    for param in params:
        prop: dict[str, Any] = {"type": param["type"]}
        if "constraints" in param:
            prop["description"] = param["constraints"]
        if "enum" in param:
            prop["enum"] = list(param["enum"])
        properties[param["name"]] = prop
        if param.get("required"):
            required.append(param["name"])
    schema: dict[str, Any] = {
        "type": "object",
        "properties": properties,
        "additionalProperties": False,
    }
    if required:
        schema["required"] = required
    return schema


def _annotations(operation: dict[str, Any]) -> dict[str, Any]:
    kind = operation["kind"]
    if operation["physical"]:
        # Clients use destructiveHint to decide when to ask a human first. Moving a heater
        # next to a sleeping person is exactly that case.
        return {
            "readOnlyHint": False,
            "destructiveHint": True,
            "idempotentHint": operation["name"] == "turn_off",
            "openWorldHint": True,
        }
    if kind == "lease":
        return {"readOnlyHint": False, "destructiveHint": False, "openWorldHint": False}
    return {"readOnlyHint": True, "openWorldHint": False}


def build_tools(contract: Mapping[str, Any] | None = None) -> dict[str, Tool]:
    """Every request/response operation in the contract, as an MCP tool, keyed by name."""
    contract = contract if contract is not None else agent_contract()
    routes = {name: (method, path) for name, method, path, _ in ROUTES}
    tools: dict[str, Tool] = {}
    for operation in contract["operations"]:
        name = operation["name"]
        if name in EXCLUDED_OPERATIONS:
            continue
        method, path = routes[name]
        description = f"{operation['purpose']}\n\n{operation['guidance']}"
        if operation["physical"]:
            description = (
                "PHYSICAL ACTION: moves a real heater next to a sleeping person. Pass "
                "dry_run=true to rehearse without sending.\n\n" + description
            )
        definition = {
            "name": name,
            "description": description,
            "inputSchema": _input_schema(operation["params"]),
            "annotations": _annotations(operation),
        }
        tools[name] = Tool(
            name=name,
            method=method,
            path=path,
            physical=bool(operation["physical"]),
            params=tuple(param["name"] for param in operation["params"]),
            definition=definition,
        )
    return tools


def build_instructions(contract: Mapping[str, Any] | None = None) -> str:
    """The contract's ``read_first`` doctrine, handed to the client at ``initialize``."""
    contract = contract if contract is not None else agent_contract()
    lines = [
        "bedjet-local controls a BedJet 3 through a local daemon. Read this before "
        "calling any tool.",
        *(f"- {item}" for item in contract["read_first"]),
        "Failure modes, which permit different responses:",
        *(
            f"- {kind}: {mode['meaning']} {mode['response']}"
            for kind, mode in contract["failure_modes"].items()
        ),
        "Call get_contract for the full document, including state_semantics.",
    ]
    return "\n".join(lines)


# ── the JSON-RPC server ─────────────────────────────────────────────────────────────────


def _rpc_error(request_id: Any, code: int, message: str) -> dict[str, Any]:
    return {"jsonrpc": "2.0", "id": request_id, "error": {"code": code, "message": message}}


def _rpc_result(request_id: Any, result: dict[str, Any]) -> dict[str, Any]:
    return {"jsonrpc": "2.0", "id": request_id, "result": result}


class McpServer:
    """The protocol logic, separate from stdio so tests can drive it message by message."""

    def __init__(self, client: DaemonClient, *, version: str = "0") -> None:
        self._client = client
        self._contract = agent_contract()
        self._tools = build_tools(self._contract)
        self._instructions = build_instructions(self._contract)
        self._version = version
        self._protocol_version = LATEST_PROTOCOL_VERSION

    @property
    def tools(self) -> Mapping[str, Tool]:
        return self._tools

    async def close(self) -> None:
        await self._client.close()

    async def handle(self, message: Any) -> dict[str, Any] | None:
        """Answer one decoded JSON-RPC message. ``None`` for a notification."""
        if not isinstance(message, dict) or message.get("jsonrpc") != "2.0":
            return _rpc_error(None, INVALID_REQUEST, "expected a JSON-RPC 2.0 object")
        method = message.get("method")
        if method is None and ("result" in message or "error" in message):
            return None  # a response; this server sends no requests, so nothing to match
        if "id" not in message:
            return None  # a notification (initialized, cancelled, …): nothing to answer
        request_id = message["id"]
        if not isinstance(method, str):
            return _rpc_error(request_id, INVALID_REQUEST, "method must be a string")
        params = message.get("params") or {}
        if not isinstance(params, dict):
            return _rpc_error(request_id, INVALID_PARAMS, "params must be an object")

        if method == "initialize":
            return _rpc_result(request_id, self._initialize(params))
        if method == "ping":
            return _rpc_result(request_id, {})
        if method == "tools/list":
            return _rpc_result(
                request_id, {"tools": [tool.definition for tool in self._tools.values()]}
            )
        if method == "tools/call":
            name = params.get("name")
            if not isinstance(name, str) or name not in self._tools:
                return _rpc_error(request_id, INVALID_PARAMS, f"unknown tool: {name!r}")
            arguments = params.get("arguments") or {}
            if not isinstance(arguments, dict):
                return _rpc_error(request_id, INVALID_PARAMS, "arguments must be an object")
            tool = self._tools[name]
            try:
                result = await self.call_tool(tool, arguments)
            except Exception:
                log.exception("bedjet mcp: %s failed unexpectedly", tool.name)
                result = self._interpret(
                    tool, DaemonReply(status=None, body=None, sent=True, failure="internal error")
                )
            return _rpc_result(request_id, result)
        return _rpc_error(request_id, METHOD_NOT_FOUND, f"method not found: {method}")

    def _initialize(self, params: Mapping[str, Any]) -> dict[str, Any]:
        requested = params.get("protocolVersion")
        if isinstance(requested, str) and requested in SUPPORTED_PROTOCOL_VERSIONS:
            self._protocol_version = requested
        else:
            self._protocol_version = LATEST_PROTOCOL_VERSION
        return {
            "protocolVersion": self._protocol_version,
            "capabilities": {"tools": {"listChanged": False}},
            "serverInfo": {"name": "bedjet-local", "version": self._version},
            "instructions": self._instructions,
        }

    async def call_tool(self, tool: Tool, arguments: Mapping[str, Any]) -> dict[str, Any]:
        unknown = sorted(set(arguments) - set(tool.params))
        if unknown:
            return self._tool_result(
                {
                    "error": "invalid_request",
                    "detail": f"{tool.name} takes no argument(s) {unknown}; nothing was sent",
                },
                is_error=True,
            )
        body = dict(arguments) if tool.method == "POST" else None
        reply = await self._client.request(tool.method, tool.path, body)
        return self._interpret(tool, reply)

    def _interpret(self, tool: Tool, reply: DaemonReply) -> dict[str, Any]:
        payload: dict[str, Any]
        if reply.status is None:
            if not reply.sent:
                payload = {
                    "error": "daemon_unreachable",
                    "detail": (
                        f"could not connect to the bedjet daemon at "
                        f"{self._client.endpoint.base} ({reply.failure}). Nothing was sent. "
                        "Is `bedjet serve` running?"
                    ),
                    "device_was_written_to": False,
                }
            elif tool.physical:
                payload = {
                    "error": "unverified",
                    "detail": (
                        f"the request to the daemon failed ({reply.failure}) after it may "
                        "already have been delivered, so whether the device obeyed is "
                        "unknown."
                    ),
                    "device_was_written_to": True,
                    "response": self._contract["failure_modes"]["unverified"]["response"],
                }
            else:
                payload = {
                    "error": "connection_failed",
                    "detail": f"the request to the daemon failed ({reply.failure}).",
                    "device_was_written_to": False,
                    "response": "This was not a physical command; it is safe to retry.",
                }
            return self._tool_result(payload, is_error=True)

        if reply.malformed:
            payload = {
                "error": "invalid_response",
                "http_status": reply.status,
                "detail": f"the daemon's answer was not a JSON object: {reply.body['detail']!r}",
            }
            if reply.status in REJECTED_BEFORE_SENDING:
                # Every one of these is answered before anything reaches the device. Other
                # 4xx codes are not the daemon's, and something in front of it may have
                # forwarded the request first, so they keep the conservative reading.
                payload["device_was_written_to"] = False
            elif tool.physical:
                payload["device_was_written_to"] = True
                payload["response"] = self._contract["failure_modes"]["unverified"]["response"]
            else:
                payload["device_was_written_to"] = False
            return self._tool_result(payload, is_error=True)

        if 200 <= reply.status < 300:
            return self._tool_result(dict(reply.body), is_error=False)

        body = dict(reply.body)
        kind = body.get("error")
        payload = {"http_status": reply.status, **body}
        modes = self._contract["failure_modes"]
        if isinstance(kind, str) and kind in modes:
            payload["device_was_written_to"] = modes[kind]["device_was_written_to"]
            payload["response"] = modes[kind]["response"]
        elif reply.status >= 500 and tool.physical:
            # The HTTP adapter documents an unexpected 500 as "treat it like unverified".
            payload["device_was_written_to"] = True
            payload["response"] = modes["unverified"]["response"]
        elif reply.status in (401, 403):
            payload["response"] = (
                "The daemon refused this client's credentials or headers; nothing was "
                "sent. Check that BEDJET_TOKEN matches the token the daemon was started "
                "with."
            )
        elif reply.status in (404, 405):
            payload["response"] = (
                "The daemon does not serve this route: it may be a different build. Call "
                "get_contract and compare contract_version with "
                f"{CONTRACT_VERSION}."
            )
        return self._tool_result(payload, is_error=True)

    def _tool_result(self, payload: dict[str, Any], *, is_error: bool) -> dict[str, Any]:
        result: dict[str, Any] = {
            "content": [{"type": "text", "text": json.dumps(payload, indent=2)}],
            "isError": is_error,
        }
        if self._protocol_version >= "2025-06-18":
            result["structuredContent"] = payload
        return result


# ── stdio ───────────────────────────────────────────────────────────────────────────────

#: A message larger than this is refused rather than buffered: no legitimate request to
#: this server is anywhere near it.
MAX_MESSAGE_BYTES = 1 << 20

_READ_CHUNK = 64 * 1024


class ByteSource(Protocol):
    """What :func:`serve_lines` reads from: an :class:`asyncio.StreamReader`, in practice."""

    async def read(self, n: int = -1) -> bytes: ...


async def serve_lines(
    server: McpServer,
    reader: ByteSource,
    emit: Callable[[str], None],
    *,
    max_bytes: int = MAX_MESSAGE_BYTES,
) -> None:
    """Read newline-delimited JSON-RPC from ``reader`` until EOF, answering via ``emit``.

    ``emit`` takes one serialised message, without its newline; JSON encoding escapes any
    newline inside a string, so a message is always exactly one line. Requests are answered
    one at a time, in order: a second physical command never races the first.

    Framing is done here rather than with ``readline`` so that an oversized message is
    discarded *through its own newline*: its tail is never parsed as a message of its own.
    """
    buffer = bytearray()
    discarding = False

    async def process(line: bytes) -> None:
        if not line.strip():
            return
        try:
            message = json.loads(line)
        except (json.JSONDecodeError, UnicodeDecodeError):
            emit(_encode(_rpc_error(None, PARSE_ERROR, "invalid JSON")))
            return
        try:
            response = await server.handle(message)
        except Exception:
            # The loop must outlive any one request: a client that loses this process
            # mid-command cannot ask what happened.
            log.exception("bedjet mcp: unhandled error answering a request")
            request_id = message.get("id") if isinstance(message, dict) else None
            response = _rpc_error(request_id, INTERNAL_ERROR, "internal error")
        if response is not None:
            emit(_encode(response))

    while True:
        chunk = await reader.read(_READ_CHUNK)
        if not chunk:
            if buffer and not discarding:
                await process(bytes(buffer))
            return
        buffer += chunk
        while True:
            newline = buffer.find(b"\n")
            if newline == -1:
                if len(buffer) > max_bytes:
                    if not discarding:
                        emit(_encode(_rpc_error(None, PARSE_ERROR, "message too large")))
                        discarding = True
                    buffer.clear()
                break
            line = bytes(buffer[:newline])
            del buffer[: newline + 1]
            if discarding:
                discarding = False  # that newline ended the oversized message
                continue
            if len(line) > max_bytes:
                emit(_encode(_rpc_error(None, PARSE_ERROR, "message too large")))
                continue
            await process(line)


def _encode(message: dict[str, Any]) -> str:
    return json.dumps(message, separators=(",", ":"))


async def run_stdio(endpoint: DaemonEndpoint, *, version: str = "0") -> None:
    """Serve MCP on this process's stdin and stdout until stdin closes.

    stdout is the protocol channel: nothing else may be printed to it. Logging goes to
    stderr, which is the default for :mod:`logging`.
    """
    loop = asyncio.get_running_loop()
    reader = asyncio.StreamReader()
    await loop.connect_read_pipe(lambda: asyncio.StreamReaderProtocol(reader), sys.stdin)

    def emit(line: str) -> None:
        print(line, flush=True)

    server = McpServer(DaemonClient(endpoint), version=version)
    log.info("bedjet mcp: serving %d tools for the daemon at %s", len(server.tools), endpoint.base)
    try:
        await serve_lines(server, reader, emit)
    finally:
        await server.close()
