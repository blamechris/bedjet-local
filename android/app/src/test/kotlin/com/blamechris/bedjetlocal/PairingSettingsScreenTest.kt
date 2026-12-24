package com.blamechris.bedjetlocal

import android.Manifest
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.layout.positionInRoot
import androidx.test.core.app.ApplicationProvider
import com.blamechris.bedjetlocal.control.Candidate
import com.blamechris.bedjetlocal.control.LinkState
import com.blamechris.bedjetlocal.control.Scanner
import com.blamechris.bedjetlocal.protocol.StatusMode
import com.blamechris.bedjetlocal.transport.FakeBedJet
import com.blamechris.bedjetlocal.ui.AppContent
import com.blamechris.bedjetlocal.ui.BedJetTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Settings (forget, simulator switch) and the pairing screen's states. No real scanner exists here. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PairingSettingsScreenTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val simulatorCalls = mutableListOf<Boolean>()

    private fun show(rig: BedRig, settle: Long = 2_000) {
        rule.setContent { BedJetTheme { AppContent(rig.graph) { simulatorCalls += it } } }
        settle(rig, settle)
    }

    private fun settle(rig: BedRig, ms: Long) {
        rig.advance(ms)
        rule.waitForIdle()
    }

    private fun tag(t: String) = rule.onNodeWithTag(t)

    private fun grantScanPermissions() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    }

    private fun seen(address: String, name: String? = "BEDJET", rssi: Int = -60, at: Long = 0) =
        Candidate(address, name, rssi, at)

    private class RecordingScanner(private val source: () -> Flow<Candidate>) : Scanner {
        var scans = 0
        override fun scan(): Flow<Candidate> {
            scans++
            return source()
        }
    }

    // 6. Forget flow

    @Test
    fun `forgetting asks first, and cancelling keeps the bed and the link`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        rule.onNodeWithText("Settings").tap()
        rule.onNodeWithText("Forget this BedJet").tap()
        tag("forget-confirm").assertExists()
        rule.onNodeWithText("Cancel").tap()
        settle(rig, 1_000)
        tag("forget-confirm").assertDoesNotExist()
        assertEquals(FakeBedJet.DEFAULT_ADDRESS, rig.graph.ownership.registeredAddress())
        assertTrue(rig.bed.isConnected)
        tag("off-button").assertIsEnabled()
    }

    @Test
    fun `forgetting disconnects, returns to the pairing screen and removes the OFF bar`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        assertTrue(rig.bed.isConnected)
        rule.onNodeWithText("Settings").tap()
        tag("off-button").assertExists() // OFF is present on settings while a bed is chosen
        rule.onNodeWithText("Forget this BedJet").tap()
        tag("forget-confirm").assertExists()
        assertTrue(rig.bed.isConnected) // nothing happens until it is confirmed
        rule.onNodeWithText("Forget it").tap()
        settle(rig, 3_000)

        assertFalse(rig.bed.isConnected)
        assertNull(rig.graph.ownership.registeredAddress())
        assertEquals(LinkState.NOT_PAIRED, rig.graph.controller.snapshot.value.link)
        rule.onNodeWithText("Choose your BedJet").assertExists()
        tag("off-button").assertDoesNotExist()
        tag("forget-confirm").assertDoesNotExist()
        assertTrue(rig.writes.isEmpty()) // forgetting never sends anything, OFF included
    }

    @Test
    fun `after forgetting, the last reading of the old bed is not shown`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        rule.onNodeWithText("Settings").tap()
        rule.onNodeWithText("Forget this BedJet").tap()
        rule.onNodeWithText("Forget it").tap()
        settle(rig, 3_000)
        rule.onNodeWithText("Choose your BedJet").assertExists()
        rule.onAllNodes(hasText("Running: Cool", substring = true)).assertCountEquals(0)
        rule.onAllNodes(hasText("Target:", substring = true)).assertCountEquals(0)
    }

    @Test
    fun `settings offers no forget button when no bed is chosen`() {
        val rig = BedRig(registered = false)
        show(rig)
        rule.onNodeWithText("Settings").tap()
        rule.onNodeWithText("None chosen yet.").assertExists()
        rule.onAllNodes(hasText("Forget this BedJet")).assertCountEquals(0)
        tag("off-button").assertDoesNotExist()
    }

    // 8. Simulator switch

    @Test
    fun `turning the simulator switch on calls setSimulator true`() {
        val rig = BedRig()
        show(rig)
        rule.onNodeWithText("Settings").tap()
        tag("simulator-switch").tap()
        rule.waitForIdle()
        assertEquals(listOf(true), simulatorCalls)
        assertTrue(rig.writes.isEmpty())
    }

    @Test
    fun `turning the simulator switch off on a simulator graph calls setSimulator false`() {
        val rig = BedRig(simulator = true)
        show(rig)
        tag("simulator-banner").assertExists()
        rule.onNodeWithText("Settings").tap()
        tag("simulator-banner").assertExists() // still on the settings screen
        tag("simulator-switch").tap()
        rule.waitForIdle()
        assertEquals(listOf(false), simulatorCalls)
    }

    // 7. Pairing screen

    @Test
    fun `without the permission the pairing screen asks, shows no list and does not scan`() {
        val scanner = RecordingScanner { MutableSharedFlow() }
        val rig = BedRig(registered = false, scanner = scanner)
        show(rig)
        rule.onNodeWithText("Choose your BedJet").assertExists()
        rule.onNodeWithText("The app needs the Nearby devices permission", substring = true).assertExists()
        rule.onNodeWithText("Allow").assertIsEnabled()
        rule.onAllNodes(hasText("Looking for BedJets", substring = true)).assertCountEquals(0)
        assertEquals(0, scanner.scans)
        assertTrue(rig.writes.isEmpty())
        tag("off-button").assertDoesNotExist()
    }

    @Test
    fun `with the permission and no advertisements it says it is looking`() {
        grantScanPermissions()
        val scanner = RecordingScanner { MutableSharedFlow() }
        val rig = BedRig(registered = false, scanner = scanner)
        show(rig)
        rule.onNodeWithText("Looking for BedJets", substring = true).assertExists()
        rule.onAllNodes(hasText("Allow")).assertCountEquals(0)
        assertEquals(1, scanner.scans)
    }

    @Test
    fun `candidates are listed in first-seen order and an update changes a row in place`() {
        grantScanPermissions()
        val feed = MutableSharedFlow<Candidate>(replay = 8)
        val rig = BedRig(registered = false, scanner = RecordingScanner { feed })
        show(rig)
        feed.tryEmit(seen("AA:AA:AA:AA:AA:01", "BEDJET-A", -80))
        feed.tryEmit(seen("AA:AA:AA:AA:AA:02", null, -40))
        settle(rig, 500)
        rule.onNodeWithText("AA:AA:AA:AA:AA:01").assertExists()
        rule.onNodeWithText("AA:AA:AA:AA:AA:02").assertExists()
        rule.onAllNodes(hasText("Looking for BedJets", substring = true)).assertCountEquals(0)
        rule.onNodeWithText("BEDJET-A · -80 dBm", substring = true).assertExists()
        rule.onNodeWithText("(no name) · -40 dBm", substring = true).assertExists()

        // A stronger signal from the first one does not move it below the second.
        feed.tryEmit(seen("AA:AA:AA:AA:AA:01", "BEDJET-A", -30))
        settle(rig, 500)
        rule.onNodeWithText("BEDJET-A · -30 dBm", substring = true).assertExists()
        rule.onAllNodes(hasText("-80 dBm", substring = true)).assertCountEquals(0)
        val y1 = rule.onNodeWithText("AA:AA:AA:AA:AA:01").fetchSemanticsNode().positionInRoot.y
        val y2 = rule.onNodeWithText("AA:AA:AA:AA:AA:02").fetchSemanticsNode().positionInRoot.y
        assertTrue("first-seen order is kept", y1 < y2)
        assertTrue(rig.writes.isEmpty())
    }

    @Test
    fun `a scan that fails shows its message and Scan again starts another scan`() {
        grantScanPermissions()
        val scanner = RecordingScanner { flow { throw IllegalStateException("Bluetooth is off") } }
        val rig = BedRig(registered = false, scanner = scanner)
        show(rig)
        rule.onNodeWithText("Bluetooth is off").assertExists()
        assertEquals(1, scanner.scans)
        rule.onNodeWithText("Scan again").tap()
        settle(rig, 500)
        assertEquals(2, scanner.scans)
        rule.onNodeWithText("Bluetooth is off").assertExists()
    }

    @Test
    fun `picking a candidate connects read-only and shows what the bed reports`() {
        grantScanPermissions()
        val feed = MutableSharedFlow<Candidate>(replay = 1)
        val rig = BedRig(running = StatusMode.COOL, registered = false, scanner = RecordingScanner { feed })
        show(rig)
        feed.tryEmit(seen(FakeBedJet.DEFAULT_ADDRESS))
        settle(rig, 500)
        rule.onNodeWithText(FakeBedJet.DEFAULT_ADDRESS).tap()
        settle(rig, 2_000)

        rule.onNodeWithText("Connected read-only. Nothing can be sent", substring = true).assertExists()
        rule.onNodeWithText("Bed: Running: Cool").assertExists()
        rule.onNodeWithText("This is my BedJet").assertIsEnabled()
        tag("off-button").assertDoesNotExist()
        assertTrue(rig.writes.isEmpty())
        assertNull(rig.graph.ownership.registeredAddress())
    }

    @Test
    fun `not mine releases the candidate and returns to the list without registering`() {
        grantScanPermissions()
        val feed = MutableSharedFlow<Candidate>(replay = 1)
        val rig = BedRig(running = StatusMode.COOL, registered = false, scanner = RecordingScanner { feed })
        show(rig)
        feed.tryEmit(seen(FakeBedJet.DEFAULT_ADDRESS))
        settle(rig, 500)
        rule.onNodeWithText(FakeBedJet.DEFAULT_ADDRESS).tap()
        settle(rig, 2_000)
        assertTrue(rig.bed.isConnected)
        rule.onNodeWithText("Not mine / cancel").tap()
        settle(rig, 2_000)
        assertFalse(rig.bed.isConnected)
        assertNull(rig.graph.ownership.registeredAddress())
        rule.onNodeWithText("1. Close the BedJet app", substring = true).assertExists()
        assertTrue(rig.writes.isEmpty())
    }

    @Test
    fun `an inspection that is not decided is released after 60 seconds`() {
        grantScanPermissions()
        val feed = MutableSharedFlow<Candidate>(replay = 1)
        val rig = BedRig(running = StatusMode.COOL, registered = false, scanner = RecordingScanner { feed })
        show(rig)
        feed.tryEmit(seen(FakeBedJet.DEFAULT_ADDRESS))
        settle(rig, 500)
        rule.onNodeWithText(FakeBedJet.DEFAULT_ADDRESS).tap()
        settle(rig, 2_000)
        settle(rig, 61_000)
        rule.onNodeWithText("Released after 60 s without a decision", substring = true).assertExists()
        assertFalse(rig.bed.isConnected)
        assertNull(rig.graph.ownership.registeredAddress())
        rule.onNodeWithText("Back to the list").assertExists()
    }

    @Test
    fun `a bed held by another client shows a failure and a way back`() {
        grantScanPermissions()
        val feed = MutableSharedFlow<Candidate>(replay = 1)
        val rig = BedRig(registered = false, scanner = RecordingScanner { feed })
        rig.bed.busy = true
        show(rig)
        feed.tryEmit(seen(FakeBedJet.DEFAULT_ADDRESS))
        settle(rig, 500)
        rule.onNodeWithText(FakeBedJet.DEFAULT_ADDRESS).tap()
        settle(rig, 2_000)
        rule.onNodeWithText("Back to the list").assertExists()
        assertNull(rig.graph.ownership.registeredAddress())
        rule.onNodeWithText("Back to the list").tap()
        settle(rig, 500)
        rule.onNodeWithText("1. Close the BedJet app", substring = true).assertExists()
    }

    @Test
    fun `confirming it is my bed registers it and shows the control screen with OFF`() {
        grantScanPermissions()
        val feed = MutableSharedFlow<Candidate>(replay = 1)
        val rig = BedRig(running = StatusMode.COOL, registered = false, scanner = RecordingScanner { feed })
        show(rig)
        feed.tryEmit(seen(FakeBedJet.DEFAULT_ADDRESS))
        settle(rig, 500)
        rule.onNodeWithText(FakeBedJet.DEFAULT_ADDRESS).tap()
        settle(rig, 2_000)
        rule.onNodeWithText("This is my BedJet").tap()
        settle(rig, 4_000)
        assertEquals(FakeBedJet.DEFAULT_ADDRESS, rig.graph.ownership.registeredAddress())
        tag("off-button").assertIsEnabled()
        tag("mode-cool").assertExists()
        assertTrue(rig.writes.isEmpty())
    }

    @Test
    fun `pairing screen offers a way to Settings`() {
        val rig = BedRig(registered = false)
        show(rig)
        rule.onNodeWithText("Settings").performClick()
        rule.onNodeWithText("Simulator (no Bluetooth)").assertExists()
    }
}
