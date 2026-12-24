package com.blamechris.bedjetlocal

import com.blamechris.bedjetlocal.protocol.CommandMode
import com.blamechris.bedjetlocal.protocol.StatusMode
import com.blamechris.bedjetlocal.protocol.toHex
import com.blamechris.bedjetlocal.service.CommandOutcome
import com.blamechris.bedjetlocal.service.Commander
import com.blamechris.bedjetlocal.service.Reading
import com.blamechris.bedjetlocal.service.StatusReader
import com.blamechris.bedjetlocal.service.WriteGate
import com.blamechris.bedjetlocal.transport.FakeBedJet
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The readback rule, against the simulated bed. No test here can reach a real device. */
class CommanderTest {
    private class Rig(val bed: FakeBedJet, val reader: StatusReader, val commander: Commander) {
        val sent: List<String> get() = bed.writes.map { it.toHex() }
    }

    private suspend fun TestScope.rig(running: StatusMode? = null): Rig {
        val bed = FakeBedJet(backgroundScope)
        running?.let { bed.presetRunning(it) }
        bed.connect(FakeBedJet.DEFAULT_ADDRESS)
        val reader = StatusReader(bed, backgroundScope) { testScheduler.currentTime }
        reader.start()
        reader.readings.filterNotNull().first()
        return Rig(bed, reader, Commander(bed, reader.readings, FakeBedJet.DEFAULT_ADDRESS, { testScheduler.currentTime }))
    }

    private fun TestScope.commander(
        rig: Rig,
        readings: kotlinx.coroutines.flow.StateFlow<Reading?> = rig.reader.readings,
        settleMs: Long = 10_000,
        gate: WriteGate = WriteGate(),
    ) = Commander(rig.bed, readings, FakeBedJet.DEFAULT_ADDRESS, { testScheduler.currentTime }, settleMs, gate)

    private inline fun <reified T : CommandOutcome> expect(outcome: CommandOutcome): T {
        assertTrue("expected ${T::class.simpleName}, got $outcome", outcome is T)
        return outcome as T
    }

    @Test
    fun `OFF is confirmed only by the bed's own status`() = runTest {
        val rig = rig(StatusMode.COOL)
        val outcome = expect<CommandOutcome.Confirmed>(rig.commander.sendOff())
        assertEquals("01 01", outcome.sentHex)
        assertEquals(StatusMode.STANDBY, outcome.after.mode)
        assertEquals(listOf("01 01"), rig.sent)
    }

