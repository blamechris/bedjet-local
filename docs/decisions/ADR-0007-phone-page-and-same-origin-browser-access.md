# ADR-0007 — A phone page served by the daemon: same-origin browser access, still token-gated

**Date:** 2026-12-24
**Status:** Accepted

## Context

ADR-0004 decision 2 refused every request carrying an `Origin` header and said that a
browser UI "will need a deliberate CORS decision of its own". The owner wants to drive the
BedJet from an Android phone without installing anything: on/off, mode, target, fan. A page
the daemon serves itself is the smallest thing that does that.

## Decision 1 — Only the daemon's own origin is let through

An `Origin` is accepted if and only if it equals `http://<Host>` exactly, where `Host` has
already passed the existing Host check. Everything else keeps the ADR-0004 refusal (403):
other names, other ports, `https`, `null`. No CORS headers are ever sent, so a foreign page
cannot read a response either. Requests with no `Origin` (curl, MCP, scripts) are unchanged.

A rebinding page names the attacker's host in both `Origin` and `Host`, so they agree; the
Host check, which already rejects non-IP names that are not allow-listed, is what stops it.
Same-origin is not authority: the token below is still required.

## Decision 2 — The token still gates every command and every state read

`/`, `/manifest.webmanifest` and the two icons answer without a token. They are static, hold
no state and no secret. `/api/v1/*` stays behind `Authorization: Bearer`. The person types the
token into the page once; it is kept in `localStorage` for that origin only. The token is
never put in a URL (ADR-0004 decision 1).

## Decision 3 — The page is locked down

One inline script and one inline style, allowed by hash only: `default-src 'none'`,
`connect-src 'self'`, `frame-ancestors 'none'`, `form-action 'none'`, `base-uri 'none'`, no
`unsafe-inline`, `no-store`, `nosniff`. The page writes server text with `textContent`, never
as HTML. Starting heat asks for a confirmation tap. A 502 `unverified` is shown as a warning
that the heater may have obeyed, not as a failure.

## Consequences

- The LAN case is plain http with a bearer token, as ADR-0004 already accepted ("a token over
  a trusted network"). Anyone on the LAN who sniffs traffic can read the token. Use a network
  you trust, or terminate TLS in front (for example `tailscale serve`).
- Chrome on Android only offers true standalone install on a secure context. Over plain http
  on a LAN address, "Add to Home screen" gives an icon that opens in a normal browser tab.
  The manifest is there so that it is a proper installed app once served over https.
- A browser extension or malware on the phone can read `localStorage`. That is the threat
  model of any token the owner holds.

## Non-browser phone clients

An Android app such as HTTP Shortcuts is not a browser: it sends no `Origin` and a bare
address in `Host`, so it needs no change here and keeps the same token requirement
(`docs/ANDROID-SHORTCUTS.md`, tested in `tests/integration/test_android_shortcuts.py`).

## Not decided here

Voice assistants. No documented Google path starts one specific shortcut by voice; see
`docs/ANDROID-SHORTCUTS.md`.
