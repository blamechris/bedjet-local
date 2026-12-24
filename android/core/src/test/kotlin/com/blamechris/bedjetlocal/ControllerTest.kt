package com.blamechris.bedjetlocal

import com.blamechris.bedjetlocal.control.BedCommand
import com.blamechris.bedjetlocal.control.BedJetController
import com.blamechris.bedjetlocal.control.BedSnapshot
import com.blamechris.bedjetlocal.control.Confirmations
import com.blamechris.bedjetlocal.control.Gate
import com.blamechris.bedjetlocal.control.InMemoryAttendedStore
import com.blamechris.bedjetlocal.control.InMemoryOwnershipStore
import com.blamechris.bedjetlocal.control.LinkState
import com.blamechris.bedjetlocal.control.Preset
import com.blamechris.bedjetlocal.device.Power
import com.blamechris.bedjetlocal.protocol.CommandMode
import com.blamechris.bedjetlocal.protocol.StatusMode
import com.blamechris.bedjetlocal.protocol.toHex
import com.blamechris.bedjetlocal.service.CommandOutcome
import com.blamechris.bedjetlocal.transport.FakeBedJet
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControllerTest {
    private class Rig(
        val bed: FakeBedJet,
        val controller: BedJetController,
        val ownership: InMemoryOwnershipStore,
        val attended: InMemoryAttendedStore,
    ) {
        val sent: List<String> get() = bed.writes.map { it.toHex() }
        val now: BedSnapshot get() = controller.snapshot.value
    }

    private fun TestScope.rig(
        registered: String? = FakeBedJet.DEFAULT_ADDRESS,
        running: StatusMode? = null,
    ): Rig {
        val bed = FakeBedJet(backgroundScope)
        running?.let { bed.presetRunning(it) }
        val ownership = InMemoryOwnershipStore(registered)
        val attended = InMemoryAttendedStore()
        val controller = BedJetController(bed, ownership, attended, backgroundScope) { testScheduler.currentTime }
        return Rig(bed, controller, ownership, attended)
    }

    private suspend fun Rig.connected(): Rig {
        controller.start()
        controller.snapshot.first { it.link == LinkState.CONNECTED && it.reading != null }
        return this
    }

    /** Wait for the command in flight to end, and return how. */
    private suspend fun Rig.outcome(): CommandOutcome {
        val before = now.lastOutcome
        return controller.snapshot.first { it.inProgress == null && it.lastOutcome !== before }
            .lastOutcome!!.outcome
    }

    // ── ownership ──────────────────────────────────────────────────────────────────────

    @Test
    fun `with no registered unit the app connects to nothing and can command nothing`() = runTest {
        val rig = rig(registered = null)
        rig.controller.start()
        advanceTimeBy(60_000)
        assertEquals(LinkState.NOT_PAIRED, rig.now.link)
        assertEquals(0, rig.bed.connectCount)

        assertEquals(Gate.Started, rig.controller.request(BedCommand.Off))
        assertTrue(rig.outcome() is CommandOutcome.Refused)
        assertEquals(Gate.Started, rig.controller.request(BedCommand.Mode(CommandMode.COOL)))
        assertTrue(rig.outcome() is CommandOutcome.Refused)
        assertEquals(0, rig.bed.connectCount)
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun `it connects only to the registered address - a BedJet in range that is not ours is never touched`() = runTest {
        // The only BedJet in range is not the one registered.
        val rig = rig(registered = "AA:BB:CC:DD:EE:FF")
        rig.controller.start()
        advanceTimeBy(60_000)
        assertEquals(LinkState.UNREACHABLE, rig.now.link)
        assertEquals("the unregistered unit was never connected to", 0, rig.bed.connectCount)
    }

    // ── link, staleness ───────────────────────────────────────────────────────────────

    @Test
    fun `link and power are reported separately, and a fresh reading is not stale`() = runTest {
        val rig = rig().connected()
        assertEquals(LinkState.CONNECTED, rig.now.link)
        assertEquals(Power.OFF, rig.now.reading!!.power)
        assertFalse(rig.now.isStale(testScheduler.currentTime))
    }

    @Test
    fun `a connected bed that goes quiet is stale, not off`() = runTest {
        val rig = rig(running = StatusMode.HEAT).connected()
        rig.bed.silent = true
        advanceTimeBy(BedSnapshot.STALE_AFTER_MS + 1_000)
        assertTrue(rig.now.isStale(testScheduler.currentTime))
        assertEquals("the last reading is kept, not reinterpreted", Power.ON, rig.now.reading!!.power)
        assertEquals(StatusMode.HEAT, rig.now.reading!!.mode)
    }

    @Test
    fun `a busy or absent bed is reported plainly and retried`() = runTest {
        val rig = rig()
        rig.bed.busy = true
        rig.controller.start()
        rig.controller.snapshot.first { it.link == LinkState.UNREACHABLE }
        assertEquals(BedJetController.UNREACHABLE_MESSAGE, rig.now.linkMessage)
        assertNull(rig.now.reading)

        rig.bed.busy = false // the daemon yielded
        rig.controller.snapshot.first { it.link == LinkState.CONNECTED }
    }

    @Test
    fun `a dropped link keeps the last reading as stale, says so, and reconnects`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        rig.bed.dropLink()
        runCurrent()
        assertTrue(rig.now.link != LinkState.CONNECTED)
        assertTrue(rig.now.isStale(testScheduler.currentTime))
        assertEquals(StatusMode.COOL, rig.now.reading!!.mode)
        assertNotNull(rig.now.linkMessage)
        assertEquals("losing the link does not stop the bed", StatusMode.COOL, rig.bed.mode)

        rig.controller.snapshot.first { it.link == LinkState.CONNECTED }
        assertEquals(2, rig.bed.connectCount)
    }

    @Test
    fun `leaving the screen releases the bed's one slot and does not switch it off`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        rig.controller.stop()
        assertFalse(rig.bed.isConnected)
        assertEquals(LinkState.IDLE, rig.now.link)
        assertEquals(StatusMode.COOL, rig.bed.mode)
        assertTrue(rig.sent.isEmpty())
        advanceTimeBy(60_000)
        assertEquals("no reconnect while off screen", 1, rig.bed.connectCount)
    }

    // ── commands ──────────────────────────────────────────────────────────────────────

    @Test
    fun `nothing is shown as done until the bed confirms it`() = runTest {
        val rig = rig().connected()
        assertEquals(Gate.Started, rig.controller.request(BedCommand.Mode(CommandMode.COOL)))
        runCurrent()
        assertEquals("mode -> cool", rig.now.inProgress)
        assertNull("no result exists while the bed has not answered", rig.now.lastOutcome)
        val outcome = rig.outcome()
        assertTrue(outcome is CommandOutcome.Confirmed)
        assertEquals(StatusMode.COOL, rig.now.reading!!.mode)
    }

    @Test
    fun `heat is not sent without a confirmation`() = runTest {
        val rig = rig().connected()
        assertEquals(Gate.NeedsHeatConfirmation, rig.controller.request(BedCommand.Mode(CommandMode.HEAT)))
        val warm = Preset("Warm up", CommandMode.HEAT, targetC = 32.0, fanPercent = 40)
        assertEquals(Gate.NeedsHeatConfirmation, rig.controller.request(BedCommand.RunPreset(warm)))
        advanceTimeBy(15_000)
        assertTrue(rig.sent.isEmpty())
        assertNull(rig.now.lastOutcome)

        assertEquals(
            Gate.Started,
            rig.controller.request(BedCommand.Mode(CommandMode.HEAT), Confirmations(heat = true)),
        )
        assertTrue(rig.outcome() is CommandOutcome.Confirmed)
        assertEquals(listOf("01 03"), rig.sent)
    }

    @Test
    fun `the first dry and the first timer need the owner at the bed, and a confirmed one is remembered`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        assertEquals(
            Gate.NeedsAttendedConfirmation(BedJetController.KEY_TIMER),
            rig.controller.request(BedCommand.Timer(1, 0)),
        )
        assertEquals(
            Gate.NeedsAttendedConfirmation(BedJetController.KEY_DRY),
            rig.controller.request(BedCommand.Mode(CommandMode.DRY)),
        )
        assertTrue(rig.sent.isEmpty())

        rig.controller.request(BedCommand.Timer(1, 0), Confirmations(attended = true))
        assertTrue(rig.outcome() is CommandOutcome.Confirmed)
        assertTrue(rig.attended.isConfirmed(BedJetController.KEY_TIMER))
        assertEquals(Gate.Started, rig.controller.request(BedCommand.Timer(2, 0)))
        rig.outcome()
    }

    @Test
    fun `an attended command the bed did not confirm is not remembered as verified`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        rig.bed.ignoreCommands = true
        rig.controller.request(BedCommand.Mode(CommandMode.DRY), Confirmations(attended = true))
        assertTrue(rig.outcome() is CommandOutcome.Unverified)
        assertFalse(rig.attended.isConfirmed(BedJetController.KEY_DRY))
    }

    @Test
    fun `locked modes are refused whatever is confirmed`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        for (mode in listOf(CommandMode.TURBO, CommandMode.EXTENDED_HEAT)) {
            rig.controller.request(BedCommand.Mode(mode), Confirmations(heat = true, attended = true))
            assertTrue(rig.outcome() is CommandOutcome.Refused)
        }
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun `one command at a time - a second is turned away while the first awaits the bed`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        rig.bed.ignoreCommands = true
        assertEquals(Gate.Started, rig.controller.request(BedCommand.Fan(80)))
        runCurrent()
        assertEquals(Gate.Busy, rig.controller.request(BedCommand.Fan(20)))
        assertTrue(rig.outcome() is CommandOutcome.Unverified)
        assertEquals(listOf("07 0f"), rig.sent)
    }

    // ── OFF ───────────────────────────────────────────────────────────────────────────

    @Test
    fun `OFF interrupts a command that is still waiting for the bed`() = runTest {
        val rig = rig(running = StatusMode.HEAT).connected()
        rig.bed.ignoreCommands = true
        rig.controller.request(BedCommand.Fan(100))
        advanceTimeBy(1_000) // the fan command is now waiting out its 10 s settle window
        assertEquals("fan -> 100%", rig.now.inProgress)

        rig.bed.ignoreCommands = false
        val pressedAt = testScheduler.currentTime
        assertEquals(Gate.Started, rig.controller.request(BedCommand.Off))
        val outcome = rig.outcome()
        assertTrue("got $outcome", outcome is CommandOutcome.Confirmed && outcome.description == "off")
        assertTrue("OFF did not wait for the other command", testScheduler.currentTime - pressedAt < 3_000)
        assertEquals(StatusMode.STANDBY, rig.bed.mode)
    }

    @Test
    fun `OFF pressed twice sends one OFF`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        rig.controller.request(BedCommand.Off)
        rig.controller.request(BedCommand.Off)
        rig.outcome()
        advanceTimeBy(15_000)
        assertEquals(listOf("01 01"), rig.sent)
    }

    @Test
    fun `OFF connects first when the app is not connected`() = runTest {
        val rig = rig(running = StatusMode.HEAT)
        assertEquals(Gate.Started, rig.controller.request(BedCommand.Off))
        val outcome = rig.outcome()
        assertTrue("got $outcome", outcome is CommandOutcome.Confirmed)
        assertEquals(StatusMode.STANDBY, rig.bed.mode)
    }

    @Test
    fun `OFF that cannot reach the bed says it was NOT sent and points at the plug`() = runTest {
        val rig = rig(running = StatusMode.HEAT)
        rig.bed.busy = true
        rig.controller.start()
        rig.controller.request(BedCommand.Off)
        val outcome = rig.outcome()
        assertTrue(outcome is CommandOutcome.Refused)
        val reason = (outcome as CommandOutcome.Refused).reason
        assertTrue(reason.contains("NOT sent"))
        assertTrue(reason.contains("unplug"))
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun `OFF sent into silence is unverified, never 'off'`() = runTest {
        val rig = rig(running = StatusMode.HEAT).connected()
        rig.bed.silent = true
        rig.bed.ignoreCommands = true
        advanceTimeBy(6_000)
        rig.controller.request(BedCommand.Off)
        assertTrue(rig.outcome() is CommandOutcome.Unverified)
        assertEquals("the screen still shows what it last knew", StatusMode.HEAT, rig.now.reading!!.mode)
    }

    // ── presets ───────────────────────────────────────────────────────────────────────

    @Test
    fun `a preset is mode, then target, then fan, each confirmed before the next`() = runTest {
        val rig = rig().connected()
        val preset = Preset("Cool down", CommandMode.COOL, targetC = 20.0, fanPercent = 60)
        assertEquals(Gate.Started, rig.controller.request(BedCommand.RunPreset(preset)))
        val outcome = rig.outcome()
        assertTrue("got $outcome", outcome is CommandOutcome.Confirmed)
        assertEquals(listOf("01 02", "03 28", "07 0b"), rig.sent)
        assertEquals(StatusMode.COOL, rig.bed.mode)
        assertEquals(20.0, rig.bed.targetC, 0.0)
        assertEquals(60, rig.bed.fanPercent)
    }

    @Test
    fun `a preset stops at a target the new mode does not permit, and says what was already sent`() = runTest {
        val rig = rig().connected()
        // 30 C is inside standby's 10-40 range, but not inside cool's 19-26.
        val preset = Preset("Wrong", CommandMode.COOL, targetC = 30.0, fanPercent = 60)
        rig.controller.request(BedCommand.RunPreset(preset))
        val outcome = rig.outcome()
        assertTrue("got $outcome", outcome is CommandOutcome.Refused)
        assertTrue((outcome as CommandOutcome.Refused).reason.contains("01 02"))
        assertEquals("the fan step was never sent", listOf("01 02"), rig.sent)
    }

    @Test
    fun `a preset stops when the bed does not confirm a step`() = runTest {
        val rig = rig().connected()
        rig.bed.ignoreCommands = true
        rig.controller.request(BedCommand.RunPreset(Preset("Cool", CommandMode.COOL, 20.0, 60)))
        assertTrue(rig.outcome() is CommandOutcome.Unverified)
        assertEquals(listOf("01 02"), rig.sent)
    }

    @Test
    fun `forgetting the unit disconnects and leaves nothing to connect to`() = runTest {
        val rig = rig().connected()
        rig.controller.forgetDevice()
        assertFalse(rig.bed.isConnected)
        assertNull(rig.ownership.registeredAddress())
        assertEquals(LinkState.NOT_PAIRED, rig.now.link)
        assertNull(rig.now.reading)
        rig.controller.start()
        advanceTimeBy(30_000)
        assertEquals(1, rig.bed.connectCount)
    }
}