    @Test
    fun `OFF to a bed that freshly reports standby sends nothing`() = runTest {
        val rig = rig()
        expect<CommandOutcome.AlreadySo>(rig.commander.sendOff())
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun `OFF with no baseline is still sent, and stays unverified until the bed answers`() = runTest {
        val rig = rig(StatusMode.HEAT)
        rig.bed.silent = true
        advanceTimeBy(Commander.BASELINE_MAX_AGE_MS + 1_000)
        val outcome = expect<CommandOutcome.Unverified>(rig.commander.sendOff())
        assertEquals("01 01", outcome.sentHex)
        assertEquals(listOf("01 01"), rig.sent)
        assertEquals("the simulated bed did switch off; we just could not see it", StatusMode.STANDBY, rig.bed.mode)
    }

    @Test
    fun `OFF with a stale baseline that said standby is sent anyway`() = runTest {
        val rig = rig()
        rig.bed.silent = true
        advanceTimeBy(Commander.BASELINE_MAX_AGE_MS + 1_000)
        rig.bed.presetRunning(StatusMode.HEAT) // started by something else while we heard nothing
        expect<CommandOutcome.Unverified>(rig.commander.sendOff())
        assertEquals(listOf("01 01"), rig.sent)
    }

    @Test
    fun `cool and heat are confirmed through the status enum, not the command enum`() = runTest {
        val rig = rig()
        val cool = expect<CommandOutcome.Confirmed>(rig.commander.setMode(CommandMode.COOL))
        assertEquals("01 02", cool.sentHex)
        assertEquals(StatusMode.COOL, cool.after.mode) // status 0x04 for command 0x02 (RL-014)
        val heat = expect<CommandOutcome.Confirmed>(rig.commander.setMode(CommandMode.HEAT))
        assertEquals("01 03", heat.sentHex)
        assertEquals(StatusMode.HEAT, heat.after.mode)
        assertTrue("heat's default session is 30 minutes (RL-023)", heat.after.timeRemainingS!! <= 1800)
    }

    @Test
    fun `turbo and extended heat are refused before anything is written`() = runTest {
        val rig = rig(StatusMode.COOL)
        for (mode in listOf(CommandMode.TURBO, CommandMode.EXTENDED_HEAT)) {
            expect<CommandOutcome.Refused>(rig.commander.setMode(mode))
        }
        assertTrue("no byte may reach the bed for a locked mode", rig.sent.isEmpty())
        assertEquals(StatusMode.COOL, rig.bed.mode)
    }

    @Test
    fun `RL-018 - a write the bed ignores is unverified, never confirmed`() = runTest {
        val rig = rig()
        rig.bed.ignoreCommands = true
        val outcome = expect<CommandOutcome.Unverified>(rig.commander.setMode(CommandMode.COOL))
        assertEquals("01 02", outcome.sentHex)
    }

    @Test
    fun `a link failure during the write is unverified, not 'nothing was sent'`() = runTest {
        val rig = rig()
        rig.bed.failWrites = "GATT error 133"
        val outcome = expect<CommandOutcome.Unverified>(rig.commander.setMode(CommandMode.COOL))
        assertTrue(outcome.detail.contains("may or may not"))
    }

    @Test
    fun `no fresh status means no command, except OFF`() = runTest {
        val rig = rig(StatusMode.COOL)
        rig.bed.silent = true
        advanceTimeBy(Commander.BASELINE_MAX_AGE_MS + 1_000)
        expect<CommandOutcome.Refused>(rig.commander.setMode(CommandMode.HEAT))
        expect<CommandOutcome.Refused>(rig.commander.setFanPercent(80))
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun `corrupt packets are no baseline`() = runTest {
        val rig = rig(StatusMode.COOL)
        rig.bed.corruptReads = true
        advanceTimeBy(Commander.BASELINE_MAX_AGE_MS + 1_000)
        expect<CommandOutcome.Refused>(rig.commander.setTemperature(22.0))
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun `a disconnected transport refuses and sends nothing`() = runTest {
        val rig = rig(StatusMode.COOL)
        rig.bed.dropLink()
        expect<CommandOutcome.Refused>(rig.commander.sendOff())
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun `a link to any address but the registered one refuses every command, OFF included`() = runTest {
        val rig = rig(StatusMode.HEAT)
        val wrong = Commander(rig.bed, rig.reader.readings, "AA:BB:CC:DD:EE:FF", { testScheduler.currentTime })
        expect<CommandOutcome.Refused>(wrong.sendOff())
        expect<CommandOutcome.Refused>(wrong.setMode(CommandMode.COOL))
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun `a write that never returns ends as unverified and does not hold the lock`() = runTest {
        val rig = rig(StatusMode.COOL)
        rig.bed.hangWrites = true
        val started = testScheduler.currentTime
        expect<CommandOutcome.Unverified>(rig.commander.setFanPercent(80))
        assertTrue(testScheduler.currentTime - started <= Commander.WRITE_TIMEOUT_MS + 1_000)
        rig.bed.hangWrites = false
        expect<CommandOutcome.Confirmed>(rig.commander.sendOff())
    }

    @Test
    fun `an impossible timer is refused, never 'already so'`() = runTest {
        val rig = rig(StatusMode.COOL)
        expect<CommandOutcome.Confirmed>(rig.commander.setTimer(1, 30))
        expect<CommandOutcome.Refused>(rig.commander.setTimer(0, 90)) // also 5400 s
        expect<CommandOutcome.Refused>(rig.commander.setTimer(-1, 0))
        expect<CommandOutcome.Refused>(rig.commander.setTimer(1_193_046, 30)) // overflows Int seconds
        assertEquals(listOf("02 01 1e"), rig.sent)
    }

    @Test
    fun `target is bounded by the range the bed reports for its current mode, never clamped`() = runTest {
        val rig = rig(StatusMode.COOL) // cool permits 19.0-26.0 C
        expect<CommandOutcome.Refused>(rig.commander.setTemperature(30.0))
        expect<CommandOutcome.Refused>(rig.commander.setTemperature(18.5))
        assertTrue(rig.sent.isEmpty())
        assertEquals(24.0, rig.bed.targetC, 0.0)

        val ok = expect<CommandOutcome.Confirmed>(rig.commander.setTemperature(22.0))
        assertEquals("03 2c", ok.sentHex)
        assertEquals(22.0, ok.after.targetTempC)
    }

    @Test
    fun `the bounds move with the mode - 30 C is refused in cool and accepted in heat`() = runTest {
        val rig = rig(StatusMode.COOL)
        expect<CommandOutcome.Refused>(rig.commander.setTemperature(30.0))
        expect<CommandOutcome.Confirmed>(rig.commander.setMode(CommandMode.HEAT))
        expect<CommandOutcome.Confirmed>(rig.commander.setTemperature(30.0, heatConfirmed = true))
        expect<CommandOutcome.Refused>(rig.commander.setTemperature(41.0, heatConfirmed = true))
    }

    @Test
    fun `the snapped target is what is sent and what is verified`() = runTest {
        val rig = rig(StatusMode.COOL)
        val outcome = expect<CommandOutcome.Confirmed>(rig.commander.setTemperature(22.3))
        assertEquals("03 2d", outcome.sentHex)
        assertEquals(22.5, outcome.after.targetTempC)
        expect<CommandOutcome.AlreadySo>(rig.commander.setTemperature(22.5))
    }

    @Test
    fun `target, fan and timer are refused while the bed is in standby`() = runTest {
        val rig = rig()
        expect<CommandOutcome.Refused>(rig.commander.setTemperature(22.0))
        // The standby fan byte already reads 50%: a memory, not airflow, so not "already so".
        expect<CommandOutcome.Refused>(rig.commander.setFanPercent(50))
        expect<CommandOutcome.Refused>(rig.commander.setTimer(1, 0))
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun `fan is snapped to the 5 percent grid, and the snapped value is what is verified`() = runTest {
        val rig = rig(StatusMode.COOL) // fan 50%
        val outcome = expect<CommandOutcome.Confirmed>(rig.commander.setFanPercent(72))
        assertEquals("fan -> 70%", outcome.description)
        assertEquals("07 0d", outcome.sentHex)
        assertEquals(70, outcome.after.fanPercent)
        // 68 snaps to 70, which the bed now has: nothing to send.
        expect<CommandOutcome.AlreadySo>(rig.commander.setFanPercent(68))
        assertEquals(listOf("07 0d"), rig.sent)
    }

    @Test
    fun `fan out of range is refused, not snapped inward`() = runTest {
        val rig = rig(StatusMode.COOL)
        expect<CommandOutcome.Refused>(rig.commander.setFanPercent(0))
        expect<CommandOutcome.Refused>(rig.commander.setFanPercent(101))
        val outcome = expect<CommandOutcome.Confirmed>(rig.commander.setFanPercent(100))
        assertEquals("07 13", outcome.sentHex)
        assertEquals(100, outcome.after.fanPercent)
    }

    @Test
    fun `timer is confirmed by the bed's countdown and bounded by its reported maximum`() = runTest {
        val rig = rig(StatusMode.COOL) // max runtime 12:00, running a 10:00:00 session
        val outcome = expect<CommandOutcome.Confirmed>(rig.commander.setTimer(1, 30))
        assertEquals("02 01 1e", outcome.sentHex)
        assertTrue(outcome.after.timeRemainingS!! in (5400 - 20)..5400)

        expect<CommandOutcome.Refused>(rig.commander.setTimer(12, 1))
        expect<CommandOutcome.Refused>(rig.commander.setTimer(0, 0))
        assertEquals(listOf("02 01 1e"), rig.sent)
    }

    @Test
    fun `the bed's own countdown can never confirm a timer the bed ignored`() = runTest {
        val rig = rig(StatusMode.COOL) // a fresh 10:00:00 session, counting down
        rig.bed.ignoreCommands = true
        // Ask for the time it already has: a discarded write would drift into "confirmed".
        val outcome = expect<CommandOutcome.Refused>(rig.commander.setTimer(10, 0))
        assertTrue(outcome.reason.contains("could not tell"))
        expect<CommandOutcome.Refused>(rig.commander.setTimer(9, 59))
        assertTrue("nothing is sent when the result could not be told apart", rig.sent.isEmpty())
    }

    @Test
    fun `OFF straight after an unconfirmed write is sent, whatever the last reading says`() = runTest {
        val rig = rig() // standby, and a fresh reading says so
        // The heat write is handed over but the bed never shows it: every reading before and
        // after OFF is pressed says standby, and they keep arriving, so the newest is fresh.
        rig.bed.ignoreCommands = true
        expect<CommandOutcome.Unverified>(rig.commander.setMode(CommandMode.HEAT))
        assertEquals(StatusMode.STANDBY, rig.bed.mode)
        rig.bed.ignoreCommands = false
        // A fresh "standby" reading is not proof here: the unconfirmed heat may yet take
        // effect. OFF is written, not skipped as "already so".
        expect<CommandOutcome.Confirmed>(rig.commander.sendOff())
        assertEquals(listOf("01 03", "01 01"), rig.sent)
    }

    @Test
    fun `a target in standby is refused, not 'already so'`() = runTest {
        val rig = rig() // standby shows a remembered 24.0 C
        expect<CommandOutcome.Refused>(rig.commander.setTemperature(24.0))
    }

    @Test
    fun `a timer the bed ignores is unverified`() = runTest {
        val rig = rig(StatusMode.HEAT)
        rig.bed.ignoreCommands = true
        expect<CommandOutcome.Unverified>(rig.commander.setTimer(2, 0, heatConfirmed = true))
    }

    // ── OFF pre-empts: it waits for a write on the air, never for a confirmation window ──

    @Test
    fun `OFF is written as soon as the write ahead of it completes, not after that command's confirmation window`() = runTest {
        val rig = rig(StatusMode.COOL)
        rig.bed.ignoreCommands = true // the fan command would wait out its whole 10 s window
        rig.bed.writeDelayMs = 3_000 // and its write is slow to complete
        val fan = async { rig.commander.setFanPercent(80) }
        advanceTimeBy(1_000) // the fan write is on the air
        val off = async { rig.commander.sendOff() }
        rig.bed.writeDelayMs = FakeBedJet.GATT_DELAY_MS

        advanceTimeBy(1_990) // t = 2.99 s
        assertTrue("OFF does not jump a write already on the air", rig.sent.isEmpty())
        advanceTimeBy(20) // t = 3.01 s: the fan write has completed
        assertEquals(listOf("07 0f"), rig.sent)
        rig.bed.ignoreCommands = false
        advanceTimeBy(FakeBedJet.GATT_DELAY_MS + 10)
        assertEquals("OFF went straight after it", listOf("07 0f", "01 01"), rig.sent)

        val offOutcome = expect<CommandOutcome.Confirmed>(off.await())
        assertEquals("off", offOutcome.description)
        assertTrue("OFF was confirmed well inside the fan's window", testScheduler.currentTime < 6_000)
        expect<CommandOutcome.Unverified>(fan.await())
        assertEquals(StatusMode.STANDBY, rig.bed.mode)
    }

    @Test
    fun `B1 holds when OFF pre-empts - behind an unconfirmed write, OFF is written on a fresh standby reading`() = runTest {
        val rig = rig() // standby, and fresh readings keep saying so
        rig.bed.ignoreCommands = true // the heat write is handed over and never shows
        rig.bed.writeDelayMs = 3_000
        val heat = async { rig.commander.setMode(CommandMode.HEAT) }
        advanceTimeBy(1_000)
        val off = async { rig.commander.sendOff() }
        rig.bed.writeDelayMs = FakeBedJet.GATT_DELAY_MS
        advanceTimeBy(2_000 + FakeBedJet.GATT_DELAY_MS + 20)
        assertEquals(listOf("01 03", "01 01"), rig.sent)
        val outcome = off.await()
        assertTrue("never 'already off' behind a write the bed has not confirmed: $outcome", outcome !is CommandOutcome.AlreadySo)
        expect<CommandOutcome.Unverified>(heat.await())
    }

    @Test
    fun `behind a wedged write, OFF waits no longer than the write backstop`() = runTest {
        val rig = rig(StatusMode.COOL)
        rig.bed.hangWrites = true
        val fan = async { rig.commander.setFanPercent(80) }
        advanceTimeBy(1_000) // the fan write is wedged
        val off = async { rig.commander.sendOff() }
        runCurrent()
        rig.bed.hangWrites = false // the radio recovers; the wedged write is abandoned at its timeout
        advanceTimeBy(Commander.WRITE_TIMEOUT_MS - 1_000 - 10)
        assertTrue(rig.sent.isEmpty())
        advanceTimeBy(10 + FakeBedJet.GATT_DELAY_MS + 10)
        assertEquals(listOf("01 01"), rig.sent)
        expect<CommandOutcome.Unverified>(fan.await())
        expect<CommandOutcome.Confirmed>(off.await())
    }

    @Test
    fun `a command that has not written when OFF takes the gate never writes`() = runTest {
        val rig = rig(StatusMode.COOL)
        rig.bed.silent = true
        advanceTimeBy(Commander.BASELINE_MAX_AGE_MS + 1_000) // no fresh baseline for anyone
        val heat = async { rig.commander.setMode(CommandMode.HEAT) } // waiting for a baseline
        advanceTimeBy(500)
        val off = async { rig.commander.sendOff() } // waits briefly for one, then sends without
        advanceTimeBy(Commander.OFF_BASELINE_WAIT_MS + FakeBedJet.GATT_DELAY_MS + 20)
        assertEquals(listOf("01 01"), rig.sent)
        rig.bed.silent = false // status resumes, and the heat command now gets its baseline
        expect<CommandOutcome.Confirmed>(off.await())
        val refused = expect<CommandOutcome.Refused>(heat.await())
        assertTrue(refused.reason, refused.reason.contains("OFF was pressed"))
        assertEquals("heat is never written after OFF", listOf("01 01"), rig.sent)
        assertEquals(StatusMode.STANDBY, rig.bed.mode)
    }

    @Test
    fun `an unconfirmed write outlives the link session - OFF on the next commander is still written`() = runTest {
        val rig = rig() // standby
        val gate = WriteGate()
        rig.bed.ignoreCommands = true
        val first = commander(rig, settleMs = 1_000, gate = gate)
        expect<CommandOutcome.Unverified>(first.setMode(CommandMode.HEAT))
        first.retire() // the link session ends; the controller builds a new commander
        rig.bed.ignoreCommands = false
        val next = commander(rig, gate = gate)
        expect<CommandOutcome.Confirmed>(next.sendOff())
        assertEquals(listOf("01 03", "01 01"), rig.sent)
        // Without the shared gate the new commander would have taken the reading at its word.
        expect<CommandOutcome.AlreadySo>(commander(rig).sendOff())
    }

    @Test
    fun `a retired commander writes nothing, OFF included`() = runTest {
        val rig = rig(StatusMode.COOL)
        rig.commander.retire()
        expect<CommandOutcome.Refused>(rig.commander.setFanPercent(80))
        expect<CommandOutcome.Refused>(rig.commander.sendOff())
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun `a confirmation wait ends as unverified when the link session ends`() = runTest {
        val rig = rig(StatusMode.COOL)
        rig.bed.ignoreCommands = true
        val fan = async { rig.commander.setFanPercent(80) }
        advanceTimeBy(500)
        val retiredAt = testScheduler.currentTime
        rig.commander.retire()
        val outcome = expect<CommandOutcome.Unverified>(fan.await())
        assertTrue(outcome.detail, outcome.detail.contains("link dropped"))
        assertTrue("not the whole 10 s window: ${testScheduler.currentTime - retiredAt} ms", testScheduler.currentTime - retiredAt < 100)
    }

    // ── heat gate, decided on the commander's own baseline ─────────────────────────────

    @Test
    fun `target and timer on a heating bed are refused unless heat was confirmed`() = runTest {
        val rig = rig(StatusMode.HEAT)
        val target = expect<CommandOutcome.Refused>(rig.commander.setTemperature(30.0))
        assertTrue(target.reason, target.reason.contains("heat confirmation"))
        val timer = expect<CommandOutcome.Refused>(rig.commander.setTimer(2, 0))
        assertTrue(timer.reason, timer.reason.contains("heat confirmation"))
        assertTrue(rig.sent.isEmpty())
        expect<CommandOutcome.Confirmed>(rig.commander.setTemperature(30.0, heatConfirmed = true))
        expect<CommandOutcome.Confirmed>(rig.commander.setTimer(2, 0, heatConfirmed = true))
    }

    @Test
    fun `target and timer on a bed that is not heating need no heat confirmation`() = runTest {
        val rig = rig(StatusMode.COOL)
        expect<CommandOutcome.Confirmed>(rig.commander.setTemperature(22.0))
        expect<CommandOutcome.Confirmed>(rig.commander.setTimer(2, 0))
    }

    // ── timer edges ────────────────────────────────────────────────────────────────────

    /** A copy of the live reading with [remainingS] as the countdown, stamped now. */
    private fun TestScope.readingWith(rig: Rig, remainingS: Int?): MutableStateFlow<Reading?> {
        val live = rig.reader.readings.value!!
        return MutableStateFlow(
            live.copy(state = live.state.copy(timeRemainingS = remainingS), atMs = testScheduler.currentTime),
        )
    }

    @Test
    fun `a timer is refused when the bed reports no countdown`() = runTest {
        val rig = rig(StatusMode.COOL)
        val outcome = expect<CommandOutcome.Refused>(commander(rig, readingWith(rig, null)).setTimer(1, 30))
        assertTrue(outcome.reason, outcome.reason.contains("did not report its countdown"))
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun `a timer within 60 s of the countdown is refused, and 61 s away is sent`() = runTest {
        val rig = rig(StatusMode.COOL)
        val requested = 5_400 // 1:30
        for (remaining in listOf(requested + 60, requested - 60, requested)) {
            expect<CommandOutcome.Refused>(commander(rig, readingWith(rig, remaining), settleMs = 500).setTimer(1, 30))
        }
        assertTrue(rig.sent.isEmpty())
        for (remaining in listOf(requested + 61, requested - 61)) {
            // The synthetic reading never moves, so these end unverified; what matters is that they are sent.
            expect<CommandOutcome.Unverified>(commander(rig, readingWith(rig, remaining), settleMs = 500).setTimer(1, 30))
        }
        assertEquals(listOf("02 01 1e", "02 01 1e"), rig.sent)
    }

    // ── the settle windows ─────────────────────────────────────────────────────────────

    @Test
    fun `inside the 2 s quiet window a command waits for a later reading`() = runTest {
        val rig = rig(StatusMode.COOL) // fan 50%
        val commander = rig.commander
        rig.bed.failWrites = "GATT error 133" // ends at once, unverified: it may have reached the bed
        val writtenAt = testScheduler.currentTime
        expect<CommandOutcome.Unverified>(commander.setFanPercent(80))
        rig.bed.failWrites = null
        assertTrue(testScheduler.currentTime < writtenAt + 500)
        // A reading from just after that write could predate its effect, so "already 50%" is
        // only said on a reading taken at least 2 s after the write.
        expect<CommandOutcome.AlreadySo>(commander.setFanPercent(50))
        assertTrue(testScheduler.currentTime >= writtenAt + Commander.POST_WRITE_QUIET_MS)
    }

    @Test
    fun `a write that throws, then OFF - OFF is written, not skipped as already off`() = runTest {
        val rig = rig() // standby, fresh
        rig.bed.failWrites = "GATT error 133"
        expect<CommandOutcome.Unverified>(rig.commander.setMode(CommandMode.HEAT))
        rig.bed.failWrites = null
        // The failed heat write may still have reached the bed.
        expect<CommandOutcome.Confirmed>(rig.commander.sendOff())
        assertEquals(listOf("01 01"), rig.sent)
    }

    @Test
    fun `turbo counts as heating for the timer`() = runTest {
        val rig = rig(StatusMode.TURBO) // 10 minute session, 10 minute maximum
        val timer = expect<CommandOutcome.Refused>(rig.commander.setTimer(0, 5))
        assertTrue(timer.reason, timer.reason.contains("heat confirmation"))
        assertTrue(rig.sent.isEmpty())
    }

    // ── review round 1 (#63) ──────────────────────────────────────────────────────────

    @Test
    fun `B1 does not expire - long after an unconfirmed write, OFF is still written`() = runTest {
        val rig = rig() // standby, and fresh readings keep saying so
        val gate = WriteGate()
        rig.bed.ignoreCommands = true
        expect<CommandOutcome.Unverified>(commander(rig, settleMs = 1_000, gate = gate).setMode(CommandMode.HEAT))
        rig.bed.ignoreCommands = false
        advanceTimeBy(Commander.UNSETTLED_MS + 5_000)
        expect<CommandOutcome.Confirmed>(commander(rig, gate = gate).sendOff()) // a later link session
        assertEquals(listOf("01 03", "01 01"), rig.sent)
        // Confirmed, so the mark is cleared: the next OFF may take the reading at its word.
        expect<CommandOutcome.AlreadySo>(commander(rig, gate = gate).sendOff())
    }

    @Test
    fun `a command queued behind another never writes after an OFF pressed meanwhile`() = runTest {
        val rig = rig(StatusMode.COOL)
        rig.bed.ignoreCommands = true // the fan command holds the command lock for its 10 s window
        val fan = async { rig.commander.setFanPercent(80) }
        advanceTimeBy(500)
        val heat = async { rig.commander.setMode(CommandMode.HEAT) } // queued behind the fan command
        advanceTimeBy(500)
        rig.bed.ignoreCommands = false
        expect<CommandOutcome.Confirmed>(rig.commander.sendOff())
        expect<CommandOutcome.Unverified>(fan.await())
        val refused = expect<CommandOutcome.Refused>(heat.await())
        assertTrue(refused.reason, refused.reason.contains("OFF was pressed"))
        assertEquals(listOf("07 0f", "01 01"), rig.sent)
        assertEquals(StatusMode.STANDBY, rig.bed.mode)
    }

    @Test
    fun `an OFF that found the bed already off still stops a command asked for before it`() = runTest {
        val rig = rig() // standby
        rig.bed.silent = true
        advanceTimeBy(Commander.BASELINE_MAX_AGE_MS + 1_000)
        val heat = async { rig.commander.setMode(CommandMode.HEAT) } // waiting for a baseline
        advanceTimeBy(100)
        val off = async { rig.commander.sendOff() } // also waiting, holding the write gate
        advanceTimeBy(100)
        rig.bed.silent = false // both now see the same fresh standby reading
        expect<CommandOutcome.AlreadySo>(off.await())
        val refused = expect<CommandOutcome.Refused>(heat.await())
        assertTrue(refused.reason, refused.reason.contains("OFF was pressed"))
        assertTrue("heat never follows an OFF, even one that sent nothing", rig.sent.isEmpty())
    }

    @Test
    fun `OFF behind an unconfirmed write is confirmed only by a reading taken 2 s after it`() = runTest {
        val rig = rig() // standby, and fresh readings keep saying so
        val commander = rig.commander
        rig.bed.failWrites = "GATT error 133" // may have reached the bed: unconfirmed
        expect<CommandOutcome.Unverified>(commander.setMode(CommandMode.HEAT))
        rig.bed.failWrites = null
        val pressed = testScheduler.currentTime
        expect<CommandOutcome.Confirmed>(commander.sendOff()) // the bed reads standby throughout
        assertTrue(
            "a standby reading from just after OFF could predate the heat write",
            testScheduler.currentTime - pressed >= Commander.POST_WRITE_QUIET_MS,
        )
    }

    @Test
    fun `the 2 s confirmation wait for OFF starts when its write completes, not when it was started`() = runTest {
        val rig = rig() // standby, and fresh readings keep saying so
        val commander = rig.commander
        rig.bed.failWrites = "GATT error 133" // unconfirmed: it may have reached the bed
        expect<CommandOutcome.Unverified>(commander.setMode(CommandMode.HEAT))
        rig.bed.failWrites = null
        // OFF's write is slow to complete, as when it queues behind a status read. Standby
        // readings keep arriving meanwhile; none of them may confirm it.
        rig.bed.writeDelayMs = 3_000
        val pressed = testScheduler.currentTime
        expect<CommandOutcome.Confirmed>(commander.sendOff())
        assertTrue(
            "confirmed at ${testScheduler.currentTime - pressed} ms",
            testScheduler.currentTime - pressed >= 3_000 + Commander.POST_WRITE_QUIET_MS,
        )
    }
}
