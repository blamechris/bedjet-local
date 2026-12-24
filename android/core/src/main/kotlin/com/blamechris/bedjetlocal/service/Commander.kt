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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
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
 * The write path: the only class in `:core` that puts command bytes on the wire. Mirror of
 * `service/commander.py`, with the same loop for every command:
 *
 *     fresh trustworthy baseline -> refuse if already satisfied -> write
 *         -> wait for a later trustworthy packet that shows the change
 *
 * A GATT write that returns cleanly proves only that the radio accepted the bytes (RL-018).
 *
 * Two deliberate differences from Python, both in ADR-0008:
 * - [sendOff] is sent even with no baseline, and reported [CommandOutcome.Unverified] until
 *   the bed confirms. A person pressing OFF is not refused for want of a packet.
 * - [setTimer] exists. `02 hh mm` is upstream-only; the controller makes its first use attended.
 */
class Commander(
    private val transport: Transport,
    private val readings: StateFlow<Reading?>,
    /** The registered unit. A write is refused unless the open link is to exactly this address. */
    private val expectedAddress: String,
    private val nowMs: () -> Long,
    private val settleTimeoutMs: Long = 10_000,
) {
    private val mutex = Mutex()

    /**
     * When this commander last handed bytes to the radio without the bed then confirming them
     * (unverified, or interrupted). Until it settles, a reading may still show the state from
     * before that write, so it cannot prove "already so" and cannot bound the next command.
     */
    private var unconfirmedWriteAtMs: Long? = null

    private fun unsettledSince(): Long? =
        unconfirmedWriteAtMs?.takeIf { nowMs() - it < UNSETTLED_MS }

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

    /**
     * @param build given the baseline state, returns the payload, or throws
     *   [CommandEncodingException] / [RefusedException] to refuse. Runs before anything is sent.
     * @param requireBaseline false only for OFF.
     */
    private suspend fun sendVerified(
        description: String,
        requireBaseline: Boolean = true,
        satisfied: (BedJetState) -> Boolean,
        build: (BedJetState?) -> ByteArray,
    ): CommandOutcome = mutex.withLock {
        if (!transport.isConnected) {
            return CommandOutcome.Refused(description, "Not connected to the bed. Nothing was sent.")
        }
        if (!expectedAddress.equals(transport.connectedAddress, ignoreCase = true)) {
            return CommandOutcome.Refused(
                description,
                "The open connection is not to the paired BedJet. Nothing was sent.",
            )
        }
        val baseline = when {
            requireBaseline -> freshBaseline(settleTimeoutMs, BASELINE_MAX_AGE_MS)
            // OFF right after a write the bed has not confirmed: a "standby" reading may predate
            // that write (heat sent, status not yet showing it). Do not look; send.
            unsettledSince() != null -> null
            else -> freshBaseline(OFF_BASELINE_WAIT_MS, OFF_BASELINE_MAX_AGE_MS)
        }
        if (baseline == null && requireBaseline) {
            return CommandOutcome.Refused(
                description,
                "No status from the bed in ${settleTimeoutMs / 1000} s, so there is nothing to " +
                    "check the command against. Nothing was sent.",
            )
        }
        if (baseline != null && satisfied(baseline.state)) {
            return CommandOutcome.AlreadySo(description)
        }
        val payload = try {
            build(baseline?.state)
        } catch (e: CommandEncodingException) {
            return CommandOutcome.Refused(description, e.message ?: "invalid command")
        } catch (e: RefusedException) {
            return CommandOutcome.Refused(description, e.message ?: "refused")
        }
        val sentHex = payload.toHex()
        val seqAtWrite = readings.value?.seq ?: 0L
        // Checked again right before the write: the baseline wait above can outlast a link.
        if (!transport.isConnected || !expectedAddress.equals(transport.connectedAddress, ignoreCase = true)) {
            return CommandOutcome.Refused(description, "The link dropped. Nothing was sent.")
        }
        // Set before the write and cleared only by a confirmation, so an interrupted command
        // leaves it set.
        unconfirmedWriteAtMs = nowMs()
        try {
            // Not cancellable: once the bytes are handed over, we must know whether the hand-over
            // completed, so that a cancelled command is never mistaken for an unsent one.
            // Bounded all the same: a wedged write must not hold the lock OFF is waiting for.
            withContext(NonCancellable) {
                withTimeout(WRITE_TIMEOUT_MS) { transport.write(Gatt.COMMAND_UUID, payload) }
            }
        } catch (e: TimeoutCancellationException) {
            return CommandOutcome.Unverified(
                description,
                sentHex,
                "The write did not complete within ${WRITE_TIMEOUT_MS / 1000} s. The command may " +
                    "or may not have reached the bed.",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Any failure here, not only a transport one: bytes may already be on the air.
            return CommandOutcome.Unverified(
                description,
                sentHex,
                "The link failed during the write (${e.message}). The command may or may not " +
                    "have reached the bed. Check the bed before deciding anything.",
            )
        }
        val after = withTimeoutOrNull(settleTimeoutMs) {
            readings.filterNotNull().first { it.seq > seqAtWrite && satisfied(it.state) }
        }
        if (after != null) {
            unconfirmedWriteAtMs = null
            return CommandOutcome.Confirmed(description, sentHex, after.state)
        }
        return CommandOutcome.Unverified(
            description,
            sentHex,
            "Sent, but the bed did not confirm within ${settleTimeoutMs / 1000} s. It may or " +
                "may not have obeyed.",
        )
    }

    private class RefusedException(message: String) : Exception(message)

    private fun requireRunning(state: BedJetState?, what: String): BedJetState {
        if (state == null || state.power != Power.ON) {
            throw RefusedException(
                "The bed is not running, so a $what change could not be confirmed. Start a mode first.",
            )
        }
        return state
    }

    /** `01 01`. The one command sent without a baseline; see the class comment. */
    suspend fun sendOff(): CommandOutcome = sendVerified(
        description = "off",
        requireBaseline = false,
        satisfied = { it.mode == StatusMode.STANDBY },
        build = { Encode.turnOff() },
    )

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

    /** `03 <temp>`, bounded by the range the bed reports for its current mode. Never clamps. */
    suspend fun setTemperature(celsius: Double): CommandOutcome {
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
     */
    suspend fun setTimer(hours: Int, minutes: Int): CommandOutcome {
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
                if (requestedS < 60) throw RefusedException("A timer needs at least one minute.")
                val remaining = running.timeRemainingS
                if (remaining == null || kotlin.math.abs(remaining - requestedS) <= TIMER_AMBIGUOUS_S) {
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

        /** Longer than any transport's own operation timeout; a backstop, not the first line. */
        const val WRITE_TIMEOUT_MS = 8_000L

        /** The countdown runs while we wait for confirmation; allow for it. */
        const val TIMER_CONFIRM_WINDOW_S = 20

        /**
         * A timer this close to the bed's current countdown is refused: the countdown alone
         * could reach the confirmation window, and an ignored write would look obeyed.
         */
        const val TIMER_AMBIGUOUS_S = 60

        /** How long an unconfirmed write keeps later readings from counting as "already so". */
        const val UNSETTLED_MS = 30_000L

        /** After an unconfirmed write, a baseline must be at least this much newer than it. */
        const val POST_WRITE_QUIET_MS = 2_000L
    }
}
