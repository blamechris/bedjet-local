"""The MCP server, driven against the real HTTP adapter over a loopback socket.

The device underneath is :class:`MockTransport`; nothing here reaches Bluetooth. What is
being tested is that an agent talking MCP gets the same three failure modes the HTTP API
distinguishes — and that the client refuses to carry the token anywhere ADR-0005 decision 4
does not allow, before any request is made.
"""

from __future__ import annotations

import asyncio
import json
from typing import Any

import pytest
from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer

from bedjet_local.api import BedJetAPI, agent_contract, available_modes
from bedjet_local.cli import main
from bedjet_local.integrations import mcp_stdio
from bedjet_local.integrations.http_ws import ROUTES, ServerConfig, build_app
from bedjet_local.integrations.mcp_stdio import (
    EXCLUDED_OPERATIONS,
    LATEST_PROTOCOL_VERSION,
    DaemonClient,
    DaemonEndpoint,
    EndpointRefused,
    McpServer,
    build_tools,
    serve_lines,
)
from bedjet_local.protocol.constants import COMMAND_UUID, STATUS_UUID, StatusMode
from bedjet_local.service.session import DeviceSession
from bedjet_local.transport.mock import MockTransport
from tests.unit.test_decode import build_status

RUNNING = build_status(mode=StatusMode.COOL, target=50)
STANDBY = build_status(mode=StatusMode.STANDBY, target=50, min_temp=20, max_temp=80)

TOKEN = "a-token-long-enough-to-be-worth-having"


async def _daemon(
    transport: MockTransport,
    *,
    config: ServerConfig | None = None,
    initial: bytes | None = RUNNING,
) -> tuple[TestClient[web.Request, web.Application], DeviceSession, str]:
    session = DeviceSession(transport, "mock", settle_timeout=0.3, supervise_interval=0.02)
    await session.start()
    if initial is not None:
        transport.emit(STATUS_UUID, initial)
    app = build_app(BedJetAPI(session), config or ServerConfig())
    client = TestClient(TestServer(app, host="127.0.0.1"))
    await client.start_server()
    url = f"http://127.0.0.1:{client.server.port}"
    return client, session, url


def _mcp(url: str, token: str | None = None, *, timeout: float = 5.0) -> McpServer:
    return McpServer(DaemonClient(DaemonEndpoint(url=url, token=token), timeout=timeout))


async def _call(server: McpServer, name: str, arguments: dict[str, Any] | None = None) -> Any:
    response = await server.handle(
        {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "tools/call",
            "params": {"name": name, "arguments": arguments or {}},
        }
    )
    assert response is not None
    return response["result"]


def _payload(result: dict[str, Any]) -> Any:
    return json.loads(result["content"][0]["text"])


# ── where the client will send a token ─────────────────────────────────────────────────


@pytest.mark.parametrize(
    "url",
    [
        "http://127.0.0.1:8787",
        "http://localhost:8787",
        "http://[::1]:8787",
        "http://127.0.0.1:8787/",
    ],
)
def test_loopback_needs_no_token(url: str) -> None:
    DaemonEndpoint(url=url)


@pytest.mark.parametrize(
    "url",
    [
        "http://100.101.102.103:8787",
        "http://[fd7a:115c:a1e0::1]:8787",
        "http://bedroom-mac.tailnet-name.ts.net:8787",
        "https://bedroom-mac.tailnet-name.ts.net",
    ],
)
def test_tailnet_addresses_are_accepted_with_a_token_and_refused_without(url: str) -> None:
    DaemonEndpoint(url=url, token=TOKEN)
    with pytest.raises(EndpointRefused, match="without a token"):
        DaemonEndpoint(url=url)


@pytest.mark.parametrize(
    "url",
    [
        "http://192.168.1.20:8787",
        "http://10.0.0.5:8787",
        "https://bedroom-mac.local:8787",
        "http://example.com",
        "http://100.128.0.1:8787",  # just outside 100.64.0.0/10
    ],
)
def test_lan_and_internet_addresses_are_refused_even_with_a_token(url: str) -> None:
    """The point of ADR-0005 decision 4: a token on a home LAN is a token on a segment
    shared with every unmaintained device in the house. Refused before any request."""
    with pytest.raises(EndpointRefused, match="neither loopback nor a tailnet"):
        DaemonEndpoint(url=url, token=TOKEN)


