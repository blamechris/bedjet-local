"""HTTP + WebSocket adapter. REST for commands, a socket for live state.

The primary adapter (ADR-0002), shaped like chroxy so that Jarvis integration is a known
quantity rather than a new one. It contains no protocol knowledge whatsoever: it moves
JSON between :mod:`bedjet_local.api` and a socket, and it would keep working if the device
underneath were replaced.

**This server can switch on a mains-powered heater, and that governs its defaults.**

- **Loopback by default.** The listener binds ``127.0.0.1``. Reaching it from another host
  is a deliberate act, and binding anywhere else without a token is refused outright rather
  than warned about — a heater API reachable from the LAN by anyone who can guess a port is
  not a configuration mistake worth being lenient with.
- **The token goes in a header, never a query string.** URLs end up in logs, proxies and
  browser history.
- **Browser-shaped requests are rejected.** Any request carrying an ``Origin`` header
  other than this server's own (ADR-0007) is turned away, and the ``Host`` must be one we
  recognise. Together those close DNS
  rebinding, where a page on some other tab resolves an attacker's domain to 127.0.0.1 and
  posts to this port from inside the machine. Our own clients — Jarvis, curl, a script —
  send neither header, so the cost is nil.
- **Commands are REST-only.** The socket is one-way, state out. Two authenticated paths to
  a heater is one more than this needs.
"""

from __future__ import annotations

import asyncio
import contextlib
import functools
import ipaddress
import json
import logging
import re
import secrets
import time
from collections import deque
from collections.abc import Awaitable, Callable, Mapping
from dataclasses import dataclass, field
from types import MappingProxyType
from typing import Any
from urllib.parse import urlsplit

from aiohttp import WSMsgType, web

from ..api import (
    ApiError,
    BedJetAPI,
    CommandOutcome,
    DeviceSnapshot,
    Refused,
    Unavailable,
    Unverified,
    agent_contract,
)
from .web_ui import handle_icon, handle_manifest, handle_page

log = logging.getLogger(__name__)

#: Hostnames a request's ``Host`` header may carry. Anything else is a sign the request
#: arrived via a name that resolves here rather than by being addressed here.
LOOPBACK_HOSTNAMES = frozenset({"localhost", "127.0.0.1", "::1", "[::1]"})

API_PREFIX = "/api/v1"

#: Served without the token: the liveness probe, and the static phone page, which carries no
#: state and no secret (the page asks the person for the token and keeps it in the browser).
PUBLIC_PATHS = frozenset(
    {"/healthz", "/", "/manifest.webmanifest", "/icon-192.png", "/icon-512.png"}
)

#: How the API's three failure modes leave this transport. One mapping, used both to
#: translate the exceptions in ``guard`` and to describe itself in the served contract —
#: so the number an agent is told to expect is the number the middleware produces, by
#: construction. 409 refused / 503 unavailable / 502 unverified; the reasoning for keeping
#: them distinct is ADR-0004 decision 4.
FAILURE_MODE_STATUS: Mapping[str, int] = MappingProxyType(
    {
        "refused": 409,
        "unavailable": 503,
        "unverified": 502,
    }
)

_API_KEY = web.AppKey[BedJetAPI]("bedjet_api")
_CONFIG_KEY = web.AppKey["ServerConfig"]("bedjet_config")
_SOCKETS_KEY = web.AppKey[set[web.WebSocketResponse]]("bedjet_sockets")
_REFUSALS_KEY = web.AppKey["UnauthorizedWatch"]("bedjet_refusals")


