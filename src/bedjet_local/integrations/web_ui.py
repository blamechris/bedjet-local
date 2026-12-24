"""The phone page: one static HTML document served by the daemon at ``/`` (ADR-0007).

It is a client of the HTTP API like any other. It holds no protocol knowledge, calls the
same ``/api/v1`` routes with ``Authorization: Bearer``, and shows the API's own failure
words. Served with a strict Content-Security-Policy (a hash of the one inline script and
one inline style, ``connect-src 'self'``, no framing) so a page that cannot be changed
without changing its hash is the only code that ever holds the token.

The token is typed into the page once and kept in the browser's ``localStorage`` for this
origin only. The page itself carries no secret and no device state, which is why ``/`` is
the one route besides ``/healthz`` that answers without a credential.
"""

from __future__ import annotations

import base64
import functools
import hashlib
import json
import struct
import zlib

from aiohttp import web

_STYLE = """
:root{color-scheme:dark}
body{margin:0;font:18px system-ui,sans-serif;background:#111;color:#eee;padding:16px;max-width:30rem;margin:auto}
h1{font-size:1.1rem;margin:0 0 12px}
#status{background:#222;border-radius:12px;padding:12px;margin-bottom:12px;line-height:1.5}
#big{font-size:2rem;font-weight:600}
.row{display:flex;gap:8px;margin:8px 0}
button{flex:1;font:inherit;padding:16px 8px;border:0;border-radius:12px;background:#333;color:#eee}
button:disabled{opacity:.4}
button.off{background:#8b1e1e;font-weight:700}
button.heat{background:#7a4a10}
button.cool{background:#17506b}
#msg{min-height:3em;padding:8px;border-radius:8px;background:#222;white-space:pre-wrap}
#msg.bad{background:#5a1a1a}
#msg.warn{background:#6a4a00}
input{font:inherit;width:100%;box-sizing:border-box;padding:12px;border-radius:8px;border:1px solid #555;background:#000;color:#eee}
small{color:#999}
#sim{background:#a00;padding:8px;border-radius:8px;margin-bottom:12px;font-weight:700}
"""

_BODY = """
<h1>BedJet</h1><!--BANNER-->
<div id="login" hidden>
  <p>Enter the access token printed when the daemon started.</p>
  <input id="tok" type="password" autocomplete="off" autocapitalize="off" spellcheck="false">
  <div class="row"><button id="save">Save token</button></div>
</div>
<div id="status"><div id="big">...</div><div id="detail"></div></div>
<div class="row"><button class="off" data-act="off">OFF</button></div>
<div class="row">
  <button class="cool" data-act="cool">Cool</button>
  <button class="heat" data-act="heat">Heat</button>
  <button data-act="dry">Dry</button>
</div>
<div class="row"><button data-act="tdown">Temp -</button><button data-act="tup">Temp +</button></div>
<div class="row"><button data-act="fdown">Fan -</button><button data-act="fup">Fan +</button></div>
<div id="msg"></div>
<div class="row">
  <button data-act="yield">Hand back to the BedJet app (5 min)</button>
  <button data-act="resume">Take it back</button>
</div>
<div class="row"><button id="forget"><small>Forget token on this phone</small></button></div>
"""

_SCRIPT = """
"use strict";
const $ = (id) => document.getElementById(id);
const KEY = "bedjet-token";
let state = null, busy = false;
const token = () => localStorage.getItem(KEY) || "";
function say(text, cls) { const m = $("msg"); m.textContent = text; m.className = cls || ""; }
async function call(method, path, body) {
  const headers = {};
  if (token()) headers["Authorization"] = "Bearer " + token();
  if (body !== undefined) headers["Content-Type"] = "application/json";
  const r = await fetch(path, {method, headers, cache: "no-store",
    body: body === undefined ? undefined : JSON.stringify(body)});
  let j = {};
  try { j = await r.json(); } catch (e) {}
  return {status: r.status, body: j};
}
const f = (c) => (c == null ? "?" : Math.round(c * 9 / 5 + 32) + "\\u00b0F");
function render(s) {
  state = s;
  const on = s.power === "on";
  $("big").textContent = (on ? String(s.mode).toUpperCase() : "OFF") + " \\u00b7 target " + f(s.target_temp_c);
  const lines = ["Air " + f(s.actual_temp_c) + " \\u00b7 room " + f(s.ambient_temp_c) + " \\u00b7 fan " + (s.fan_percent == null ? "?" : s.fan_percent + "%")];
  if (s.link !== "connected" || !s.available) lines.push("LINK: " + s.link + " (nothing can be sent)");
  if (s.stale) lines.push("No recent reading; this may be out of date");
  $("detail").textContent = lines.join("\\n");
  $("detail").style.whiteSpace = "pre-line";
}
async function poll() {
  try {
    const r = await call("GET", "/api/v1/state");
    if (r.status === 401) { $("login").hidden = false; state = null; $("big").textContent = "Locked"; $("detail").textContent = token() ? "Token rejected. Copy it again from the terminal." : ""; return; }
    $("login").hidden = true;
    if (r.status === 200) render(r.body); else say(r.body.detail || ("HTTP " + r.status), "bad");
  } catch (e) { $("big").textContent = "No connection to the daemon"; }
}
function report(r) {
  const b = r.body || {};
  if (r.status === 200) return say((b.ok === false ? "Not done: " : "") + (b.detail || "ok"));
  if (r.status === 502) return say("UNVERIFIED: the command was sent but the BedJet did not visibly obey. It may have. Check the unit before retrying.\\n" + (b.detail || ""), "warn");
  say("Nothing was sent (" + (b.error || r.status) + "): " + (b.detail || ""), "bad");
}
async function act(a) {
  if (busy) return;
  const s = state || {};
  let m = null;
  if (a === "off") m = ["POST", "/api/v1/command/off", {}];
  else if (a === "cool" || a === "dry") m = ["POST", "/api/v1/command/mode", {mode: a}];
  else if (a === "heat") {
    if (!confirm("Start HEAT at " + f(s.target_temp_c) + "? Make sure the BedJet is clear of bedding.")) return;
    m = ["POST", "/api/v1/command/mode", {mode: "heat"}];
  } else if (a === "tup" || a === "tdown") {
    if (s.target_temp_c == null) return say("No target reading yet", "bad");
    const t = s.target_temp_c + (a === "tup" ? 0.5 : -0.5);
    if (s.min_target_c != null && (t < s.min_target_c || t > s.max_target_c)) return say("At the limit for this mode (" + f(s.min_target_c) + " to " + f(s.max_target_c) + ")");
    m = ["POST", "/api/v1/command/temperature", {celsius: t}];
  } else if (a === "fup" || a === "fdown") {
    if (s.fan_percent == null) return say("No fan reading yet", "bad");
    const p = s.fan_percent + (a === "fup" ? 5 : -5);
    if (p < 5 || p > 100) return say("Fan is at its limit");
    m = ["POST", "/api/v1/command/fan", {percent: p}];
  } else if (a === "yield") m = ["POST", "/api/v1/link/yield", {seconds: 300}];
  else if (a === "resume") m = ["POST", "/api/v1/link/resume", {}];
  if (!m) return;
  busy = true; document.querySelectorAll("button").forEach((x) => x.disabled = true);
  try {
    const r = await call(m[0], m[1], m[2]);
    report(r);
    if (r.status === 200 && r.body.after) render(r.body.after);
  }
  catch (e) { say("The request failed before an answer came back. Check the state before retrying.", "warn"); }
  await poll();
  busy = false; document.querySelectorAll("button").forEach((x) => x.disabled = false);
}
document.querySelectorAll("button[data-act]").forEach((x) => x.addEventListener("click", () => act(x.dataset.act)));
$("save").addEventListener("click", () => { localStorage.setItem(KEY, $("tok").value.trim()); $("tok").value = ""; poll(); });
$("forget").addEventListener("click", () => { localStorage.removeItem(KEY); poll(); });
poll(); setInterval(poll, 3000);
"""


