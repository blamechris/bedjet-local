package com.blamechris.bedjetlocal.service

import com.blamechris.bedjetlocal.device.BedJetState
import com.blamechris.bedjetlocal.device.Power
import com.blamechris.bedjetlocal.protocol.CommandEncodingException
import com.blamechris.bedjetlocal.protocol.CommandMode
import com.blamechris.bedjetlocal.protocol.Encode
import com.blamechris.bedjetlocal.protocol.Gatt
import com.blamechris.bedjetlocal.protocol.StatusMode
import com.blamechris.bedjetlocal.protocol.toHex
import com.blamechris.bedjetlocal.transport.Transport
import com.blamechris.bedjetlocal.transport.TransportException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import java.util.Locale
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * How a command ended. The four cases are never merged: a client that cannot tell
 * [Unverified] from [Refused] will retry the wrong one (ADR-0004 decision 4).
 */
sealed interface CommandOutcome {
    /** What was asked for, e.g. "mode -> cool". */
    val description: String

    /** Bytes were written and the bed's own status then showed the change. */
    data class Confirmed(
        override val description: String,
        val sentHex: String,
        val after: BedJetState,
    ) : CommandOutcome

    /** The bed already reported the requested state. Nothing was sent, nothing was verified. */
    data class AlreadySo(override val description: String) : CommandOutcome

    /** **Nothing was sent.** [reason] says why. */
    data class Refused(override val description: String, val reason: String) : CommandOutcome

    /**
     * A sequence (a preset) whose earlier steps were sent and confirmed by the bed, and which
     * then stopped before a later step, sending nothing more. The bed HAS changed. Never
     * report this as "nothing was sent".
     */
    data class Partial(
        override val description: String,
        val sentHex: String,
        val detail: String,
    ) : CommandOutcome

    /**
     * Bytes were handed to the radio and the bed did not visibly obey. It may have obeyed:
     * there is no acknowledgement in this protocol. Never report this as a failure to send.
     */
    data class Unverified(
        override val description: String,
        val sentHex: String,
        val detail: String,
    ) : CommandOutcome
}

/**
 * What has been written to one transport and not yet confirmed, and the rule of one command
 * write on the air at a time. It outlives a link session: the controller builds a new
 * [Commander] on every reconnect and hands each the same gate, so a write the bed never
 * confirmed still counts after the link comes back (an OFF pressed then is written, not
 * skipped as "already off" on a reading that may predate that write).
 */
class WriteGate {
    /**
     * Held for one write's hand-over to the radio, and by OFF while it decides whether to
     * send (at most [Commander.OFF_BASELINE_WAIT_MS]). Never held for a confirmation wait.
     */
    internal val lock = Mutex()

    private val fields = Any()
    private var writes = 0L
    private var offs = 0L
    private var unconfirmedAtMs: Long? = null
    private var unconfirmedWrite = 0L

    /** How many writes have been handed to the radio through this gate. */
    internal fun writeCount(): Long = synchronized(fields) { writes }

    /** A write is about to be handed over. Returns its id. Call with [lock] held. */
    internal fun begin(atMs: Long): Long = synchronized(fields) {
        writes++
        unconfirmedAtMs = atMs
        unconfirmedWrite = writes
        writes
    }

    /**
     * The bed confirmed write [id]. Clears the unconfirmed mark only if no later write has
     * been handed over since: an OFF written after this command is still unconfirmed.
     */
    internal fun confirmed(id: Long) = synchronized(fields) {
        if (unconfirmedWrite == id) unconfirmedAtMs = null
    }

    /**
     * When the last write the bed has not confirmed was handed over, or null. Set before the
     * write is attempted, so a write that failed before any byte left still counts: that is
     * the conservative side.
     */
    internal fun unconfirmedSince(): Long? = synchronized(fields) { unconfirmedAtMs }

    /** How many times OFF has taken the gate, whether it then wrote or not. */
    internal fun offCount(): Long = synchronized(fields) { offs }

    /** OFF has taken the gate. Every command asked for before this can no longer write. */
    internal fun offTaken() = synchronized(fields) { offs++ }
}

