package com.blamechris.bedjetlocal.ui

import com.blamechris.bedjetlocal.control.AttendedStore
import com.blamechris.bedjetlocal.control.BedJetController
import com.blamechris.bedjetlocal.control.OwnershipStore
import com.blamechris.bedjetlocal.control.PairingInspector
import com.blamechris.bedjetlocal.control.Scanner
import com.blamechris.bedjetlocal.transport.Transport
import com.blamechris.bedjetlocal.transport.readOnly
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Small app settings that are not safety state. */
interface SettingsStore {
    var daemonAddress: String?
}

class InMemorySettings(override var daemonAddress: String? = null) : SettingsStore

/**
 * Everything the screens need, wired once. The controller and the pairing inspector share the
 * one [transport]; the screens never let both use it at once.
 *
 * [clock] emits the current [nowMs] about once a second (injectable for tests); [stopGraceMs]
 * is how long the app may be off screen before the bed's Bluetooth slot is released.
 */
class AppGraph(
    val transport: Transport,
    val ownership: OwnershipStore,
    val attended: AttendedStore,
    val controller: BedJetController,
    val pairing: PairingInspector,
    val scanner: Scanner,
    val settings: SettingsStore,
    val scope: CoroutineScope,
    val nowMs: () -> Long,
    val clock: Flow<Long>,
    val stopGraceMs: Long,
    val isSimulator: Boolean,
) {
    /** A scheduled release of the bed's Bluetooth slot, cancelled if the app comes back first. */
    var pendingStop: kotlinx.coroutines.Job? = null

    companion object {
        const val DEFAULT_STOP_GRACE_MS = 5_000L

        fun build(
            transport: Transport,
            ownership: OwnershipStore,
            attended: AttendedStore,
            scanner: Scanner,
            settings: SettingsStore,
            scope: CoroutineScope,
            nowMs: () -> Long,
            clock: Flow<Long>,
            stopGraceMs: Long = DEFAULT_STOP_GRACE_MS,
            isSimulator: Boolean = false,
        ): AppGraph {
            // Read-only by type: pairing is handed a view of the transport that cannot write.
            val pairing = PairingInspector(transport.readOnly(), ownership, scope, nowMs)
            return AppGraph(
                transport, ownership, attended,
                BedJetController(transport, ownership, attended, scope, nowMs).also {
                    it.onForgotten = pairing::forgotten
                },
                pairing,
                scanner, settings, scope, nowMs, clock, stopGraceMs, isSimulator,
            )
        }
    }
}

/** Owns the current graph; the simulator switch replaces it. */
interface AppHost {
    val graph: StateFlow<AppGraph>

    fun setSimulator(on: Boolean)
}

class StaticHost(graph: AppGraph) : AppHost {
    override val graph: StateFlow<AppGraph> = MutableStateFlow(graph)

    override fun setSimulator(on: Boolean) = Unit
}
