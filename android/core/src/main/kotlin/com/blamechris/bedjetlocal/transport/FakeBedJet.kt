package com.blamechris.bedjetlocal.transport

import com.blamechris.bedjetlocal.protocol.Gatt
import com.blamechris.bedjetlocal.protocol.StatusMode
import com.blamechris.bedjetlocal.protocol.computeChecksum
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * A simulated BedJet V3 behind the [Transport] interface. It opens no Bluetooth and heats
 * nothing. Unit tests drive the reader, commander and controller with it, and the app's demo
 * mode shows it behind a banner.
 *
 * It reproduces what has been observed on the real unit, and nothing more is claimed for it:
 * - a 31-byte status packet with the verified layout and checksum, sent as a 20-byte
 *   notification four times a second and completed by a read that serves bytes 20..30;
 * - per-mode limits and default sessions (RL-013, RL-021, RL-023);
 * - commands `01 <mode>`, `03 <temp>`, `07 <step>`; a target outside the current mode's range
 *   is ignored, as is anything it does not know.
 * `02 hh mm` (timer) and `01 05` (dry) behave as upstream describes: that is an assumption
 * about the real unit, not an observation of it.
 *
 * The public `var`s are fault injection for tests.
 */
class FakeBedJet(
    private val scope: CoroutineScope,
    val address: String = DEFAULT_ADDRESS,
) : Transport {
    private data class Limits(val maxRuntimeS: Int, val minC: Double, val maxC: Double, val defaultS: Int)

    var mode: StatusMode = StatusMode.STANDBY
        private set
    var fanStep = 9
        private set
    var remainingS = 0
        internal set
    var actualC = 22.5
    var ambientC = 21.0
    private val targets = mutableMapOf(
        StatusMode.COOL to 24.0, StatusMode.HEAT to 31.5, StatusMode.DRY to 27.0, StatusMode.TURBO to 43.0,
    )
    private var shownTargetC = 24.0
    private var turboElapsedS = 0

    /** Another client holds the single slot: [connect] fails. */
    var busy = false

    /** Writes are accepted by the "radio" and ignored by the device (the RL-018 shape). */
    var ignoreCommands = false

    /** [write] throws with this message. */
    var failWrites: String? = null

    /** [write] throws a cancellation, as a transport may when the link dies under a pending write. */
    var cancelWrites = false

    /** [write] never returns: a wedged radio. */
    var hangWrites = false

    /** How long a write's GATT operation takes before it completes. A slow radio, for timing tests. */
    var writeDelayMs = GATT_DELAY_MS

    /** No notifications are sent while true. */
    var silent = false

    /** The follow-up read returns a tail with a wrong checksum byte. */
    var corruptReads = false

    /** Send whole 31-byte notifications instead of the split form. */
    var wholeNotifications = false

    /** Every payload written to the command characteristic, in order. */
    val writes = mutableListOf<ByteArray>()

    var connectCount = 0
        private set

    /** Every call to [connect], including ones that failed or overlapped another. */
    var connectAttempts = 0
        private set

    private var connected = false
    private var subscriber: ((ByteArray) -> Unit)? = null
    private var ticker: Job? = null
    private var ticks = 0

    override var onLinkLost: (() -> Unit)? = null
    override val isConnected: Boolean get() = connected
    override val connectedAddress: String? get() = if (connected) address else null
    private var connecting = false

    val targetC: Double get() = shownTargetC
    val fanPercent: Int get() = 5 + 5 * fanStep

    override suspend fun connect(address: String) {
        connectAttempts++
        if (connected || connecting) throw TransportException("this transport already has a link")
        connecting = true
        try {
            delay(CONNECT_DELAY_MS)
        } finally {
            connecting = false
        }
        if (!address.equals(this.address, ignoreCase = true)) {
            throw TransportException("no device with address $address was found")
        }
        if (busy) throw TransportException("the connection attempt timed out")
        connected = true
        connectCount++
        ticker = scope.launch {
            while (isActive) {
                delay(TICK_MS)
                tick()
            }
        }
    }

    override suspend fun disconnect() {
        connected = false
        subscriber = null
        ticker?.cancel()
        ticker = null
    }

    /** Test hook: the link dies under the client. The device carries on in its current mode. */
    fun dropLink() {
        if (!connected) return
        connected = false
        subscriber = null
        ticker?.cancel()
        ticker = null
        onLinkLost?.invoke()
    }

    /** Test hook: put the simulated unit into a running mode as if the vendor app had. */
    fun presetRunning(mode: StatusMode, fanPercent: Int = 50) {
        enter(mode)
        fanStep = (fanPercent - 5) / 5
    }

    override suspend fun read(characteristic: String): ByteArray {
        requireConnected()
        delay(GATT_DELAY_MS)
        requireConnected()
        val tail = packet().copyOfRange(HEAD_LENGTH, PACKET_LENGTH)
        if (corruptReads) tail[tail.lastIndex] = (tail.last().toInt() xor 0x5A).toByte()
        return tail
    }

    override suspend fun write(characteristic: String, data: ByteArray) {
        requireConnected()
        delay(writeDelayMs)
        failWrites?.let { throw TransportException(it) }
        if (cancelWrites) throw kotlinx.coroutines.CancellationException("the pending write was cancelled")
        if (hangWrites) kotlinx.coroutines.awaitCancellation()
        requireConnected()
        if (!characteristic.equals(Gatt.COMMAND_UUID, ignoreCase = true)) {
            throw TransportException("the simulated bed accepts writes to the command characteristic only")
        }
        writes += data.copyOf()
        if (!ignoreCommands) apply(data)
    }

    override suspend fun subscribe(characteristic: String, onValue: (ByteArray) -> Unit) {
        requireConnected()
        subscriber = onValue
    }

    override suspend fun unsubscribe(characteristic: String) {
        subscriber = null
    }

    private fun requireConnected() {
        if (!connected) throw TransportException("not connected")
    }

    private fun tick() {
        ticks++
        if (ticks % TICKS_PER_SECOND == 0 && mode != StatusMode.STANDBY) {
            if (mode == StatusMode.TURBO) turboElapsedS++
            remainingS--
            if (remainingS <= 0) enter(StatusMode.STANDBY)
        }
        if (silent) return
        val packet = packet()
        subscriber?.invoke(if (wholeNotifications) packet else packet.copyOfRange(0, HEAD_LENGTH))
    }

    private fun enter(next: StatusMode) {
        mode = next
        turboElapsedS = 0
        if (next == StatusMode.STANDBY) {
            remainingS = 0
        } else {
            remainingS = LIMITS.getValue(next).defaultS
            shownTargetC = targets.getValue(next)
        }
    }

    private fun apply(data: ByteArray) {
        if (data.size < 2) return
        val operand = data[1].toInt() and 0xFF
        when (data[0].toInt() and 0xFF) {
            0x01 -> when (operand) {
                0x01 -> enter(StatusMode.STANDBY)
                0x02 -> enter(StatusMode.COOL)
                0x03 -> enter(StatusMode.HEAT)
                0x04 -> enter(StatusMode.TURBO)
                0x05 -> enter(StatusMode.DRY)
            }
            0x03 -> {
                val limits = LIMITS.getValue(mode)
                val celsius = operand / 2.0
                if (mode != StatusMode.STANDBY && celsius >= limits.minC && celsius <= limits.maxC) {
                    targets[mode] = celsius
                    shownTargetC = celsius
                }
            }
            0x07 -> if (operand <= 19) fanStep = operand
            0x02 -> if (data.size >= 3 && mode != StatusMode.STANDBY) {
                val seconds = operand * 3600 + (data[2].toInt() and 0xFF) * 60
                if (seconds in 60..LIMITS.getValue(mode).maxRuntimeS) remainingS = seconds
            }
        }
    }

    /** The current 31-byte status packet, in the layout verified against the real unit. */
    fun packet(): ByteArray {
        val limits = LIMITS.getValue(mode)
        val body = ByteArray(PACKET_LENGTH - 1)
        fun put(index: Int, value: Int) {
            body[index] = value.toByte()
        }
        put(0, 0x01); put(1, 0x56); put(2, 0x1b); put(3, 0x01)
        put(4, remainingS / 3600); put(5, remainingS % 3600 / 60); put(6, remainingS % 60)
        put(7, (actualC * 2).toInt()); put(8, (shownTargetC * 2).toInt())
        put(9, mode.raw); put(10, fanStep)
        put(11, limits.maxRuntimeS / 3600); put(12, limits.maxRuntimeS % 3600 / 60)
        put(13, (limits.minC * 2).toInt()); put(14, (limits.maxC * 2).toInt())
        put(15, turboElapsedS shr 8); put(16, turboElapsedS and 0xFF)
        put(17, (ambientC * 2).toInt()); put(18, 0)
        INVARIANT.forEachIndexed { i, v -> put(19 + i, v) }
        put(26, 0x15); put(27, 0x34); put(28, 0); put(29, 0)
        return body + computeChecksum(body).toByte()
    }

    companion object {
        const val DEFAULT_ADDRESS = "00:00:00:00:00:01"
        const val TICK_MS = 250L
        const val CONNECT_DELAY_MS = 300L
        const val GATT_DELAY_MS = 40L
        private const val TICKS_PER_SECOND = 4
        private const val PACKET_LENGTH = 31
        private const val HEAD_LENGTH = 20

        /** Bytes 19-25, identical in every capture from the real unit. */
        private val INVARIANT = intArrayOf(0x12, 0x01, 0x9a, 0x01, 0x10, 0xff, 0x00)

        private val LIMITS = mapOf(
            StatusMode.STANDBY to Limits(0, 10.0, 40.0, 0),
            StatusMode.HEAT to Limits(12 * 3600, 22.5, 40.0, 30 * 60),
            StatusMode.TURBO to Limits(600, 43.0, 43.0, 600),
            StatusMode.COOL to Limits(12 * 3600, 19.0, 26.0, 10 * 3600),
            StatusMode.DRY to Limits(12 * 3600, 24.0, 31.0, 10 * 3600),
        )
    }
}
