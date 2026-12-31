# Claude Development Notes — bedjet-local

## Project overview

Local control of a **BedJet 3** over BLE, with no vendor cloud, behind a device abstraction
clean enough that Jarvis never learns what GATT is. This is the fleet's first physical-device
integration and is intended to become the pattern for the next one.

**Read [`AGENTS.md`](AGENTS.md) before any hardware-touching task**, and
[`docs/SAFETY.md`](docs/SAFETY.md) before any task that writes to the device. This repo drives
a mains-powered heater; the usual "revert it" safety net does not exist.

## Architecture (the one big rule)

**Dependencies point downward, and `protocol/` is pure.**

```
transport/ → protocol/ → device/ → service/ → api/ → integrations/
```

`protocol/` takes bytes and returns dataclasses. No I/O, no async, no `bleak`. That is what
makes the entire protocol layer testable with zero hardware, which is the difference between a
project we can iterate on and one that needs a bedroom visit per change.
`tests/unit/test_layering.py` enforces it.

Rationale: [ADR-0001](docs/decisions/ADR-0001-architecture.md) (transport),
[ADR-0002](docs/decisions/ADR-0002-language-and-api.md) (Python + adapters),
[ADR-0003](docs/decisions/ADR-0003-licensing.md) (MIT; upstream as evidence, not source).

## Build & test

```bash
uv sync --locked --extra dev   # install exactly the locked set
make test               # unit + integration — the CI merge gate, no hardware
make test-unit
make test-integration
make test-hardware      # ⚠️ real device, human present, never in CI
make lint               # ruff + mypy --strict
```

`make test` must pass on a machine that has never seen a BedJet. If a change breaks that, the
change is wrong.

**Dependencies are locked, and `uv.lock` is the hardware-verified set.** The BLE transport leans
on `bleak`'s CoreBluetooth backend in ways CI cannot exercise: the notification discriminator
(#6) and the adapter-power watcher, which reaches `CentralManagerDelegate` through `importlib`
(#20), written against bleak 3.0.2 (RL-035). The lock pins the set the field runs
(RL-034..RL-037) were made with: bleak 3.0.2, bleak-retry-connector 4.6.3. Upgrading `bleak`,
`bleak-retry-connector` or `pyobjc-*` (`uv lock --upgrade-package …`) is therefore an attended
change: green CI says nothing about it, and it lands with a RESEARCH-LOG entry from a run
against the device.

## Documentation is load-bearing here

Three documents are part of the deliverable, not commentary on it:

- `docs/protocol/PROTOCOL.md` — every field carries ✅ `VERIFIED` / 📖 `UPSTREAM` /
  ❓ `HYPOTHESIS`. **Never promote a row to `VERIFIED` without a fixture captured from our
  device.**
- `docs/research/RESEARCH-LOG.md` — append-only, fixed format. Every experiment, before and
  after. A discovery that lives only in a transcript gets rediscovered at full cost.
- `tests/fixtures/PROVENANCE.md` — where each captured packet came from, and against which
  firmware.

## Milestones

1. ✅ **Discover → connect → read state.** Read-only.
2. ✅ **Safe control**: off, fan, cool, target, then heat (attended, last). Five commands
   verified on hardware; turbo and extended heat deliberately still locked.
3. ✅ **Stable local API**: `api/` plus HTTP+WS and MQTT adapters over the core library.
   Exposure decisions in [ADR-0004](docs/decisions/ADR-0004-exposing-the-device.md).
4. **Jarvis integration** — scope and siting in
   [ADR-0005](docs/decisions/ADR-0005-milestone-4-scope-and-siting.md); the first caller is
   MCP, per [ADR-0006](docs/decisions/ADR-0006-mcp-is-the-first-caller.md). Built; the
   attended end-to-end run is device-gated. ← *we are here*

The gate on Milestone 4 — an attended run of the reconnection path Milestone 3 added, which
could not be exercised without the device — was discharged by
[#4](https://github.com/blamechris/bedjet-local/issues/4); the evidence is RL-024.

Read ADR-0005 before starting work here. Milestone 4 delivers a **contract an agent can
call**, not client code. ADR-0005 assigned three things to this repository, and all three are
done:

- **Describing the contract for an agent** — `GET /api/v1/contract` (#24).
- **Reachability** — loopback by default; a non-loopback bind is refused without a token, and
  the tailnet recipe is in `deploy/macos/README.md` (ADR-0004, ADR-0005 decision 4).
- **Unattended operation** — the `deploy/macos/` wrapper holds the Bluetooth grant (RL-029)
  and launchd starts and stops it (RL-030..033). Separately, a Terminal-launched
  `bedjet serve` held the link for 15 h 22 m and recovered an unprovoked drop in ~2 s with
  nobody touching it (RL-036, RL-037). Starting at login stays opt-in and the LaunchAgent is
  deliberately not installed (ADR-0005 decision 5). Read RL-025 and its correction (RL-028)
  before assuming a daemon can simply be launched on macOS.

ADR-0005 decision 2 held back any adapter until a caller existed. ADR-0006 names that caller:
MCP clients (Claude Code, Codex, Chroxy), served by `bedjet mcp`, a stdio server generated
from the contract that calls the running daemon over HTTP and **never opens Bluetooth
itself**. Keep it that way: the daemon is the only holder of the link, and the MCP client
calls only loopback or tailnet addresses (ADR-0006 decision 4). The voice path is still a
future caller.

### When nothing unblocked is queued

Before inventing work, check the open issues. Anything labelled `blocked: device` needs the
BedJet and a human present (#39, #40, #42, #45), and anything labelled `blocked: owner`
needs the owner's decision. Neither can be advanced by an unattended session, and an
unattended session must not send a command to the device to try. If the tracker holds
nothing else, report the repository as at rest and stop; do not re-derive this from the
handoff history.

## Device facts to remember

- **One BLE client at a time.** Our daemon holding the link locks the owner out of the vendor
  app. The service layer owns a connection lease with an explicit yield.
- **Silence is ambiguous** — the device barely notifies while off. `available` (link) and
  `power` (device state) are independent and must never be inferred from each other.
- **The status packet is larger than a notification.** Expect partial-then-read.
- **There is no working physical remote on this unit.** The only control paths are our
  software and the vendor app, and they are mutually exclusive, so the owner *can* be locked
  out of their own bed by a daemon that holds the link. The lease's yield endpoint is the
  software escape; unplugging at the wall is the primary one. See `docs/SAFETY.md`
  ("Physical-safety escape hatches", corrected 2026-08-16).

## Commit format

`type(scope): description` — types: feat, fix, refactor, docs, chore, test, research.
`research(protocol): ...` is for RESEARCH-LOG and PROTOCOL.md updates.

## Session lifecycle

Global conventions (the fleet root `~/.fleet/AGENTS.md`) govern status blocks, session boundaries, seeds, and
the follow-on protocol. Handoff seeds go to `$CLAUDE_HANDOFF_DIR/NEXT-bedjet-local.md` via
`session-seed.py write` — never inside this working tree.