class UnauthorizedWatch:
    """Notices repeated token refusals from one peer and says so in the log. Refuses nobody.

    There is deliberately no lockout (#54). A lockout only slows guessing if it also refuses
    the correct token while it is active, and that would lock the phone out of OFF: behind
    ``tailscale serve`` every request arrives from one peer address, and the phone page keeps
    polling with its old token after the token changes. The token is at least 16 characters,
    so online guessing is not a practical attack. What is still worth having is knowing it is
    happening, so this logs one warning per peer per window once that peer has been refused
    ``threshold`` times within ``window_s`` seconds.

    The warning names the peer address and the count, never anything the peer supplied. Behind
    a local proxy the peer is the proxy (often 127.0.0.1); a forwarded-for header is not used,
    because the peer sets it. Memory is bounded: at most ``threshold`` timestamps per peer and
    at most ``max_peers`` peers, the least recently refused dropped first. A peer dropped that
    way loses its count and its cooldown, so under a flood of more than ``max_peers`` distinct
    peers a peer may be warned about again sooner, or counted afresh. That only affects the log.
    """

    THRESHOLD = 20
    WINDOW_S = 60.0
    MAX_PEERS = 1024

    def __init__(
        self,
        clock: Callable[[], float] = time.monotonic,
        *,
        threshold: int = THRESHOLD,
        window_s: float = WINDOW_S,
        max_peers: int = MAX_PEERS,
    ) -> None:
        self._clock = clock
        self._threshold = threshold
        self._window_s = window_s
        self._max_peers = max_peers
        # The most recent refusal times per peer, newest last; insertion order is recency.
        self._refusals: dict[str, deque[float]] = {}
        self._warned_at: dict[str, float] = {}

    def refused(self, peer: str | None) -> bool:
        """Record one refusal from ``peer``. True if this call logged the warning."""
        now = self._clock()
        key = peer or "an unknown peer"
        times = self._refusals.pop(key, None)
        if times is None:
            self._make_room(now)
            times = deque(maxlen=self._threshold)
        times.append(now)
        self._refusals[key] = times  # re-inserted, so the dict stays ordered by recency
        # A full deque whose oldest entry is inside the window is `threshold` refusals in it.
        if len(times) < self._threshold or now - times[0] > self._window_s:
            return False
        warned = self._warned_at.get(key)
        if warned is not None and now - warned < self._window_s:
            return False
        self._warned_at[key] = now
        log.warning(
            "%d requests from %s were refused for a missing or wrong token within %d s. "
            "Nobody is locked out. If this is not a client still using an old token, "
            "someone may be guessing it.",
            self._threshold,
            key,
            int(self._window_s),
        )
        return True

    def _make_room(self, now: float) -> None:
        """Drop peers from the least recently refused end until there is room for one more.

        The dict is ordered by most recent refusal, so expired peers are all at the front and
        the walk stops at the first one still inside the window (or once there is room).
        """
        while self._refusals:
            oldest = next(iter(self._refusals))
            expired = now - self._refusals[oldest][-1] > self._window_s
            if not expired and len(self._refusals) < self._max_peers:
                return
            del self._refusals[oldest]
            self._warned_at.pop(oldest, None)


class ConfigurationRefused(Exception):
    """A server configuration that would be unsafe to run, refused before it listens."""


@dataclass(frozen=True, slots=True)
class ServerConfig:
    """How the listener is exposed. The defaults are the safe ones.

    Args:
        host: interface to bind. Anything outside loopback requires a token.
        port: TCP port.
        token: shared secret required in ``Authorization: Bearer <token>``. ``None`` means
            no authentication, which is only permitted on loopback.
        allowed_hosts: extra ``Host`` header values to accept, for reaching the service by
            a name (a Pi's hostname, say). Loopback names are always accepted.
    """

    host: str = "127.0.0.1"
    port: int = 8787
    token: str | None = None
    allowed_hosts: frozenset[str] = field(default_factory=frozenset)
    simulated: bool = False
    """Show a SIMULATOR banner on the phone page so nobody mistakes it for a heater."""

    def __post_init__(self) -> None:
        if self.token is None and not self._is_loopback():
            raise ConfigurationRefused(
                f"refusing to bind {self.host} without a token.\n"
                f"On any interface but loopback this would let anything that can reach the "
                f"port switch on a heater. Either bind 127.0.0.1, or set a token "
                f"(BEDJET_TOKEN, or --token).\n"
                f"Generate one with: python3 -c 'import secrets; print(secrets.token_urlsafe(32))'"
            )
        for entry in self.allowed_hosts:
            if hostname_of(entry) is None:
                raise ConfigurationRefused(
                    f"allowed host {entry!r} is not a hostname, with or without a port, so no "
                    f"request could ever match it. Give the bare name, e.g. pi.local."
                )
        if self.token is not None and len(self.token) < 16:
            raise ConfigurationRefused(
                "the token is too short to be worth having. Use at least 16 characters — "
                "python3 -c 'import secrets; print(secrets.token_urlsafe(32))'"
            )

    def _is_loopback(self) -> bool:
        try:
            return ipaddress.ip_address(self.host).is_loopback
        except ValueError:
            return self.host in LOOPBACK_HOSTNAMES

    def permitted_hosts(self) -> frozenset[str]:
        return LOOPBACK_HOSTNAMES | self.allowed_hosts | {self.host}


