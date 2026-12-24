"""The HTTP + WebSocket adapter, driven end to end over a real loopback socket.

Two things are being tested, and the second matters more than the first. One: the adapter
translates faithfully — the three API failure modes have to arrive as three different status
codes, because a client that cannot tell "nothing was sent" from "we do not know what
happened" will retry the wrong one. Two: **this server can switch on a heater**, so the
tests that assert it refuses to expose itself are load-bearing, not box-ticking.
"""

from __future__ import annotations

import asyncio

import pytest
from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer

from bedjet_local.api import CONTRACT_VERSION, BedJetAPI, agent_contract
from bedjet_local.integrations.http_ws import (
    FAILURE_MODE_STATUS,
    ROUTES,
    ConfigurationRefused,
    ServerConfig,
    UnauthorizedWatch,
    build_app,
    host_is_permitted,
    hostname_of,
)
from bedjet_local.protocol.constants import COMMAND_UUID, STATUS_UUID, StatusMode
from bedjet_local.service.session import DeviceSession
from bedjet_local.transport.mock import MockTransport
from tests.unit.test_decode import build_status

RUNNING = build_status(mode=StatusMode.COOL, target=50)
STANDBY = build_status(mode=StatusMode.STANDBY, target=50, min_temp=20, max_temp=80)

TOKEN = "a-token-long-enough-to-be-worth-having"


async def _client(
    transport: MockTransport,
    *,
    config: ServerConfig | None = None,
    initial: bytes | None = RUNNING,
) -> tuple[TestClient[web.Request, web.Application], DeviceSession]:
    session = DeviceSession(transport, "mock", settle_timeout=0.3, supervise_interval=0.02)
    await session.start()
    if initial is not None:
        transport.emit(STATUS_UUID, initial)
    app = build_app(BedJetAPI(session), config or ServerConfig())
    client = TestClient(TestServer(app))
    await client.start_server()
    return client, session


# ── exposure ────────────────────────────────────────────────────────────────────────────


def test_binding_beyond_loopback_without_a_token_is_refused_not_warned() -> None:
    """The failure mode this prevents is a heater API answering anything on the LAN that
    can guess a port. A warning would be read once and then scrolled past."""
    with pytest.raises(ConfigurationRefused, match="without a token"):
        ServerConfig(host="0.0.0.0")

    ServerConfig(host="0.0.0.0", token=TOKEN)  # with a token, fine


def test_a_token_too_short_to_matter_is_refused() -> None:
    with pytest.raises(ConfigurationRefused, match="too short"):
        ServerConfig(host="0.0.0.0", token="hunter2")


def test_loopback_addresses_are_recognised_in_both_families() -> None:
    ServerConfig(host="127.0.0.1")
    ServerConfig(host="::1")
    ServerConfig(host="localhost")


# ── repeated refusals: logged, never locked out (#54) ─────────────────────────────────────


class _Clock:
    def __init__(self) -> None:
        self.now = 1_000.0

    def __call__(self) -> float:
        return self.now


def _warnings(caplog: pytest.LogCaptureFixture) -> list[str]:
    return [
        r.getMessage()
        for r in caplog.records
        if "refused for a missing or wrong token" in r.getMessage()
    ]


def test_refusals_below_the_threshold_log_nothing(caplog: pytest.LogCaptureFixture) -> None:
    clock = _Clock()
    watch = UnauthorizedWatch(clock, threshold=5, window_s=60)
    for _ in range(4):
        assert not watch.refused("100.64.0.7")
        clock.now += 1
    assert _warnings(caplog) == []


def test_the_threshold_within_the_window_logs_one_warning_naming_the_peer(
    caplog: pytest.LogCaptureFixture,
) -> None:
    clock = _Clock()
    watch = UnauthorizedWatch(clock, threshold=5, window_s=60)
    results = []
    for _ in range(12):
        results.append(watch.refused("100.64.0.7"))
        clock.now += 1
    assert results.count(True) == 1 and results[4] is True
    (message,) = _warnings(caplog)
    assert "100.64.0.7" in message and "Nobody is locked out" in message


