package com.blamechris.bedjetlocal.control

import com.blamechris.bedjetlocal.device.BedJetState
import com.blamechris.bedjetlocal.protocol.CommandMode
import com.blamechris.bedjetlocal.service.CommandOutcome
import com.blamechris.bedjetlocal.service.Commander
import com.blamechris.bedjetlocal.service.StatusReader
import com.blamechris.bedjetlocal.transport.Transport
import com.blamechris.bedjetlocal.transport.TransportException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** The radio. Independent of whether the bed is running: never infer one from the other. */
enum class LinkState {
    /** No unit has been registered. Nothing can be connected to or commanded. */
    NOT_PAIRED,

    /** Not trying: the app is not on screen. */
    IDLE,
    CONNECTING,
    CONNECTED,

    /** The last attempt failed; another is scheduled. See [BedSnapshot.linkMessage]. */
    UNREACHABLE,
}

data class OutcomeReport(val outcome: CommandOutcome, val atMs: Long)

/** Everything a screen may show. Immutable; a new one is published on every change. */
data class BedSnapshot(
    val link: LinkState = LinkState.IDLE,
    val linkMessage: String? = null,
    /** The last trustworthy reading, kept (not reinterpreted) when the link drops. */
    val reading: BedJetState? = null,
    val readingAtMs: Long? = null,
    /** What is being sent or awaited right now, or null. Not a result. */
    val inProgress: String? = null,
    val lastOutcome: OutcomeReport? = null,
) {
    fun readingAgeMs(nowMs: Long): Long? = readingAtMs?.let { nowMs - it }

    /**
     * Whether [reading] may be out of date. Stale means "we have not heard from the bed
     * recently". It never means the bed is off.
     */
    fun isStale(nowMs: Long): Boolean {
        val age = readingAgeMs(nowMs) ?: return true
        return link != LinkState.CONNECTED || age > STALE_AFTER_MS
    }

    companion object {
        const val STALE_AFTER_MS = 10_000L
    }
}

/** A named sequence of verified commands: mode, then target, then fan. */
data class Preset(
    val name: String,
    val mode: CommandMode,
    val targetC: Double? = null,
    val fanPercent: Int? = null,
)

sealed interface BedCommand {
    data object Off : BedCommand

    data class Mode(val mode: CommandMode) : BedCommand

    data class Target(val celsius: Double) : BedCommand

    data class Fan(val percent: Int) : BedCommand

    data class Timer(val hours: Int, val minutes: Int) : BedCommand

    data class RunPreset(val preset: Preset) : BedCommand
}

/** What the person has explicitly agreed to for this one request. */
data class Confirmations(val heat: Boolean = false, val attended: Boolean = false)

/** The immediate answer to a request. Only [Started] means anything will be sent. */
sealed interface Gate {
    data object Started : Gate

    /** Heat was asked for and not confirmed. Ask, then repeat with [Confirmations.heat]. */
    data object NeedsHeatConfirmation : Gate

    /**
     * This unit has never been seen to obey this command. Ask the person to be at the bed with
     * the plug located, then repeat with [Confirmations.attended].
     */
    data class NeedsAttendedConfirmation(val what: String) : Gate

    /** Another command is still waiting for the bed. Only OFF may interrupt it. */
    data object Busy : Gate
}

/**
 * The app's one path to the bed: owns the connection to the registered unit while the app is
 * on screen, publishes what is known, and runs commands one at a time.
 *
 * Safety rules enforced here rather than in a screen (ADR-0008 decision 4):
 * - it connects only to the address in [ownership]; with none, it does nothing;
 * - heat needs [Confirmations.heat]; an upstream-only command needs [Confirmations.attended]
 *   until this unit has confirmed it once;
 * - OFF is always accepted, interrupts anything else, and connects first if it must;
 * - nothing is reported as done unless the commander saw the bed's own status confirm it.
 *
 * [scope] must be confined to one thread.
 */
