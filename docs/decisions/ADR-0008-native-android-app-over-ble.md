# ADR-0008 — A native Android app that talks to the BedJet directly over BLE

**Date:** 2026-12-24
**Status:** Accepted

## Context

On 2026-12-24 the owner controlled the real unit from his Android phone for the first time:
HTTP Shortcuts → the Mac daemon (`bedjet serve`) → BLE. Cool and OFF were confirmed at the bed.
That path needs the Mac awake, on the same Wi-Fi, and within radio range of the bed, where its
link is marginal (−95 … −73 dBm, RL-010; the siting survey #40 is still open). The phone lies
next to the bed. The owner asked for a proper app with more control.

Three ways to give him one were weighed.

| | Native Kotlin app, direct BLE | Web Bluetooth page in Chrome | The daemon's page (ADR-0007) |
|---|---|---|---|
| Needs the Mac | no | no | yes: awake, in range, same LAN |
| Install | Play internal testing (the phone cannot sideload) | none | none |
| Hosting | none | a published https page (secure context is required) | the daemon |
| Connects only to our unit | yes: the hardware address is visible and can be pinned | **no**, see below | yes (the daemon's registry) |
| Reconnect without a prompt | yes | no: a tap and a device chooser on each load | n/a |
| Credential on the phone | none | none | bearer token over plain http |
| Can run unit tests against a fake bed in CI | yes (pure-JVM core) | partly | yes (exists) |

**Web Bluetooth fails on ownership, and that decides it.** Two units advertise as `BEDJET_V3`
within range of this bed, with the same service UUID and no manufacturer data (RL-005). A web
page never sees a hardware address: `BluetoothDevice.id` is an opaque per-origin value, and
`requestDevice()` must go through the browser's chooser, which would list two identical rows.
`getDevices()`, the call that would let a page reconnect to a remembered device, is marked
experimental with limited availability on MDN (read 2026-12-24); it cannot be relied on. So
every session would ask the owner to pick between two indistinguishable entries, and a wrong
pick takes a neighbour's single BLE slot and offers them our controls. The repository's rule
since RL-006 is that ownership is recorded once, deliberately, and checked before every
connection. A web page cannot keep that rule.

The daemon page stays what it is: the right client when the daemon already holds the link. It
is not replaced.

## Decision 1 — Build the native app

Kotlin, under `android/`, in two Gradle modules:

- `:core` is plain Kotlin/JVM with no Android import: protocol, state, the status reader, the
  commander, the controller, and a simulated bed. It is the Kotlin mirror of `protocol/`,
  `device/` and `service/`, and it is tested on any JVM.
- `:app` holds the only Android-specific code: the `BluetoothGatt` transport, the stored
  ownership record, and the Compose UI.

Python stays the authority on the protocol. `tests/vectors/protocol-vectors.json` is generated
from the Python functions (and a Python test fails if it drifts); the Kotlin tests decode and
encode against the same file, including the seven packets captured from our unit. The Kotlin
code is a port of this repository's own MIT code, not of any upstream (ADR-0003).

## Decision 2 — The app is a borrower of the one BLE slot, and says "busy" plainly

The BedJet accepts one client. The Mac daemon, the vendor app and this app exclude one another.

- The app connects when it is on screen and **disconnects when it leaves the screen** (after a
  short grace period). It never holds the link in the background. Disconnecting does not stop
  the unit; the UI says so.
- When the registered unit cannot be reached, the app does not guess. It says: something else
  may be connected (the Mac daemon, the BedJet app), or the unit is unplugged or out of range.
  ❓ Whether our unit stops advertising while a client is connected is still RL-009's open
  question, so the app cannot yet tell "busy" from "absent", and it does not pretend to.
- For the daemon case the app offers the daemon's own `link/yield`: a button opens the daemon's
  page (address entered once, optional) in the browser, where "Hand back" calls it with the
  token the browser already holds. The existing "BedJet Hand Back" shortcut does the same.
- **The app has no `INTERNET` permission.** An app that can switch a heater on and cannot open
  a socket is a property worth being able to read off the manifest. Calling `link/yield` from
  inside the app would need that permission, cleartext http and a stored token; that is a
  separate decision and is not made here.

If the owner later runs the daemon all the time, each phone session starts with a yield. That
cost is known and accepted for the first version.

## Decision 3 — Ownership: one registered unit, chosen by a deliberate pairing step

- The app stores exactly one hardware address, in app-private storage that is excluded from
  backup. With none stored, no connection for control can be made, and no command path exists.
- Pairing: scan (filtered on the BedJet service UUID), show each candidate with its address,
  signal and "last seen". The screen tells the owner to unplug his unit and watch which row
  stops being seen (RL-006), then plug it back in. He picks a row. The app connects to it
  **read-only, for at most 60 s**, shows what that unit reports (mode, target, fan), and asks
  whether that is his bed (RL-012's test). Only an explicit confirmation stores the address.
  No command can be sent during pairing: the pairing session has no commander.
- Every later connection is made to the stored address only, and the store is read again
  before each connection attempt and each command. Scan results are never auto-selected, and
  signal strength is never used as identity.
- Pairing and control share one transport and never overlap: pairing refuses to start while
  a unit is registered, a transport refuses a second link, and the commander refuses to write
  unless the open link is to the registered address.
- ❓ This assumes the unit's address as Android sees it is stable. macOS hides the address, so
  that has never been observed (RL-009 raised rotation as a possibility). If it rotates, the
  app fails safe: it finds nothing to connect to. The attended first run checks it across a
  power cycle.

## Decision 4 — The SAFETY.md rules, as the app applies them

1. **Readback, never assumed.** Every command follows the commander's loop: a trustworthy
   baseline, refuse if already satisfied, write, then wait for a status packet that passes its
   checksum and shows the change. The UI has four outcomes and never merges them: confirmed,
   already so, refused (nothing sent), **unverified** (sent, the bed did not confirm; it may
   have obeyed). Nothing is drawn as done before the bed's own status says so.
2. **The device is the authority on limits.** Target bounds and maximum runtime come from the
   current status packet. Out-of-range requests are refused, never clamped.
3. **Locked modes.** Turbo and extended heat cannot be sent; the refusal is in `:core`, not in
   the UI.
4. **Heat asks first.** Starting heat, or a preset that includes heat, needs a confirmation.
   So does a timer or a target sent while the bed is heating, or while its mode is not known
   to be something else: a timer can lift heat's 30 minute default session to 12 hours.
5. **OFF is one tap on every screen**, and it is the one command that differs from the Python
   commander: with no fresh trustworthy baseline it is **sent anyway** and reported as
   unverified until the bed confirms standby. A person pressing OFF should not be refused
   because the app has not heard a packet. With a fresh baseline that already reads standby,
   nothing is sent; "fresh" means under 2 s old and no write of ours still unconfirmed, because
   a standby reading can predate a heat command already on its way. The record of a write the
   bed has not confirmed is kept across reconnects, so it survives a dropped link. OFF also
   cancels any other command or preset in progress, and connects first if the app is not
   connected.

   **OFF does not queue behind another command** (#60). It waits only for a write that is
   already being handed to the radio, and goes out as soon as that write's GATT operation
   completes, without waiting for that command's confirmation window. On Android a GATT
   operation cannot be cancelled once started and each is bounded at 5 s, so behind a wedged
   write OFF can wait about 10 s (a status read queued ahead of the write, then the write).
   An operation that times out drops the link, and OFF is then sent on the reopened link,
   as is an OFF whose own write was cut off by a dropped link. A command asked for before
   OFF can no longer write once OFF has taken the write slot, so nothing reaches the bed
   after OFF from a command OFF interrupted.

   After any write the bed has not confirmed, however long ago, OFF writes `01 01` and is
   confirmed only by a reading taken at least 2 s after its own write: a standby packet
   already on its way may predate the earlier write taking effect. ❓ `01 01` sent to a unit already in standby has never
   been observed here; upstream describes it as "off", not a toggle.
6. **Stale is not off.** A reading older than 10 s is shown as stale with its age, and a lost
   link keeps the last reading, marked as such. Link and power are shown separately.
7. **First use of a command this unit has never been seen to obey is attended.** `01 05` (dry)
   and `02 hh mm` (timer) are 📖 upstream and untested on our unit. The app asks for an
   explicit "I am at the bed and know where the plug is" before the first send of each, verifies
   by readback like any other command, and remembers a confirmed result. A timer within a
   minute of the bed's current countdown is refused, because the countdown alone would then
   look like obedience. These are experiments
   under SAFETY.md: the RESEARCH-LOG entry is opened before the attended run
   (`docs/ANDROID-APP.md`). The device's M1–M3 preset buttons are unverified and are not used;
   the app's presets are sequences of verified commands, each confirmed before the next.
8. **No hardware in CI.** All tests run against a fake transport or the simulated bed. No test
   opens a Bluetooth adapter.

## Consequences

- The phone needs the app installed through Play internal testing; the owner does the Play
  Console steps himself (`docs/ANDROID-APP.md`). No signing key or token enters the repository.
- There are now two implementations of the protocol. The shared vectors keep them in step; a
  protocol change lands in Python first, then the vectors, then Kotlin.
- The `BluetoothGatt` transport cannot be exercised in CI. It is kept thin, and its first proof
  is the attended run on the real unit, recorded in the RESEARCH-LOG.
- Android delivers notifications and read responses through separate callbacks, so the
  CoreBluetooth discriminator problem (#6) does not arise there. The split packet (a 20-byte
  notification completed by a read) is handled the same way as in Python.

## Not decided here

- Calling the daemon's API from the app (needs network permission and a token).
- A home-screen widget, a Quick Settings tile, schedules or biorhythm sequences.
- Publishing beyond internal testing.
