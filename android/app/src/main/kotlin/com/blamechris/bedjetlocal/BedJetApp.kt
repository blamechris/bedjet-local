package com.blamechris.bedjetlocal

import android.app.Application
import android.os.SystemClock
import com.blamechris.bedjetlocal.ble.AndroidBleTransport
import com.blamechris.bedjetlocal.ble.AndroidScanner
import com.blamechris.bedjetlocal.control.Candidate
import com.blamechris.bedjetlocal.control.InMemoryAttendedStore
import com.blamechris.bedjetlocal.control.InMemoryOwnershipStore
import com.blamechris.bedjetlocal.control.Scanner
import com.blamechris.bedjetlocal.data.PrefsAttendedStore
import com.blamechris.bedjetlocal.data.PrefsOwnershipStore
import com.blamechris.bedjetlocal.data.PrefsSettings
import com.blamechris.bedjetlocal.transport.FakeBedJet
import com.blamechris.bedjetlocal.ui.AppGraph
import com.blamechris.bedjetlocal.ui.AppHost
import com.blamechris.bedjetlocal.ui.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/** Owns the one main-thread scope and the current [AppGraph]. */
class BedJetApp : Application(), AppHost {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var settings: SettingsStore
    private lateinit var _graph: MutableStateFlow<AppGraph>
    override val graph: StateFlow<AppGraph> get() = _graph

    override fun onCreate() {
        super.onCreate()
        settings = PrefsSettings(this)
        // Always the real bed at launch. The simulator is a rehearsal for this run of the
        // app only: an app that reopened in it would show an OFF that reaches nothing.
        _graph = MutableStateFlow(buildGraph(simulator = false))
    }

    private var switching = false

    override fun setSimulator(on: Boolean) {
        if (switching || _graph.value.isSimulator == on) return
        switching = true
        scope.launch {
            try {
                val old = _graph.value
                // Release everything the old graph holds before the new one exists.
                old.pendingStop?.cancel()
                old.pairing.cancel()
                old.controller.stop()
                old.transport.disconnect()
                _graph.value = buildGraph(on)
            } finally {
                switching = false
            }
        }
    }

    private fun buildGraph(simulator: Boolean): AppGraph {
        val now: () -> Long = SystemClock::elapsedRealtime
        val clock: Flow<Long> = flow {
            while (true) {
                emit(now())
                delay(1_000)
            }
        }
        return if (simulator) {
            val bed = FakeBedJet(scope)
            AppGraph.build(
                transport = bed,
                ownership = InMemoryOwnershipStore(FakeBedJet.DEFAULT_ADDRESS),
                attended = InMemoryAttendedStore(),
                scanner = SimulatedScanner(bed.address, now),
                settings = settings, scope = scope, nowMs = now, clock = clock, isSimulator = true,
            )
        } else {
            AppGraph.build(
                transport = AndroidBleTransport(this),
                ownership = PrefsOwnershipStore(this),
                attended = PrefsAttendedStore(this),
                scanner = AndroidScanner(this),
                settings = settings, scope = scope, nowMs = now, clock = clock,
            )
        }
    }
}

/** Emits the simulated bed's address now and then, as a real scan would. */
class SimulatedScanner(private val address: String, private val now: () -> Long) : Scanner {
    override fun scan(): Flow<Candidate> = flow {
        while (true) {
            emit(Candidate(address, "BEDJET_V3 (simulated)", -60, now()))
            delay(2_000)
        }
    }
}