def test_refusals_spread_wider_than_the_window_never_warn(caplog: pytest.LogCaptureFixture) -> None:
    clock = _Clock()
    watch = UnauthorizedWatch(clock, threshold=5, window_s=60)
    for _ in range(50):
        watch.refused("100.64.0.7")
        clock.now += 16  # 5 refusals span 64 s
    assert _warnings(caplog) == []


def test_a_peer_still_refused_is_warned_about_again_once_per_window(
    caplog: pytest.LogCaptureFixture,
) -> None:
    clock = _Clock()
    watch = UnauthorizedWatch(clock, threshold=5, window_s=60)
    for _ in range(130):  # 130 s at one a second
        watch.refused("100.64.0.7")
        clock.now += 1
    assert len(_warnings(caplog)) == 3  # at 4 s, 64 s and 124 s


def test_peers_are_counted_separately(caplog: pytest.LogCaptureFixture) -> None:
    clock = _Clock()
    watch = UnauthorizedWatch(clock, threshold=5, window_s=60)
    for i in range(8):
        watch.refused(f"100.64.0.{i % 2}")  # four each
    assert _warnings(caplog) == []


def test_tracked_peers_are_bounded() -> None:
    clock = _Clock()
    watch = UnauthorizedWatch(clock, threshold=5, window_s=60, max_peers=3)
    for i in range(10):
        watch.refused(f"10.0.0.{i}")
    assert len(watch._refusals) == 3
    # The most recently heard peers are the ones kept.
    assert list(watch._refusals) == ["10.0.0.7", "10.0.0.8", "10.0.0.9"]


def test_the_window_boundary_is_inclusive_and_so_is_the_cooldown(
    caplog: pytest.LogCaptureFixture,
) -> None:
    clock = _Clock()
    watch = UnauthorizedWatch(clock, threshold=5, window_s=60)
    for _ in range(4):
        watch.refused("100.64.0.7")
        clock.now += 15
    assert watch.refused("100.64.0.7")  # five refusals spanning exactly 60 s

    burst = UnauthorizedWatch(clock, threshold=5, window_s=60)
    start = clock.now
    assert [burst.refused("100.64.0.9") for _ in range(5)] == [False] * 4 + [True]
    clock.now = start + 59.999
    assert not burst.refused("100.64.0.9")  # in the window, but still inside the cooldown
    clock.now = start + 60
    assert burst.refused("100.64.0.9")  # exactly one window after the last warning

    late = UnauthorizedWatch(_Clock(), threshold=5, window_s=60)
    for _ in range(4):
        late.refused("100.64.0.8")
        late._clock.now += 15.001  # type: ignore[attr-defined]
    assert not late.refused("100.64.0.8")  # five refusals spanning just over 60 s
    assert len(_warnings(caplog)) == 3


def test_quiet_peers_are_pruned_and_evicted_peers_lose_their_cooldown() -> None:
    clock = _Clock()
    watch = UnauthorizedWatch(clock, threshold=2, window_s=60, max_peers=3)
    watch.refused("10.0.0.1")
    assert watch.refused("10.0.0.1")  # warned, so it has a cooldown
    clock.now += 61
    watch.refused("10.0.0.2")  # the first peer has gone quiet: pruned on the way in
    assert list(watch._refusals) == ["10.0.0.2"]
    assert "10.0.0.1" not in watch._warned_at
    watch.refused("10.0.0.3")
    watch.refused("10.0.0.4")
    watch.refused("10.0.0.5")  # full of live peers: the least recently refused goes
    assert list(watch._refusals) == ["10.0.0.3", "10.0.0.4", "10.0.0.5"]


async def test_a_failing_observer_does_not_change_the_401(monkeypatch: pytest.MonkeyPatch) -> None:
    def broken(self: UnauthorizedWatch, peer: str | None) -> bool:
        raise RuntimeError("log handler is broken")

    monkeypatch.setattr(UnauthorizedWatch, "refused", broken)
    transport = MockTransport()
    client, session = await _client(transport, config=ServerConfig(token=TOKEN))
    try:
        response = await client.get("/api/v1/state", headers={"Authorization": "Bearer wrong"})
        assert response.status == 401
        assert (await response.json())["error"] == "unauthorized"
    finally:
        await client.close()
        await session.stop()


