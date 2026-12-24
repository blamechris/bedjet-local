package com.blamechris.bedjetlocal.service

import com.blamechris.bedjetlocal.device.BedJetState
import com.blamechris.bedjetlocal.protocol.Decode
import com.blamechris.bedjetlocal.protocol.Gatt
import com.blamechris.bedjetlocal.protocol.StatusPacket
import com.blamechris.bedjetlocal.transport.ReadOnlyTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** One trustworthy status packet, when it was accepted, and its order of arrival. */
data class Reading(
    val state: BedJetState,
    val packet: StatusPacket,
    val atMs: Long,
    val seq: Long,
)

/**
 * Subscribes to status, completes each split notification with one follow-up read, and
 * publishes only packets that pass their checksum. Read-only by construction: this class has
 * no way to send a command. Mirror of the notify path in `service/reader.py`.
 *
 * Two rules from RL-017, where a tail fragment was published as state and a running heater
 * was reported off:
 * 1. a packet that fails its checksum is never published;
 * 2. only one follow-up read is in flight at a time; notifications arriving meanwhile are
 *    dropped (the device repeats itself about four times a second).
 *
 * [scope] must be confined to one thread (the main dispatcher, or a test scheduler): every
 * notification is handed to it, so the fields below need no locking.
 */
class StatusReader(
    private val transport: ReadOnlyTransport,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
) {
    private val _readings = MutableStateFlow<Reading?>(null)

    /** The latest trustworthy reading on this link, or null before the first one. */
    val readings: StateFlow<Reading?> = _readings

    var packetsSeen = 0L
        private set
    var rejectedChecksum = 0L
        private set
    var rejectedNotAPacket = 0L
        private set
    var droppedWhileBusy = 0L
        private set
    var failedReads = 0L
        private set

    private var running = false
    private var completion: Job? = null
    private var seq = 0L

    suspend fun start() {
        running = true
        transport.subscribe(Gatt.STATUS_UUID) { data -> scope.launch { onNotify(data) } }
    }

    suspend fun stop() {
        if (!running) return
        running = false
        completion?.cancelAndJoin()
        completion = null
        try {
            transport.unsubscribe(Gatt.STATUS_UUID)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The link is usually already gone when we stop; nothing to release.
        }
    }

    private fun onNotify(data: ByteArray) {
        if (!running) return
        packetsSeen++
        if (!Decode.looksLikePacketStart(data)) {
            rejectedNotAPacket++
            return
        }
        val packet = Decode.decodeStatus(data)
        if (packet.isComplete) {
            publish(packet)
            return
        }
        if (completion?.isActive == true) {
            droppedWhileBusy++
            return
        }
        completion = scope.launch { completePartial(data) }
    }

    private suspend fun completePartial(first: ByteArray) {
        val remainder = try {
            withTimeout(FOLLOW_UP_READ_TIMEOUT_MS) { transport.read(Gatt.STATUS_UUID) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            failedReads++
            return
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failedReads++
            return
        }
        if (!running) return
        publish(Decode.decodeStatus(Decode.reassemble(first, remainder)))
    }

    /**
     * Readings are published in the order they are completed, and [Reading.seq] counts that
     * order. A split packet is published when its follow-up read returns, so if a whole
     * notification were published while that read was in flight, the split packet that
     * started earlier would be published after it. The real unit always splits (RL-012) and
     * only one follow-up read is in flight at a time, so in practice the order is the order
     * the bed sent them. Consumers compare [Reading.seq] and [Reading.atMs], never assume a
     * later reading describes a later moment at the bed by more than that.
     */
    private fun publish(packet: StatusPacket) {
        // Includes the declared-length rule: a packet declaring fewer bytes than the fields we
        // act on is never trustworthy, whatever its checksum says (StatusPacket, #57).
        if (!packet.isTrustworthy) {
            rejectedChecksum++
            return
        }
        _readings.value = Reading(BedJetState.fromStatus(packet), packet, nowMs(), ++seq)
    }

    companion object {
        const val FOLLOW_UP_READ_TIMEOUT_MS = 5_000L
    }
}
