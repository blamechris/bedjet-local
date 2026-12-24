package com.blamechris.bedjetlocal

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.blamechris.bedjetlocal.control.BedJetController
import com.blamechris.bedjetlocal.protocol.StatusMode
import com.blamechris.bedjetlocal.ui.AppContent
import com.blamechris.bedjetlocal.ui.BedJetTheme
import com.blamechris.bedjetlocal.ui.CONFIRM_LIMIT_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScreenTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun show(rig: BedRig, settle: Long = 2_000) {
        rule.setContent { BedJetTheme { AppContent(rig.graph) { } } }
        settle(rig, settle)
    }

    private fun settle(rig: BedRig, ms: Long) {
        rig.advance(ms)
        rule.waitForIdle()
    }

    private fun tag(t: String) = rule.onNodeWithTag(t)

    // a
    @Test
    fun `OFF is present and enabled on control and settings and while a command runs`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        tag("off-button").assertIsEnabled()

        // a preset takes several confirmed steps, so something is in flight for a while
        rule.onNodeWithText("Gentle cool", substring = true).tap()
        settle(rig, 20)
        tag("progress-line").assertExists()
        tag("off-button").assertIsEnabled()

        rule.onNodeWithText("Settings").tap()
        rule.waitForIdle()
        tag("off-button").assertIsEnabled()
    }

    // a
    @Test
    fun `tapping OFF sends exactly 01 01 and the bed's confirmation is shown`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        tag("off-button").performClick()
        settle(rig, 20)
        tag("progress-line").assertExists()
        settle(rig, 3_000)
        assertEquals(listOf(listOf(1, 1)), rig.writes)
        assertTrue(tag("outcome-card").texts().contains("Confirmed by the bed"))
    }

    // b
    @Test
    fun `heat asks first, cancel sends nothing, confirming sends 01 03`() {
        val rig = BedRig()
        show(rig)
        tag("mode-heat").tap()
        settle(rig, 100)
        tag("heat-confirm").assertExists()
        assertTrue(rig.writes.isEmpty())

        rule.onNodeWithText("Cancel").tap()
        settle(rig, 1_000)
        tag("heat-confirm").assertDoesNotExist()
        assertTrue(rig.writes.isEmpty())

        tag("mode-heat").tap()
        settle(rig, 100)
        rule.onNodeWithText("Start heat").tap()
        settle(rig, 3_000)
        assertEquals(listOf(listOf(1, 3)), rig.writes)
        assertTrue(tag("outcome-card").texts().contains("Confirmed by the bed"))
        tag("mode-heat").assertIsSelected()
    }

    // c
    @Test
    fun `cool shows progress first and only the bed's reading marks cool`() {
        val rig = BedRig()
        show(rig)
        tag("mode-cool").assertIsNotSelected()
        tag("mode-cool").tap()
        settle(rig, 20)
        tag("progress-line").assertExists()
        tag("mode-cool").assertIsNotSelected()
        assertFalse(tag("status-card").texts().contains("Cool"))

        settle(rig, 3_000)
        tag("progress-line").assertDoesNotExist()
        tag("mode-cool").assertIsSelected()
        assertTrue(tag("outcome-card").texts().contains("Confirmed by the bed"))
    }

    // d
    @Test
    fun `a command the bed ignores ends as unverified and cool is not shown`() {
        val rig = BedRig()
        rig.bed.ignoreCommands = true
        show(rig)
        tag("mode-cool").tap()
        settle(rig, 12_000)
        assertTrue(tag("outcome-card").texts().contains("may or may not"))
        tag("mode-cool").assertIsNotSelected()
        assertFalse(tag("status-card").texts().contains("Cool"))
    }

    // e
    @Test
    fun `a silent bed shows the stale badge and is not called off`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        tag("stale-badge").assertDoesNotExist()
        rig.bed.silent = true
        settle(rig, 11_000)
        tag("stale-badge").assertExists()
        assertTrue(tag("stale-badge").texts().contains("STALE"))
        assertFalse(tag("status-card").texts().contains("off", ignoreCase = true))
    }

    // f
    @Test
    fun `a busy bed shows the unreachable message`() {
        val rig = BedRig()
        rig.bed.busy = true
        show(rig, settle = 1_000)
        assertTrue(tag("link-banner").texts().contains(BedJetController.UNREACHABLE_MESSAGE))
    }

    // g
    @Test
    fun `turbo and extended heat are not offered on the control or pairing screens`() {
        val rig = BedRig()
        show(rig)
        rule.onAllNodes(hasText("Turbo", substring = true, ignoreCase = true)).assertCountEquals(0)
        rule.onAllNodes(hasText("Extended", substring = true, ignoreCase = true)).assertCountEquals(0)
    }

    // g (pairing screen)
    @Test
    fun `pairing screen offers no OFF and no turbo`() {
        val rig = BedRig(registered = false)
        show(rig)
        tag("off-button").assertDoesNotExist()
        rule.onAllNodes(hasText("Turbo", substring = true, ignoreCase = true)).assertCountEquals(0)
        rule.onAllNodes(hasText("Extended", substring = true, ignoreCase = true)).assertCountEquals(0)
    }

    // h
    @Test
    fun `the first dry tap asks for attended confirmation and sends nothing`() {
        val rig = BedRig()
        show(rig)
        tag("mode-dry").tap()
        settle(rig, 100)
        tag("attended-confirm").assertExists()
        tag("heat-confirm").assertDoesNotExist()
        assertTrue(rig.writes.isEmpty())
        assertTrue(tag("attended-confirm").texts().contains("dry mode"))
    }

    @Test
    fun `a timer while heating asks as heat does, then asks for the at-the-bed check, and sends nothing until both`() {
        val rig = BedRig(running = StatusMode.HEAT)
        show(rig)
        rule.onNodeWithText("Set timer").tap()
        settle(rig, 100)
        tag("heat-confirm").assertExists()
        assertTrue(tag("heat-confirm").texts().contains("how long"))
        assertTrue(rig.writes.isEmpty())

        rule.onNodeWithText("Yes, send it").tap()
        settle(rig, 100)
        tag("attended-confirm").assertExists()
        assertTrue(tag("attended-confirm").texts().contains("timer"))
        assertTrue(rig.writes.isEmpty())

        rule.onNodeWithText("I am at the bed, send it").tap()
        settle(rig, 3_000)
        assertEquals(listOf(listOf(2, 1, 0)), rig.writes)
        assertTrue(tag("outcome-card").texts().contains("Confirmed by the bed"))
    }

    @Test
    fun `a question is withdrawn when OFF is pressed, and stale readings disable everything but OFF`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        tag("mode-heat").tap()
        settle(rig, 100)
        tag("heat-confirm").assertExists()
        assertTrue(tag("heat-confirm").texts().contains("This will send: heat mode"))
        tag("off-button").performClick()
        settle(rig, 3_000)
        tag("heat-confirm").assertDoesNotExist()
        assertEquals(listOf(listOf(1, 1)), rig.writes)

        rig.bed.silent = true
        settle(rig, 11_000)
        tag("stale-badge").assertExists()
        tag("mode-cool").assertIsNotEnabled()
        tag("mode-heat").assertIsNotEnabled()
        tag("off-button").assertIsEnabled()
    }

    @Test
    fun `an unanswered question lapses after its time limit and sends nothing`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        tag("mode-heat").tap()
        settle(rig, 100)
        tag("heat-confirm").assertExists()
        assertTrue(tag("heat-confirm").texts().contains("withdrawn if it is not answered"))

        settle(rig, CONFIRM_LIMIT_MS - 1_000)
        tag("heat-confirm").assertExists()

        settle(rig, 1_000)
        tag("heat-confirm").assertDoesNotExist()
        rule.onAllNodes(hasText("Start heat")).assertCountEquals(0)
        settle(rig, 3_000)
        assertTrue(rig.writes.isEmpty())

        // Asking again gives a fresh question with its own full time limit.
        tag("mode-heat").tap()
        settle(rig, CONFIRM_LIMIT_MS - 1_000)
        rule.onNodeWithText("Start heat").tap()
        settle(rig, 3_000)
        assertEquals(listOf(listOf(1, 3)), rig.writes)
    }

    @Test
    fun `a yes that lands after the limit but before the card is redrawn withdraws it and sends nothing`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        tag("mode-dry").tap()
        settle(rig, 100)
        tag("attended-confirm").assertExists()

        // Time passes but the once-a-second ticker has not run yet, so the card is still drawn.
        rig.scheduler.advanceTimeBy(CONFIRM_LIMIT_MS)
        rig.scheduler.runCurrent()
        rule.waitForIdle()
        tag("attended-confirm").assertExists()

        rule.onNodeWithText("I am at the bed, send it").tap()
        settle(rig, 3_000)
        tag("attended-confirm").assertDoesNotExist()
        assertTrue(rig.writes.isEmpty())
    }

    /**
     * A timer while heating asks twice. The second card carries the heat answer already given,
     * and has its own limit: a "yes" 1 ms before it sends, a "yes" at it sends nothing. The
     * ticker is held back in both, so only the tap's own clock check decides.
     */
    private fun answerSecondCardAfter(ms: Long): BedRig {
        val rig = BedRig(running = StatusMode.HEAT)
        show(rig)
        rule.onNodeWithText("Set timer").tap()
        settle(rig, 100)
        rule.onNodeWithText("Yes, send it").tap()
        // The second card is asked at this tap, so the 100 ms settled here count towards it.
        settle(rig, 100)
        tag("attended-confirm").assertExists()
        rig.scheduler.advanceTimeBy(ms - 100)
        rig.scheduler.runCurrent()
        rule.waitForIdle()
        tag("attended-confirm").assertExists()
        rule.onNodeWithText("I am at the bed, send it").tap()
        settle(rig, 3_000)
        return rig
    }

    @Test
    fun `the second card of a heating timer still sends 1 ms before its limit`() {
        val rig = answerSecondCardAfter(CONFIRM_LIMIT_MS - 1)
        assertEquals(listOf(listOf(2, 1, 0)), rig.writes)
    }

    @Test
    fun `the second card of a heating timer sends nothing once its limit is reached`() {
        val rig = answerSecondCardAfter(CONFIRM_LIMIT_MS)
        tag("attended-confirm").assertDoesNotExist()
        tag("heat-confirm").assertDoesNotExist()
        assertTrue(rig.writes.isEmpty())
    }

    // i
    @Test
    fun `the simulator banner shows only for the simulator graph`() {
        val sim = BedRig(simulator = true)
        show(sim)
        tag("simulator-banner").assertExists()
    }

    @Test
    fun `no simulator banner on the real graph`() {
        val rig = BedRig()
        show(rig)
        tag("simulator-banner").assertDoesNotExist()
    }
}
