"""Generate the shared protocol test vectors from the real Python protocol layer.

Python is the authority: every expected value below is the output of the production
functions, never hand-typed. Pure and offline; opens no Bluetooth.

    uv run python tests/vectors/generate.py          # rewrite protocol-vectors.json
    uv run python tests/vectors/generate.py --check  # exit 1 if the committed file differs
"""

from __future__ import annotations

import json
import sys
from collections.abc import Callable
from functools import partial
from pathlib import Path
from typing import Any

from bedjet_local.device.state import BedJetState
from bedjet_local.protocol.constants import (
    HEADER_LENGTH,
    MIN_TRUSTED_LENGTH,
    CommandMode,
    compute_checksum,
)
from bedjet_local.protocol.decode import decode_status, looks_like_packet_start
from bedjet_local.protocol.encode import (
    CommandError,
    set_fan_percent,
    set_fan_step,
    set_mode,
    set_temperature,
    set_timer,
    snap_fan_percent,
    snap_target_c,
    turn_off,
)

HERE = Path(__file__).resolve().parent
FIXTURES = HERE.parent / "fixtures"
VECTORS_PATH = HERE / "protocol-vectors.json"

SCHEMA = 1
COOL_FIXTURE = "cool_fan50_target75f"
MODE_OFFSET = 9
FAN_STEP_OFFSET = 10
PAYLOAD_LENGTH_OFFSET = 2
CHECKSUM_OFFSET = 30
VALID_FIXTURES = (
    "cool_fan50_target75f",
    "dry_fan100",
    "heat_fan100_target89f",
    "off_after_heating",
    "off_standby",
    "turbo_fan100_target109f",
)


def fixture_names() -> list[str]:
    return sorted(p.stem for p in FIXTURES.glob("*.bin"))


def _decode_vector(name: str, source: str, data: bytes) -> dict[str, Any]:
    packet = decode_status(data)
    state = BedJetState.from_status(packet)
    return {
        "name": name,
        "source": source,
        "hex": data.hex(),
        "expected": {
            "looks_like_packet_start": looks_like_packet_start(data),
            "is_complete": packet.is_complete,
            "checksum_ok": packet.checksum_ok,
            "is_trustworthy": packet.is_trustworthy,
            "packet_format": packet.packet_format,
            "packet_type": packet.packet_type,
            "declared_length": packet.declared_length,
            "time_remaining_s": packet.time_remaining_s,
            "actual_temp_c": packet.actual_temp_c,
            "target_temp_c": packet.target_temp_c,
            "ambient_temp_c": packet.ambient_temp_c,
            "min_temp_c": packet.min_temp_c,
            "max_temp_c": packet.max_temp_c,
            "mode": packet.mode.name.lower() if packet.mode is not None else None,
            "mode_raw": packet.mode_raw,
            "fan_step": packet.fan_step,
            "fan_percent": packet.fan_percent,
            "max_runtime_s": packet.max_runtime_s,
            "turbo_elapsed_s": packet.turbo_elapsed_s,
            "anomaly_count": len(packet.anomalies),
            "power": state.power.value,
            "fan_is_stale": state.fan_is_stale,
        },
    }


def _with_byte(data: bytes, offset: int, value: int, *, refresh_checksum: bool) -> bytes:
    out = bytearray(data)
    out[offset] = value
    if refresh_checksum:
        out[CHECKSUM_OFFSET] = compute_checksum(bytes(out[:CHECKSUM_OFFSET]))
    return bytes(out)


def _declaring(data: bytes, total: int, *, keep_tail: bool) -> bytes:
    """``data`` with its header declaring ``total`` bytes and a checksum that passes for them.

    With ``keep_tail`` the bytes past ``total`` are still sent: a checksum over the declared
    region passes while the fields beyond it are unchecked (#57).
    """
    out = bytearray(data)
    out[PAYLOAD_LENGTH_OFFSET] = total - HEADER_LENGTH
    out[total - 1] = compute_checksum(bytes(out[: total - 1]))
    return bytes(out if keep_tail else out[:total])


