"""The importable HTTP Shortcuts set (deploy/android/bedjet.shortcuts.json).

Two promises: the file holds no secret and no address, and every shortcut's request, rebuilt
exactly as the app would send it (no Origin header, a bare address in Host), is accepted by
the daemon and does what its name says against the simulator.
"""

from __future__ import annotations

import json
import re
import uuid
from pathlib import Path
from typing import Any

import pytest
from aiohttp.test_utils import TestClient, TestServer

from bedjet_local.api import BedJetAPI
from bedjet_local.integrations.http_ws import ServerConfig, build_app
from bedjet_local.service.session import DeviceSession
from bedjet_local.transport.sim import SimulatedTransport

FILE = Path(__file__).resolve().parents[2] / "deploy" / "android" / "bedjet.shortcuts.json"
TOKEN = "a-token-long-enough-to-be-worth-having"
DOC: dict[str, Any] = json.loads(FILE.read_text())
SHORTCUTS: list[dict[str, Any]] = [s for c in DOC["categories"] for s in c["shortcuts"]]
VARIABLES: list[dict[str, Any]] = DOC["variables"]


def test_the_file_matches_the_importers_rules() -> None:
    """Mirrors ImportExportBase.validate() of HTTP Shortcuts (MIT), enough to catch a file
    the app would reject. The authoritative check is importing it on the phone."""
    assert DOC["version"] == 92 and DOC["compatibilityVersion"] <= 92
    ids = [DOC["categories"][0]["id"]] + [s["id"] for s in SHORTCUTS] + [v["id"] for v in VARIABLES]
    assert len(ids) == len(set(ids))
    for value in ids:
        uuid.UUID(value)
    keys = [v["key"] for v in VARIABLES]
    assert len(keys) == len(set(keys))
    assert all(re.fullmatch(r"[A-Za-z0-9_]{1,30}", k) for k in keys)
    for s in SHORTCUTS:
        assert s["executionType"] == "app"  # ShortcutExecutionType.HTTP's serialized value
        assert s["name"].strip() and 250 <= s["timeout"] <= 86_400_000
        assert s["method"] in {"GET", "POST"} and s["requestBodyType"] == "custom_text"
        assert s["responseHandling"]["uiType"] in {"dialog", "toast"}
        assert all(re.fullmatch(r"[A-Za-z0-9-]+", h["key"]) for h in s["headers"])


def test_the_file_holds_no_token_and_no_address() -> None:
    by_key = {v["key"]: v for v in VARIABLES}
    for key in ("bedjet_token", "bedjet_address"):
        assert by_key[key]["value"] == "" and by_key[key]["isExcludeValueFromExport"] is True
    assert by_key["bedjet_token"]["isSecret"] is True
    text = FILE.read_text()
    assert not re.search(r"\b\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}\b", text)
    for s in SHORTCUTS:
        auth = [h["value"] for h in s["headers"] if h["key"] == "Authorization"]
        assert auth == ["Bearer {{bedjet_token}}"]
        assert s["url"].startswith("http://{{bedjet_address}}/api/v1/")
        assert "?" not in s["url"]  # nothing, least of all a token, rides in a URL
        assert s["excludeFromHistory"] is True and s["followRedirects"] is False
        assert s["responseHandling"]["failureOutput"] == "simple"  # no request echo on failure


def test_heat_asks_for_confirmation_and_only_allowed_modes_are_offered() -> None:
    heat = next(s for s in SHORTCUTS if s["name"] == "BedJet Heat")
    assert heat["confirmation"] == "simple"
    assert [s["name"] for s in SHORTCUTS if s.get("confirmation")] == ["BedJet Heat"]
    modes = {
        json.loads(s["bodyContent"])["mode"]
        for s in SHORTCUTS
        if s["bodyContent"].startswith('{"mode"')
    }
    assert modes == {"cool", "heat"}
    text = FILE.read_text().lower()
    assert "turbo" not in text and "extended" not in text


def _fill(text: str, values: dict[str, str]) -> str:
    return re.sub(r"\{\{(\w+)\}\}", lambda m: values[m.group(1)], text)


@pytest.fixture
async def client():  # type: ignore[no-untyped-def]
    transport = SimulatedTransport()
    session = DeviceSession(transport, "simulator", settle_timeout=1.0, supervise_interval=0.02)
    await session.start()
    test_client = TestClient(TestServer(build_app(BedJetAPI(session), ServerConfig(token=TOKEN))))
    await test_client.start_server()
    try:
        yield test_client
    finally:
        await test_client.close()
        await session.stop()


async def test_every_shortcut_works_against_the_simulator(client) -> None:  # type: ignore[no-untyped-def]
    values = {
        "bedjet_address": f"127.0.0.1:{client.port}",
        "bedjet_token": TOKEN,
        "temp_f": "73",
        "fan_pct": "60",
    }
    order = ["BedJet Status", "BedJet Cool", "BedJet Temp", "BedJet Fan", "BedJet Heat",
             "BedJet OFF", "BedJet Hand Back"]  # fmt: skip
    assert sorted(order) == sorted(s["name"] for s in SHORTCUTS)
    by_name = {s["name"]: s for s in SHORTCUTS}
    for name in order:
        shortcut = by_name[name]
        headers = {h["key"]: _fill(h["value"], values) for h in shortcut["headers"]}
        if shortcut.get("contentType"):
            headers["Content-Type"] = shortcut["contentType"]
        headers["User-Agent"] = "okhttp/4.12.0"  # what the app sends; never an Origin
        headers["Host"] = f"192.168.1.50:{client.port}"  # a bare LAN address, not loopback
        assert "Origin" not in headers
        url = _fill(shortcut["url"], values).replace(f"http://127.0.0.1:{client.port}", "")
        body = _fill(shortcut["bodyContent"], values) if shortcut["bodyContent"] else None
        response = await client.request(shortcut["method"], url, data=body, headers=headers)
        payload = await response.json()
        assert response.status == 200, (name, payload)
        state = await (await client.get("/api/v1/state", headers=headers)).json()
        if name == "BedJet Heat":
            assert state["mode"] == "heat"
        if name == "BedJet OFF":
            assert state["power"] == "off"
        if name == "BedJet Hand Back":
            assert state["link"] != "connected"


async def test_a_locked_mode_is_refused_with_the_shortcuts_headers(client) -> None:  # type: ignore[no-untyped-def]
    headers = {"Authorization": f"Bearer {TOKEN}", "Content-Type": "application/json"}
    response = await client.post("/api/v1/command/mode", data='{"mode": "turbo"}', headers=headers)
    assert response.status == 409


async def test_the_shortcuts_set_what_they_say(client) -> None:  # type: ignore[no-untyped-def]
    auth = {"Authorization": f"Bearer {TOKEN}"}
    by_name = {s["name"]: s for s in SHORTCUTS}
    values = {"bedjet_address": "x", "bedjet_token": TOKEN, "temp_f": "73", "fan_pct": "60"}

    async def run(name: str) -> None:
        s = by_name[name]
        path = _fill(s["url"], values).removeprefix("http://x")
        response = await client.request(
            s["method"], path, data=_fill(s["bodyContent"], values) or None,
            headers={**auth, "Content-Type": "application/json"},
        )  # fmt: skip
        assert response.status == 200

    for name in ("BedJet Cool", "BedJet Temp", "BedJet Fan"):
        await run(name)
    state = await (await client.get("/api/v1/state", headers=auth)).json()
    assert state["mode"] == "cool" and state["fan_percent"] == 60
    assert abs(state["target_temp_f"] - 73.0) < 1.0