def _hash(text: str) -> str:
    return "'sha256-" + base64.b64encode(hashlib.sha256(text.encode()).digest()).decode() + "'"


PAGE = (
    '<!doctype html><html lang="en"><head><meta charset="utf-8">'
    '<meta name="viewport" content="width=device-width,initial-scale=1">'
    '<meta name="color-scheme" content="dark"><meta name="theme-color" content="#111111"><link rel="manifest" href="/manifest.webmanifest"><link rel="icon" href="/icon-192.png"><link rel="apple-touch-icon" href="/icon-192.png"><title>BedJet</title>'
    f"<style>{_STYLE}</style></head><body>{_BODY}<script>{_SCRIPT}</script></body></html>"
)

#: The script and style are the only inline code, and they are allowed by hash alone.
MANIFEST = json.dumps(
    {
        "id": "/",
        "name": "BedJet",
        "short_name": "BedJet",
        "start_url": "/",
        "scope": "/",
        "display": "standalone",
        "background_color": "#111111",
        "theme_color": "#111111",
        # The same images serve as maskable icons: the background fills the square and the
        # disc (radius 34% of the side) sits inside the maskable safe zone, a centred circle of
        # radius 40% that a launcher's mask never cuts.
        "icons": [
            {"src": f"/icon-{n}.png", "sizes": f"{n}x{n}", "type": "image/png", "purpose": purpose}
            for purpose in ("any", "maskable")
            for n in (192, 512)
        ],
    }
)


def _chunk(kind: bytes, payload: bytes) -> bytes:
    body = kind + payload
    return struct.pack(">I", len(payload)) + body + struct.pack(">I", zlib.crc32(body))


@functools.lru_cache(maxsize=4)
def icon_png(size: int) -> bytes:
    """A dependency-free PNG icon: a warm disc on the page's dark background."""
    centre, radius = size / 2, size * 0.34
    rows = bytearray()
    for y in range(size):
        rows.append(0)  # filter: none
        for x in range(size):
            inside = (x - centre) ** 2 + (y - centre) ** 2 <= radius**2
            rows += bytes((232, 120, 40)) if inside else bytes((17, 17, 17))
    header = struct.pack(">IIBBBBB", size, size, 8, 2, 0, 0, 0)
    return (
        b"\x89PNG\r\n\x1a\n"
        + _chunk(b"IHDR", header)
        + _chunk(b"IDAT", zlib.compress(bytes(rows), 9))
        + _chunk(b"IEND", b"")
    )


CSP = (
    f"default-src 'none'; script-src {_hash(_SCRIPT)}; style-src {_hash(_STYLE)}; "
    "connect-src 'self'; manifest-src 'self'; img-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'"
)


async def handle_page(_request: web.Request, simulated: bool = False) -> web.Response:
    banner = '<div id="sim">SIMULATOR: nothing is heating</div>' if simulated else ""
    return web.Response(
        text=PAGE.replace("<!--BANNER-->", banner),
        content_type="text/html",
        headers={
            "Content-Security-Policy": CSP,
            "Cache-Control": "no-store",
            "X-Content-Type-Options": "nosniff",
            "Referrer-Policy": "no-referrer",
        },
    )


async def handle_manifest(_request: web.Request) -> web.Response:
    return web.Response(text=MANIFEST, content_type="application/manifest+json")


async def handle_icon(request: web.Request) -> web.Response:
    size = int(request.match_info["size"])
    return web.Response(body=icon_png(size), content_type="image/png")