class BedJetController(
    private val transport: Transport,
    private val ownership: OwnershipStore,
    private val attended: AttendedStore,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
) {
    private class Session(val reader: StatusReader, val commander: Commander)

    private val _snapshot = MutableStateFlow(
        BedSnapshot(link = if (ownership.registeredAddress() == null) LinkState.NOT_PAIRED else LinkState.IDLE),
    )
    val snapshot: StateFlow<BedSnapshot> = _snapshot

    private val session = MutableStateFlow<Session?>(null)
    private val retryNow = Channel<Unit>(Channel.CONFLATED)
    private var linkJob: Job? = null
    private var commandJob: Job? = null
    private var commandIsOff = false

    /** The app came on screen: connect to the registered unit and keep trying while visible. */
    fun start() {
        if (linkJob?.isActive == true) return
        val address = ownership.registeredAddress()
        if (address == null) {
            _snapshot.update { it.copy(link = LinkState.NOT_PAIRED, linkMessage = null) }
            return
        }
        linkJob = scope.launch { linkLoop(address) }
    }

    /**
     * The app left the screen: release the bed's one Bluetooth slot so the BedJet app or the
     * Mac can use it. This does not switch the bed off; it carries on in its current mode.
     */
    suspend fun stop() {
        commandJob?.cancelAndJoin()
        linkJob?.cancelAndJoin()
        linkJob = null
        _snapshot.update {
            it.copy(
                inProgress = null,
                link = if (ownership.registeredAddress() == null) LinkState.NOT_PAIRED else LinkState.IDLE,
                linkMessage = null,
            )
        }
    }

    /** Forget the registered unit. Disconnects first. */
    suspend fun forgetDevice() {
        stop()
        ownership.forget()
        _snapshot.value = BedSnapshot(link = LinkState.NOT_PAIRED)
    }

    private suspend fun linkLoop(address: String) {
        var backoffMs = FIRST_RETRY_MS
        var message: String? = null
        while (true) {
            _snapshot.update { it.copy(link = LinkState.CONNECTING, linkMessage = message) }
            val lost = CompletableDeferred<Unit>()
            val reader = StatusReader(transport, scope, nowMs)
            try {
                transport.onLinkLost = { lost.complete(Unit) }
                withTimeout(CONNECT_TIMEOUT_MS) { transport.connect(address) }
                reader.start()
            } catch (e: Exception) {
                if (e is CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) {
                    release(reader)
                    throw e
                }
                release(reader)
                _snapshot.update {
                    it.copy(link = LinkState.UNREACHABLE, linkMessage = UNREACHABLE_MESSAGE)
                }
                withTimeoutOrNull(backoffMs) { retryNow.receive() }
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_RETRY_MS)
                message = null
                continue
            }
            backoffMs = FIRST_RETRY_MS
            _snapshot.update { it.copy(link = LinkState.CONNECTED, linkMessage = null) }
            session.value = Session(reader, Commander(transport, reader.readings, nowMs))
            val forward = scope.launch {
                reader.readings.filterNotNull().collect { reading ->
                    _snapshot.update { it.copy(reading = reading.state, readingAtMs = reading.atMs) }
                }
            }
            try {
                lost.await()
            } finally {
                session.value = null
                forward.cancel()
                release(reader)
            }
            message = "The link to the bed dropped. Reconnecting. The bed carries on in whatever " +
                "mode it was in."
        }
    }

    private suspend fun release(reader: StatusReader) = withContext(NonCancellable) {
        transport.onLinkLost = null
        try {
            reader.stop()
        } catch (_: Exception) {
        }
        try {
            transport.disconnect()
        } catch (_: Exception) {
        }
    }

    /**
     * Ask for [command]. The answer is immediate; the result arrives in
     * [BedSnapshot.lastOutcome] once the bed has confirmed it, or has not.
     */
    fun request(command: BedCommand, confirm: Confirmations = Confirmations()): Gate {
        if (command is BedCommand.Off) {
            if (commandJob?.isActive == true && commandIsOff) return Gate.Started
            val interrupted = commandJob
            commandIsOff = true
            commandJob = scope.launch {
                // Say "off" is in progress before the other command reports its interruption,
                // so no screen ever shows a gap in which nothing appears to be happening.
                _snapshot.update { it.copy(inProgress = "off") }
                interrupted?.cancelAndJoin()
                run("off") { sendOff() }
            }
            return Gate.Started
        }
        if (commandJob?.isActive == true) return Gate.Busy

        val mode = when (command) {
            is BedCommand.Mode -> command.mode
            is BedCommand.RunPreset -> command.preset.mode
            else -> null
        }
        if (mode == CommandMode.OFF) return request(BedCommand.Off)
        if (mode == CommandMode.HEAT && !confirm.heat) return Gate.NeedsHeatConfirmation
        val attendedKey = when {
            mode == CommandMode.DRY -> KEY_DRY
            command is BedCommand.Timer -> KEY_TIMER
            else -> null
        }
        if (attendedKey != null && !attended.isConfirmed(attendedKey) && !confirm.attended) {
            return Gate.NeedsAttendedConfirmation(attendedKey)
        }

        commandIsOff = false
        commandJob = scope.launch {
            run(label(command)) {
                val commander = session.value?.commander
                    ?: return@run CommandOutcome.Refused(
                        label(command),
                        "Not connected to the bed. Nothing was sent.",
                    )
                val outcome = when (command) {
                    is BedCommand.Mode -> commander.setMode(command.mode)
                    is BedCommand.Target -> commander.setTemperature(command.celsius)
                    is BedCommand.Fan -> commander.setFanPercent(command.percent)
                    is BedCommand.Timer -> commander.setTimer(command.hours, command.minutes)
                    is BedCommand.RunPreset -> runPreset(commander, command.preset)
                    BedCommand.Off -> error("handled above")
                }
                if (attendedKey != null && outcome is CommandOutcome.Confirmed) {
                    attended.markConfirmed(attendedKey)
                }
                outcome
            }
        }
        return Gate.Started
    }

    private fun label(command: BedCommand): String = when (command) {
        BedCommand.Off -> "off"
        is BedCommand.Mode -> "mode -> ${command.mode.name.lowercase()}"
        is BedCommand.Target -> "target"
        is BedCommand.Fan -> "fan -> ${command.percent}%"
        is BedCommand.Timer -> "timer"
        is BedCommand.RunPreset -> "preset ${command.preset.name}"
    }

    private suspend fun run(label: String, block: suspend () -> CommandOutcome) {
        _snapshot.update { it.copy(inProgress = label) }
        try {
            val outcome = block()
            _snapshot.update { it.copy(inProgress = null, lastOutcome = OutcomeReport(outcome, nowMs())) }
        } catch (e: CancellationException) {
            // Whoever interrupted this (OFF, or leaving the screen) owns `inProgress` now.
            val interrupted = CommandOutcome.Unverified(
                label,
                sentHex = "",
                detail = "Interrupted before the bed confirmed it. It may or may not have been sent.",
            )
            _snapshot.update { it.copy(lastOutcome = OutcomeReport(interrupted, nowMs())) }
            throw e
        }
    }

    /** OFF connects first if it must, and says plainly when it could not be sent at all. */
    private suspend fun sendOff(): CommandOutcome {
        if (ownership.registeredAddress() == null) {
            return CommandOutcome.Refused("off", "No BedJet is paired with this app. Nothing was sent.")
        }
        if (session.value == null) {
            start()
            retryNow.trySend(Unit)
        }
        val live = withTimeoutOrNull(OFF_CONNECT_WAIT_MS) { session.filterNotNull().first() }
            ?: return CommandOutcome.Refused(
                "off",
                "Could not reach the bed, so OFF was NOT sent. If it is running, use the BedJet " +
                    "app or unplug it at the wall.",
            )
        return live.commander.sendOff()
    }

    /**
     * Mode, then target, then fan: each confirmed by the bed before the next is sent, and the
     * target checked against the bounds of the mode the bed is then actually in. Stops at the
     * first step the bed does not confirm.
     */
    private suspend fun runPreset(commander: Commander, preset: Preset): CommandOutcome {
        val name = "preset ${preset.name}"
        val steps = buildList<suspend () -> CommandOutcome> {
            add { commander.setMode(preset.mode) }
            preset.targetC?.let { c -> add { commander.setTemperature(c) } }
            preset.fanPercent?.let { p -> add { commander.setFanPercent(p) } }
        }
        val sent = mutableListOf<String>()
        var last: BedJetState? = null
        for (step in steps) {
            when (val outcome = step()) {
                is CommandOutcome.Confirmed -> {
                    sent += outcome.sentHex
                    last = outcome.after
                }
                is CommandOutcome.AlreadySo -> Unit
                is CommandOutcome.Refused -> return CommandOutcome.Refused(
                    name,
                    "Stopped at '${outcome.description}': ${outcome.reason}" + alreadySent(sent),
                )
                is CommandOutcome.Unverified -> return CommandOutcome.Unverified(
                    name,
                    (sent + outcome.sentHex).joinToString(", "),
                    "Stopped at '${outcome.description}': ${outcome.detail}",
                )
            }
        }
        return if (last == null) {
            CommandOutcome.AlreadySo(name)
        } else {
            CommandOutcome.Confirmed(name, sent.joinToString(", "), last)
        }
    }

    private fun alreadySent(sent: List<String>): String =
        if (sent.isEmpty()) "" else " Earlier steps were sent and confirmed (${sent.joinToString(", ")})."

    companion object {
        const val KEY_DRY = "dry"
        const val KEY_TIMER = "timer"
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val FIRST_RETRY_MS = 2_000L
        const val MAX_RETRY_MS = 15_000L
        const val OFF_CONNECT_WAIT_MS = 20_000L

        /**
         * Android cannot yet tell "another client holds the slot" from "not there" (RL-009 is
         * open), so the message names both and does not guess.
         */
        const val UNREACHABLE_MESSAGE =
            "Can't reach your BedJet. Either something else is connected to it (the Mac daemon " +
                "or the BedJet app: it accepts one connection at a time), or it is unplugged or " +
                "out of range."
    }
}
