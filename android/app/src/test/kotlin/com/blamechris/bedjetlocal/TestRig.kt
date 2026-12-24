package com.blamechris.bedjetlocal

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.blamechris.bedjetlocal.control.Candidate
import com.blamechris.bedjetlocal.control.InMemoryAttendedStore
import com.blamechris.bedjetlocal.control.InMemoryOwnershipStore
import com.blamechris.bedjetlocal.control.Scanner
import com.blamechris.bedjetlocal.protocol.StatusMode
import com.blamechris.bedjetlocal.transport.FakeBedJet
import com.blamechris.bedjetlocal.ui.AppGraph
import com.blamechris.bedjetlocal.ui.InMemorySettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent

/**
 * The real controller driving a [FakeBedJet], all on one virtual-time scheduler that the test
 * advances by hand. No Bluetooth class is touched.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BedRig(
    running: StatusMode? = null,
    registered: Boolean = true,
    simulator: Boolean = false,
    scanner: Scanner = object : Scanner {
        override fun scan(): Flow<Candidate> = emptyFlow()
    },
) {
    val scheduler = TestCoroutineScheduler()
    val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
    val bed = FakeBedJet(scope).also { b -> running?.let { b.presetRunning(it) } }
    val tick = MutableStateFlow(0L)
    val graph: AppGraph = AppGraph.build(
        transport = bed,
        ownership = InMemoryOwnershipStore(if (registered) FakeBedJet.DEFAULT_ADDRESS else null),
        attended = InMemoryAttendedStore(),
        scanner = scanner,
        settings = InMemorySettings(),
        scope = scope,
        nowMs = { scheduler.currentTime },
        clock = tick,
        stopGraceMs = 5_000,
        isSimulator = simulator,
    )

    /** Advance virtual time (the bed, the controller and the UI's 1 s ticker all follow it). */
    fun advance(ms: Long) {
        scheduler.advanceTimeBy(ms)
        scheduler.runCurrent()
        tick.value = scheduler.currentTime
    }

    val writes: List<List<Int>> get() = bed.writes.map { w -> w.map { it.toInt() and 0xFF } }
}

fun SemanticsNode.allText(): String {
    val own = config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }.orEmpty()
    return own + " " + children.joinToString(" ") { it.allText() }
}

fun SemanticsNodeInteraction.texts(): String = fetchSemanticsNode().allText()

fun SemanticsNodeInteraction.tap() {
    performScrollTo()
    performClick()
}