async def test_repeated_wrong_tokens_are_logged_without_the_value_and_lock_nobody_out(
    caplog: pytest.LogCaptureFixture,
) -> None:
    transport = MockTransport()
    client, session = await _client(transport, config=ServerConfig(token=TOKEN))
    guess = "not-the-token-but-long-enough"
    try:
        for _ in range(UnauthorizedWatch.THRESHOLD * 2):
            response = await client.get(
                "/api/v1/state", headers={"Authorization": f"Bearer {guess}"}
            )
            assert response.status == 401
        (message,) = _warnings(caplog)  # once, not once per refusal
        assert "127.0.0.1" in message
        assert guess not in caplog.text and TOKEN not in caplog.text

        # No lockout: the right token still works straight away.
        ok = await client.get("/api/v1/state", headers={"Authorization": f"Bearer {TOKEN}"})
        assert ok.status == 200
    finally:
        await client.close()
        await session.stop()


async def test_the_token_is_required_and_only_in_a_header() -> None:
    transport = MockTransport()
    client, session = await _client(transport, config=ServerConfig(token=TOKEN))
    try:
        assert (await client.get("/api/v1/state")).status == 401

        # A query parameter must NOT work: URLs end up in logs, proxies and history.
        assert (await client.get(f"/api/v1/state?token={TOKEN}")).status == 401

        response = await client.get("/api/v1/state", headers={"Authorization": f"Bearer {TOKEN}"})
        assert response.status == 200
    finally:
        await client.close()
        await session.stop()


async def test_health_answers_without_a_credential_and_says_nothing_about_the_device() -> None:
    transport = MockTransport()
    client, session = await _client(transport, config=ServerConfig(token=TOKEN))
    try:
        response = await client.get("/healthz")
        assert response.status == 200
        assert await response.json() == {"status": "ok"}
    finally:
        await client.close()
        await session.stop()


async def test_a_request_carrying_an_origin_is_refused() -> None:
    """Only browsers send Origin, and no browser has business commanding this heater. This
    is the outbound half of the DNS-rebinding defence."""
    transport = MockTransport()
    client, session = await _client(transport)
    try:
        response = await client.get("/api/v1/state", headers={"Origin": "https://example.invalid"})
        assert response.status == 403
        assert (await response.json())["error"] == "forbidden"
    finally:
        await client.close()
        await session.stop()


def test_an_ip_literal_host_is_accepted_including_the_lan_case() -> None:
    """The bug this covers: bound to 0.0.0.0 with a token, a LAN client sends the server's
    own address in Host — and rejecting it would break the exact deployment ADR-0004
    supports. An IP literal cannot be a rebinding target: rebinding needs a *name*."""
    config = ServerConfig(host="0.0.0.0", token=TOKEN)
    assert host_is_permitted("192.168.1.50:8787", config) is True
    assert host_is_permitted("[fe80::1]:8787", config) is True
    assert host_is_permitted("attacker.invalid:8787", config) is False


def test_a_named_host_passes_only_when_it_was_allowed() -> None:
    config = ServerConfig(host="0.0.0.0", token=TOKEN, allowed_hosts=frozenset({"pi.local"}))
    assert host_is_permitted("pi.local:8787", config) is True
    assert host_is_permitted("PI.LOCAL", config) is True, "hostnames are case-insensitive"
    assert host_is_permitted("evil.invalid", config) is False


def test_ipv6_host_headers_survive_the_port_split() -> None:
    """``split(":")[0]`` turns ``[::1]:8787`` into ``[`` and would reject loopback itself."""
    assert hostname_of("[::1]:8787") == "::1"
    assert hostname_of("::1") == "::1"
    assert hostname_of("localhost:8787") == "localhost"
    assert hostname_of("localhost") == "localhost"


