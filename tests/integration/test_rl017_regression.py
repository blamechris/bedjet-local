"""Regression tests for RL-017: a corrupt fragment reported a heater as switched off.

What happened: `bedjet off` wrote `01 01`, an 11-byte tail fragment arrived, its tenth byte
happened to be `0x00`, it decoded as `mode=standby`, and the tool printed
**"✅ verified: the device did what we asked"** while the BedJet carried on running.

Three independent defects lined up. Each gets a test, because any one of them alone would
have prevented the false positive and all three were needed to produce it.
"""

from __future__ import annotations

import asyncio
from pathlib import Path

import pytest

from bedjet_local.protocol.constants import STATUS_UUID, StatusMode, compute_checksum
from bedjet_local.protocol.decode import decode_status, looks_like_packet_start
from bedjet_local.service.commander import Commander, CommandRefused, CommandUnverified
from bedjet_local.service.reader import StatusReader
from bedjet_local.transport.mock import MockTransport
from tests.unit.test_decode import build_status

FIXTURES = Path(__file__).resolve().parents[1] / "fixtures"

#: The actual bytes that caused the false verification, captured from the real session.
CORRUPT_TAIL = (FIXTURES / "corrupt_tail_fragment.bin").read_bytes()

RUNNING = build_status(mode=StatusMode.COOL, target=50)


def test_the_corrupt_fragment_is_never_believed() -> None:
    """The trap itself, preserved. This is why field values alone cannot be trusted.

    Until #57 these bytes decoded to ``mode=standby``. The decoder now reads no field beyond
    the length the header declares, and this fragment's third byte "declares" a 5-byte
    packet, so the misleading standby no longer appears at all. The checksum still fails,
    and the packet must still never be believed.
    """
    packet = decode_status(CORRUPT_TAIL)
    assert packet.mode is None, "no field is read past the declared length (#57)"
    assert packet.checksum_ok is False
    assert not packet.is_trustworthy, "it must never be believed"


def test_a_full_length_packet_with_a_bad_checksum_still_decodes_misleadingly() -> None:
    """The trap in its full-length form, kept: a mangled packet that declares its whole
    length decodes to a plausible standby, and only the checksum says not to believe it."""
    mangled = bytearray(RUNNING)
    mangled[9] = 0x00  # mode -> standby, checksum not fixed
    packet = decode_status(bytes(mangled))
    assert packet.mode is StatusMode.STANDBY, "the misleading decode is the whole point"
    assert packet.checksum_ok is False
    assert not packet.is_trustworthy


def test_the_corrupt_fragment_is_rejected_as_a_packet_start() -> None:
    """Defect 1: a tail fragment was decoded as though it were a whole packet."""
    assert not looks_like_packet_start(CORRUPT_TAIL)
    assert looks_like_packet_start(build_status())


async def test_reader_never_publishes_an_untrustworthy_packet() -> None:
    """Defect 2: the reader published state from a packet that failed its own checksum."""
    transport = MockTransport()
    await transport.connect("mock")
    published: list[object] = []
    reader = StatusReader(transport, lambda state, packet: published.append(state))
    await reader.start()

    transport.emit(STATUS_UUID, CORRUPT_TAIL)

    assert published == [], "a corrupt packet must never reach the device layer"
    assert reader.rejected >= 1


async def test_reader_rejects_a_corrupted_full_length_packet() -> None:
    """A packet that starts correctly but has been mangled must also be dropped."""
    mangled = bytearray(build_status())
    mangled[9] = 0x00  # flip the mode to standby without fixing the checksum
    transport = MockTransport()
    await transport.connect("mock")
    published: list[object] = []
    reader = StatusReader(transport, lambda state, packet: published.append(state))
    await reader.start()

    transport.emit(STATUS_UUID, bytes(mangled))

    assert published == []
    assert reader.rejected_checksum == 1


