package com.blamechris.bedjetlocal.control

import com.blamechris.bedjetlocal.device.BedJetState
import com.blamechris.bedjetlocal.protocol.CommandMode
import com.blamechris.bedjetlocal.service.CommandOutcome
import com.blamechris.bedjetlocal.service.Commander
import com.blamechris.bedjetlocal.service.StatusReader
import com.blamechris.bedjetlocal.service.WriteGate
import com.blamechris.bedjetlocal.transport.Transport
import com.blamechris.bedjetlocal.transport.TransportException
import com.blamechris.bedjetlocal.transport.releaseLinkLost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import com.blamechris.bedjetlocal.protocol.StatusMode
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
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
    /** While [LinkState.UNREACHABLE]: what the radio itself said went wrong, if it said. */
    val linkDetail: String? = null,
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
    /** Called after [forgetDevice] has forgotten the unit: the pairing side resets itself. */
    var onForgotten: (() -> Unit)? = null

    private class Session(val address: String, val reader: StatusReader, val commander: Commander)

    private val _snapshot = MutableStateFlow(
        BedSnapshot(link = if (ownership.registeredAddress() == null) LinkState.NOT_PAIRED else LinkState.IDLE),
    )
    val snapshot: StateFlow<BedSnapshot> = _snapshot

    private val session = MutableStateFlow<Session?>(null)

    /**
     * One command write at a time, and the last write the bed has not confirmed. Shared by
     * every session's commander, so neither resets when the link is reopened.
     */
    private val writeGate = WriteGate()

    /** The unit the snapshot's reading came from, so a different unit's reading is not shown. */
    private var readingFrom: String? = null
    private val retryNow = Channel<Unit>(Channel.CONFLATED)
    private var linkJob: Job? = null

    /** The most recent link loop, running or still releasing the link after being cancelled. */
    private var lastLoop: Job? = null

    /**
     * Start a link loop once the previous one is completely gone. A cancelled loop still has
     * its release to do (give up its own link-lost handler, disconnect); a new loop that
     * started before that finished would have its link closed under it by that disconnect.
     */
    private fun launchLoop(): Job {
        val previous = lastLoop
        return scope.launch {
            // Not cancellable: a loop that gave up waiting here would end at once, and the
            // loop after it would then start while the one before is still releasing.
            withContext(NonCancellable) { previous?.cancelAndJoin() }
            currentCoroutineContext().ensureActive()
            linkLoop()
        }.also { lastLoop = it }
    }
    private var commandJob: Job? = null
    private var commandIsOff = false

    /** Whether the app is on screen, i.e. whether the link is wanted beyond one OFF. */
    private var foreground = false

    /** The app came on screen: connect to the registered unit and keep trying while visible. */
    fun start() {
        foreground = true
        ensureLink()
    }

    private fun ensureLink() {
        if (linkJob?.isActive == true) return
        val address = ownership.registeredAddress()
        if (address == null) {
            _snapshot.update { it.copy(link = LinkState.NOT_PAIRED, linkMessage = null) }
            return
        }
        linkJob = launchLoop()
    }

    /**
     * The app left the screen: release the bed's one Bluetooth slot so the BedJet app or the
     * Mac can use it. This does not switch the bed off; it carries on in its current mode.
     */
    suspend fun stop() {
        foreground = false
        // An OFF already under way is allowed to finish (it is bounded by its own timeouts):
        // pressing OFF and then locking the phone must not lose the OFF.
        if (commandIsOff) commandJob?.join() else commandJob?.cancelAndJoin()
        if (foreground) return // the app came back while OFF was finishing
        releaseLink()
        // An OFF pressed during the release owns the progress line now.
        if (commandJob?.isActive != true) _snapshot.update { it.copy(inProgress = null) }
    }

    private suspend fun releaseLink() {
        // Cleared before the join, so a start() during the join launches a loop this
        // function does not then orphan.
        val loop = linkJob
        linkJob = null
        loop?.cancelAndJoin()
        if (linkJob == null) {
            _snapshot.update {
                it.copy(
                    link = if (ownership.registeredAddress() == null) LinkState.NOT_PAIRED else LinkState.IDLE,
                    linkMessage = null,
                )
            }
        }
    }

    /** Forget the registered unit. Disconnects first. */
    suspend fun forgetDevice() {
        stop()
        ownership.forget()
        readingFrom = null
        _snapshot.value = BedSnapshot(link = LinkState.NOT_PAIRED)
        onForgotten?.invoke()
    }

    private suspend fun linkLoop() {
        var backoffMs = FIRST_RETRY_MS
        var message: String? = null
        while (true) {
            // Ownership is read before every connection, never remembered across attempts: if
            // the registered unit was forgotten or replaced, the old address is not retried.
            val address = ownership.registeredAddress()
            if (address == null) {
                _snapshot.value = BedSnapshot(link = LinkState.NOT_PAIRED)
                return
            }
            if (readingFrom != null && !address.equals(readingFrom, ignoreCase = true)) {
                // The registration changed: the last reading is another unit's. Not shown.
                readingFrom = null
                _snapshot.update { it.copy(reading = null, readingAtMs = null) }
            }
            _snapshot.update { it.copy(link = LinkState.CONNECTING, linkMessage = message) }
            val lost = CompletableDeferred<Unit>()
            // Kept as one value: it is released by identity (releaseLinkLost), so the same
            // reference must be set and released.
            val onLost: () -> Unit = { lost.complete(Unit) }
            val reader = StatusReader(transport, scope, nowMs)
            try {
                transport.onLinkLost = onLost
                withTimeout(CONNECT_TIMEOUT_MS) { transport.connect(address) }
                reader.start()
            } catch (e: Exception) {
                if (e is CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) {
                    release(reader, onLost)
                    throw e
                }
                release(reader, onLost)
                _snapshot.update {
                    it.copy(
                        link = LinkState.UNREACHABLE,
                        linkMessage = UNREACHABLE_MESSAGE,
                        linkDetail = (e as? TransportException)?.message,
                    )
                }
                withTimeoutOrNull(backoffMs) { retryNow.receive() }
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_RETRY_MS)
                message = null
                continue
            }
            backoffMs = FIRST_RETRY_MS
            _snapshot.update { it.copy(link = LinkState.CONNECTED, linkMessage = null) }
            val commander = Commander(transport, reader.readings, address, nowMs, gate = writeGate)
            session.value = Session(address, reader, commander)
            val forward = scope.launch {
                reader.readings.filterNotNull().collect { reading ->
                    readingFrom = address
                    _snapshot.update { it.copy(reading = reading.state, readingAtMs = reading.atMs) }
                }
            }
            message = "The link to the bed dropped. Reconnecting. The bed carries on in whatever " +
                "mode it was in."
            try {
                lost.await()
                _snapshot.update { it.copy(link = LinkState.CONNECTING, linkMessage = message) }
            } finally {
                // Nothing more is written on this session's readings, even if the transport
                // reconnects to the same unit before a queued command reaches its write.
                commander.retire()
                session.value = null
                forward.cancel()
                release(reader, onLost)
            }
            // A link that drops as soon as it opens must not spin connect/drop at full speed.
            delay(REOPEN_DELAY_MS)
        }
    }

    private suspend fun release(reader: StatusReader, onLost: () -> Unit) = withContext(NonCancellable) {
        // Only this loop's own handler: a handler set since by someone else is not cleared.
        transport.releaseLinkLost(onLost)
        // Bounded: a wedged radio must not make leaving the screen hang.
        try {
            withTimeoutOrNull(RELEASE_TIMEOUT_MS) { reader.stop() }
        } catch (_: Exception) {
        }
        try {
            withTimeoutOrNull(RELEASE_TIMEOUT_MS) { transport.disconnect() }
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
                // Cancelled, not joined: OFF does not wait for the other command to wind down.
                // The commander's write gate makes OFF wait for at most one write already being
                // handed to the radio, never for that command's confirmation window, and a
                // command that has not written yet can no longer write once OFF holds the gate.
                interrupted?.cancel()
                run("off") {
                    val outcome = sendOff()
                    // The interrupted command reports its interruption first, so OFF's result
                    // is the last word on screen. It is past its write by now (OFF waited for
                    // that), so this is short; bounded all the same.
                    withTimeoutOrNull(INTERRUPTED_REPORT_WAIT_MS) { interrupted?.join() }
                    outcome
                }
            }
            return Gate.Started
        }
        val mode = when (command) {
            is BedCommand.Mode -> command.mode
            is BedCommand.RunPreset -> command.preset.mode
            else -> null
        }
        // Before the Busy check: "off" by any spelling interrupts whatever is in flight.
        if (mode == CommandMode.OFF) return request(BedCommand.Off)
        if (commandJob?.isActive == true) return Gate.Busy
        if (mode == CommandMode.HEAT && !confirm.heat) return Gate.NeedsHeatConfirmation
        // A timer or a target sent to a bed that is heating changes how long or how hot it
        // heats (a timer can lift heat's 30 minute default to 12 hours), so it asks as heat
        // does. "Not known to be in another mode" is treated as heating.
        if ((command is BedCommand.Timer || command is BedCommand.Target) && !confirm.heat && mayBeHeating()) {
            return Gate.NeedsHeatConfirmation
        }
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
                val commander = ownedSession()?.commander
                    ?: return@run CommandOutcome.Refused(
                        label(command),
                        "Not connected to the bed. Nothing was sent.",
                    )
                val outcome = when (command) {
                    is BedCommand.Mode -> commander.setMode(command.mode)
                    is BedCommand.Target -> commander.setTemperature(command.celsius, confirm.heat)
                    is BedCommand.Fan -> commander.setFanPercent(command.percent)
                    is BedCommand.Timer -> commander.setTimer(command.hours, command.minutes, confirm.heat)
                    is BedCommand.RunPreset -> runPreset(commander, command.preset, confirm.heat) {
                        // Only the mode step's own confirmation proves the mode command.
                        attendedKey?.let(attended::markConfirmed)
                    }
                    BedCommand.Off -> error("handled above")
                }
                if (attendedKey != null && command !is BedCommand.RunPreset &&
                    outcome is CommandOutcome.Confirmed
                ) {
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
            // If OFF (or leaving the screen) interrupted this while it was finishing, the
            // interrupter owns `inProgress`: report the result, do not clear the progress line.
            val interrupted = !currentCoroutineContext().isActive
            _snapshot.update {
                it.copy(
                    inProgress = if (interrupted) it.inProgress else null,
                    lastOutcome = OutcomeReport(outcome, nowMs()),
                )
            }
        } catch (e: CancellationException) {
            val interrupted = CommandOutcome.Unverified(
                label,
                sentHex = "",
                detail = "Interrupted before the bed confirmed it. It may or may not have been sent.",
            )
            // If this job was cancelled, whoever did it (OFF, or leaving the screen) owns
            // `inProgress` now. If the cancellation came from below instead (a transport that
            // cancels a pending operation when the link dies), nobody else will clear it.
            val cancelledFromOutside = !currentCoroutineContext().isActive
            _snapshot.update {
                it.copy(
                    inProgress = if (cancelledFromOutside) it.inProgress else null,
                    lastOutcome = OutcomeReport(interrupted, nowMs()),
                )
            }
            if (cancelledFromOutside) throw e
        } catch (e: Exception) {
            // Nothing below should throw; if it does, say the honest thing and keep the scope alive.
            val failed = CommandOutcome.Unverified(
                label,
                sentHex = "",
                detail = "Something went wrong (${e.message}). It may or may not have been sent.",
            )
            _snapshot.update { it.copy(inProgress = null, lastOutcome = OutcomeReport(failed, nowMs())) }
        }
    }

    /** OFF connects first if it must, and says plainly when it could not be sent at all. */
    private suspend fun sendOff(): CommandOutcome {
        if (ownership.registeredAddress() == null) {
            return CommandOutcome.Refused("off", "No BedJet is paired with this app. Nothing was sent.")
        }
        if (ownedSession() == null) {
            ensureLink()
            retryNow.trySend(Unit)
        }
        try {
            return sendOffOverLink()
        } finally {
            // The app borrows the link only while on screen. An OFF that outlived the screen
            // gives it back once it is done.
            if (!foreground) withContext(NonCancellable) { releaseLink() }
        }
    }

    /**
     * Send OFF on the live session to the registered unit, waiting up to [OFF_CONNECT_WAIT_MS]
     * for one. A refusal from the commander's OFF always means the link was unusable at the
     * moment of sending, and nothing was sent (a write in flight ahead of OFF can time out and
     * end the link), so OFF tries again on the next session until the time is up. So does an
     * OFF that was sent but went unconfirmed because the link ended under it: OFF is safe to
     * repeat. If time runs out after such a send, the answer stays "unverified", never "NOT
     * sent".
     *
     * Only the waits for a session are timed out, never the send itself: a send cut short
     * after its write could otherwise be reported as "NOT sent".
     */
    private suspend fun sendOffOverLink(): CommandOutcome {
        val deadline = nowMs() + OFF_CONNECT_WAIT_MS
        var tried: Session? = null
        var sentUnconfirmed: CommandOutcome? = null
        while (true) {
            val registered = ownership.registeredAddress()
                ?: return CommandOutcome.Refused("off", "No BedJet is paired with this app. Nothing was sent.")
            val remaining = deadline - nowMs()
            val live = if (remaining <= 0) {
                null
            } else {
                withTimeoutOrNull(remaining) {
                    session.filterNotNull().first {
                        it !== tried && it.address.equals(registered, ignoreCase = true)
                    }
                }
            }
                ?: return sentUnconfirmed ?: CommandOutcome.Refused(
                    "off",
                    "Could not reach the bed, so OFF was NOT sent. If it is running, use the BedJet " +
                        "app or unplug it at the wall.",
                )
            val outcome = live.commander.sendOff()
            val linkEnded = live.commander.isRetired || !transport.isConnected
            when {
                outcome is CommandOutcome.Refused -> Unit
                outcome is CommandOutcome.Unverified && linkEnded -> sentUnconfirmed = outcome
                else -> return outcome
            }
            tried = live
            ensureLink()
        }
    }

    /**
     * The live session, only if it is to the unit registered right now. A session to any other
     * address (the registration changed under it) is dropped and the link restarted.
     */
    private fun ownedSession(): Session? {
        val live = session.value ?: return null
        if (live.address.equals(ownership.registeredAddress(), ignoreCase = true)) return live
        // The registration changed under the session: its reading is another unit's.
        readingFrom = null
        _snapshot.update { it.copy(reading = null, readingAtMs = null) }
        linkJob?.cancel()
        // Off screen nothing may hold the slot on its own. An OFF that needs a link opens one
        // through ensureLink() and gives it back when it is done.
        linkJob = if (foreground) launchLoop() else null
        return null
    }

    /**
     * Mode, then target, then fan: each confirmed by the bed before the next is sent, and the
     * target checked against the bounds of the mode the bed is then actually in. Stops at the
     * first step the bed does not confirm.
     */
    private suspend fun runPreset(
        commander: Commander,
        preset: Preset,
        heatConfirmed: Boolean,
        onModeConfirmed: () -> Unit,
    ): CommandOutcome {
        val name = "preset ${preset.name}"
        val steps = buildList<suspend () -> CommandOutcome> {
            add { commander.setMode(preset.mode).also { if (it is CommandOutcome.Confirmed) onModeConfirmed() } }
            preset.targetC?.let { c -> add { commander.setTemperature(c, heatConfirmed) } }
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
                is CommandOutcome.Refused -> return if (sent.isEmpty()) {
                    CommandOutcome.Refused(name, "Stopped at '${outcome.description}': ${outcome.reason}")
                } else {
                    // Earlier steps changed the bed. This is not "nothing was sent".
                    CommandOutcome.Partial(
                        name,
                        sent.joinToString(", "),
                        // The step's own "nothing was sent" is true of that step only.
                        "Stopped at '${outcome.description}': " +
                            outcome.reason.replace("Nothing was sent.", "").trim() +
                            " That step and the ones after it were not sent.",
                    )
                }
                is CommandOutcome.Partial -> error("a single step is never partial")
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

    private fun mayBeHeating(): Boolean {
        val now = _snapshot.value
        val mode = now.reading?.mode
        if (now.isStale(nowMs())) return true
        return mode == null || mode == StatusMode.HEAT || mode == StatusMode.TURBO
    }

    companion object {
        const val KEY_DRY = "dry"
        const val KEY_TIMER = "timer"
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val FIRST_RETRY_MS = 2_000L
        const val MAX_RETRY_MS = 15_000L
        const val OFF_CONNECT_WAIT_MS = 20_000L
        const val REOPEN_DELAY_MS = 1_000L
        const val RELEASE_TIMEOUT_MS = 5_000L

        /** How long OFF waits for the command it interrupted to report, before its own result. */
        const val INTERRUPTED_REPORT_WAIT_MS = 2_000L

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