def test_a_host_header_with_anything_but_host_and_port_is_not_read_as_a_host() -> None:
    """``localhost:8787@evil.invalid`` used to parse as ``localhost``. A value must be
    exactly ``host[:port]``; userinfo, paths, queries, bad ports and junk give ``None``."""
    for junk in (
        "localhost:8787@evil.invalid",
        "evil.invalid@localhost",
        "localhost/evil",
        "localhost?x=1",
        "localhost#x",
        "localhost:",
        "localhost:http",
        "localhost:99999",
        "local host",
        "[::1",
        "[::1]junk",
        "",
        "   ",
    ):
        assert hostname_of(junk) is None, junk
    assert hostname_of("LOCALHOST:8787") == "localhost"
    assert hostname_of("127.0.0.1:8787") == "127.0.0.1"
    assert hostname_of("127.0.0.1") == "127.0.0.1"


def test_a_malformed_or_empty_host_is_not_permitted() -> None:
    config = ServerConfig()
    assert host_is_permitted("localhost:8787", config) is True
    assert host_is_permitted("localhost:8787@evil.invalid", config) is False
    assert host_is_permitted("127.0.0.1:8787@evil.invalid", config) is False
    assert host_is_permitted("", config) is False


def test_allowed_hosts_match_in_every_form_they_are_given() -> None:
    config = ServerConfig(
        host="0.0.0.0",
        token=TOKEN,
        allowed_hosts=frozenset({"pi.local:8787", "bed_jet.lan", "[fe80::2]:8787"}),
    )
    assert host_is_permitted("pi.local", config) is True
    assert host_is_permitted("pi.local:9999", config) is True, "the port is not compared"
    assert host_is_permitted("bed_jet.lan:8787", config) is True
    assert host_is_permitted("[fe80::2]:8787", config) is True
    assert host_is_permitted("pi.local.", config) is False, "a trailing dot is a different name"


def test_an_allowed_host_that_could_never_match_is_refused_at_startup() -> None:
    for entry in ("http://pi.local", "pi.local/", "pi local", "pi.local:port"):
        with pytest.raises(ConfigurationRefused):
            ServerConfig(host="0.0.0.0", token=TOKEN, allowed_hosts=frozenset({entry}))


def test_an_ipv6_zone_id_must_be_ordinary_characters() -> None:
    assert hostname_of("fe80::1%eth0") == "fe80::1%eth0"
    assert hostname_of("[fe80::1%25eth0]:8787") == "fe80::1%25eth0"
    assert hostname_of("fe80::1%eth0/x") is None
    assert hostname_of("fe80::1%eth 0") is None


async def test_an_empty_host_is_refused_everywhere_but_healthz() -> None:
    transport = MockTransport()
    client, session = await _client(transport)
    try:
        refused = await client.get("/api/v1/state", headers={"Host": ""})
        assert refused.status == 403
        page = await client.get("/", headers={"Host": ""})
        assert page.status == 403
        health = await client.get("/healthz", headers={"Host": ""})
        assert health.status == 200
    finally:
        await client.close()
        await session.stop()


async def test_every_response_forbids_content_type_sniffing() -> None:
    transport = MockTransport()
    client, session = await _client(transport)
    try:
        for path in ("/", "/manifest.webmanifest", "/icon-192.png", "/healthz", "/api/v1/state"):
            response = await client.get(path)
            assert response.headers.get("X-Content-Type-Options") == "nosniff", path
        refused = await client.get("/api/v1/state", headers={"Host": "attacker.invalid"})
        assert refused.headers.get("X-Content-Type-Options") == "nosniff"
        missing = await client.get("/no-such-page")
        assert missing.status == 404
        assert missing.headers.get("X-Content-Type-Options") == "nosniff"
        async with client.ws_connect("/api/v1/ws") as socket:
            assert socket._response.headers.get("X-Content-Type-Options") == "nosniff"
    finally:
        await client.close()
        await session.stop()


async def test_an_unrecognised_host_header_is_refused() -> None:
    """DNS rebinding arrives as a request that reached this port by resolving somebody
    else's name to 127.0.0.1. A request genuinely addressed to us names us."""
    transport = MockTransport()
    client, session = await _client(transport)
    try:
        response = await client.get("/api/v1/state", headers={"Host": "attacker.invalid"})
        assert response.status == 403
    finally:
        await client.close()
        await session.stop()


# ── reading ─────────────────────────────────────────────────────────────────────────────