#: What a name in a ``Host`` header may be made of: letters, digits, dots, hyphens and
#: underscores (not valid in DNS names, but in use on local networks and kept by clients).
_HOSTNAME_CHARS = re.compile(r"[A-Za-z0-9._-]+")

#: An IPv6 zone ID, optionally written ``%25`` as RFC 6874 has it in a URI.
_IPV6_ZONE = re.compile(r"%(25)?[A-Za-z0-9._~-]+")


def _is_ipv6_with_sane_zone(address: str) -> bool:
    """Whether ``address`` is IPv6 and any zone ID on it is made of ordinary characters.
    ``ipaddress`` accepts a zone ID of anything, which is more than a Host header carries."""
    try:
        ipaddress.IPv6Address(address)
    except ValueError:
        return False
    zone = address.find("%")
    return zone == -1 or bool(_IPV6_ZONE.fullmatch(address[zone:]))


def hostname_of(header: str) -> str | None:
    """The hostname in a ``Host`` header, without the port, or ``None`` if it is not one.

    Bracketed IPv6 (``[::1]:8787``) and bare IPv6 (``::1``) both have to survive this, which
    a naive ``split(":")[0]`` does not: it turns ``[::1]:8787`` into ``[``.

    Strict, so a value with anything but a host and an optional port is not read as a host.
    ``localhost:8787@evil.invalid`` is not ``localhost``. The value must parse as
    ``host[:port]`` and rebuild to exactly what was sent (case aside), so userinfo, a path, a
    query, an empty or non-numeric port, and characters no hostname has all give ``None``.
    A trailing dot is kept (``pi.local.`` is not ``pi.local``), so such a name is refused
    unless it was allowed in that form.
    """
    value = header.strip()
    if not value:
        return None
    if ":" in value and _is_ipv6_with_sane_zone(value):
        return value  # bare IPv6, which has no port to split off
    try:
        ipaddress.IPv4Address(value)
    except ValueError:
        pass
    else:
        return value
    try:
        parts = urlsplit("//" + value)
        hostname = parts.hostname
        port = parts.port
    except ValueError:
        return None
    if not hostname:
        return None
    if ":" in hostname:
        if not _is_ipv6_with_sane_zone(hostname):
            return None
    elif not _HOSTNAME_CHARS.fullmatch(hostname):
        return None
    rebuilt = f"[{hostname}]" if ":" in hostname else hostname
    if port is not None:
        rebuilt += f":{port}"
    if rebuilt.lower() != value.lower():
        return None
    return hostname