def _declaring_more(data: bytes, total: int) -> bytes:
    """``data`` with its header declaring more bytes than it carries: incomplete."""
    out = bytearray(data)
    out[PAYLOAD_LENGTH_OFFSET] = total - HEADER_LENGTH
    return bytes(out)


def _decode_vectors() -> list[dict[str, Any]]:
    vectors = [
        _decode_vector(stem, "fixture", (FIXTURES / f"{stem}.bin").read_bytes())
        for stem in fixture_names()
    ]
    cool = (FIXTURES / f"{COOL_FIXTURE}.bin").read_bytes()
    synthetic: list[tuple[str, bytes]] = [
        ("empty", b""),
        ("three_byte_packet", cool[:3]),
        ("cool_split_head_20_bytes", cool[:20]),
        ("cool_payload_byte_flipped", _with_byte(cool, 8, cool[8] ^ 0x01, refresh_checksum=False)),
        (
            "cool_mode_0x03_checksum_fixed",
            _with_byte(cool, MODE_OFFSET, 0x03, refresh_checksum=True),
        ),
        (
            "cool_mode_0x07_checksum_fixed",
            _with_byte(cool, MODE_OFFSET, 0x07, refresh_checksum=True),
        ),
        (
            "cool_fan_step_20_checksum_fixed",
            _with_byte(cool, FAN_STEP_OFFSET, 20, refresh_checksum=True),
        ),
        ("cool_tail_11_bytes", cool[20:31]),
        # #57: the declared length must reach every field read. MIN_TRUSTED_LENGTH is 19.
        ("cool_declares_8_tail_sent", _declaring(cool, 8, keep_tail=True)),
        ("cool_declares_15_tail_sent", _declaring(cool, 15, keep_tail=True)),
        ("cool_declares_15_only", _declaring(cool, 15, keep_tail=False)),
        ("cool_declares_18_tail_sent", _declaring(cool, MIN_TRUSTED_LENGTH - 1, keep_tail=True)),
        ("cool_declares_19_tail_sent", _declaring(cool, MIN_TRUSTED_LENGTH, keep_tail=True)),
        ("cool_declares_19_only", _declaring(cool, MIN_TRUSTED_LENGTH, keep_tail=False)),
        ("cool_declares_4_tail_sent", _declaring(cool, 4, keep_tail=True)),
        ("cool_declares_11_only", _declaring(cool, 11, keep_tail=False)),
        ("cool_declares_30_tail_sent", _declaring(cool, 30, keep_tail=True)),
        ("cool_declares_31_plus_two_extra_bytes", cool + bytes([0x5A, 0xA5])),
        ("cool_declares_40_incomplete", _declaring_more(cool, 40)),
    ]
    vectors += [_decode_vector(n, "synthetic", d) for n, d in synthetic]
    return vectors


def _encode_case(
    name: str, op: str, args: dict[str, Any], fn: Callable[[], bytes]
) -> dict[str, Any]:
    case: dict[str, Any] = {"name": name, "op": op, "args": args}
    try:
        case["hex"] = fn().hex()
    except CommandError:
        case["error"] = True
    return case


def _temp(name: str, c: float, lo: float | None, hi: float | None) -> dict[str, Any]:
    return _encode_case(
        name,
        "set_temperature",
        {"celsius": c, "min_c": lo, "max_c": hi},
        lambda: set_temperature(c, min_c=lo, max_c=hi),
    )


def _timer(name: str, h: int, m: int, mx: int) -> dict[str, Any]:
    return _encode_case(
        name,
        "set_timer",
        {"hours": h, "minutes": m, "max_runtime_s": mx},
        lambda: set_timer(h, m, max_runtime_s=mx),
    )


