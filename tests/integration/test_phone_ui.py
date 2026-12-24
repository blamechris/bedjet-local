"""The phone page (ADR-0007): same-origin browser access, still behind the token.

The security properties are the point. A browser may drive the heater only through the page
this server serves, and only with the token; every other browser origin stays refused.
"""

from __future__ import annotations

import pytest
from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer

from bedjet_local.api import BedJetAPI
from bedjet_local.integrations.http_ws import ServerConfig, build_app
from bedjet_local.integrations.web_ui import CSP, PAGE
from bedjet_local.protocol.constants import COMMAND_UUID
from bedjet_local.service.session import DeviceSession
from bedjet_local.transport.sim import SimulatedTransport

TOKEN = "a-token-long-enough-to-be-worth-having"
AUTH = {"Authorization": f"Bearer {TOKEN}"}


async def _client(
    config: ServerConfig,
) -> tuple[TestClient[web.Request, web.Application], DeviceSession, SimulatedTransport]:
    transport = SimulatedTransport()
    session = DeviceSession(transport, "simulator", settle_timeout=1.0, supervise_interval=0.02)
    await session.start()
    client = TestClient(TestServer(build_app(BedJetAPI(session), config)))
    await client.start_server()
    return client, session, transport


@pytest.fixture
async def rig():  # type: ignore[no-untyped-def]
    client, session, transport = await _client(ServerConfig(token=TOKEN))
    try:
        yield client, transport
    finally:
        await client.close()
        await session.stop()


def _own_origin(client: TestClient[web.Request, web.Application]) -> dict[str, str]:
    return {"Origin": f"http://127.0.0.1:{client.port}", **AUTH}


async def test_the_page_is_served_without_a_token_and_locked_down(rig) -> None:  # type: ignore[no-untyped-def]
    client, _ = rig
    response = await client.get("/")
    assert response.status == 200
    assert await response.text() == PAGE.replace("<!--BANNER-->", "")
    assert response.headers["Content-Security-Policy"] == CSP
    assert "frame-ancestors 'none'" in CSP and "connect-src 'self'" in CSP
    assert "unsafe-inline" not in CSP
    assert response.headers["Cache-Control"] == "no-store"
    assert TOKEN not in PAGE


async def test_the_page_does_not_open_the_api(rig) -> None:  # type: ignore[no-untyped-def]
    client, _ = rig
    assert (await client.get("/api/v1/state")).status == 401
    assert (await client.post("/api/v1/command/off", json={})).status == 401


async def test_same_origin_with_the_token_can_command(rig) -> None:  # type: ignore[no-untyped-def]
    client, transport = rig
    response = await client.post(
        "/api/v1/command/mode", json={"mode": "cool"}, headers=_own_origin(client)
    )
    assert response.status == 200, await response.text()
    assert (COMMAND_UUID, bytes([0x01, 0x02])) in transport.writes


async def test_same_origin_without_the_token_is_refused(rig) -> None:  # type: ignore[no-untyped-def]
    client, transport = rig
    headers = {"Origin": f"http://127.0.0.1:{client.port}"}
    response = await client.post("/api/v1/command/mode", json={"mode": "cool"}, headers=headers)
    assert response.status == 401
    assert transport.writes == []


@pytest.mark.parametrize(
    "origin",
    [
        "https://evil.example",
        "http://evil.example",
        "null",
        "http://127.0.0.1:1",  # right name, wrong port
        "https://127.0.0.1:8787",  # right name, wrong scheme
        "http://127.0.0.1",  # no port
    ],
)
async def test_every_other_origin_is_refused_even_with_the_token(rig, origin: str) -> None:  # type: ignore[no-untyped-def]
    client, transport = rig
    response = await client.post(
        "/api/v1/command/mode", json={"mode": "cool"}, headers={"Origin": origin, **AUTH}
    )
    assert response.status == 403
    assert transport.writes == []


async def test_a_rebound_name_is_refused_even_when_origin_matches_host(rig) -> None:  # type: ignore[no-untyped-def]
    """DNS rebinding: Origin and Host both name the attacker, so they agree. The Host check
    is what stops it."""
    client, transport = rig
    response = await client.post(
        "/api/v1/command/mode",
        json={"mode": "cool"},
        headers={"Host": "evil.example:8787", "Origin": "http://evil.example:8787", **AUTH},
    )
    assert response.status == 403
    assert transport.writes == []
    page = await client.get("/", headers={"Host": "evil.example:8787"})
    assert page.status == 403