def host_is_permitted(header: str, config: ServerConfig) -> bool:
    """Whether a ``Host`` header is one this service should answer to.

    A missing, empty or malformed ``Host`` is refused: every HTTP/1.1 client sends one, and
    a value this cannot read as ``host[:port]`` is not a request addressed to us.

    **An IP literal always passes, and that is not a hole.** DNS rebinding needs a *name*:
    the attacker points a hostname they control at an address inside the victim's network,
    and the browser then sends that hostname in ``Host``. A request addressed to a bare
    address had no name to rebind. Rejecting IP literals here would instead break the case
    ADR-0004 explicitly supports — a token-protected listener reached over the LAN, where
    the header is the server's own address and nobody has configured a name for it.

    A browser reaching a LAN address directly is a different attack, and it is the ``Origin``
    check and the token that answer it, not this one.
    """
    hostname = hostname_of(header)
    if hostname is None:
        return False
    try:
        ipaddress.ip_address(hostname)
    except ValueError:
        pass
    else:
        return True
    permitted = {
        name.lower()
        for name in (hostname_of(entry) for entry in config.permitted_hosts())
        if name is not None
    }
    return hostname.lower() in permitted


def _is_same_origin(origin: str, host: str) -> bool:
    """Whether ``Origin`` is exactly this server's own http origin (ADR-0007).

    The server speaks plain http, so the only origin that is "us" is ``http://<Host>``,
    compared exactly. ``Origin: null``, other schemes, other ports and other names all fail.
    The ``Host`` was already checked by the caller, and a rebound name fails that check.
    """
    return bool(host) and origin.lower() == f"http://{host}".lower()


def _json(payload: dict[str, Any], status: int = 200) -> web.Response:
    return web.json_response(payload, status=status)


def _error(kind: str, detail: str, status: int) -> web.Response:
    return _json({"error": kind, "detail": detail}, status=status)


@web.middleware
async def guard(
    request: web.Request, handler: Callable[[web.Request], Awaitable[web.StreamResponse]]
) -> web.StreamResponse:
    """Authentication and the two browser checks, in front of everything but ``/healthz``.

    ``/healthz`` is exempt because a process supervisor has to be able to ask "are you
    alive?" without holding a credential, and the answer says nothing about the device.
    """
    config = request.app[_CONFIG_KEY]

    if request.path != "/healthz":
        host = request.headers.get("Host") or ""
        if not host_is_permitted(host, config):
            # DNS rebinding: the request reached this port by resolving somebody else's
            # name to 127.0.0.1. A request genuinely addressed to us names us.
            return _error(
                "forbidden",
                f"unrecognised Host header {host!r}. If this service should answer to that "
                f"name, add it to allowed_hosts.",
                403,
            )
        origin = request.headers.get("Origin")
        if origin is not None and not _is_same_origin(origin, host):
            # A browser on some other origin: the rebinding attack arriving from the other
            # side, or a page that has no business commanding this heater. Only the page
            # this server itself serves (ADR-0007) is the same origin, and it must still
            # present the token below.
            return _error(
                "forbidden",
                "requests carrying a foreign Origin header are refused: this is a local "
                "machine API. Use the page this server serves, or a client that is not a "
                "browser.",
                403,
            )
        if config.token is not None and request.path not in PUBLIC_PATHS:
            supplied = request.headers.get("Authorization", "")
            prefix = "Bearer "
            token = supplied[len(prefix) :] if supplied.startswith(prefix) else ""
            # Constant-time: the comparison is against a secret, and a timing oracle on a
            # local socket is cheap to build.
            if not secrets.compare_digest(
                token.encode("utf-8", "surrogateescape"), config.token.encode()
            ):
                # Logged (rate-limited), never throttled: see UnauthorizedWatch. It is only an
                # observer, so a failure in it (a broken log handler, say) must not turn this
                # 401 into a 500.
                with contextlib.suppress(Exception):
                    request.app[_REFUSALS_KEY].refused(request.remote)
                return _error(
                    "unauthorized",
                    "supply the token as `Authorization: Bearer <token>`. It is not "
                    "accepted as a query parameter — URLs end up in logs.",
                    401,
                )

    try:
        return await handler(request)
    except Unavailable as exc:
        return _error("unavailable", str(exc), FAILURE_MODE_STATUS["unavailable"])
    except Unverified as exc:
        # 502, deliberately: something downstream of us did not answer for itself. This is
        # the response an operator must not be able to confuse with a refusal.
        return _error("unverified", str(exc), FAILURE_MODE_STATUS["unverified"])
    except Refused as exc:
        return _error("refused", str(exc), FAILURE_MODE_STATUS["refused"])
    except ApiError as exc:  # pragma: no cover - defensive
        return _error("error", str(exc), 500)


