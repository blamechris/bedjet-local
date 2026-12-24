"""A BedJet in memory that answers commands, for trying the UI without a heater.

:class:`~bedjet_local.transport.mock.MockTransport` records writes and replays scripted
bytes; it never changes state. This subclass closes that loop: a command written to the
command characteristic changes a model, and the model's status packet is emitted back, so
the daemon's verify-by-readback path runs exactly as it would against hardware.

**This is a simulator, not evidence.** Nothing it does promotes a protocol claim; its
per-mode temperature bounds are modelled on RL-013's observations but are not a capture.
It exists so the phone page and the Siri recipe can be tried with no radio and nothing
that can warm a bed. It never opens Bluetooth.
"""

from __future__ import annotations

import asyncio

from ..protocol.constants import (
    COMMAND_UUID,
    HEADER_LENGTH,
    OBSERVED_PACKET_LENGTH,
    STATUS_UUID,
    CommandMode,
    Offset,
    StatusMode,
    compute_checksum,
)
from ..protocol.encode import OPCODE_BUTTON, OPCODE_FAN, OPCODE_TEMPERATURE
from .mock import MockTransport

#: Per-mode target bounds in wire units (2 x degrees C), after RL-013's observations.
_BOUNDS: dict[StatusMode, tuple[int, int]] = {
    StatusMode.STANDBY: (20, 80),
    StatusMode.COOL: (38, 52),
    StatusMode.HEAT: (45, 80),
    StatusMode.DRY: (48, 62),
}

_FROM_COMMAND: dict[int, StatusMode] = {
    CommandMode.OFF: StatusMode.STANDBY,
    CommandMode.COOL: StatusMode.COOL,
    CommandMode.HEAT: StatusMode.HEAT,
    CommandMode.DRY: StatusMode.DRY,
}


class SimulatedTransport(MockTransport):
    """A mock whose commands change the status it reports."""

    def __init__(self) -> None:
        super().__init__()
        self._mode = StatusMode.STANDBY
        self._target = 50  # 25.0 C
        self._fan_step = 9  # 50 %
        self._heartbeat: asyncio.Task[None] | None = None
        self.reads[STATUS_UUID] = self._packet()

    def _packet(self) -> bytes:
        low, high = _BOUNDS[self._mode]
        data = bytearray(OBSERVED_PACKET_LENGTH)
        data[Offset.PAYLOAD_LENGTH] = OBSERVED_PACKET_LENGTH - HEADER_LENGTH
        data[Offset.PACKET_FORMAT] = 0x56
        data[Offset.PACKET_TYPE] = 0x01
        data[Offset.TIME_MINUTES] = 0 if self._mode is StatusMode.STANDBY else 30
        data[Offset.ACTUAL_TEMP] = 44
        data[Offset.TARGET_TEMP] = self._target
        data[Offset.MODE] = int(self._mode)
        data[Offset.FAN_STEP] = self._fan_step
        data[Offset.MIN_TEMP] = low
        data[Offset.MAX_TEMP] = high
        data[Offset.AMBIENT_TEMP] = 42
        data[OBSERVED_PACKET_LENGTH - 1] = compute_checksum(bytes(data[:-1]))
        return bytes(data)

    def _publish(self) -> None:
        packet = self._packet()
        self.reads[STATUS_UUID] = packet
        self.emit(STATUS_UUID, packet)

    async def subscribe(self, characteristic, callback, *, notification_discriminator=None):  # type: ignore[no-untyped-def]
        await super().subscribe(
            characteristic, callback, notification_discriminator=notification_discriminator
        )
        if characteristic == STATUS_UUID:
            asyncio.get_running_loop().call_soon(self._publish)
            if self._heartbeat is None or self._heartbeat.done():
                self._heartbeat = asyncio.get_running_loop().create_task(self._beat())

    async def _beat(self) -> None:
        """Re-announce status while connected, so readings do not go stale like a quiet one."""
        while self.is_connected:
            await asyncio.sleep(2.0)
            if self.is_connected and self._subs.get(STATUS_UUID):
                self._publish()

    async def write(
        self, characteristic: str, data: bytes, *, response: bool | None = None
    ) -> None:
        await super().write(characteristic, data, response=response)
        if characteristic != COMMAND_UUID or len(data) != 2:
            return
        opcode, operand = data
        if opcode == OPCODE_BUTTON and operand in _FROM_COMMAND:
            self._mode = _FROM_COMMAND[operand]
            low, high = _BOUNDS[self._mode]
            self._target = min(max(self._target, low), high)
        elif opcode == OPCODE_FAN and operand <= 19:
            self._fan_step = operand
        elif opcode == OPCODE_TEMPERATURE:
            low, high = _BOUNDS[self._mode]
            if low <= operand <= high:
                self._target = operand
        else:
            return  # anything else (turbo, timer, presets): a no-op, like a refusing device
        asyncio.get_running_loop().call_soon(self._publish)
