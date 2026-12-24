package com.blamechris.bedjetlocal.control

import com.blamechris.bedjetlocal.device.BedJetState
import com.blamechris.bedjetlocal.service.StatusReader
import com.blamechris.bedjetlocal.transport.ReadOnlyTransport
import com.blamechris.bedjetlocal.transport.releaseLinkLost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** A BedJet-looking advertisement. Signal strength is shown, and is never identity (RL-008). */
data class Candidate(val address: String, val name: String?, val rssi: Int, val lastSeenMs: Long)

/** Scans for units advertising the BedJet service. Scanning connects to nothing. */
interface Scanner {
    fun scan(): Flow<Candidate>
}

sealed interface PairingState {
    data object Idle : PairingState

    data class Connecting(val address: String) : PairingState

    /** Connected read-only. [reading] is what that unit reports, or null before its first packet. */
    data class Inspecting(val address: String, val reading: BedJetState?) : PairingState

    data class Failed(val address: String, val message: String) : PairingState

    data class Registered(val address: String) : PairingState
}

/**
 * The deliberate pairing step (ADR-0008 decision 3): connect to one candidate **read-only**,
 * show what it reports, and register it only when the owner says that is their bed.
 *
 * It is given a [ReadOnlyTransport], which has no write, so nothing here can send a command,
 * and the compiler enforces it (build it with `transport.readOnly()`, which cannot be cast
 * back). It has no commander and constructs none. The
 * connection is released after [INSPECT_LIMIT_MS] whatever happens: if the candidate turns out
 * to be someone else's unit, their slot is given back without anyone having to act.
 *
 * [scope] must be confined to one thread.
 */
class PairingInspector(
    private val transport: ReadOnlyTransport,
    private val ownership: OwnershipStore,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
) {
    private val _state = MutableStateFlow<PairingState>(PairingState.Idle)
    val state: StateFlow<PairingState> = _state
    private var job: Job? = null

    fun inspect(address: String) {
        if (job?.isActive == true) return
        if (ownership.registeredAddress() != null) {
            // Pairing and control share one transport and must never overlap: with a unit
            // registered, the controller may hold the link. Forget the unit first.
            _state.value = PairingState.Failed(address, "A BedJet is already paired. Forget it first.")
            return
        }
        job = scope.launch {
            _state.value = PairingState.Connecting(address)
            val reader = StatusReader(transport, scope, nowMs)
            // Kept as one value: it is released by identity (releaseLinkLost).
            val onLost: () -> Unit = { scope.launch { failed(address, "The connection dropped.") } }
            var ended: PairingState = PairingState.Idle
            try {
                transport.onLinkLost = onLost
                withTimeout(BedJetController.CONNECT_TIMEOUT_MS) { transport.connect(address) }
                reader.start()
                _state.value = PairingState.Inspecting(address, null)
                val forward = launch {
                    reader.readings.filterNotNull().collect {
                        if (_state.value is PairingState.Inspecting) {
                            _state.value = PairingState.Inspecting(address, it.state)
                        }
                    }
                }
                delay(INSPECT_LIMIT_MS)
                forward.cancel()
                ended = PairingState.Failed(
                    address,
                    "Released after ${INSPECT_LIMIT_MS / 1000} s without a decision. Nothing was " +
                        "changed on that unit.",
                )
            } catch (e: CancellationException) {
                if (e is kotlinx.coroutines.TimeoutCancellationException) {
                    ended = PairingState.Failed(address, BedJetController.UNREACHABLE_MESSAGE)
                } else {
                    release(reader, onLost)
                    throw e
                }
            } catch (e: Exception) {
                ended = PairingState.Failed(address, BedJetController.UNREACHABLE_MESSAGE)
            }
            release(reader, onLost)
            if (_state.value !is PairingState.Failed) _state.value = ended
        }
    }

    private suspend fun failed(address: String, message: String) {
        if (_state.value is PairingState.Inspecting || _state.value is PairingState.Connecting) {
            _state.value = PairingState.Failed(address, message)
            job?.cancelAndJoin()
        }
    }

    private suspend fun release(reader: StatusReader, onLost: () -> Unit) = withContext(NonCancellable) {
        // Only this inspection's own handler: the controller's is never cleared from here.
        transport.releaseLinkLost(onLost)
        try {
            withTimeoutOrNull(BedJetController.RELEASE_TIMEOUT_MS) { reader.stop() }
        } catch (_: Exception) {
        }
        try {
            withTimeoutOrNull(BedJetController.RELEASE_TIMEOUT_MS) { transport.disconnect() }
        } catch (_: Exception) {
        }
    }

    /**
     * The owner has looked at the reading and says this is their bed. Refused until the unit
     * has actually reported something to compare against.
     */
    suspend fun confirmMine(): Boolean {
        val asked = _state.value
        if (asked !is PairingState.Inspecting || asked.reading == null) return false
        job?.cancelAndJoin()
        // Re-read: the time limit or a link loss may have ended the inspection during the join.
        val current = _state.value
        if (current !is PairingState.Inspecting || current.reading == null) return false
        ownership.register(current.address)
        _state.value = PairingState.Registered(current.address)
        return true
    }

    /**
     * The registered unit has been forgotten ([BedJetController.forgetDevice] calls this). A
     * pairing that ended in [PairingState.Registered] no longer describes anything, so the
     * next visit to the pairing screen starts from a scan. An inspection still running is
     * left alone (none can start while a unit is registered).
     */
    fun forgotten() {
        if (job?.isActive != true) _state.value = PairingState.Idle
    }

    /** Not mine, or changed my mind: release the candidate without recording anything. */
    suspend fun cancel() {
        job?.cancelAndJoin()
        _state.value = PairingState.Idle
    }

    companion object {
        const val INSPECT_LIMIT_MS = 60_000L
    }
}