@pytest.mark.parametrize(
    "url",
    [
        "ftp://127.0.0.1:8787",
        f"http://user:{TOKEN}@127.0.0.1:8787",
        "http://127.0.0.1:8787/api/v1",
        f"http://127.0.0.1:8787?token={TOKEN}",
        "http://127.0.0.1:8787#x",
        "http://127.0.0.1:notaport",
        "http://:8787",
    ],
)
def test_malformed_or_credential_carrying_urls_are_refused(url: str) -> None:
    with pytest.raises(EndpointRefused):
        DaemonEndpoint(url=url)


def test_a_token_the_daemon_would_refuse_is_refused_here_too() -> None:
    with pytest.raises(EndpointRefused, match="shorter than"):
        DaemonEndpoint(url="http://127.0.0.1:8787", token="hunter2")


def test_the_token_never_appears_in_the_repr() -> None:
    endpoint = DaemonEndpoint(url="http://100.101.102.103:8787", token=TOKEN)
    assert TOKEN not in repr(endpoint)
    assert TOKEN not in repr(DaemonClient(endpoint).endpoint)


def test_the_cli_refuses_a_lan_daemon_before_serving(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("BEDJET_TOKEN", TOKEN)
    assert main(["mcp", "--url", "http://192.168.1.20:8787"]) == 1


# ── the tools are the contract ──────────────────────────────────────────────────────────


def test_every_request_response_operation_is_a_tool_on_its_served_route() -> None:
    contract = agent_contract()
    tools = build_tools(contract)
    expected = {op["name"] for op in contract["operations"]} - EXCLUDED_OPERATIONS
    assert set(tools) == expected

    routes = {name: (method, path) for name, method, path, _ in ROUTES}
    for tool in tools.values():
        assert (tool.method, tool.path) == routes[tool.name]


def test_physical_commands_are_marked_destructive_and_reads_read_only() -> None:
    """MCP clients decide when to ask a human from these hints."""
    tools = build_tools()
    for name in ("turn_off", "set_mode", "set_temperature", "set_fan"):
        annotations = tools[name].definition["annotations"]
        assert tools[name].physical
        assert annotations["destructiveHint"] is True
        assert annotations["readOnlyHint"] is False
        assert "PHYSICAL ACTION" in tools[name].definition["description"]
    for name in ("get_state", "get_capabilities", "get_contract"):
        assert tools[name].definition["annotations"]["readOnlyHint"] is True
    assert tools["yield_link"].definition["annotations"]["destructiveHint"] is False


def test_tool_schemas_come_from_the_contract() -> None:
    tools = build_tools()
    mode_schema = tools["set_mode"].definition["inputSchema"]
    assert mode_schema["properties"]["mode"]["enum"] == list(available_modes())
    assert mode_schema["required"] == ["mode"]
    for tool in tools.values():
        assert tool.definition["inputSchema"]["additionalProperties"] is False
    assert "dry_run" in tools["turn_off"].definition["inputSchema"]["properties"]


# ── the protocol ────────────────────────────────────────────────────────────────────────


async def test_initialize_negotiates_and_hands_over_the_contract_doctrine() -> None:
    server = _mcp("http://127.0.0.1:1")
    response = await server.handle(
        {
            "jsonrpc": "2.0",
            "id": 0,
            "method": "initialize",
            "params": {"protocolVersion": "2025-03-26", "capabilities": {}},
        }
    )
    assert response is not None
    result = response["result"]
    assert result["protocolVersion"] == "2025-03-26"
    assert result["capabilities"] == {"tools": {"listChanged": False}}
    for item in agent_contract()["read_first"]:
        assert item in result["instructions"]

    unknown = await server.handle(
        {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "1999"}}
    )
    assert unknown is not None
    assert unknown["result"]["protocolVersion"] == LATEST_PROTOCOL_VERSION