async def test_off_is_not_verified_by_a_corrupt_packet() -> None:
    """Defect 3, and the one that mattered: verification accepted noise as proof.

    This is the exact scenario — running unit, write goes out, a corrupt fragment arrives
    that decodes to standby. It must end in CommandUnverified, not success.
    """
    transport = MockTransport()
    await transport.connect("mock")
    commander = Commander(transport, settle_timeout=0.3)
    await commander.start()
    transport.emit(STATUS_UUID, RUNNING)

    async def send_corruption() -> None:
        for _ in range(3):
            await asyncio.sleep(0.05)
            transport.emit(STATUS_UUID, CORRUPT_TAIL)

    task = asyncio.create_task(send_corruption())
    with pytest.raises(CommandUnverified):
        await commander.send_off()
    await task

    assert transport.writes, "the write happened; only the verification was wrong before"


async def test_off_refuses_when_the_baseline_is_untrustworthy() -> None:
    """No trustworthy 'before' means nothing to compare against — do not send."""
    transport = MockTransport()
    await transport.connect("mock")
    commander = Commander(transport, settle_timeout=0.2)
    await commander.start()

    transport.emit(STATUS_UUID, CORRUPT_TAIL)

    with pytest.raises(CommandRefused):
        await commander.send_off()
    assert transport.writes == []


# ── Concurrency: the root cause of the corruption ───────────────────────────────────────


async def test_only_one_follow_up_read_is_in_flight_at_a_time() -> None:
    """Defect 0, the root cause.

    Every status arrives split and the device notifies several times a second, so an
    unserialised reader issues overlapping reads of one characteristic. Bleak's
    CoreBluetooth backend keys pending reads by handle, so they collide and return each
    other's data — which is what produced the stray tail in the first place.
    """
    whole = build_status()
    transport = MockTransport(reads={STATUS_UUID: whole[20:]})
    await transport.connect("mock")
    reader = StatusReader(transport, lambda state, packet: None)
    await reader.start()

    for _ in range(5):
        transport.emit(STATUS_UUID, whole[:20])

    assert reader.partials_seen == 1, "only the first should start a read"
    assert reader.dropped_while_busy == 4, "the rest must be skipped, not queued"


async def test_stop_cancels_an_in_flight_read() -> None:
    """A read outliving its subscription produced a storm of backend errors at teardown."""

    class SlowTransport(MockTransport):
        async def read(self, characteristic: str) -> bytes:
            await asyncio.sleep(10)
            raise AssertionError("should have been cancelled")

    transport = SlowTransport()
    await transport.connect("mock")
    reader = StatusReader(transport, lambda state, packet: None)
    await reader.start()
    transport.emit(STATUS_UUID, build_status()[:20])
    await asyncio.sleep(0)

    await asyncio.wait_for(reader.stop(), timeout=1.0)


# ── RL-018: the write type ──────────────────────────────────────────────────────────────


async def test_commander_lets_the_transport_choose_the_write_type() -> None:
    """RL-018. Every command we sent was discarded by the local Bluetooth stack.

    BLE treats ``write`` and ``write-without-response`` as separate GATT properties. Our
    command characteristic declares only ``write`` — i.e. write-*with*-response — and we
    were defaulting to without-response, which CoreBluetooth silently drops. No error, no
    exception, nothing on the wire.

    The commander must not pin a write type: the transport picks it from the
    characteristic's declared properties, because the device is the authority on what it
    accepts. Same principle as the temperature bounds (RL-013).
    """
    transport = MockTransport()
    await transport.connect("mock")
    commander = Commander(transport, settle_timeout=0.2)
    await commander.start()
    transport.emit(STATUS_UUID, RUNNING)

    with pytest.raises(CommandUnverified):
        await commander.send_off()

    assert transport.write_responses == [None], (
        "the commander must leave the write type to the transport, not hardcode it"
    )


async def test_reader_never_publishes_a_short_declared_packet() -> None:
    """#57: a checksum covers only the declared bytes, so a packet declaring too few is
    dropped even though its checksum passes."""
    short = bytearray(build_status())
    short[2] = 18 - 4  # declares 18 bytes: its checksum byte sits where ambient is read
    short[17] = compute_checksum(bytes(short[:17]))
    transport = MockTransport()
    await transport.connect("mock")
    published: list[object] = []
    reader = StatusReader(transport, lambda state, packet: published.append(state))
    await reader.start()

    transport.emit(STATUS_UUID, bytes(short))
    assert published == []

    transport.emit(STATUS_UUID, build_status())  # control: a whole declaration is published
    assert len(published) == 1