async def _body(request: web.Request) -> dict[str, Any]:
    """Parse a JSON object body. An empty body is an empty object, not an error."""
    if not request.can_read_body:
        return {}
    try:
        parsed = await request.json()
    except (json.JSONDecodeError, ValueError) as exc:
        raise web.HTTPBadRequest(
            text=json.dumps({"error": "invalid_request", "detail": f"malformed JSON: {exc}"}),
            content_type="application/json",
        ) from exc
    if not isinstance(parsed, dict):
        raise web.HTTPBadRequest(
            text=json.dumps({"error": "invalid_request", "detail": "expected a JSON object"}),
            content_type="application/json",
        )
    return parsed


def _bool(body: dict[str, Any], key: str, default: bool = False) -> bool:
    value = body.get(key, default)
    if not isinstance(value, bool):
        raise web.HTTPBadRequest(
            text=json.dumps({"error": "invalid_request", "detail": f"{key} must be true or false"}),
            content_type="application/json",
        )
    return value


def _number(body: dict[str, Any], key: str) -> float | None:
    value = body.get(key)
    if value is None:
        return None
    if isinstance(value, bool) or not isinstance(value, int | float):
        raise web.HTTPBadRequest(
            text=json.dumps({"error": "invalid_request", "detail": f"{key} must be a number"}),
            content_type="application/json",
        )
    return float(value)


def _outcome(outcome: CommandOutcome) -> web.Response:
    return _json(outcome.to_dict())


# ── handlers ────────────────────────────────────────────────────────────────────────────


async def handle_health(_request: web.Request) -> web.Response:
    """Liveness only. Deliberately says nothing about the device: this is the one route
    that answers without a credential."""
    return _json({"status": "ok"})


async def handle_contract(_request: web.Request) -> web.Response:
    """The agent-facing contract (ADR-0005 decision 1), decorated with this transport.

    The core document comes from ``api/contract.py`` and knows nothing about HTTP; the
    ``http`` section added here is this adapter describing itself — the same split that
    keeps :class:`Refused` in the API and 409 in this file. The route table is ``ROUTES``,
    the one ``build_app`` registers from, so the served description cannot drift from the
    served surface.
    """
    payload = agent_contract()
    payload["http"] = {
        "auth": (
            "When a token is configured, every route except /healthz requires "
            "`Authorization: Bearer <token>`. The token is never accepted as a query "
            "parameter. Requests carrying a foreign Origin header, or an unrecognised Host, "
            "are refused."
        ),
        "requests": (
            "Parameters travel as a JSON object in the body of a POST "
            "(Content-Type: application/json); GET routes take no parameters. An "
            "omitted optional parameter takes its default."
        ),
        "errors": (
            'Every non-2xx answer is {"error": "<kind>", "detail": "<one sentence>"} — '
            "kind is the failure mode name for 409/502/503, and the detail is written "
            "to be read, not parsed."
        ),
        "routes": {
            operation: {"method": method, "path": path} for operation, method, path, _ in ROUTES
        },
        "failure_mode_status": dict(FAILURE_MODE_STATUS),
        "other_status": {
            "200": "success, including a satisfied request that wrote nothing",
            "400": "invalid_request — malformed body; nothing was sent",
            "401": "unauthorized — token missing or wrong",
            "403": "forbidden — foreign Origin header, or unrecognised Host",
            "500": (
                "error — unexpected failure; whether anything was written is unknown, "
                "so treat it like unverified and never blind-retry"
            ),
        },
        "notes": (
            "stream_state is a WebSocket: connect to its path with a WebSocket client; "
            'every message is {"type": "state", "state": {...}} with the same body '
            "get_state returns. Commands are REST-only."
        ),
    }
    return _json(payload)