async def test_the_simulator_closes_the_loop_through_the_real_command_path(rig) -> None:  # type: ignore[no-untyped-def]
    """Command -> write -> status readback -> verified, with no radio."""
    client, _ = rig
    for path, body in (
        ("/api/v1/command/mode", {"mode": "cool"}),
        ("/api/v1/command/temperature", {"celsius": 23}),
        ("/api/v1/command/fan", {"percent": 60}),
    ):
        response = await client.post(path, json=body, headers=AUTH)
        data = await response.json()
        assert response.status == 200 and data["ok"] and data["changed"], data
    state = await (await client.get("/api/v1/state", headers=AUTH)).json()
    assert (state["mode"], state["target_temp_c"], state["fan_percent"]) == ("cool", 23.0, 60)
    response = await client.post("/api/v1/command/off", json={}, headers=AUTH)
    assert (await response.json())["changed"] is True


async def test_the_simulator_keeps_the_safety_clamps(rig) -> None:  # type: ignore[no-untyped-def]
    client, transport = rig
    await client.post("/api/v1/command/mode", json={"mode": "cool"}, headers=AUTH)
    sent = len(transport.writes)
    too_hot = await client.post("/api/v1/command/temperature", json={"celsius": 40}, headers=AUTH)
    assert too_hot.status == 409
    turbo = await client.post("/api/v1/command/mode", json={"mode": "turbo"}, headers=AUTH)
    assert turbo.status == 409
    assert len(transport.writes) == sent


async def test_the_page_is_installable_as_a_web_app(rig) -> None:  # type: ignore[no-untyped-def]
    client, _ = rig
    assert 'rel="manifest"' in PAGE and "viewport" in PAGE
    manifest = await (await client.get("/manifest.webmanifest")).json()
    assert manifest["display"] == "standalone" and manifest["start_url"] == "/"
    assert manifest["id"] == "/"
    sizes = {icon["sizes"] for icon in manifest["icons"]}
    assert sizes == {"192x192", "512x512"}
    maskable = {icon["sizes"] for icon in manifest["icons"] if icon["purpose"] == "maskable"}
    assert maskable == sizes, "a launcher that masks icons needs one at each size"
    for icon in manifest["icons"]:
        response = await client.get(icon["src"])
        assert response.status == 200 and response.content_type == "image/png"
        assert (await response.read()).startswith(b"\x89PNG\r\n\x1a\n")
    assert (await client.get("/icon-999.png", headers=AUTH)).status == 404
    rebound = await client.get("/manifest.webmanifest", headers={"Host": "evil.example"})
    assert rebound.status == 403


async def test_a_non_ascii_token_is_a_401_not_a_crash(rig) -> None:  # type: ignore[no-untyped-def]
    client, _ = rig
    response = await client.get("/api/v1/state", headers={"Authorization": "Bearer \u00e9\u00e9"})
    assert response.status == 401


async def test_dry_uses_its_own_bounds(rig) -> None:  # type: ignore[no-untyped-def]
    client, _ = rig
    await client.post("/api/v1/command/mode", json={"mode": "dry"}, headers=AUTH)
    ok = await client.post("/api/v1/command/temperature", json={"celsius": 28}, headers=AUTH)
    assert ok.status == 200
    low = await client.post("/api/v1/command/temperature", json={"celsius": 20}, headers=AUTH)
    assert low.status == 409


async def test_the_simulator_banner_appears_only_when_simulating() -> None:
    client, session, _ = await _client(ServerConfig(token=TOKEN, simulated=True))
    try:
        assert "SIMULATOR" in await (await client.get("/")).text()
    finally:
        await client.close()
        await session.stop()
    client, session, _ = await _client(ServerConfig(token=TOKEN))
    try:
        assert 'id="sim"' not in await (await client.get("/")).text()
    finally:
        await client.close()
        await session.stop()


def test_the_csp_hashes_the_script_that_is_served() -> None:
    import base64
    import hashlib

    from bedjet_local.integrations.web_ui import _SCRIPT

    digest = base64.b64encode(hashlib.sha256(_SCRIPT.encode()).digest()).decode()
    assert f"sha256-{digest}" in CSP and _SCRIPT in PAGE


@pytest.mark.parametrize("size", [192, 512])
def test_the_icon_disc_sits_inside_the_maskable_safe_zone(size: int) -> None:
    """A maskable icon keeps a centred circle of radius 40%; the disc must fit inside it."""
    import zlib

    from bedjet_local.integrations.web_ui import icon_png

    png = icon_png(size)
    start = png.index(b"IDAT") + 4
    length = int.from_bytes(png[start - 8 : start - 4], "big")
    rows = zlib.decompress(png[start : start + length])
    stride = 1 + size * 3
    centre = size / 2
    background = bytes(rows[1:4])
    foreground = 0
    for y in range(size):
        for x in range(size):
            pixel = rows[y * stride + 1 + x * 3 : y * stride + 4 + x * 3]
            if pixel != background:
                foreground += 1
                assert (x - centre) ** 2 + (y - centre) ** 2 <= (0.40 * size) ** 2, (x, y)
    assert foreground > 0, "the icon has a disc to keep"
