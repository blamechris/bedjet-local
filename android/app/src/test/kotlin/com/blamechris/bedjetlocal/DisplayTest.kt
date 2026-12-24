package com.blamechris.bedjetlocal

import com.blamechris.bedjetlocal.control.BedSnapshot
import com.blamechris.bedjetlocal.control.LinkState
import com.blamechris.bedjetlocal.device.BedJetState
import com.blamechris.bedjetlocal.device.Power
import com.blamechris.bedjetlocal.protocol.StatusMode
import com.blamechris.bedjetlocal.service.CommandOutcome
import com.blamechris.bedjetlocal.ui.OutcomeKind
import com.blamechris.bedjetlocal.ui.canStepTarget
import com.blamechris.bedjetlocal.ui.fanText
import com.blamechris.bedjetlocal.ui.fmtTemp
import com.blamechris.bedjetlocal.ui.isValidDaemonAddress
import com.blamechris.bedjetlocal.ui.linkBannerText
import com.blamechris.bedjetlocal.ui.outcomeView
import com.blamechris.bedjetlocal.ui.powerText
import com.blamechris.bedjetlocal.ui.staleText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plain-JVM tests of the display decisions the composables render. */
class DisplayTest {
    private fun state(power: Power, mode: StatusMode, target: Double = 24.0) = BedJetState(
        power, mode, target, 22.0, 21.0, 50, 600, 19.0, 26.0, 43200, emptyList(),
    )

    @Test
    fun `the four outcomes are never merged`() {
        val s = state(Power.ON, StatusMode.COOL)
        val kinds = listOf(
            CommandOutcome.Confirmed("x", "01 02", s),
            CommandOutcome.AlreadySo("x"),
            CommandOutcome.Refused("x", "why"),
            CommandOutcome.Partial("x", "01 03", "Stopped at 'target': out of range."),
            CommandOutcome.Unverified("x", "01 02", "detail."),
        ).map { outcomeView(it).kind }
        assertEquals(OutcomeKind.entries.toList(), kinds)
        assertTrue(outcomeView(CommandOutcome.Unverified("x", "", "d.")).headline.startsWith("NOT CONFIRMED. d."))
        assertEquals("Nothing was sent. why", outcomeView(CommandOutcome.Refused("x", "why")).headline)
        val said = "Not connected to the bed. Nothing was sent."
        assertEquals("a reason that says so is not prefixed again", said, outcomeView(CommandOutcome.Refused("x", said)).headline)
        // A preset that changed the bed and then stopped is never worded as nothing sent.
        val partial = outcomeView(CommandOutcome.Partial("preset Warm up", "01 03", "Stopped at 'target': out of range.")).headline
        assertTrue(partial.startsWith("PARTLY DONE"))
        assertFalse(partial.contains("Nothing was sent"))
        assertTrue(partial.contains("01 03"))
    }

    @Test
    fun `stale text and fresh text`() {
        val snap = BedSnapshot(link = LinkState.CONNECTED, reading = state(Power.ON, StatusMode.COOL), readingAtMs = 1_000)
        assertNull(staleText(snap, 5_000))
        assertEquals("STALE: last heard 14 s ago", staleText(snap, 15_000))
        assertEquals("No reading yet", staleText(BedSnapshot(link = LinkState.CONNECTED), 0))
        assertEquals("Connecting…", linkBannerText(BedSnapshot(link = LinkState.CONNECTING)))
        assertNull(linkBannerText(snap))
    }

    @Test
    fun `a stale reading is never described as off`() {
        val standby = state(Power.OFF, StatusMode.STANDBY)
        assertFalse(powerText(standby, stale = true).contains("off", ignoreCase = true))
        assertTrue(powerText(standby, stale = true).contains("Not confirmed now"))
        assertEquals("Standby", powerText(standby, stale = false))
        assertTrue(powerText(null, true).contains("Unknown"))
        assertEquals("50% (last set)", fanText(standby))
    }

    @Test
    fun `temperature shows fahrenheit with celsius in brackets`() {
        assertEquals("75 °F (24.0 °C)", fmtTemp(24.0))
    }

    @Test
    fun `target stepping respects the bed's bounds and power`() {
        assertTrue(canStepTarget(state(Power.ON, StatusMode.COOL, 24.0), 0.5))
        assertFalse(canStepTarget(state(Power.ON, StatusMode.COOL, 26.0), 0.5))
        assertFalse(canStepTarget(state(Power.ON, StatusMode.COOL, 19.0), -0.5))
        assertFalse(canStepTarget(state(Power.OFF, StatusMode.STANDBY, 24.0), 0.5))
        assertFalse(canStepTarget(null, 0.5))
    }

    @Test
    fun `daemon address is strict ipv4 and port`() {
        assertTrue(isValidDaemonAddress("192.168.1.20:8080"))
        assertTrue(isValidDaemonAddress("10.0.0.1:1"))
        listOf(
            "", "192.168.1.20", "192.168.1.20:0", "192.168.1.20:65536", "256.1.1.1:80", "host.local:80",
            "http://192.168.1.20:80", "192.168.1.20:80/x", "user@192.168.1.20:80", " 192.168.1.20:80", "1.2.3:80",
            "8.8.8.8:80", "172.32.0.1:80", "192.169.1.1:80",
        ).forEach { assertFalse(it, isValidDaemonAddress(it)) }
        assertTrue(isValidDaemonAddress("172.16.4.2:8080"))
        assertTrue(isValidDaemonAddress("100.101.102.103:8080"))
    }
}