async def handle_state(request: web.Request) -> web.Response:
    return _json(request.app[_API_KEY].snapshot().to_dict())


async def handle_capabilities(request: web.Request) -> web.Response:
    return _json(request.app[_API_KEY].capabilities().to_dict())


async def handle_off(request: web.Request) -> web.Response:
    body = await _body(request)
    return _outcome(await request.app[_API_KEY].turn_off(dry_run=_bool(body, "dry_run")))


async def handle_mode(request: web.Request) -> web.Response:
    body = await _body(request)
    mode = body.get("mode")
    if not isinstance(mode, str):
        raise web.HTTPBadRequest(
            text=json.dumps({"error": "invalid_request", "detail": "mode must be a string"}),
            content_type="application/json",
        )
    api = request.app[_API_KEY]
    return _outcome(await api.set_mode(mode, dry_run=_bool(body, "dry_run")))


async def handle_temperature(request: web.Request) -> web.Response:
    body = await _body(request)
    api = request.app[_API_KEY]
    return _outcome(
        await api.set_temperature(
            celsius=_number(body, "celsius"),
            fahrenheit=_number(body, "fahrenheit"),
            dry_run=_bool(body, "dry_run"),
        )
    )


async def handle_fan(request: web.Request) -> web.Response:
    body = await _body(request)
    percent = _number(body, "percent")
    if percent is None:
        raise web.HTTPBadRequest(
            text=json.dumps({"error": "invalid_request", "detail": "percent is required"}),
            content_type="application/json",
        )
    api = request.app[_API_KEY]
    return _outcome(await api.set_fan(int(percent), dry_run=_bool(body, "dry_run")))


async def handle_yield(request: web.Request) -> web.Response:
    """Hand the device's single BLE slot back to its owner for a while."""
    body = await _body(request)
    seconds = _number(body, "seconds")
    if seconds is None:
        raise web.HTTPBadRequest(
            text=json.dumps({"error": "invalid_request", "detail": "seconds is required"}),
            content_type="application/json",
        )
    snapshot = await request.app[_API_KEY].yield_link(seconds)
    return _json(snapshot.to_dict())


async def handle_resume(request: web.Request) -> web.Response:
    return _json((await request.app[_API_KEY].resume_link()).to_dict())


async def handle_ws(request: web.Request) -> web.StreamResponse:
    """Live state, pushed. One-way on purpose — commands go through REST.

    Every message is ``{"type": "state", "state": {...}}`` with the same body ``GET /state``
    returns, so a consumer parses one shape rather than two.
    """
    socket = web.WebSocketResponse(heartbeat=30.0)
    await socket.prepare(request)

    api = request.app[_API_KEY]
    sockets = request.app[_SOCKETS_KEY]
    sockets.add(socket)

    # Bounded, and the newest snapshot wins when it overflows. The producer is the BLE
    # notification path — it publishes several times a second and must never wait on a
    # socket — and state is a snapshot rather than a log, so a consumer too slow to keep up
    # wants the latest reading, not a backlog of stale ones.
    pending: asyncio.Queue[DeviceSnapshot] = asyncio.Queue(maxsize=16)

    def on_snapshot(snapshot: DeviceSnapshot) -> None:
        while True:
            try:
                pending.put_nowait(snapshot)
                return
            except asyncio.QueueFull:
                with contextlib.suppress(asyncio.QueueEmpty):
                    pending.get_nowait()

    unsubscribe = api.subscribe(on_snapshot)
    on_snapshot(api.snapshot())
    writer = asyncio.create_task(_pump(socket, pending))
    try:
        async for message in socket:
            if message.type is WSMsgType.ERROR:  # pragma: no cover - transport-level
                log.warning("websocket error: %s", socket.exception())
                break
            # Nothing else is read. The socket is an output, and saying so by ignoring
            # input is better than accepting commands on a second path.
    finally:
        unsubscribe()
        writer.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await writer
        sockets.discard(socket)
        await socket.close()
    return socket