async def test_state_is_the_snapshot_verbatim() -> None:
    transport = MockTransport()
    client, session = await _client(transport)
    try:
        body = await (await client.get("/api/v1/state")).json()
        assert body["mode"] == "cool"
        assert body["available"] is True
        assert body["min_target_c"] == 19.0
    finally:
        await client.close()
        await session.stop()


async def test_capabilities_do_not_advertise_a_locked_mode() -> None:
    transport = MockTransport()
    client, session = await _client(transport)
    try:
        body = await (await client.get("/api/v1/capabilities")).json()
        assert "turbo" not in body["modes"]
    finally:
        await client.close()
        await session.stop()


# ── commanding ──────────────────────────────────────────────────────────────────────────


async def test_a_verified_command_returns_what_went_on_the_wire() -> None:
    transport = MockTransport()
    client, session = await _client(transport)

    async def respond() -> None:
        await asyncio.sleep(0.05)
        transport.emit(STATUS_UUID, STANDBY)

    task = asyncio.create_task(respond())
    try:
        body = await (await client.post("/api/v1/command/off")).json()
        await task
        assert body["ok"] is True
        assert body["changed"] is True
        assert body["sent"] == "01 01"
        assert transport.writes == [(COMMAND_UUID, bytes([0x01, 0x01]))]
    finally:
        await client.close()
        await session.stop()


async def test_a_satisfied_request_is_a_200_not_an_error() -> None:
    """An automation that switches the heater off nightly must not page somebody because it
    was already off."""
    transport = MockTransport()
    client, session = await _client(transport, initial=STANDBY)
    try:
        response = await client.post("/api/v1/command/off")
        assert response.status == 200
        body = await response.json()
        assert body["ok"] is True and body["changed"] is False
        assert body["sent"] is None
        assert transport.writes == []
    finally:
        await client.close()
        await session.stop()


async def test_unverified_is_502_and_refused_is_409() -> None:
    """The distinction the whole error taxonomy exists for. 409: nothing was sent, and
    retrying unchanged will refuse again. 502: bytes went out and the device did not
    visibly obey — which may mean it obeyed and we lost the confirmation. A client must
    never respond to those two the same way."""
    transport = MockTransport()
    client, session = await _client(transport)
    try:
        refused = await client.post("/api/v1/command/mode", json={"mode": "turbo"})
        assert refused.status == 409
        assert (await refused.json())["error"] == "refused"
        assert transport.writes == [], "a refusal must not reach the device"

        unverified = await client.post("/api/v1/command/off")
        assert unverified.status == 502
        assert (await unverified.json())["error"] == "unverified"
        assert transport.writes, "the bytes did go out — that is what makes it unverified"
    finally:
        await client.close()
        await session.stop()


async def test_commands_against_a_yielded_link_are_503() -> None:
    transport = MockTransport()
    client, session = await _client(transport)
    try:
        yielded = await client.post("/api/v1/link/yield", json={"seconds": 60})
        assert yielded.status == 200
        assert (await yielded.json())["link"] == "yielded"

        response = await client.post("/api/v1/command/off")
        assert response.status == 503
        assert (await response.json())["error"] == "unavailable"
        assert transport.writes == []
    finally:
        await client.close()
        await session.stop()


async def test_malformed_requests_are_400_and_send_nothing() -> None:
    transport = MockTransport()
    client, session = await _client(transport)
    try:
        assert (await client.post("/api/v1/command/mode", json={})).status == 400
        assert (await client.post("/api/v1/command/fan", json={"percent": "fast"})).status == 400
        assert (
            await client.post(
                "/api/v1/command/off",
                data="{not json",
                headers={"Content-Type": "application/json"},
            )
        ).status == 400
        assert transport.writes == []
    finally:
        await client.close()
        await session.stop()


async def test_a_dry_run_over_http_writes_nothing() -> None:
    transport = MockTransport()
    client, session = await _client(transport)
    try:
        body = await (await client.post("/api/v1/command/off", json={"dry_run": True})).json()
        assert body["dry_run"] is True
        assert body["sent"] is None
        assert transport.writes == []
    finally:
        await client.close()
        await session.stop()


# ── the socket ──────────────────────────────────────────────────────────────────────────


