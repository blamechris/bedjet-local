package com.blamechris.bedjetlocal.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.blamechris.bedjetlocal.control.BedCommand
import com.blamechris.bedjetlocal.control.BedSnapshot
import com.blamechris.bedjetlocal.control.Confirmations
import com.blamechris.bedjetlocal.control.Gate
import com.blamechris.bedjetlocal.control.LinkState
import com.blamechris.bedjetlocal.control.OutcomeReport
import com.blamechris.bedjetlocal.control.Preset
import com.blamechris.bedjetlocal.device.Power
import com.blamechris.bedjetlocal.protocol.CommandMode
import com.blamechris.bedjetlocal.protocol.StatusMode
import kotlin.math.roundToInt

/** A request that is waiting for the person to say yes, drawn inline (never as a dialog). */
private data class Pending(
    val command: BedCommand,
    val confirm: Confirmations,
    val attendedKey: String?,
    /** The last result on screen when the question was asked. */
    val askedAfter: OutcomeReport?,
    /** When the question was asked, on the graph's clock. It lapses [CONFIRM_LIMIT_MS] later. */
    val askedAtMs: Long,
) {
    fun lapsed(nowMs: Long): Boolean = nowMs - askedAtMs >= CONFIRM_LIMIT_MS

    /** False for a timer or target change on a bed that is (or may be) already heating. */
    val startsHeat: Boolean get() = command is BedCommand.Mode || command is BedCommand.RunPreset
}

private val BUILT_IN_PRESETS = listOf(
    Preset("Cool down", CommandMode.COOL, 20.0, 60),
    Preset("Gentle cool", CommandMode.COOL, 24.0, 25),
    Preset("Warm up", CommandMode.HEAT, 32.0, 50),
)

@Composable
fun ControlScreen(graph: AppGraph, snap: BedSnapshot, now: Long, scroll: ScrollState, onSettings: () -> Unit) {
    var pending by remember { mutableStateOf<Pending?>(null) }
    var busy by remember { mutableStateOf(false) }
    val reading = snap.reading
    val stale = snap.isStale(now)
    // Everything except OFF waits for a live link and a fresh reading: a control never acts
    // on a value the bed reported a while ago.
    val controlsEnabled = snap.inProgress == null && snap.link == LinkState.CONNECTED && !stale

    // A question is only good for the moment it was asked in. Anything that changes what the
    // bed is doing (a command starting, OFF included, or the link going) withdraws it, and so
    // does time: a "yes" given minutes later answers a question about a bed that may since
    // have changed, so an unanswered question lapses after CONFIRM_LIMIT_MS.
    LaunchedEffect(snap.inProgress, snap.link, snap.lastOutcome, stale, now) {
        val asked = pending ?: return@LaunchedEffect
        if (snap.inProgress != null || snap.link != LinkState.CONNECTED || stale ||
            snap.lastOutcome !== asked.askedAfter || asked.lapsed(now)
        ) {
            pending = null
        }
    }
    // The question is drawn at the top; bring it into view.
    LaunchedEffect(pending) { if (pending != null) scroll.scrollTo(0) }

    fun fire(command: BedCommand, confirm: Confirmations = Confirmations()) {
        busy = false
        when (val gate = graph.controller.request(command, confirm)) {
            Gate.Started -> pending = null
            Gate.NeedsHeatConfirmation ->
                pending = Pending(command, confirm, null, snap.lastOutcome, graph.nowMs())
            is Gate.NeedsAttendedConfirmation ->
                pending = Pending(command, confirm, gate.what, snap.lastOutcome, graph.nowMs())
            Gate.Busy -> {
                busy = true
                pending = null
            }
        }
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("BedJet", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
        TextButton(onClick = onSettings, modifier = Modifier.heightIn(min = 48.dp)) { Text("Settings") }
    }

    LinkBanner(graph, snap)
    StatusCard(snap, now)
    CommandFeedback(snap, now)

    if (busy && snap.inProgress != null) Text(BUSY_NOTE, color = MaterialTheme.colorScheme.onSurfaceVariant)

    pending?.let { p ->
        // The ticker that withdraws a lapsed question runs about once a second, so a tap can
        // land just after the limit and before the card is gone. Such a tap withdraws it too.
        fun answer(confirmed: Confirmations) {
            if (p.lapsed(graph.nowMs())) pending = null else fire(p.command, confirmed)
        }
        if (p.attendedKey == null) {
            ConfirmCard(
                tag = "heat-confirm",
                text = "${describeCommand(p.command)}\n\n" +
                    if (p.startsHeat) HEAT_CONFIRM_TEXT else HEAT_CHANGE_CONFIRM_TEXT,
                yes = if (p.startsHeat) "Start heat" else "Yes, send it",
                onYes = { answer(p.confirm.copy(heat = true)) },
                onCancel = { pending = null },
            )
        } else {
            ConfirmCard(
                tag = "attended-confirm",
                text = "${describeCommand(p.command)}\n\n${attendedConfirmTextFor(p.attendedKey)}",
                yes = "I am at the bed, send it",
                onYes = { answer(p.confirm.copy(attended = true)) },
                onCancel = { pending = null },
            )
        }
    }

    // Mode. The highlighted button is the bed's own reported mode, never the last tap.
    Text("Mode", style = MaterialTheme.typography.titleMedium)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ModeButton("Cool", "mode-cool", !stale && reading?.mode == StatusMode.COOL, controlsEnabled, Modifier.weight(1f)) {
            fire(BedCommand.Mode(CommandMode.COOL))
        }
        ModeButton("Heat", "mode-heat", !stale && reading?.mode == StatusMode.HEAT, controlsEnabled, Modifier.weight(1f)) {
            fire(BedCommand.Mode(CommandMode.HEAT))
        }
        ModeButton("Dry", "mode-dry", !stale && reading?.mode == StatusMode.DRY, controlsEnabled, Modifier.weight(1f)) {
            fire(BedCommand.Mode(CommandMode.DRY))
        }
    }

    // Target.
    Text("Target temperature", style = MaterialTheme.typography.titleMedium)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StepButton("−", "Lower target", controlsEnabled && canStepTarget(reading, -0.5)) {
            reading?.targetTempC?.let { fire(BedCommand.Target(it - 0.5)) }
        }
        Text(
            fmtTemp(reading?.targetTempC),
            modifier = Modifier.weight(1f).alpha(if (stale) 0.5f else 1f),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.titleMedium,
        )
        StepButton("+", "Raise target", controlsEnabled && canStepTarget(reading, 0.5)) {
            reading?.targetTempC?.let { fire(BedCommand.Target(it + 0.5)) }
        }
    }
    rangeText(reading)?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp) }

    // Fan. Sent on release only; the thumb returns to the bed's reported value afterwards.
    Text("Fan", style = MaterialTheme.typography.titleMedium)
    FanSlider(reading?.fanPercent, controlsEnabled && reading?.power == Power.ON, snap) { percent ->
        val gate = graph.controller.request(BedCommand.Fan(percent))
        busy = gate == Gate.Busy
        gate == Gate.Started
    }

    // Timer.
    Text("Timer", style = MaterialTheme.typography.titleMedium)
    TimerControls(snap, controlsEnabled) { h, m -> fire(BedCommand.Timer(h, m)) }

    // Presets.
    Text("Presets", style = MaterialTheme.typography.titleMedium)
    BUILT_IN_PRESETS.forEach { preset ->
        OutlinedButton(
            onClick = { fire(BedCommand.RunPreset(preset)) },
            enabled = controlsEnabled,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text(describePreset(preset))
        }
    }

    Text(RELEASE_NOTE, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
}

