package com.blamechris.bedjetlocal.ui

import com.blamechris.bedjetlocal.control.BedCommand
import com.blamechris.bedjetlocal.control.BedSnapshot
import com.blamechris.bedjetlocal.control.Preset
import com.blamechris.bedjetlocal.protocol.CommandMode
import com.blamechris.bedjetlocal.control.LinkState
import com.blamechris.bedjetlocal.device.BedJetState
import com.blamechris.bedjetlocal.device.Power
import com.blamechris.bedjetlocal.protocol.StatusMode
import com.blamechris.bedjetlocal.protocol.cToF
import com.blamechris.bedjetlocal.service.CommandOutcome
import java.util.Locale
import kotlin.math.roundToInt

private val SAYS_NOT_SENT = Regex("nothing was sent|not sent", RegexOption.IGNORE_CASE)

/** How an outcome is drawn. The four kinds are never merged. */
enum class OutcomeKind { CONFIRMED, ALREADY_SO, REFUSED, PARTIAL, UNVERIFIED }

data class OutcomeView(val kind: OutcomeKind, val headline: String, val detail: String?)

fun outcomeView(outcome: CommandOutcome): OutcomeView = when (outcome) {
    is CommandOutcome.Confirmed -> OutcomeView(OutcomeKind.CONFIRMED, "Confirmed by the bed", outcome.description)
    is CommandOutcome.AlreadySo ->
        OutcomeView(OutcomeKind.ALREADY_SO, "The bed already reports this; nothing was sent", outcome.description)
    is CommandOutcome.Refused -> OutcomeView(
        OutcomeKind.REFUSED,
        // Most reasons already say so in their own words; say it once.
        if (SAYS_NOT_SENT.containsMatchIn(outcome.reason)) outcome.reason else "Nothing was sent. ${outcome.reason}",
        outcome.description,
    )
    is CommandOutcome.Partial -> OutcomeView(
        OutcomeKind.PARTIAL,
        "PARTLY DONE. The bed changed, then the rest was not sent. ${outcome.detail} " +
            "Sent and confirmed first: ${outcome.sentHex}. Check the status above. " +
            "If it is running and you want it off, press OFF.",
        outcome.description,
    )
    is CommandOutcome.Unverified -> OutcomeView(
        OutcomeKind.UNVERIFIED,
        "NOT CONFIRMED. ${outcome.detail} " +
            "If it is running and you want it off, press OFF, use the BedJet app, or unplug it at the wall.",
        outcome.description,
    )
}

const val PROGRESS_TEXT = "Sending… waiting for the bed to confirm"
const val BUSY_NOTE = "Still waiting for the bed to confirm the last command."

/** How long a confirmation card waits for an answer before it is withdrawn unanswered. */
const val CONFIRM_LIMIT_MS = 30_000L
const val CONFIRM_LAPSE_NOTE =
    "This question is withdrawn if it is not answered within ${CONFIRM_LIMIT_MS / 1000} s. Nothing is sent."
const val RELEASE_NOTE = "Closing the app releases the bed's Bluetooth connection. It does not switch the bed off."
const val NO_DAEMON_HINT =
    "If the Mac daemon holds the bed, tap your 'BedJet Hand Back' shortcut or set the daemon address in Settings."
const val HEAT_CONFIRM_TEXT =
    "Start heat? The bed will blow warm air. The screen shows the temperature it is aiming for " +
        "once the bed reports it."

fun describePreset(preset: Preset): String {
    val parts = buildList {
        add(preset.mode.name.lowercase())
        preset.targetC?.let { add("${fmtTempF(it)} °F") }
        preset.fanPercent?.let { add("fan $it%") }
    }
    return "${preset.name}: ${parts.joinToString(", ")}"
}

/** What a confirmation card is about to send, in words, so the answer is to this and no other. */
fun describeCommand(command: BedCommand): String = "This will send: " + when (command) {
    BedCommand.Off -> "off"
    is BedCommand.Mode -> "${command.mode.name.lowercase()} mode"
    is BedCommand.Target -> "target ${fmtTemp(command.celsius)}"
    is BedCommand.Fan -> "fan ${command.percent}%"
    is BedCommand.Timer -> "timer ${command.hours} h ${command.minutes} min"
    is BedCommand.RunPreset -> "preset ${describePreset(command.preset)}"
}

/** A timer or a target sent while the bed is heating, or while its mode is not known. */
const val HEAT_CHANGE_CONFIRM_TEXT =
    "The bed is heating, or its mode is not known right now. This changes how hot or how long it " +
        "heats. A timer can extend heat well past its usual 30 minutes. Send it?"

fun attendedWhat(key: String): String = when (key) {
    "dry" -> "dry mode"
    "timer" -> "timer"
    else -> key
}

