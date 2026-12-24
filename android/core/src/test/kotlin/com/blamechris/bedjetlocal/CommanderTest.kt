package com.blamechris.bedjetlocal

import com.blamechris.bedjetlocal.protocol.CommandMode
import com.blamechris.bedjetlocal.protocol.StatusMode
import com.blamechris.bedjetlocal.protocol.toHex
import com.blamechris.bedjetlocal.service.CommandOutcome
import com.blamechris.bedjetlocal.service.Commander
import com.blamechris.bedjetlocal.service.StatusReader
import com.blamechris.bedjetlocal.transport.FakeBedJet
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
        expect<CommandOutcome.Confirmed>(rig.commander.setTemperature(30.0))
        expect<CommandOutcome.Refused>(rig.commander.setTemperature(41.0))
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
        expect<CommandOutcome.Unverified>(rig.commander.setTimer(2, 0))
    }
}