async def test_notifications_get_no_answer_and_unknown_methods_get_an_error() -> None:
    server = _mcp("http://127.0.0.1:1")
    assert await server.handle({"jsonrpc": "2.0", "method": "notifications/initialized"}) is None
    assert await server.handle({"jsonrpc": "2.0", "id": 2, "method": "ping"}) == {
        "jsonrpc": "2.0",
        "id": 2,
        "result": {},
    }
    missing = await server.handle({"jsonrpc": "2.0", "id": 3, "method": "resources/list"})
    assert missing is not None and missing["error"]["code"] == -32601
    bad = await server.handle({"id": 4, "method": "ping"})
    assert bad is not None and bad["error"]["code"] == -32600
    unknown_tool = await server.handle(
        {"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {"name": "set_turbo"}}
    )
    assert unknown_tool is not None and unknown_tool["error"]["code"] == -32602


async def test_tools_list_lists_the_generated_tools() -> None:
    server = _mcp("http://127.0.0.1:1")
    response = await server.handle({"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
    assert response is not None
    names = {tool["name"] for tool in response["result"]["tools"]}
    assert names == set(build_tools())


async def test_the_stdio_loop_answers_requests_and_survives_garbage() -> None:
    server = _mcp("http://127.0.0.1:1")
    reader = asyncio.StreamReader()
    reader.feed_data(b"{not json\n")
    reader.feed_data(b"\n")
    reader.feed_data(b'{"jsonrpc":"2.0","method":"notifications/initialized"}\n')
    reader.feed_data(b'{"jsonrpc":"2.0","id":7,"method":"ping"}\n')
    reader.feed_eof()
    written: list[str] = []
    await serve_lines(server, reader, written.append)
    messages = [json.loads(line) for line in written]
    assert messages[0]["error"]["code"] == -32700
    assert messages[1] == {"jsonrpc": "2.0", "id": 7, "result": {}}
    assert len(messages) == 2
    assert all("\n" not in line for line in written)


async def test_an_oversized_line_is_refused_and_the_loop_carries_on() -> None:
    server = _mcp("http://127.0.0.1:1")
    reader = asyncio.StreamReader()
    reader.feed_data(b'{"pad":"' + b"x" * 200 + b'"}\n')
    reader.feed_data(b'{"jsonrpc":"2.0","id":8,"method":"ping"}\n')
    reader.feed_eof()
    written: list[str] = []
    await serve_lines(server, reader, written.append, max_bytes=64)
    messages = [json.loads(line) for line in written]
    assert messages[0]["error"]["code"] == -32700
    assert messages[1:] == [{"jsonrpc": "2.0", "id": 8, "result": {}}]


async def test_the_tail_of_an_oversized_message_is_never_parsed_as_a_message() -> None:
    """An oversized message that arrives in pieces is discarded through its own newline.
    Here its tail is itself valid JSON-RPC — answering it would execute a request the
    client never sent as a request."""
    server = _mcp("http://127.0.0.1:1")
    reader = asyncio.StreamReader()
    written: list[str] = []
    task = asyncio.create_task(serve_lines(server, reader, written.append, max_bytes=64))
    reader.feed_data(b"x" * 200)
    await asyncio.sleep(0.01)
    reader.feed_data(b'{"jsonrpc":"2.0","id":9,"method":"ping"}\n')
    reader.feed_data(b'{"jsonrpc":"2.0","id":10,"method":"ping"}\n')
    reader.feed_eof()
    await task
    messages = [json.loads(line) for line in written]
    assert [m.get("id") for m in messages] == [None, 10]
    assert messages[0]["error"]["code"] == -32700


async def test_an_unexpected_error_answers_the_request_and_keeps_the_loop_alive(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    server = _mcp("http://127.0.0.1:1")

    async def explode(_message: Any) -> Any:
        raise RuntimeError("bug")

    monkeypatch.setattr(server, "handle", explode)
    reader = asyncio.StreamReader()
    reader.feed_data(b'{"jsonrpc":"2.0","id":11,"method":"ping"}\n')
    reader.feed_data(b'{"jsonrpc":"2.0","id":12,"method":"ping"}\n')
    reader.feed_eof()
    written: list[str] = []
    await serve_lines(server, reader, written.append)
    messages = [json.loads(line) for line in written]
    assert [(m["id"], m["error"]["code"]) for m in messages] == [(11, -32603), (12, -32603)]


# ── end to end, against the real HTTP adapter ───────────────────────────────────────────


async def test_get_state_returns_the_daemons_snapshot() -> None:
    transport = MockTransport()
    client, session, url = await _daemon(transport)
    server = _mcp(url)
    try:
        result = await _call(server, "get_state")
        assert result["isError"] is False
        state = _payload(result)
        assert state["available"] is True
        assert state["mode"] == "cool"
    finally:
        await server.close()
        await client.close()
        await session.stop()


async def test_a_verified_command_goes_through_and_a_dry_run_sends_nothing() -> None:
    transport = MockTransport()
    client, session, url = await _daemon(transport)
    server = _mcp(url)
    try:
        rehearsal = _payload(await _call(server, "turn_off", {"dry_run": True}))
        assert rehearsal["dry_run"] is True and rehearsal["sent"] is None
        assert transport.writes == []

        async def respond() -> None:
            await asyncio.sleep(0.05)
            transport.emit(STATUS_UUID, STANDBY)

        task = asyncio.create_task(respond())
        result = await _call(server, "turn_off")
        await task
        assert result["isError"] is False
        assert _payload(result)["sent"] == "01 01"
        assert transport.writes == [(COMMAND_UUID, bytes([0x01, 0x01]))]
    finally:
        await server.close()
        await client.close()
        await session.stop()


async def test_refused_and_unverified_stay_distinct_through_mcp() -> None:
    """The distinction the whole taxonomy exists for, surviving one more translation: an
    agent must be told whether the device was written to, and what that permits."""
    transport = MockTransport()
    client, session, url = await _daemon(transport)
    server = _mcp(url)
    modes = agent_contract()["failure_modes"]
    try:
        refused = await _call(server, "set_mode", {"mode": "turbo"})
        assert refused["isError"] is True
        body = _payload(refused)
        assert body["error"] == "refused"
        assert body["http_status"] == 409
        assert body["device_was_written_to"] is False
        assert body["response"] == modes["refused"]["response"]
        assert transport.writes == []

        unverified = await _call(server, "turn_off")
        body = _payload(unverified)
        assert unverified["isError"] is True
        assert body["error"] == "unverified"
        assert body["device_was_written_to"] is True
        assert "Never blind-retry" in body["response"]
    finally:
        await server.close()
        await client.close()
        await session.stop()


async def test_a_yielded_link_reads_as_unavailable() -> None:
    transport = MockTransport()
    client, session, url = await _daemon(transport)
    server = _mcp(url)
    try:
        assert (await _call(server, "yield_link", {"seconds": 60}))["isError"] is False
        body = _payload(await _call(server, "turn_off"))
        assert body["error"] == "unavailable"
        assert body["device_was_written_to"] is False
        assert transport.writes == []
    finally:
        await server.close()
        await client.close()
        await session.stop()


async def test_undeclared_arguments_are_refused_without_a_request() -> None:
    transport = MockTransport()
    client, session, url = await _daemon(transport)
    server = _mcp(url)
    try:
        result = await _call(server, "set_mode", {"mode": "cool", "unlock": True})
        assert result["isError"] is True
        assert "nothing was sent" in _payload(result)["detail"]
        assert transport.writes == []
    finally:
        await server.close()
        await client.close()
        await session.stop()


async def test_the_token_is_sent_as_a_header_and_a_wrong_one_is_explained() -> None:
    transport = MockTransport()
    client, session, url = await _daemon(transport, config=ServerConfig(token=TOKEN))
    good = _mcp(url, TOKEN)
    bad = _mcp(url, "x" * 32)
    anonymous = _mcp(url)
    try:
        assert (await _call(good, "get_state"))["isError"] is False

        for server in (bad, anonymous):
            result = await _call(server, "get_state")
            assert result["isError"] is True
            body = _payload(result)
            assert body["http_status"] == 401
            assert "BEDJET_TOKEN" in body["response"]
            assert TOKEN not in result["content"][0]["text"]
    finally:
        for server in (good, bad, anonymous):
            await server.close()
        await client.close()
        await session.stop()


# ── when the daemon does not answer cleanly ─────────────────────────────────────────────


async def _fake_daemon(handler: Any) -> tuple[TestClient[web.Request, web.Application], str]:
    app = web.Application()
    app.router.add_route("*", "/{tail:.*}", handler)
    client = TestClient(TestServer(app, host="127.0.0.1"))
    await client.start_server()
    return client, f"http://127.0.0.1:{client.server.port}"


async def test_a_daemon_that_is_not_running_means_nothing_was_sent() -> None:
    async def ok(_request: web.Request) -> web.Response:
        return web.Response()

    fake, url = await _fake_daemon(ok)
    await fake.close()  # the port is now closed
    server = _mcp(url)
    try:
        body = _payload(await _call(server, "turn_off"))
        assert body["error"] == "daemon_unreachable"
        assert body["device_was_written_to"] is False
    finally:
        await server.close()


async def test_a_connection_lost_mid_command_is_unverified_and_mid_read_is_retryable() -> None:
    """Connected, sent, then no answer: for a physical command the heater may have obeyed,
    so it must read as unverified — never as an ordinary, retryable error."""

    async def hang(_request: web.Request) -> web.Response:
        await asyncio.sleep(5)
        return web.Response()

    fake, url = await _fake_daemon(hang)
    server = _mcp(url, timeout=0.2)
    try:
        body = _payload(await _call(server, "set_fan", {"percent": 50}))
        assert body["error"] == "unverified"
        assert body["device_was_written_to"] is True

        body = _payload(await _call(server, "get_state"))
        assert body["error"] == "connection_failed"
        assert body["device_was_written_to"] is False
    finally:
        await server.close()
        await fake.close()


async def test_an_unexpected_500_on_a_command_is_treated_as_unverified() -> None:
    async def boom(_request: web.Request) -> web.Response:
        return web.Response(status=500, text="internal error")

    fake, url = await _fake_daemon(boom)
    server = _mcp(url)
    try:
        body = _payload(await _call(server, "turn_off"))
        assert body["http_status"] == 500
        assert body["device_was_written_to"] is True
    finally:
        await server.close()
        await fake.close()


async def test_a_redirect_is_not_followed() -> None:
    """A redirect would carry the request, and its token, somewhere the endpoint check
    never saw."""
    seen: list[str] = []

    async def redirect(request: web.Request) -> web.Response:
        seen.append(request.path)
        raise web.HTTPTemporaryRedirect("http://192.168.1.20:8787/api/v1/state")

    fake, url = await _fake_daemon(redirect)
    server = _mcp(url, TOKEN)
    try:
        result = await _call(server, "get_state")
        assert result["isError"] is True
        assert _payload(result)["http_status"] == 307
        assert seen == ["/api/v1/state"]
    finally:
        await server.close()
        await fake.close()


async def test_an_answer_that_is_not_json_is_an_error_and_unverified_for_a_command() -> None:
    """A 200 whose body cannot be read is not a success: for a physical command the daemon
    may have acted, so it reads as unverified. Non-UTF-8 bytes must not crash the server."""

    async def garbled(_request: web.Request) -> web.Response:
        return web.Response(body=b"\xff\xfe not json", content_type="application/json")

    fake, url = await _fake_daemon(garbled)
    server = _mcp(url)
    try:
        command = await _call(server, "turn_off")
        assert command["isError"] is True
        body = _payload(command)
        assert body["error"] == "invalid_response"
        assert body["device_was_written_to"] is True

        read = _payload(await _call(server, "get_state"))
        assert read["error"] == "invalid_response"
        assert read["device_was_written_to"] is False
    finally:
        await server.close()
        await fake.close()


async def test_a_non_json_rejection_says_nothing_was_written() -> None:
    """A 4xx is a rejection whatever produced its body: nothing reached the device."""

    async def html_401(_request: web.Request) -> web.Response:
        return web.Response(status=401, text="<html>no</html>", content_type="text/html")

    fake, url = await _fake_daemon(html_401)
    server = _mcp(url)
    try:
        body = _payload(await _call(server, "turn_off"))
        assert body["error"] == "invalid_response"
        assert body["http_status"] == 401
        assert body["device_was_written_to"] is False
    finally:
        await server.close()
        await fake.close()


async def test_an_oversized_answer_is_not_read_into_memory(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setattr(mcp_stdio, "MAX_RESPONSE_BYTES", 1024)

    async def huge(_request: web.Request) -> web.Response:
        return web.json_response({"pad": "x" * 10_000})

    fake, url = await _fake_daemon(huge)
    server = _mcp(url)
    try:
        body = _payload(await _call(server, "set_fan", {"percent": 50}))
        assert body["error"] == "invalid_response"
        assert "larger than 1024 bytes" in body["detail"]
        assert body["device_was_written_to"] is True
    finally:
        await server.close()
        await fake.close()


async def test_an_unexpected_error_in_a_tool_call_is_unverified_for_a_command(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """A bug between sending and answering must not read as 'nothing happened'."""
    server = _mcp("http://127.0.0.1:1")

    async def explode(_tool: Any, _arguments: Any) -> Any:
        raise RuntimeError("bug")

    monkeypatch.setattr(server, "call_tool", explode)
    command = _payload(await _call(server, "turn_off"))
    assert command["error"] == "unverified"
    assert command["device_was_written_to"] is True
    read = _payload(await _call(server, "get_state"))
    assert read["error"] == "connection_failed"
    assert read["device_was_written_to"] is False


class _ChunkReader:
    """Hands ``serve_lines`` exactly one chunk per read, so a test that means to split a
    message across reads really does — a StreamReader may coalesce whatever was fed."""

    def __init__(self, chunks: list[bytes]) -> None:
        self._chunks = list(chunks)
        self.reads = 0

    async def read(self, n: int = -1) -> bytes:
        self.reads += 1
        return self._chunks.pop(0) if self._chunks else b""


async def _frame(chunks: list[bytes], *, max_bytes: int) -> list[Any]:
    server = _mcp("http://127.0.0.1:1")
    reader = _ChunkReader(chunks)
    written: list[str] = []
    await serve_lines(server, reader, written.append, max_bytes=max_bytes)
    assert reader.reads == len(chunks) + 1  # every chunk, then EOF
    return [json.loads(line) for line in written]


async def test_crlf_framed_messages_are_accepted() -> None:
    first = b'{"jsonrpc":"2.0","id":1,"method":"ping"}\r\n'
    second = b'{"jsonrpc":"2.0","id":2,"method":"ping"}\r\n'
    messages = await _frame([first, second], max_bytes=1024)
    assert messages == [
        {"jsonrpc": "2.0", "id": 1, "result": {}},
        {"jsonrpc": "2.0", "id": 2, "result": {}},
    ]


async def test_a_message_of_exactly_max_bytes_is_accepted() -> None:
    line = b'{"jsonrpc":"2.0","id":1,"method":"ping"}'
    messages = await _frame([line + b"\n"], max_bytes=len(line))
    assert messages == [{"jsonrpc": "2.0", "id": 1, "result": {}}]
    refused = await _frame([line + b"\n"], max_bytes=len(line) - 1)
    assert refused[0]["error"]["code"] == -32700


async def test_a_final_message_without_a_newline_is_still_answered() -> None:
    messages = await _frame([b'{"jsonrpc":"2.0","id":3,"method":"ping"}'], max_bytes=1024)
    assert messages == [{"jsonrpc": "2.0", "id": 3, "result": {}}]


async def test_an_overflow_across_many_chunks_is_reported_once_and_discarded_whole() -> None:
    chunks = [b"x" * 100, b"y" * 100, b"z" * 100, b'{"jsonrpc":"2.0","id":4,"method":"ping"}\n']
    chunks.append(b'{"jsonrpc":"2.0","id":5,"method":"ping"}\n')
    messages = await _frame(chunks, max_bytes=64)
    assert [m.get("id") for m in messages] == [None, 5]
    assert messages[0]["error"]["code"] == -32700


async def test_a_4xx_the_daemon_never_sends_keeps_the_conservative_reading() -> None:
    """A 408 or 499 comes from something in front of the daemon, which may already have
    forwarded the command."""

    async def proxy_timeout(_request: web.Request) -> web.Response:
        return web.Response(status=408, text="<html>timeout</html>", content_type="text/html")

    fake, url = await _fake_daemon(proxy_timeout)
    server = _mcp(url)
    try:
        body = _payload(await _call(server, "turn_off"))
        assert body["http_status"] == 408
        assert body["device_was_written_to"] is True
    finally:
        await server.close()
        await fake.close()
