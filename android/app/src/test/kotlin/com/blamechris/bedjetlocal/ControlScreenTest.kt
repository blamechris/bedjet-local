package com.blamechris.bedjetlocal

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.Lifecycle
import com.blamechris.bedjetlocal.control.LinkState
import com.blamechris.bedjetlocal.protocol.StatusMode
import com.blamechris.bedjetlocal.ui.AppContent
import com.blamechris.bedjetlocal.ui.BedJetTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Fan, target and timer controls, the stale/link-lost display, and the on-screen lifecycle. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ControlScreenTest {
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
    private fun desc(d: String) = rule.onNodeWithContentDescription(d)

    private fun fan(): SemanticsNodeInteraction =
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))

    private fun fanValue(): Float =
        fan().fetchSemanticsNode().config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)!!.current

    /** Press at the thumb's current place, drag to [toFraction] of the track's width, release. */
    private fun dragFan(toFraction: Float) {
        fan().performScrollTo()
        fan().performTouchInput {
            val y = centerY
            val from = width * (0.5f - 5f / 190f) // 50 % on a 5..100 track, roughly
            down(Offset(from, y))
            moveTo(Offset(width * toFraction, y))
            up()
        }
    }

    private fun taps(node: SemanticsNodeInteraction, n: Int, rig: BedRig, each: Long = 0) {
        repeat(n) {
            node.tap()
            if (each > 0) settle(rig, each) else rule.waitForIdle()
        }
    }

    // 1. Fan slider

    @Test
    fun `releasing the fan slider at the far end sends fan 100 percent and the bed confirms`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        assertEquals(50f, fanValue(), 0.01f)
        dragFan(1.5f) // past the end: clamped to 100
        settle(rig, 3_000)
        assertEquals(listOf(listOf(7, 19)), rig.writes)
        assertTrue(tag("outcome-card").texts().contains("Confirmed by the bed"))
        assertEquals(100f, fanValue(), 0.01f)
        assertTrue(tag("status-card").texts().contains("Fan: 100%"))
    }

    @Test
    fun `releasing the fan slider at the low end sends the lowest step`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        dragFan(-0.5f)
        settle(rig, 3_000)
        assertEquals(listOf(listOf(7, 0)), rig.writes)
        assertEquals(5f, fanValue(), 0.01f)
    }

    @Test
    fun `nothing is sent while the thumb is being dragged, only on release`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        fan().performScrollTo()
        fan().performTouchInput {
            down(Offset(width * 0.48f, centerY))
            moveTo(Offset(width * 0.95f, centerY))
        }
        settle(rig, 500)
        assertTrue(rig.writes.isEmpty())
        fan().performTouchInput { up() }
        settle(rig, 3_000)
        assertEquals(1, rig.writes.size)
        assertEquals(7, rig.writes[0][0])
    }

    @Test
    fun `the thumb goes back to the bed's value when the bed ignores the fan command`() {
        val rig = BedRig(running = StatusMode.COOL)
        rig.bed.ignoreCommands = true
        show(rig)
        dragFan(1.5f)
        settle(rig, 12_000)
        assertEquals(listOf(listOf(7, 19)), rig.writes)
        assertTrue(tag("outcome-card").texts().contains("NOT CONFIRMED"))
        // The bed still reports 50 %: the slider shows that, not what was asked for.
        assertEquals(50f, fanValue(), 0.01f)
    }

    @Test
    fun `the fan slider is disabled when the bed is off`() {
        val rig = BedRig()
        show(rig)
        fan().assertIsNotEnabled()
        assertTrue(rig.writes.isEmpty())
    }

    @Test
    fun `the fan slider is enabled while the bed runs`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        fan().assertIsEnabled()
    }

    // 2. Target stepper bounds

    @Test
    fun `raising the target steps by half a degree and stops at the mode's maximum`() {
        val rig = BedRig(running = StatusMode.COOL) // cool: 19.0 to 26.0 C, target starts at 24.0
        show(rig)
        desc("Raise target").assertIsEnabled()
        desc("Lower target").assertIsEnabled()
        taps(desc("Raise target"), 1, rig, each = 3_000)
        assertEquals(listOf(listOf(3, 49)), rig.writes) // 24.5 C
        taps(desc("Raise target"), 3, rig, each = 3_000)
        assertEquals(listOf(listOf(3, 49), listOf(3, 50), listOf(3, 51), listOf(3, 52)), rig.writes)
        assertTrue(tag("status-card").texts().contains("Target: 79 °F (26.0 °C)"))
        desc("Raise target").assertIsNotEnabled()
        desc("Lower target").assertIsEnabled()
    }

    @Test
    fun `lowering the target stops at the mode's minimum`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        taps(desc("Lower target"), 1, rig, each = 3_000)
        assertEquals(listOf(listOf(3, 47)), rig.writes) // 23.5 C
        // 23.5 down to 19.0 is nine more steps
        taps(desc("Lower target"), 9, rig, each = 3_000)
        assertEquals(10, rig.writes.size)
        assertEquals(listOf(3, 38), rig.writes.last()) // 19.0 C
        assertTrue(tag("status-card").texts().contains("(19.0 °C)"))
        desc("Lower target").assertIsNotEnabled()
        desc("Raise target").assertIsEnabled()
    }

    @Test
    fun `both target steppers are disabled when the bed is off`() {
        val rig = BedRig()
        show(rig)
        desc("Raise target").assertIsNotEnabled()
        desc("Lower target").assertIsNotEnabled()
    }

    @Test
    fun `a target step on a heating bed asks first and sends nothing until confirmed`() {
        val rig = BedRig(running = StatusMode.HEAT) // heat: target 31.5 C
        show(rig)
        desc("Raise target").tap()
        settle(rig, 100)
        tag("heat-confirm").assertExists()
        assertTrue(rig.writes.isEmpty())
        rule.onNodeWithText("Yes, send it").tap()
        settle(rig, 3_000)
        assertEquals(listOf(listOf(3, 64)), rig.writes) // 32.0 C
    }

    // 3. Timer steppers

    @Test
    fun `timer hours stop at zero and minutes stop at 0 and 55`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        assertTrue(tag("status-card").texts().isNotEmpty())
        rule.onNodeWithText("1 h").assertExists()
        rule.onNodeWithText("0 min").assertExists()
        desc("Fewer minutes").assertIsNotEnabled()
        taps(desc("More minutes"), 11, rig)
        rule.onNodeWithText("55 min").assertExists()
        desc("More minutes").assertIsNotEnabled()
        desc("Fewer minutes").assertIsEnabled()
        taps(desc("Fewer minutes"), 11, rig)
        rule.onNodeWithText("0 min").assertExists()
        desc("Fewer minutes").assertIsNotEnabled()
        desc("Fewer hours").assertIsEnabled()
        desc("Fewer hours").tap()
        rule.onNodeWithText("0 h").assertExists()
        desc("Fewer hours").assertIsNotEnabled()
        assertTrue(rig.writes.isEmpty())
    }

    @Test
    fun `timer hours stop at the bed's maximum run time`() {
        val rig = BedRig(running = StatusMode.COOL) // the bed reports 12 h for cool
        show(rig)
        rule.onNodeWithText("The bed allows up to 12:00:00", substring = true).assertExists()
        taps(desc("More hours"), 11, rig)
        rule.onNodeWithText("12 h").assertExists()
        desc("More hours").assertIsNotEnabled()
        // At 12 h nothing more fits, not even five minutes.
        desc("More minutes").assertIsNotEnabled()
        rule.onNodeWithText("Set timer").assertIsEnabled()
    }

    @Test
    fun `a timer beyond the bed's maximum cannot be set`() {
        // Turbo reports a 10 minute maximum. The default 1 h is already over it.
        val rig = BedRig(running = StatusMode.TURBO)
        show(rig)
        desc("More hours").assertIsNotEnabled()
        desc("More minutes").assertIsNotEnabled()
        rule.onNodeWithText("Set timer").assertIsNotEnabled()
    }

    @Test
    fun `set timer is disabled when the bed is not running`() {
        val rig = BedRig()
        show(rig)
        rule.onNodeWithText("Set timer").assertIsNotEnabled()
    }

    @Test
    fun `set timer is disabled under one minute and enabled from five minutes`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        rule.onNodeWithText("Set timer").assertIsEnabled()
        desc("Fewer hours").tap()
        rule.onNodeWithText("0 h").assertExists()
        rule.onNodeWithText("Set timer").assertIsNotEnabled()
        desc("More minutes").tap()
        rule.onNodeWithText("5 min").assertExists()
        rule.onNodeWithText("Set timer").assertIsEnabled()
        assertTrue(rig.writes.isEmpty())
    }

    // 4. Link lost while a reading is held

    @Test
    fun `when the link is lost the last reading stays, is marked stale and is not called off`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        assertTrue(tag("status-card").texts().contains("Running: Cool"))
        tag("stale-badge").assertDoesNotExist()
        tag("mode-cool").assertIsSelected() // so the check after the drop is not vacuous

        rig.bed.busy = true // reconnecting keeps failing
        rig.bed.dropLink()
        settle(rig, 2_000)

        tag("stale-badge").assertExists()
        assertTrue(tag("stale-badge").texts().contains("STALE"))
        tag("link-banner").assertExists()
        val status = tag("status-card").texts()
        assertTrue(status, status.contains("Last reported: Running: Cool. Not confirmed now."))
        assertFalse(status, status.contains("Standby"))
        assertTrue(status, status.contains("Target: 75 °F (24.0 °C)")) // the held reading is still shown
        assertTrue(status, status.contains("Fan: 50%"))
        assertFalse(rig.graph.controller.snapshot.value.link == LinkState.CONNECTED)
        tag("mode-cool").assertIsNotSelected()
    }

    @Test
    fun `every control except OFF is disabled while the link is lost`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        rig.bed.busy = true
        rig.bed.dropLink()
        settle(rig, 2_000)

        tag("mode-cool").assertIsNotEnabled()
        tag("mode-heat").assertIsNotEnabled()
        tag("mode-dry").assertIsNotEnabled()
        desc("Raise target").assertIsNotEnabled()
        desc("Lower target").assertIsNotEnabled()
        fan().assertIsNotEnabled()
        desc("More hours").assertIsNotEnabled()
        desc("Fewer hours").assertIsNotEnabled()
        desc("More minutes").assertIsNotEnabled()
        rule.onNodeWithText("Set timer").assertIsNotEnabled()
        rule.onNodeWithText("Gentle cool", substring = true).assertIsNotEnabled()
        rule.onNodeWithText("Cool down", substring = true).assertIsNotEnabled()
        rule.onNodeWithText("Warm up", substring = true).assertIsNotEnabled()
        tag("off-button").assertIsEnabled()
        assertTrue(rig.writes.isEmpty())
    }

    @Test
    fun `OFF while the link is lost is refused as not sent, not shown as done`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        rig.bed.busy = true
        rig.bed.dropLink()
        settle(rig, 2_000)
        tag("off-button").performClick()
        settle(rig, 20_000)
        assertTrue(rig.writes.isEmpty())
        val outcome = tag("outcome-card").texts()
        assertFalse(outcome, outcome.contains("Confirmed by the bed"))
        // Says plainly that OFF did not go out, so a tap that did nothing at all fails here.
        assertTrue(outcome, outcome.contains("NOT sent"))
        tag("stale-badge").assertExists()
    }

    @Test
    fun `controls come back once the link is re-established and a fresh reading arrives`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        rig.bed.dropLink()
        settle(rig, 20_000)
        assertTrue(rig.bed.isConnected)
        tag("stale-badge").assertDoesNotExist()
        tag("mode-cool").assertIsEnabled()
    }

    // 5. ON_STOP grace

    @Test
    fun `after the grace period off screen the link is released`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        assertTrue(rig.bed.isConnected)
        val scenario = rule.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        rule.waitForIdle()

        settle(rig, 4_000)
        assertTrue("still within the grace period", rig.bed.isConnected)
        settle(rig, 1_500)
        assertFalse(rig.bed.isConnected)
        assertEquals(LinkState.IDLE, rig.graph.controller.snapshot.value.link)
        assertTrue(rig.writes.isEmpty()) // releasing never writes, OFF included
        assertEquals(1, rig.bed.connectCount)
    }

    @Test
    fun `coming back within the grace period keeps the link and does not reconnect`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        val scenario = rule.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        rule.waitForIdle()
        settle(rig, 3_000)
        scenario.moveToState(Lifecycle.State.RESUMED)
        rule.waitForIdle()
        settle(rig, 20_000) // well past the original grace
        assertTrue(rig.bed.isConnected)
        assertEquals(1, rig.bed.connectCount)
        assertEquals(1, rig.bed.connectAttempts)
        assertEquals(LinkState.CONNECTED, rig.graph.controller.snapshot.value.link)
        tag("stale-badge").assertDoesNotExist()
        assertTrue(rig.writes.isEmpty())
    }

    @Test
    fun `coming back after the release connects again`() {
        val rig = BedRig(running = StatusMode.COOL)
        show(rig)
        val scenario = rule.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        rule.waitForIdle()
        settle(rig, 6_000)
        assertFalse(rig.bed.isConnected)
        scenario.moveToState(Lifecycle.State.RESUMED)
        rule.waitForIdle()
        settle(rig, 3_000)
        assertTrue(rig.bed.isConnected)
        assertEquals(2, rig.bed.connectCount)
        assertEquals(LinkState.CONNECTED, rig.graph.controller.snapshot.value.link)
    }
}
