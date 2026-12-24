# ADR-0006 — MCP is the first caller, and it sits in front of the daemon

**Date:** 2026-12-23
**Status:** Accepted (owner decision on
[#38](https://github.com/blamechris/bedjet-local/issues/38)). Amends
[ADR-0005](ADR-0005-milestone-4-scope-and-siting.md) decision 2 and settles the contract
shape it left undecided.

## Context

ADR-0005 decision 2 held that no adapter is written until there is a caller to write it
against, and named that caller as no-it-all tool-calling. Four months later that caller
still does not exist, and everything ADR-0005 assigned to this repository is done: the
agent-facing contract (`GET /api/v1/contract`), reachability (loopback by default, tailnet
with a token), and unattended operation on macOS. The milestone had nothing left to build
without a caller.

A caller does exist now, just not the one ADR-0005 named. The agents that already work on
this machine (Claude Code, Codex, and Chroxy sessions) all speak the Model Context
Protocol: they launch a tool server as a child process and call its tools over stdin and
stdout. That makes MCP a caller we can verify end to end today, which is exactly the
condition decision 2 set. An adapter written against it is not "an unverified claim about a
caller". ADR-0005's "Not decided here" listed MCP as one candidate shape for the contract.

## Decision 1 — The first caller is MCP

Milestone 4's remaining deliverable is `bedjet mcp`: an MCP server over stdio that exposes
the daemon's API as tools. The voice path (no-it-all, or whatever replaces it) stays a
future caller. When it arrives it can use this server, or the HTTP API directly, with no
change here.

## Decision 2 — It is a client of the daemon, not a second owner of the link

`bedjet mcp` makes HTTP requests to a running `bedjet serve` and never opens Bluetooth.
The BedJet permits one BLE client, and the daemon is that client (ADR-0004). An MCP server
that held the link itself would make every agent session a competitor for the owner's only
control path. It would also put a lease on the heater into a process whose lifetime is a
chat session's.

So the MCP server's failure modes are the HTTP API's failure modes, carried through
unchanged: refused, unavailable and unverified stay distinct, each tool result says whether
the device was written to, and each failure carries the contract's own instruction for what
that outcome permits. Two outcomes are new, because a client can fail where the API cannot:

- **The daemon is not reachable** (connection refused). The request never left this host,
  so nothing was sent.
- **The connection fails after the request was sent.** For a physical command this is
  reported as *unverified*: the daemon may have written to the heater. For a read it is
  safe to retry.

## Decision 3 — It is generated from the contract

Tool names, descriptions, parameter schemas and the session instructions come from
`api/contract.py`. Routes come from the HTTP adapter's `ROUTES` table, which is the same
table the daemon registers and serves. There is no second statement of what a command
means. Physical commands carry MCP's `destructiveHint`, which clients use to decide when to
ask a human first. The tool set is the five verified commands, the yield and resume, and
the reads. Turbo and extended heat stay locked in the commander, and no tool parameter
reaches past that.

## Decision 4 — It widens nothing

- **It binds nothing.** Its only channel is the stdio of the process that launched it.
- **It calls only loopback or tailnet addresses** (`100.64.0.0/10`, `fd7a:115c:a1e0::/48`,
  `*.ts.net`), with a token required off loopback. A LAN address is refused before any
  request is made, even with a token. This is ADR-0005 decision 4 applied from the client
  side: the bearer token never crosses a network segment the fleet does not own. It does
  not follow redirects, for the same reason. A `*.ts.net` name is accepted as configured,
  without resolving it. Tailscale Funnel can publish such a name to the internet, so the URL
  must name the owner's own machine.
- **The token comes from `BEDJET_TOKEN` only.** An argument would be visible in the process
  list and would end up in an MCP client's config file.
- **Starting at login is unchanged.** The MCP server needs the daemon running. Whether the
  daemon starts unprompted is still ADR-0005 decision 5's deliberate, opt-in step.

## Decision 5 — No SDK, for now

The server implements only the part of MCP a tool server needs: `initialize`, `ping`,
`tools/list` and `tools/call`, as newline-delimited JSON-RPC. The official Python SDK would
add a large dependency tree to a lockfile whose BLE stack was verified on the device, and
none of its extra capabilities (resources, prompts, sampling, HTTP transports) are used
here. If a later need wants them, adopting the SDK is a contained change behind the same
tool definitions.

## Consequences

- An agent on this Mac can read the heater's state and send the verified commands through
  its ordinary tool interface, with the contract's doctrine delivered as session
  instructions and the failure modes kept intact.
- There is still one owner of the BLE link. Agents queue behind the daemon's lease and
  yield exactly as HTTP clients do.
- The attended end-to-end run (an MCP client, through the daemon, to the device) is
  device-gated and tracked separately. Everything below the HTTP boundary is already
  verified on hardware, and everything above it is tested against the real HTTP adapter
  over a mock transport.

## Not decided here

- **Intent vocabulary.** What "warm the bed" means in modes, targets and fan steps is still
  a product question (ADR-0005).
- **Remote MCP transports.** Streamable HTTP would need its own exposure decision. Stdio
  keeps that question closed.
- **The voice path.** It remains a future caller.