def _encode_vectors() -> list[dict[str, Any]]:
    out: list[dict[str, Any]] = [_encode_case("turn_off", "turn_off", {}, turn_off)]
    for mode in CommandMode:
        key = mode.name.lower()
        out.append(
            _encode_case(f"set_mode_{key}", "set_mode", {"mode": key}, partial(set_mode, mode))
        )
    for p in (5, 7, 47, 48, 50, 100, 0, 4, 101, 200):
        out.append(
            _encode_case(
                f"set_fan_percent_{p}",
                "set_fan_percent",
                {"percent": p},
                partial(set_fan_percent, p),
            )
        )
    for s in (0, 19, -1, 20):
        out.append(
            _encode_case(f"set_fan_step_{s}", "set_fan_step", {"step": s}, partial(set_fan_step, s))
        )
    out += [
        _temp("temp_22.0_in_19_26", 22.0, 19.0, 26.0),
        _temp("temp_31.5_in_22.5_40", 31.5, 22.5, 40.0),
        _temp("temp_19.0_at_min", 19.0, 19.0, 26.0),
        _temp("temp_26.0_at_max", 26.0, 19.0, 26.0),
        _temp("temp_22.25_in_19_26", 22.25, 19.0, 26.0),
        _temp("temp_22.75_in_19_26", 22.75, 19.0, 26.0),
        _temp("temp_below_min", 18.5, 19.0, 26.0),
        _temp("temp_above_max", 26.5, 19.0, 26.0),
        _temp("temp_missing_min", 22.0, None, 26.0),
        _temp("temp_missing_max", 22.0, 19.0, None),
        _timer("timer_0_30", 0, 30, 43200),
        _timer("timer_1_30", 1, 30, 43200),
        _timer("timer_12_00", 12, 0, 43200),
        _timer("timer_0_10_turbo_max", 0, 10, 600),
        _timer("timer_12_01_over_max", 12, 1, 43200),
        _timer("timer_0_11_over_turbo_max", 0, 11, 600),
        _timer("timer_hours_24", 24, 0, 43200),
        _timer("timer_minutes_60", 0, 60, 43200),
        _timer("timer_negative_minutes", 0, -1, 43200),
    ]
    return out


def _snap(op: str, value: float, fn: Callable[[], float]) -> dict[str, Any]:
    case: dict[str, Any] = {"op": op, "in": value}
    try:
        case["out"] = fn()
    except CommandError:
        case["error"] = True
    return case


def _snap_vectors() -> list[dict[str, Any]]:
    out = [
        _snap("snap_fan_percent", p, partial(snap_fan_percent, p))
        for p in (5, 6, 7, 8, 47, 48, 52, 53, 98, 100, 4, 101)
    ]
    out += [
        _snap("snap_target_c", c, partial(snap_target_c, c))
        for c in (22.0, 22.2, 22.25, 22.3, 22.75, 23.25, 19.9, 200.0, -1.0)
    ]
    return out


def _checksum_vectors() -> list[dict[str, Any]]:
    out = []
    for stem in VALID_FIXTURES:
        body = (FIXTURES / f"{stem}.bin").read_bytes()[:CHECKSUM_OFFSET]
        out.append({"body_hex": body.hex(), "checksum": compute_checksum(body)})
    return out


def build_vectors() -> dict[str, Any]:
    return {
        "schema": SCHEMA,
        "decode": _decode_vectors(),
        "encode": _encode_vectors(),
        "snap": _snap_vectors(),
        "checksum": _checksum_vectors(),
    }


def render() -> str:
    return json.dumps(build_vectors(), indent=2, sort_keys=True) + "\n"


def main(argv: list[str]) -> int:
    text = render()
    if "--check" in argv:
        if not VECTORS_PATH.exists() or VECTORS_PATH.read_text() != text:
            print(f"{VECTORS_PATH} is out of date; regenerate it", file=sys.stderr)
            return 1
        return 0
    VECTORS_PATH.write_text(text)
    print(f"wrote {VECTORS_PATH}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