async def test_the_websocket_pushes_the_current_state_then_changes() -> None:
    transport = MockTransport()
    client, session = await _client(transport)
    try:
        async with client.ws_connect("/api/v1/ws") as socket:
            first = await asyncio.wait_for(socket.receive_json(), timeout=2.0)
            assert first["type"] == "state"
            assert first["state"]["mode"] == "cool"

            transport.emit(STATUS_UUID, STANDBY)
            while True:
                message = await asyncio.wait_for(socket.receive_json(), timeout=2.0)
                if message["state"]["mode"] == "standby":
                    break
    finally:
        await client.close()
        await session.stop()


async def test_the_websocket_requires_the_token_too() -> None:
    transport = MockTransport()
    client, session = await _client(transport, config=ServerConfig(token=TOKEN))
    try:
        with pytest.raises(Exception, match="401"):
            async with client.ws_connect("/api/v1/ws"):
                pass
    finally:
        await client.close()
        await session.stop()


# ── the agent-facing contract (ADR-0005 decision 1) ─────────────────────────────────────


def test_the_contract_names_exactly_the_routes_this_adapter_serves() -> None:
    """The parity test both module docstrings promise. ``build_app`` registers from
    ``ROUTES`` and ``handle_contract`` describes ``ROUTES``, so within this adapter the
    description cannot drift — what can drift is the api-layer document itself. Holding
    the two name sets to exact equality means a route added without a contract entry, or
    an operation described but never served, fails here by name."""
    listed = [operation["name"] for operation in agent_contract()["operations"]]
    operations = set(listed)
    served = {name for name, _method, _path, _handler in ROUTES}
    assert operations == served
    # Set equality alone would let a duplicated name collapse silently.
    assert len(listed) == len(operations)
    assert len(ROUTES) == len(served)


async def test_the_served_contract_describes_this_transport_truthfully() -> None:
    """What an agent fetches must match what this server does: the advertised status
    numbers are the ones the middleware produces (same mapping, by construction — pinned
    here against the doctrine numbers), and every operation resolves to a callable route."""
    transport = MockTransport()
    client, session = await _client(transport)
    try:
        response = await client.get("/api/v1/contract")
        assert response.status == 200
        body = await response.json()

        assert body["contract_version"] == CONTRACT_VERSION
        assert body["http"]["failure_mode_status"] == {
            "refused": 409,
            "unavailable": 503,
            "unverified": 502,
        }
        assert body["http"]["failure_mode_status"] == FAILURE_MODE_STATUS

        routes = body["http"]["routes"]
        assert set(routes) == {op["name"] for op in body["operations"]}
        assert routes["set_mode"] == {"method": "POST", "path": "/api/v1/command/mode"}
        assert routes["health"] == {"method": "GET", "path": "/healthz"}

        # The shape of the http section is what a parser depends on; the prose inside it
        # stays the review gate's business.
        assert set(body["http"]) == {
            "auth",
            "requests",
            "errors",
            "routes",
            "failure_mode_status",
            "other_status",
            "notes",
        }
        assert set(body["http"]["other_status"]) == {"200", "400", "401", "403", "500"}
        # The api-layer document and this adapter's translation table, held together the
        # same way ROUTES and the operation list are.
        assert set(body["failure_modes"]) == set(FAILURE_MODE_STATUS)

        # Every advertised route is one the running application actually registered —
        # the document may not advertise a path this server would 404.
        app = client.app
        assert app is not None
        registered = {
            (route.method, route.resource.canonical)
            for route in app.router.routes()
            if route.resource is not None
        }
        for spec in routes.values():
            assert (spec["method"], spec["path"]) in registered
    finally:
        await client.close()
        await session.stop()


async def test_the_contract_requires_the_token() -> None:
    """The contract describes the control surface of a heater. ``/healthz`` stays the one
    free route; a description of what the service can be told to do is not liveness."""
    transport = MockTransport()
    client, session = await _client(transport, config=ServerConfig(token=TOKEN))
    try:
        assert (await client.get("/api/v1/contract")).status == 401
        response = await client.get(
            "/api/v1/contract", headers={"Authorization": f"Bearer {TOKEN}"}
        )
        assert response.status == 200
    finally:
        await client.close()
        await session.stop()
