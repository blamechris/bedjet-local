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
import com.blamechris.bedjetlocal.service.Commander
import com.blamechris.bedjetlocal.transport.FakeBedJet
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.launch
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

    @Test
    fun `ownership is read before every connection - a replaced registration is never reconnected to`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        rig.ownership.forget()
        rig.ownership.register("AA:BB:CC:DD:EE:FF") // re-paired to a different unit
        rig.bed.dropLink()
        advanceTimeBy(60_000)
        assertEquals("the old unit is not reconnected to", 1, rig.bed.connectCount)
        assertFalse(rig.bed.isConnected)
    }

    @Test
    fun `a session to a unit that is no longer the registered one sends nothing`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        rig.ownership.forget()
        rig.ownership.register("AA:BB:CC:DD:EE:FF")
        rig.controller.request(BedCommand.Fan(80))
        assertTrue(rig.outcome() is CommandOutcome.Refused)
        rig.controller.request(BedCommand.Off)
        assertTrue(rig.outcome() is CommandOutcome.Refused)
        assertTrue("nothing reached the unit that is no longer ours", rig.sent.isEmpty())
        assertFalse("and its slot was released", rig.bed.isConnected)
    }

    @Test
    fun `a forgotten registration stops the link loop`() = runTest {
        val rig = rig().connected()
        rig.ownership.forget()
        rig.bed.dropLink()
        advanceTimeBy(30_000)
        assertEquals(LinkState.NOT_PAIRED, rig.now.link)
        assertEquals(1, rig.bed.connectCount)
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
    fun `B2 - a timer or a target on a heating bed asks as heat does`() = runTest {
        val rig = rig(running = StatusMode.HEAT).connected()
        rig.attended.markConfirmed(BedJetController.KEY_TIMER)
        assertEquals(Gate.NeedsHeatConfirmation, rig.controller.request(BedCommand.Timer(8, 0)))
        assertEquals(Gate.NeedsHeatConfirmation, rig.controller.request(BedCommand.Target(38.0)))
        advanceTimeBy(12_000)
        assertTrue(rig.sent.isEmpty())

        rig.controller.request(BedCommand.Timer(1, 0), Confirmations(heat = true))
        assertTrue(rig.outcome() is CommandOutcome.Confirmed)
    }

    @Test
    fun `B2 - when the mode is not known to be something else, timer and target ask as heat does`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        rig.attended.markConfirmed(BedJetController.KEY_TIMER)
        assertEquals(Gate.Started, rig.controller.request(BedCommand.Target(21.0)))
        rig.outcome()
        rig.bed.silent = true
        advanceTimeBy(BedSnapshot.STALE_AFTER_MS + 1_000) // the reading is now stale
        assertEquals(Gate.NeedsHeatConfirmation, rig.controller.request(BedCommand.Timer(8, 0)))
        assertEquals(Gate.NeedsHeatConfirmation, rig.controller.request(BedCommand.Target(22.0)))
    }

    @Test
    fun `B3 - a timer the bed ignored is never remembered as verified`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        rig.bed.ignoreCommands = true
        rig.controller.request(BedCommand.Timer(10, 0), Confirmations(attended = true))
        assertTrue(rig.outcome() is CommandOutcome.Refused)
        rig.controller.request(BedCommand.Timer(3, 0), Confirmations(attended = true))
        assertTrue(rig.outcome() is CommandOutcome.Unverified)
        assertFalse(rig.attended.isConfirmed(BedJetController.KEY_TIMER))
    }

    @Test
    fun `a preset does not prove dry if the bed was already in dry`() = runTest {
        val rig = rig(running = StatusMode.DRY).connected()
        val preset = Preset("Dry", CommandMode.DRY, targetC = 28.0, fanPercent = 30)
        rig.controller.request(BedCommand.RunPreset(preset), Confirmations(attended = true))
        assertTrue(rig.outcome() is CommandOutcome.Confirmed) // target and fan were confirmed
        assertEquals(listOf("03 38", "07 05"), rig.sent)
        assertFalse("01 05 was never sent, so it is not verified", rig.attended.isConfirmed(BedJetController.KEY_DRY))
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
        advanceTimeBy(FakeBedJet.GATT_DELAY_MS + 10)
        assertEquals("OFF is on the air at once", listOf("07 13", "01 01"), rig.sent)
        val outcome = rig.outcome()
        assertTrue("got $outcome", outcome is CommandOutcome.Confirmed && outcome.description == "off")
        assertTrue("OFF did not wait for the other command", testScheduler.currentTime - pressedAt < 3_000)
        assertEquals(StatusMode.STANDBY, rig.bed.mode)
    }

    @Test
    fun `off by any spelling interrupts - mode OFF and a preset whose mode is OFF are never 'busy'`() = runTest {
        for (spelling in listOf(
            BedCommand.Mode(CommandMode.OFF),
            BedCommand.RunPreset(Preset("Stop", CommandMode.OFF)),
        )) {
            val rig = rig(running = StatusMode.HEAT).connected()
            rig.bed.ignoreCommands = true
            rig.controller.request(BedCommand.Fan(100))
            advanceTimeBy(1_000)
            rig.bed.ignoreCommands = false
            assertEquals(Gate.Started, rig.controller.request(spelling))
            val outcome = rig.outcome()
            assertTrue("got $outcome", outcome is CommandOutcome.Confirmed && outcome.description == "off")
            assertEquals(StatusMode.STANDBY, rig.bed.mode)
        }
    }

    @Test
    fun `OFF gets through even when the command before it is stuck in a write`() = runTest {
        val rig = rig(running = StatusMode.HEAT).connected()
        rig.bed.hangWrites = true
        rig.controller.request(BedCommand.Fan(100))
        advanceTimeBy(1_000)
        rig.controller.request(BedCommand.Off)
        advanceTimeBy(2_000)
        rig.bed.hangWrites = false // the radio recovers; the stuck write itself is abandoned at its timeout
        val outcome = rig.outcome()
        assertTrue("got $outcome", outcome is CommandOutcome.Confirmed && outcome.description == "off")
    }

    @Test
    fun `a write cancelled from below does not leave the progress line stuck`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        rig.bed.cancelWrites = true
        rig.controller.request(BedCommand.Fan(100))
        val outcome = rig.outcome() // waits for inProgress to clear
        assertTrue("got $outcome", outcome is CommandOutcome.Unverified)
        rig.bed.cancelWrites = false
        assertEquals("the controller still takes commands", Gate.Started, rig.controller.request(BedCommand.Off))
        val off = rig.outcome()
        assertTrue("got $off", off is CommandOutcome.Confirmed && off.description == "off")
    }

    @Test
    fun `B1 - heat sent, no reading since, OFF pressed - OFF is written, not skipped as already off`() = runTest {
        val rig = rig().connected() // standby, confirmed by a reading a moment ago
        rig.bed.silent = true // the status has not caught up with what comes next
        rig.controller.request(BedCommand.Mode(CommandMode.HEAT), Confirmations(heat = true))
        advanceTimeBy(1_000)
        assertEquals(listOf("01 03"), rig.sent)
        assertEquals("the last reading still says standby", StatusMode.STANDBY, rig.now.reading!!.mode)

        rig.controller.request(BedCommand.Off)
        advanceTimeBy(1_000)
        assertEquals(listOf("01 03", "01 01"), rig.sent)
        assertEquals(StatusMode.STANDBY, rig.bed.mode)
        assertTrue("unseen, so unverified, never 'already off'", rig.outcome() is CommandOutcome.Unverified)
    }

    @Test
    fun `OFF pressed just before leaving the screen is still sent, and then the link is released`() = runTest {
        val rig = rig(running = StatusMode.HEAT).connected()
        rig.controller.request(BedCommand.Off)
        rig.controller.stop()
        assertEquals(listOf("01 01"), rig.sent)
        assertEquals(StatusMode.STANDBY, rig.bed.mode)
        assertFalse(rig.bed.isConnected)
    }

    @Test
    fun `an OFF that had to open the link itself gives the link back afterwards`() = runTest {
        val rig = rig(running = StatusMode.HEAT) // start() was never called: not on screen
        rig.controller.request(BedCommand.Off)
        assertTrue(rig.outcome() is CommandOutcome.Confirmed)
        runCurrent()
        assertFalse("the app holds the slot only while on screen", rig.bed.isConnected)
        advanceTimeBy(60_000)
        assertEquals(1, rig.bed.connectCount)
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
        // Not "refused": the mode step was sent and the bed changed.
        assertTrue("got $outcome", outcome is CommandOutcome.Partial)
        assertEquals("01 02", (outcome as CommandOutcome.Partial).sentHex)
        assertFalse("got ${outcome.detail}", outcome.detail.contains("Nothing was sent"))
        assertEquals("the fan step was never sent", listOf("01 02"), rig.sent)
    }

    @Test
    fun `a preset refused at its first step is refused, nothing having been sent`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        // Already in cool, so the mode step sends nothing; 30 C is outside cool's range.
        val preset = Preset("Wrong", CommandMode.COOL, targetC = 30.0, fanPercent = 60)
        rig.controller.request(BedCommand.RunPreset(preset))
        val outcome = rig.outcome()
        assertTrue("got $outcome", outcome is CommandOutcome.Refused)
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun `coming back while the link is being released still ends with a link that notices a drop`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        val leaving = launch { rig.controller.stop() }
        runCurrent() // the old loop is cancelled and part-way through its release
        rig.controller.start()
        leaving.join()
        rig.controller.snapshot.first { it.link == LinkState.CONNECTED }
        val connects = rig.bed.connectCount
        rig.bed.dropLink()
        advanceTimeBy(10_000)
        assertEquals("the drop was noticed and the link reopened", connects + 1, rig.bed.connectCount)
        assertEquals(LinkState.CONNECTED, rig.now.link)
    }

    @Test
    fun `leaving the screen clears the controller's own link-lost handler and no one else's`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        assertNotNull(rig.bed.onLinkLost)
        rig.controller.stop()
        assertNull("its own handler is given up", rig.bed.onLinkLost)

        rig.connected()
        val theirs: () -> Unit = {}
        rig.bed.onLinkLost = theirs
        rig.controller.stop()
        assertTrue("a handler set by someone else meanwhile is left alone", rig.bed.onLinkLost === theirs)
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

    // ── OFF pre-empts (#60) ───────────────────────────────────────────────────────────

    @Test
    fun `OFF goes out as soon as the write in flight completes, not after that command's window`() = runTest {
        val rig = rig(running = StatusMode.HEAT).connected()
        rig.bed.writeDelayMs = 3_000
        rig.bed.ignoreCommands = true
        rig.controller.request(BedCommand.Fan(100))
        advanceTimeBy(1_000) // the fan write is on the air
        rig.bed.writeDelayMs = FakeBedJet.GATT_DELAY_MS
        assertEquals(Gate.Started, rig.controller.request(BedCommand.Off))
        runCurrent()
        assertEquals("off", rig.now.inProgress)

        advanceTimeBy(2_010) // the fan write has just completed
        assertEquals(listOf("07 13"), rig.sent)
        rig.bed.ignoreCommands = false
        advanceTimeBy(FakeBedJet.GATT_DELAY_MS + 10)
        assertEquals(listOf("07 13", "01 01"), rig.sent)

        val outcome = rig.outcome()
        assertTrue("got $outcome", outcome is CommandOutcome.Confirmed && outcome.description == "off")
        assertTrue("confirmed within the fan's 10 s window", testScheduler.currentTime < 8_000)
        assertEquals(StatusMode.STANDBY, rig.bed.mode)
    }

    @Test
    fun `a write in flight that loses the link - OFF waits for the reconnect, then is written`() = runTest {
        val rig = rig(running = StatusMode.HEAT).connected()
        rig.bed.writeDelayMs = 3_000
        rig.controller.request(BedCommand.Fan(100))
        advanceTimeBy(1_000)
        rig.controller.request(BedCommand.Off)
        rig.bed.writeDelayMs = FakeBedJet.GATT_DELAY_MS
        advanceTimeBy(1_000)
        rig.bed.dropLink() // the radio gives up on the link under the fan write
        val outcome = rig.outcome()
        assertTrue("got $outcome", outcome is CommandOutcome.Confirmed && outcome.description == "off")
        assertEquals(listOf("01 01"), rig.sent)
        assertEquals("written on the reopened link", 2, rig.bed.connectCount)
        assertEquals(StatusMode.STANDBY, rig.bed.mode)
    }

    @Test
    fun `stop() then start() during a pending OFF keeps one link and sends one OFF`() = runTest {
        val rig = rig(running = StatusMode.HEAT).connected()
        rig.controller.request(BedCommand.Off)
        val leaving = launch { rig.controller.stop() } // waits for the OFF to finish
        runCurrent()
        rig.controller.start() // back on screen before it has
        leaving.join()
        assertEquals(listOf("01 01"), rig.sent)
        assertEquals(StatusMode.STANDBY, rig.bed.mode)
        assertTrue("the link is kept for the screen that came back", rig.bed.isConnected)
        advanceTimeBy(10_000)
        assertEquals(LinkState.CONNECTED, rig.now.link)
        assertEquals(1, rig.bed.connectCount)
    }

    @Test
    fun `stop() then start() during the release join runs one link loop`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        val leaving = launch { rig.controller.stop() }
        runCurrent()
        rig.controller.start()
        leaving.join()
        advanceTimeBy(10_000)
        assertEquals(LinkState.CONNECTED, rig.now.link)
        assertEquals("one reconnect, no second loop backing off and retrying", 2, rig.bed.connectAttempts)
    }

    // ── other #60 follow-ups ──────────────────────────────────────────────────────────

    @Test
    fun `the commander refuses a target on a bed that started heating since the screen last looked`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        rig.bed.silent = true
        advanceTimeBy(Commander.BASELINE_MAX_AGE_MS + 1_000) // too old for a baseline, not yet stale on screen
        assertFalse(rig.now.isStale(testScheduler.currentTime))
        rig.bed.presetRunning(StatusMode.HEAT) // the vendor app switched heat on
        rig.bed.silent = false
        assertEquals(Gate.Started, rig.controller.request(BedCommand.Target(25.0)))
        val outcome = rig.outcome()
        assertTrue("got $outcome", outcome is CommandOutcome.Refused && outcome.reason.contains("heat confirmation"))
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun `after the registration changes, the old unit's reading is not shown`() = runTest {
        val rig = rig(running = StatusMode.COOL).connected()
        assertNotNull(rig.now.reading)
        rig.controller.stop()
        rig.ownership.register("AA:BB:CC:DD:EE:FF") // a different unit, not in range
        rig.controller.start()
        advanceTimeBy(1_000)
        assertNull(rig.now.reading)
        assertNull(rig.now.readingAtMs)
    }

    @Test
    fun `forgetting the unit tells the pairing side`() = runTest {
        var told = 0
        val bed = FakeBedJet(backgroundScope)
        val controller = BedJetController(
            bed,
            InMemoryOwnershipStore(FakeBedJet.DEFAULT_ADDRESS),
            InMemoryAttendedStore(),
            backgroundScope,
        ) { testScheduler.currentTime }
        controller.onForgotten = { told++ }
        controller.forgetDevice()
        assertEquals(1, told)
    }

    @Test
    fun `a heat preset's target step carries the heat confirmation`() = runTest {
        val rig = rig().connected()
        val gate = rig.controller.request(
            BedCommand.RunPreset(Preset("Warm", CommandMode.HEAT, targetC = 32.0, fanPercent = 40)),
            Confirmations(heat = true),
        )
        assertEquals(Gate.Started, gate)
        val outcome = rig.outcome()
        assertTrue("got $outcome", outcome is CommandOutcome.Confirmed)
        assertEquals(listOf("01 03", "03 40", "07 07"), rig.sent)
    }

    @Test
    fun `an OFF whose own write is cut off by a dropped link is sent again on the reopened link`() = runTest {
        val rig = rig(running = StatusMode.HEAT).connected()
        rig.bed.writeDelayMs = 1_000
        rig.controller.request(BedCommand.Off)
        advanceTimeBy(500)
        rig.bed.writeDelayMs = FakeBedJet.GATT_DELAY_MS
        rig.bed.dropLink() // the link dies under OFF's write
        val outcome = rig.outcome()
        assertTrue("got $outcome", outcome is CommandOutcome.Confirmed && outcome.description == "off")
        assertEquals(listOf("01 01"), rig.sent)
        assertEquals(2, rig.bed.connectCount)
        assertEquals(StatusMode.STANDBY, rig.bed.mode)
    }

    @Test
    fun `an OFF sent but cut off, with no link to retry on, stays unverified, never 'NOT sent'`() = runTest {
        val rig = rig(running = StatusMode.HEAT).connected()
        rig.bed.writeDelayMs = 1_000
        rig.controller.request(BedCommand.Off)
        advanceTimeBy(500)
        rig.bed.busy = true // the reconnect never succeeds
        rig.bed.dropLink()
        val outcome = rig.outcome()
        assertTrue("got $outcome", outcome is CommandOutcome.Unverified && outcome.description == "off")
    }
}