@Composable
fun LinkBanner(graph: AppGraph, snap: BedSnapshot) {
    val text = linkBannerText(snap) ?: return
    val context = LocalContext.current
    Card(
        Modifier.fillMaxWidth().testTag("link-banner"),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF4A3B12), contentColor = Color(0xFFFFE9A8)),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text)
            if (snap.link == LinkState.UNREACHABLE) {
                snap.linkDetail?.let { Text("What the phone's Bluetooth said: $it", fontSize = 13.sp) }
                val address = graph.settings.daemonAddress?.takeIf { isValidDaemonAddress(it) }
                if (address != null) {
                    OutlinedButton(
                        onClick = {
                            // The browser makes the request; this app opens no socket.
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://$address/")))
                            } catch (_: ActivityNotFoundException) {
                            }
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("Open the Mac daemon's page to hand the bed back") }
                } else {
                    Text(NO_DAEMON_HINT)
                }
            }
        }
    }
}

@Composable
fun StatusCard(snap: BedSnapshot, now: Long) {
    val reading = snap.reading
    val stale = snap.isStale(now)
    Card(Modifier.fillMaxWidth().testTag("status-card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            staleText(snap, now)?.let {
                Text(
                    it,
                    modifier = Modifier.testTag("stale-badge"),
                    color = Color(0xFFFFD54F),
                    fontWeight = FontWeight.Bold,
                )
            }
            Text("Link: ${linkLabel(snap.link)}", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.alpha(if (stale) 0.5f else 1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Bed: ${powerText(reading, stale)}", style = MaterialTheme.typography.titleMedium)
                if (reading != null) {
                    Text("Target: ${fmtTemp(reading.targetTempC)}")
                    Text("Air from the bed: ${fmtTemp(reading.actualTempC)}")
                    Text("Fan: ${fanText(reading)}")
                    Text("Time remaining: ${fmtDuration(reading.timeRemainingS)}")
                    if (reading.anomalies.isNotEmpty()) {
                        Text(
                            "The bed reported something unexpected (${reading.anomalies.size}).",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/** The in-flight line and the last result. Nothing here is drawn as done unless the bed said so. */
@Composable
fun CommandFeedback(snap: BedSnapshot, now: Long) {
    snap.inProgress?.let {
        Text(
            "$PROGRESS_TEXT ($it)",
            modifier = Modifier.fillMaxWidth().testTag("progress-line"),
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    val report = snap.lastOutcome ?: return
    val view = outcomeView(report.outcome)
    val (container, content) = when (view.kind) {
        OutcomeKind.CONFIRMED -> Color(0xFF1B4332) to Color(0xFFD8F3DC)
        OutcomeKind.ALREADY_SO -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
        OutcomeKind.REFUSED -> Color(0xFF4A3B12) to Color(0xFFFFE9A8)
        OutcomeKind.PARTIAL -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        OutcomeKind.UNVERIFIED -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
    }
    val strong = view.kind == OutcomeKind.UNVERIFIED || view.kind == OutcomeKind.PARTIAL
    Card(
        Modifier.fillMaxWidth().testTag("outcome-card"),
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
        border = if (strong) BorderStroke(2.dp, MaterialTheme.colorScheme.error) else null,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(view.headline, fontWeight = if (strong) FontWeight.Bold else FontWeight.Medium)
            val age = ((now - report.atMs) / 1000).coerceAtLeast(0)
            Text("${view.detail.orEmpty()} · $age s ago", fontSize = 12.sp)
        }
    }
}

@Composable
private fun ConfirmCard(tag: String, text: String, yes: String, onYes: () -> Unit, onCancel: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().testTag(tag),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF4A3B12), contentColor = Color(0xFFFFE9A8)),
        border = BorderStroke(2.dp, Color(0xFFFFD54F)),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text)
            Text(CONFIRM_LAPSE_NOTE, fontSize = 13.sp)
            Button(onClick = onYes, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(yes) }
            OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Cancel") }
        }
    }
}

@Composable
private fun ModeButton(label: String, tag: String, active: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val m = modifier.heightIn(min = 56.dp).testTag(tag).semantics { selected = active }
    if (active) {
        Button(onClick = onClick, enabled = enabled, modifier = m) { Text(label) }
    } else {
        OutlinedButton(onClick = onClick, enabled = enabled, modifier = m) { Text(label) }
    }
}

@Composable
private fun StepButton(symbol: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.widthIn(min = 56.dp).heightIn(min = 56.dp).semantics { contentDescription = description },
    ) { Text(symbol, fontSize = 22.sp) }
}

@Composable
private fun FanSlider(reported: Int?, enabled: Boolean, snap: BedSnapshot, onRelease: (Int) -> Boolean) {
    var drag by remember { mutableStateOf<Float?>(null) }
    // After the bed has answered (or the command ended), the thumb goes back to what it reports.
    LaunchedEffect(snap.inProgress, snap.lastOutcome) { if (snap.inProgress == null) drag = null }
    val shown = drag ?: reported?.toFloat() ?: 5f
    Slider(
        value = shown.coerceIn(5f, 100f),
        onValueChange = { drag = it },
        valueRange = 5f..100f,
        steps = 18,
        enabled = enabled,
        onValueChangeFinished = {
            val v = drag
            if (v != null) {
                val started = onRelease((v / 5f).roundToInt() * 5)
                if (!started) drag = null
            }
        },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    )
}

@Composable
private fun TimerControls(snap: BedSnapshot, enabled: Boolean, onSet: (Int, Int) -> Unit) {
    var hours by rememberSaveable { mutableStateOf(1) }
    var minutes by rememberSaveable { mutableStateOf(0) }
    val reading = snap.reading
    val maxS = reading?.maxRuntimeS ?: 0
    val total = hours * 3600 + minutes * 60
    val running = reading?.power == Power.ON
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StepButton("−", "Fewer hours", enabled && hours > 0) { hours -= 1 }
        Text("$hours h", modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
        StepButton("+", "More hours", enabled && total + 3600 <= maxS) { hours += 1 }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StepButton("−", "Fewer minutes", enabled && minutes >= 5) { minutes -= 5 }
        Text("$minutes min", modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
        StepButton("+", "More minutes", enabled && minutes + 5 <= 55 && total + 300 <= maxS) { minutes += 5 }
    }
    if (maxS > 0) {
        Text(
            "The bed allows up to ${fmtDuration(maxS)} in this mode.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp,
        )
    }
    Button(
        onClick = { onSet(hours, minutes) },
        enabled = enabled && running && total >= 60 && total <= maxS,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) { Text("Set timer") }
}