fun attendedConfirmTextFor(key: String): String =
    "This BedJet has never been seen to obey the ${attendedWhat(key)} command. Only continue if you are " +
        "at the bed and know where its plug is. The app will check the bed's own status afterwards."

/** The text for the stale badge, or null when the reading is fresh. */
fun staleText(s: BedSnapshot, now: Long): String? {
    if (!s.isStale(now)) return null
    val age = s.readingAgeMs(now) ?: return "No reading yet"
    return "STALE: last heard ${(age / 1000).coerceAtLeast(0)} s ago"
}

/** The link banner text, or null while connected. */
fun linkBannerText(s: BedSnapshot): String? = when (s.link) {
    LinkState.CONNECTED, LinkState.NOT_PAIRED -> null
    LinkState.CONNECTING -> s.linkMessage ?: "Connecting…"
    LinkState.UNREACHABLE -> s.linkMessage ?: "Can't reach your BedJet."
    LinkState.IDLE -> s.linkMessage ?: "Not connected. The app connects while it is on screen."
}

fun linkLabel(link: LinkState): String = when (link) {
    LinkState.CONNECTED -> "Connected"
    LinkState.CONNECTING -> "Connecting"
    LinkState.UNREACHABLE -> "Cannot reach the bed"
    LinkState.IDLE -> "Not connected"
    LinkState.NOT_PAIRED -> "No BedJet chosen"
}

private fun modeWord(mode: StatusMode?): String = when (mode) {
    StatusMode.COOL -> "Cool"
    StatusMode.HEAT -> "Heat"
    StatusMode.DRY -> "Dry"
    StatusMode.STANDBY -> "Standby"
    StatusMode.TURBO -> "A mode this app does not control"
    null -> "Unknown"
}

/** What the bed's power is, in words. A stale reading is never described as the present state. */
fun powerText(reading: BedJetState?, stale: Boolean): String {
    if (reading == null) return "Unknown. No reading yet."
    if (reading.power == Power.UNKNOWN) return "Unknown"
    val word = if (reading.power == Power.OFF) "Standby" else "Running: ${modeWord(reading.mode)}"
    return if (stale) "Last reported: $word. Not confirmed now." else word
}

fun fmtTemp(c: Double?): String =
    if (c == null) "unknown" else "${cToF(c).roundToInt()} °F (${String.format(Locale.US, "%.1f", c)} °C)"

fun fmtTempF(c: Double): String = "${cToF(c).roundToInt()}"

fun fmtDuration(totalS: Int?): String {
    if (totalS == null) return "unknown"
    val s = totalS.coerceAtLeast(0)
    return String.format(Locale.US, "%d:%02d:%02d", s / 3600, s % 3600 / 60, s % 60)
}

fun fanText(reading: BedJetState): String {
    val p = reading.fanPercent ?: return "unknown"
    return if (reading.fanIsStale) "$p% (last set)" else "$p%"
}

/** Whether a target step of [delta] stays inside the bounds the bed reported. */
fun canStepTarget(reading: BedJetState?, delta: Double): Boolean {
    if (reading == null || reading.power != Power.ON) return false
    val t = reading.targetTempC ?: return false
    val min = reading.minTargetC ?: return false
    val max = reading.maxTargetC ?: return false
    val next = t + delta
    return next >= min - 1e-9 && next <= max + 1e-9
}

fun rangeText(reading: BedJetState?): String? {
    if (reading == null) return null
    val min = reading.minTargetC ?: return null
    val max = reading.maxTargetC ?: return null
    return "allowed in this mode: ${fmtTempF(min)}–${fmtTempF(max)} °F"
}

private val OCTET = "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)"
private val PORT = "([1-9]\\d{0,3}|[1-5]\\d{4}|6[0-4]\\d{3}|65[0-4]\\d{2}|655[0-2]\\d|6553[0-5])"
private val DAEMON_RE = Regex("^($OCTET\\.){3}$OCTET:$PORT$")

/**
 * Strict IPv4:port on a private or loopback network. Anything else (names, paths, schemes,
 * credentials, a public address typed by mistake) is refused.
 */
fun isValidDaemonAddress(text: String): Boolean {
    if (!DAEMON_RE.matches(text)) return false
    val octets = text.substringBefore(':').split('.').map { it.toInt() }
    return when (octets[0]) {
        10, 127 -> true
        172 -> octets[1] in 16..31
        192 -> octets[1] == 168
        100 -> octets[1] in 64..127 // carrier-grade NAT range, used by Tailscale
        else -> false
    }
}

/** Whole age of a scan row in seconds, and whether it is greyed (not seen for 10 s). */
fun seenSeconds(lastSeenMs: Long, now: Long): Long = ((now - lastSeenMs) / 1000).coerceAtLeast(0)

fun isRowStale(lastSeenMs: Long, now: Long): Boolean = now - lastSeenMs >= 10_000