/**
 * The write path: the only class in `:core` that puts command bytes on the wire. Mirror of
 * `service/commander.py`, with the same loop for every command:
 *
 *     fresh trustworthy baseline -> refuse if already satisfied -> write
 *         -> wait for a later trustworthy packet that shows the change
 *
 * A GATT write that returns cleanly proves only that the radio accepted the bytes (RL-018).
 *
 * Deliberate differences from Python, all in ADR-0008:
 * - [sendOff] is sent even with no baseline, and reported [CommandOutcome.Unverified] until
 *   the bed confirms. A person pressing OFF is not refused for want of a packet.
 * - [sendOff] does not queue behind another command. It waits only for a write already being
 *   handed to the radio (the [WriteGate]), never for that command's confirmation window. A
 *   command that has not yet written when OFF takes the gate can no longer write at all.
 * - [setTimer] exists. `02 hh mm` is upstream-only; the controller makes its first use attended.
 * - Target and timer refuse a heating bed unless the caller says heat was confirmed.
 */
class Commander(
    private val transport: Transport,
    private val readings: StateFlow<Reading?>,
    /** The registered unit. A write is refused unless the open link is to exactly this address. */
    private val expectedAddress: String,
    private val nowMs: () -> Long,
    private val settleTimeoutMs: Long = 10_000,
    /** Shared by every commander on this transport; see [WriteGate]. */
    private val gate: WriteGate = WriteGate(),
) {
    /** One non-OFF command at a time. OFF never takes it. */
    private val commandMutex = Mutex()

    /** Set when the link session this commander was built for has ended. */
    private val retired = MutableStateFlow(false)

    /**
     * The link session this commander was built for has ended. Nothing more is written through
     * it, even if the transport reconnects to the same unit: its readings belong to the old
     * session. A confirmation it is waiting for ends at once, as unverified.
     */
    fun retire() {
        retired.value = true
    }

    /** Whether [retire] has been called: the link session this commander served has ended. */
    val isRetired: Boolean get() = retired.value

    /**
     * Until a write settles, a reading may still show the state from before that write, so it
     * cannot prove "already so" and cannot bound the next command.
     */
    private fun unsettledSince(): Long? =
        gate.unconfirmedSince()?.takeIf { nowMs() - it < UNSETTLED_MS }

    private fun linkProblem(): String? = when {
        retired.value -> "The link this command was prepared on has ended. Nothing was sent."
        !transport.isConnected -> "Not connected to the bed. Nothing was sent."
        !expectedAddress.equals(transport.connectedAddress, ignoreCase = true) ->
            "The open connection is not to the paired BedJet. Nothing was sent."
        else -> null
    }

    private suspend fun freshBaseline(timeoutMs: Long, maxAgeMs: Long): Reading? {
        // After an unconfirmed write, only a reading taken a little after it counts: the bed
        // needs a moment to show what that write did.
        val notBefore = unsettledSince()?.let { it + POST_WRITE_QUIET_MS } ?: Long.MIN_VALUE
        val latest = readings.value
        if (latest != null && nowMs() - latest.atMs <= maxAgeMs && latest.atMs >= notBefore) return latest
        val seen = latest?.seq ?: 0L
        return withTimeoutOrNull(timeoutMs) {
            readings.filterNotNull().first { it.seq > seen && it.atMs >= notBefore }
        }
    }

    /** A write that reached the radio, or the outcome of one that may not have. */
    private sealed interface Handover {
        /** [completedAtMs]: when the radio reported the write done, not when it was started. */
        class Sent(val id: Long, val sentHex: String, val seqAtWrite: Long, val completedAtMs: Long) : Handover

        class Failed(val outcome: CommandOutcome) : Handover
    }

    /** Hand [payload] to the radio. The caller holds [WriteGate.lock] and has checked the link. */
    private suspend fun handOver(description: String, payload: ByteArray): Handover {
        // A command cancelled while it waited for the gate does not write.
        currentCoroutineContext().ensureActive()
        val sentHex = payload.toHex()
        val seqAtWrite = readings.value?.seq ?: 0L
        // Marked before the write and cleared only by a confirmation, so an interrupted
        // command leaves it set.
        val id = gate.begin(nowMs())
        try {
            // Not cancellable: once the bytes are handed over, we must know whether the hand-over
            // completed, so that a cancelled command is never mistaken for an unsent one.
            // Bounded all the same: a wedged write must not hold the gate OFF is waiting for.
            withContext(NonCancellable) {
                withTimeout(WRITE_TIMEOUT_MS) { transport.write(Gatt.COMMAND_UUID, payload) }
            }
        } catch (e: TimeoutCancellationException) {
            return Handover.Failed(
                CommandOutcome.Unverified(
                    description,
                    sentHex,
                    "The write did not complete within ${WRITE_TIMEOUT_MS / 1000} s. The command " +
                        "may or may not have reached the bed.",
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Any failure here, not only a transport one: bytes may already be on the air.
            return Handover.Failed(
                CommandOutcome.Unverified(
                    description,
                    sentHex,
                    "The link failed during the write (${e.message}). The command may or may not " +
                        "have reached the bed. Check the bed before deciding anything.",
                ),
            )
        }
        // Taken after the write returns: on Android a write can wait behind a status read, and a
        // reading published during that wait predates the write reaching the bed.
        return Handover.Sent(id, sentHex, seqAtWrite, nowMs())
    }

    /**
     * Wait, outside the gate, for the bed's own status to show what [sent] asked for.
     *
     * @param quietAfterWrite only a reading taken [POST_WRITE_QUIET_MS] after the write
     *   completed counts (completed, not started: the write may have queued behind a read).
     *   OFF sent behind an unconfirmed write uses it: a standby packet already on its way may
     *   predate that earlier write taking effect, and must not confirm OFF.
     */
    private suspend fun confirm(
        description: String,
        sent: Handover,
        satisfied: (BedJetState) -> Boolean,
        quietAfterWrite: Boolean = false,
    ): CommandOutcome {
        if (sent is Handover.Failed) return sent.outcome
        sent as Handover.Sent
        val notBefore = if (quietAfterWrite) sent.completedAtMs + POST_WRITE_QUIET_MS else Long.MIN_VALUE
        val after = withTimeoutOrNull(settleTimeoutMs) {
            merge(
                readings.filterNotNull().filter {
                    it.seq > sent.seqAtWrite && it.atMs >= notBefore && satisfied(it.state)
                },
                retired.filter { it }.map { null },
            ).first()
        }
        if (after != null) {
            gate.confirmed(sent.id)
            return CommandOutcome.Confirmed(description, sent.sentHex, after.state)
        }
        val detail = if (retired.value) {
            "Sent, but the link dropped before the bed confirmed it. It may or may not have obeyed."
        } else {
            "Sent, but the bed did not confirm within ${settleTimeoutMs / 1000} s. It may or " +
                "may not have obeyed."
        }
        return CommandOutcome.Unverified(description, sent.sentHex, detail)
    }

    /**
     * Every command but OFF.
     *
     * @param build given the baseline state, returns the payload, or throws
     *   [CommandEncodingException] / [RefusedException] to refuse. Runs before anything is sent.
     */
    private suspend fun sendVerified(
        description: String,
        satisfied: (BedJetState) -> Boolean,
        build: (BedJetState) -> ByteArray,
    ): CommandOutcome {
        // Taken before queueing for the command lock: an OFF at any point after this request
        // means it must not write, however long it waited.
        val offsBefore = gate.offCount()
        return commandMutex.withLock { sendVerifiedLocked(description, offsBefore, satisfied, build) }
    }

    private suspend fun sendVerifiedLocked(
        description: String,
        offsBefore: Long,
        satisfied: (BedJetState) -> Boolean,
        build: (BedJetState) -> ByteArray,
    ): CommandOutcome {
        linkProblem()?.let { return CommandOutcome.Refused(description, it) }
        // Any write after this point (an OFF, above all) makes the baseline below out of date.
        val writesBefore = gate.writeCount()
        val baseline = freshBaseline(settleTimeoutMs, BASELINE_MAX_AGE_MS)
            ?: return CommandOutcome.Refused(
                description,
                "No status from the bed in ${settleTimeoutMs / 1000} s, so there is nothing to " +
                    "check the command against. Nothing was sent.",
            )
        if (satisfied(baseline.state)) return CommandOutcome.AlreadySo(description)
        val payload = try {
            build(baseline.state)
        } catch (e: CommandEncodingException) {
            return CommandOutcome.Refused(description, e.message ?: "invalid command")
        } catch (e: RefusedException) {
            return CommandOutcome.Refused(description, e.message ?: "refused")
        }
        val sent = gate.lock.withLock {
            if (gate.offCount() != offsBefore) {
                return CommandOutcome.Refused(
                    description,
                    "OFF was pressed after this was asked for. Nothing was sent.",
                )
            }
            if (gate.writeCount() != writesBefore) {
                return CommandOutcome.Refused(
                    description,
                    "Another command reached the bed while this one was being prepared. Nothing was sent.",
                )
            }
            // Checked again right before the write: the baseline wait above can outlast a link.
            if (linkProblem() != null) {
                return CommandOutcome.Refused(description, "The link dropped. Nothing was sent.")
            }
            handOver(description, payload)
        }
        return confirm(description, sent, satisfied)
    }

    private class RefusedException(message: String) : Exception(message)

    private fun requireRunning(state: BedJetState, what: String): BedJetState {
        if (state.power != Power.ON) {
            throw RefusedException(
                "The bed is not running, so a $what change could not be confirmed. Start a mode first.",
            )
        }
        return state
    }

    /**
     * A target or a timer sent to a bed that is heating changes how hot or how long it heats
     * (a timer can lift heat's 30 minute default session to 12 hours). The controller asks the
     * person first; this is the same rule, decided on the baseline the write is checked
     * against rather than on the screen's older snapshot.
     */
    private fun requireHeatConfirmed(state: BedJetState, what: String, heatConfirmed: Boolean) {
        if (!heatConfirmed && state.mode in HEATING) {
            throw RefusedException(
                "The bed is heating, and a $what change while it heats needs the heat " +
                    "confirmation. Nothing was sent.",
            )
        }
    }

    /**
     * `01 01`. The one command sent without a baseline; see the class comment.
     *
     * It does not wait for another command to finish, only for the [WriteGate]: at most one
     * write's hand-over to the radio (bounded by [WRITE_TIMEOUT_MS]). With the gate held, it
     * decides whether to send, so no command can write between that decision and OFF's own
     * write, and no command asked for before this OFF can write afterwards. After any write
     * the bed has not confirmed, however long ago, it always writes (B1).
     */
    suspend fun sendOff(): CommandOutcome {
        val description = "off"
        val satisfied: (BedJetState) -> Boolean = { it.mode == StatusMode.STANDBY }
        var behindUnconfirmed = false
        val sent = gate.lock.withLock {
            gate.offTaken()
            linkProblem()?.let { return CommandOutcome.Refused(description, it) }
            // After a write the bed has not confirmed, a "standby" reading may predate that
            // write (heat sent, status not yet showing it). Do not look; send. No time limit:
            // only a confirmation clears the mark.
            behindUnconfirmed = gate.unconfirmedSince() != null
            val baseline = if (behindUnconfirmed) {
                null
            } else {
                freshBaseline(OFF_BASELINE_WAIT_MS, OFF_BASELINE_MAX_AGE_MS)
            }
            if (baseline != null && satisfied(baseline.state)) return CommandOutcome.AlreadySo(description)
            if (linkProblem() != null) {
                return CommandOutcome.Refused(description, "The link dropped. Nothing was sent.")
            }
            handOver(description, Encode.turnOff())
        }
        return confirm(description, sent, satisfied, quietAfterWrite = behindUnconfirmed)
    }

    /** `01 <mode>`. Only [UNLOCKED_MODES] can be sent; turbo and extended heat are refused here. */
    suspend fun setMode(mode: CommandMode): CommandOutcome {
        val description = "mode -> ${mode.name.lowercase()}"
        if (mode == CommandMode.OFF) return sendOff()
        val expected = EXPECTED_STATUS[mode]
        if (mode !in UNLOCKED_MODES || expected == null) {
            return CommandOutcome.Refused(
                description,
                "${mode.name.lowercase().replace('_', ' ')} is locked in this app. Nothing was sent.",
            )
        }
        return sendVerified(
            description = description,
            satisfied = { it.mode == expected },
            build = { Encode.setMode(mode) },
        )
    }

    /**
     * `03 <temp>`, bounded by the range the bed reports for its current mode. Never clamps.
     * Refused on a heating bed unless [heatConfirmed].
     */
    suspend fun setTemperature(celsius: Double, heatConfirmed: Boolean = false): CommandOutcome {
        val snapped = try {
            Encode.snapTargetC(celsius)
        } catch (e: CommandEncodingException) {
            return CommandOutcome.Refused("target", e.message ?: "invalid target")
        }
        return sendVerified(
            description = "target -> $snapped C",
            // In standby the target byte is a memory of a mode, not a running setting.
            satisfied = { it.power == Power.ON && it.targetTempC == snapped },
            build = { state ->
                val running = requireRunning(state, "target")
                requireHeatConfirmed(running, "target", heatConfirmed)
                Encode.setTemperature(snapped, running.minTargetC, running.maxTargetC)
            },
        )
    }

    /** `07 <step>`. The snapped 5% value is what is sent and what is verified (#23). */
    suspend fun setFanPercent(percent: Int): CommandOutcome {
        val snapped = try {
            Encode.snapFanPercent(percent)
        } catch (e: CommandEncodingException) {
            return CommandOutcome.Refused("fan", e.message ?: "invalid fan speed")
        }
        return sendVerified(
            description = "fan -> $snapped%",
            // In standby the fan byte is a memory, not airflow (RL-013): not a satisfied request.
            satisfied = { it.power == Power.ON && it.fanPercent == snapped },
            build = { state ->
                requireRunning(state, "fan")
                Encode.setFanPercent(snapped)
            },
        )
    }

    /**
     * `02 hh mm`: set the remaining run time, within the maximum the bed reports for its
     * current mode. Confirmed when the bed's countdown reads at or just under the request.
     * Refused on a heating bed unless [heatConfirmed].
     */
    suspend fun setTimer(hours: Int, minutes: Int, heatConfirmed: Boolean = false): CommandOutcome {
        var baselineChecked = false
        if (hours !in 0..23 || minutes !in 0..59) {
            return CommandOutcome.Refused("timer", "That is not a valid time. Nothing was sent.")
        }
        val requestedS = hours * 3600 + minutes * 60
        val description = "timer -> $hours:${"%02d".format(Locale.ROOT, minutes)}"
        val window = (requestedS - TIMER_CONFIRM_WINDOW_S)..requestedS
        return sendVerified(
            description = description,
            // Only ever evaluated after the write: `build` below refuses any baseline from
            // which the bed's own countdown could drift into this window unaided.
            satisfied = { it.power == Power.ON && it.timeRemainingS in window && baselineChecked },
            build = { state ->
                val running = requireRunning(state, "timer")
                requireHeatConfirmed(running, "timer", heatConfirmed)
                if (requestedS < 60) throw RefusedException("A timer needs at least one minute.")
                val remaining = running.timeRemainingS
                    ?: throw RefusedException(
                        "The bed did not report its countdown, so the app could not tell whether " +
                            "it obeyed. Nothing was sent.",
                    )
                if (kotlin.math.abs(remaining - requestedS) <= TIMER_AMBIGUOUS_S) {
                    throw RefusedException(
                        "The bed's countdown is already within a minute of that, so the app could " +
                            "not tell whether the bed obeyed. Nothing was sent.",
                    )
                }
                baselineChecked = true
                val max = running.maxRuntimeS
                if (max == null || max <= 0) {
                    throw RefusedException("The bed did not report a maximum run time for this mode.")
                }
                Encode.setTimer(hours, minutes, max)
            },
        )
    }

    companion object {
        /**
         * Mode operands this class may send. Turbo is the device's most aggressive setting and
         * nothing needs it; extended heat's status value has never been observed, so its result
         * could not be verified even if it worked (docs/SAFETY.md).
         */
        val UNLOCKED_MODES: Set<CommandMode> =
            setOf(CommandMode.OFF, CommandMode.COOL, CommandMode.HEAT, CommandMode.DRY)

        /** Modes in which a target or timer change needs the heat confirmation. */
        private val HEATING = setOf(StatusMode.HEAT, StatusMode.TURBO)

        /** Which status mode a command mode should produce: different enums (RL-014). */
        private val EXPECTED_STATUS = mapOf(
            CommandMode.COOL to StatusMode.COOL,
            CommandMode.HEAT to StatusMode.HEAT,
            CommandMode.DRY to StatusMode.DRY,
        )

        /** A baseline older than this is not a baseline. The bed reports about 4 times a second. */
        const val BASELINE_MAX_AGE_MS = 5_000L

        /** How long OFF waits for a baseline before sending without one. */
        const val OFF_BASELINE_WAIT_MS = 1_500L

        /** OFF is only skipped as "already off" on a reading this recent; otherwise it is sent. */
        const val OFF_BASELINE_MAX_AGE_MS = 2_000L

        /**
         * Longer than any transport's own operation timeout; a backstop, not the first line.
         * It bounds how long OFF waits for a write already being handed over only for a
         * transport whose write can be cancelled. The Android transport's operations are not
         * cancellable once started and queue behind one another (5 s each at most), so there
         * OFF can wait about 10 s: a status read ahead of the write, then the write (ADR-0008).
         */
        const val WRITE_TIMEOUT_MS = 8_000L

        /** The countdown runs while we wait for confirmation; allow for it. */
        const val TIMER_CONFIRM_WINDOW_S = 20

        /**
         * A timer this close to the bed's current countdown is refused: the countdown alone
         * could reach the confirmation window, and an ignored write would look obeyed.
         */
        const val TIMER_AMBIGUOUS_S = 60

        /**
         * How long an unconfirmed write keeps later readings from counting as a baseline for a
         * command other than OFF. OFF itself never skips a write after one (B1).
         */
        const val UNSETTLED_MS = 30_000L

        /** After an unconfirmed write, a baseline must be at least this much newer than it. */
        const val POST_WRITE_QUIET_MS = 2_000L
    }
}
