package com.blamechris.bedjetlocal

import com.blamechris.bedjetlocal.control.InMemoryOwnershipStore
import com.blamechris.bedjetlocal.control.PairingInspector
import com.blamechris.bedjetlocal.control.PairingState
import com.blamechris.bedjetlocal.protocol.StatusMode
import com.blamechris.bedjetlocal.transport.FakeBedJet
import com.blamechris.bedjetlocal.transport.Transport
import com.blamechris.bedjetlocal.transport.readOnly
import com.blamechris.bedjetlocal.transport.releaseLinkLost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingTest {
    private class Rig(val bed: FakeBedJet, val store: InMemoryOwnershipStore, val inspector: PairingInspector)

    private fun TestScope.rig(): Rig {
        val bed = FakeBedJet(backgroundScope)
        bed.presetRunning(StatusMode.COOL, fanPercent = 50)
        val store = InMemoryOwnershipStore()
        return Rig(bed, store, PairingInspector(bed.readOnly(), store, backgroundScope) { testScheduler.currentTime })
    }

    private suspend fun Rig.showingAReading(): PairingState.Inspecting {
        inspector.inspect(FakeBedJet.DEFAULT_ADDRESS)
        return inspector.state.first { it is PairingState.Inspecting && it.reading != null } as PairingState.Inspecting
    }

    @Test
    fun `pairing shows what the unit reports and registers it only on an explicit yes`() = runTest {
        val rig = rig()
        val shown = rig.showingAReading()
        assertEquals(StatusMode.COOL, shown.reading!!.mode)
        assertEquals(50, shown.reading!!.fanPercent)
        assertNull("looking is not registering", rig.store.registeredAddress())

        assertTrue(rig.inspector.confirmMine())
        assertEquals(FakeBedJet.DEFAULT_ADDRESS, rig.store.registeredAddress())
        assertEquals(PairingState.Registered(FakeBedJet.DEFAULT_ADDRESS), rig.inspector.state.value)
        assertFalse("the slot is released after pairing", rig.bed.isConnected)
        assertTrue("pairing never writes to the unit", rig.bed.writes.isEmpty())
    }

    @Test
    fun `pairing refuses to touch the transport while a unit is registered`() = runTest {
        val rig = rig()
        rig.store.register(FakeBedJet.DEFAULT_ADDRESS)
        rig.inspector.inspect("AA:BB:CC:DD:EE:FF")
        advanceTimeBy(5_000)
        assertTrue(rig.inspector.state.value is PairingState.Failed)
        assertEquals(0, rig.bed.connectCount)
    }

    @Test
    fun `one transport serves one link - a second connect is refused, not swapped in`() = runTest {
        val rig = rig()
        rig.bed.connect(FakeBedJet.DEFAULT_ADDRESS)
        try {
            rig.bed.connect(FakeBedJet.DEFAULT_ADDRESS)
            org.junit.Assert.fail("a second connect must throw")
        } catch (e: com.blamechris.bedjetlocal.transport.TransportException) {
            assertEquals(1, rig.bed.connectCount)
        }
    }

    @Test
    fun `it cannot be confirmed before the unit has reported anything`() = runTest {
        val rig = rig()
        rig.bed.silent = true
        rig.inspector.inspect(FakeBedJet.DEFAULT_ADDRESS)
        rig.inspector.state.first { it is PairingState.Inspecting }
        assertFalse(rig.inspector.confirmMine())
        assertNull(rig.store.registeredAddress())
    }

    @Test
    fun `a candidate nobody decides on is released after 60 seconds, unregistered and unwritten`() = runTest {
        val rig = rig()
        rig.showingAReading()
        advanceTimeBy(PairingInspector.INSPECT_LIMIT_MS + 1_000)
        assertTrue(rig.inspector.state.value is PairingState.Failed)
        assertFalse(rig.bed.isConnected)
        assertNull(rig.store.registeredAddress())
        assertFalse(rig.inspector.confirmMine())
        assertTrue(rig.bed.writes.isEmpty())
        assertEquals("the unit carries on as it was", StatusMode.COOL, rig.bed.mode)
    }

    @Test
    fun `'not mine' releases the candidate and records nothing`() = runTest {
        val rig = rig()
        rig.showingAReading()
        rig.inspector.cancel()
        assertFalse(rig.bed.isConnected)
        assertNull(rig.store.registeredAddress())
        assertEquals(PairingState.Idle, rig.inspector.state.value)
    }

    @Test
    fun `a busy or absent candidate fails plainly`() = runTest {
        val rig = rig()
        rig.bed.busy = true
        rig.inspector.inspect(FakeBedJet.DEFAULT_ADDRESS)
        val failed = rig.inspector.state.first { it is PairingState.Failed }
        assertTrue((failed as PairingState.Failed).message.contains("one connection at a time"))
        assertNull(rig.store.registeredAddress())
    }

    @Test
    fun `a link lost during inspection ends it without registering`() = runTest {
        val rig = rig()
        rig.showingAReading()
        rig.bed.dropLink()
        runCurrent()
        assertTrue(rig.inspector.state.value is PairingState.Failed)
        assertFalse(rig.inspector.confirmMine())
        assertNull(rig.store.registeredAddress())
    }

    @Test
    fun `a finished pairing goes back to idle when the unit is forgotten`() = runTest {
        val rig = rig()
        rig.showingAReading()
        assertTrue(rig.inspector.confirmMine())
        assertTrue(rig.inspector.state.value is PairingState.Registered)
        rig.store.forget()
        rig.inspector.forgotten()
        assertEquals(PairingState.Idle, rig.inspector.state.value)
    }

    @Test
    fun `releasing the link-lost slot clears only the caller's own handler, through the read-only view too`() = runTest {
        val bed = FakeBedJet(backgroundScope)
        val view = bed.readOnly()
        val mine: () -> Unit = {}
        val theirs: () -> Unit = {}

        view.onLinkLost = mine
        bed.onLinkLost = theirs
        view.releaseLinkLost(mine)
        assertSame("another user's handler is left in place", theirs, bed.onLinkLost)

        bed.releaseLinkLost(theirs)
        assertNull(bed.onLinkLost)

        view.onLinkLost = mine
        view.releaseLinkLost(mine)
        assertNull("its own handler is cleared, set and released through the view", bed.onLinkLost)
    }

    @Test
    fun `an inspection that ends does not clear a link-lost handler set by someone else meanwhile`() = runTest {
        val rig = rig()
        rig.showingAReading()
        // Another user of the transport takes the slot while the inspection is running.
        var theirsCalled = 0
        val theirs: () -> Unit = { theirsCalled++ }
        rig.bed.onLinkLost = theirs

        rig.inspector.cancel()
        assertFalse(rig.bed.isConnected)
        assertSame("pairing's release left the other handler alone", theirs, rig.bed.onLinkLost)

        // And it still hears a drop on the next link.
        rig.bed.connect(FakeBedJet.DEFAULT_ADDRESS)
        rig.bed.dropLink()
        assertEquals(1, theirsCalled)
    }

    @Test
    fun `an inspection clears its own link-lost handler when it ends`() = runTest {
        val rig = rig()
        rig.showingAReading()
        assertNotNull(rig.bed.onLinkLost)
        rig.inspector.cancel()
        assertNull(rig.bed.onLinkLost)
    }

    @Test
    fun `the read-only view cannot be cast back to a transport that writes`() = runTest {
        val view: Any = FakeBedJet(backgroundScope).readOnly()
        assertFalse("pairing's view of the link has no write, even by casting", view is Transport)
    }

    @Test
    fun `the read-only view shares the one link - a second connect through it is refused`() = runTest {
        val bed = FakeBedJet(backgroundScope)
        bed.connect(FakeBedJet.DEFAULT_ADDRESS)
        try {
            bed.readOnly().connect(FakeBedJet.DEFAULT_ADDRESS)
            org.junit.Assert.fail("a second connect must throw")
        } catch (e: com.blamechris.bedjetlocal.transport.TransportException) {
            assertEquals(1, bed.connectCount)
        }
    }
}