async def _pump(socket: web.WebSocketResponse, pending: asyncio.Queue[DeviceSnapshot]) -> None:
    """Drain snapshots to one socket, in order, until cancelled."""
    while True:
        snapshot = await pending.get()
        if socket.closed:
            return
        try:
            await socket.send_json({"type": "state", "state": snapshot.to_dict()})
        except (ConnectionResetError, RuntimeError):  # pragma: no cover - timing-dependent
            log.debug("dropped a state push to a closing socket")
            return


#: Every route this adapter serves, named by the operation it implements in the contract.
#: ``build_app`` registers from this table and ``handle_contract`` describes it, so the
#: description and the surface cannot disagree; the parity test in
#: ``tests/integration/test_http_ws.py`` holds this list and the contract's operation
#: list to exactly each other. Add a route here without a contract entry — or the other
#: way round — and that test names the missing half.
ROUTES: tuple[tuple[str, str, str, Callable[[web.Request], Awaitable[web.StreamResponse]]], ...] = (
    ("health", "GET", "/healthz", handle_health),
    ("get_contract", "GET", f"{API_PREFIX}/contract", handle_contract),
    ("get_state", "GET", f"{API_PREFIX}/state", handle_state),
    ("get_capabilities", "GET", f"{API_PREFIX}/capabilities", handle_capabilities),
    ("stream_state", "GET", f"{API_PREFIX}/ws", handle_ws),
    ("turn_off", "POST", f"{API_PREFIX}/command/off", handle_off),
    ("set_mode", "POST", f"{API_PREFIX}/command/mode", handle_mode),
    ("set_temperature", "POST", f"{API_PREFIX}/command/temperature", handle_temperature),
    ("set_fan", "POST", f"{API_PREFIX}/command/fan", handle_fan),
    ("yield_link", "POST", f"{API_PREFIX}/link/yield", handle_yield),
    ("resume_link", "POST", f"{API_PREFIX}/link/resume", handle_resume),
)


def build_app(api: BedJetAPI, config: ServerConfig | None = None) -> web.Application:
    """Assemble the application. Separate from serving so tests can drive it directly."""
    app = web.Application(middlewares=[guard])
    app[_API_KEY] = api
    app[_CONFIG_KEY] = config or ServerConfig()
    app[_SOCKETS_KEY] = set()
    app[_REFUSALS_KEY] = UnauthorizedWatch()

    app.add_routes([web.route(method, path, handler) for _, method, path, handler in ROUTES])
    # The phone page is not an API operation, so it is not in ROUTES or the contract.
    app.router.add_get("/", functools.partial(handle_page, simulated=app[_CONFIG_KEY].simulated))
    app.router.add_get("/manifest.webmanifest", handle_manifest)
    app.router.add_get(r"/icon-{size:192|512}.png", handle_icon)
    app.on_response_prepare.append(_no_sniff)
    app.on_shutdown.append(_close_sockets)
    return app


async def _no_sniff(_request: web.Request, response: web.StreamResponse) -> None:
    """Every response says what it is and means it: no browser content-type sniffing, on
    the JSON API, the manifest and the icons as well as the page."""
    response.headers["X-Content-Type-Options"] = "nosniff"


async def _close_sockets(app: web.Application) -> None:
    """Close every socket before the loop stops, so clients see a clean close rather than
    a connection that simply stops answering."""
    sockets: set[web.WebSocketResponse] = app[_SOCKETS_KEY]
    for socket in list(sockets):
        await socket.close(code=1001, message=b"server shutting down")


async def serve(api: BedJetAPI, config: ServerConfig) -> web.AppRunner:
    """Start listening. Returns the runner so the caller owns the shutdown."""
    runner = web.AppRunner(build_app(api, config), access_log=None)
    await runner.setup()
    site = web.TCPSite(runner, config.host, config.port)
    await site.start()
    log.info(
        "listening on http://%s:%d%s (auth: %s)",
        config.host,
        config.port,
        API_PREFIX,
        "token" if config.token else "none — loopback only",
    )
    return runner
