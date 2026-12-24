package com.blamechris.bedjetlocal.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.blamechris.bedjetlocal.control.BedCommand
import com.blamechris.bedjetlocal.control.LinkState
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

enum class Screen { CONTROL, SETTINGS }

/** The app's root. The graph changes when the simulator switch is flipped. */
@Composable
fun Root(host: AppHost) {
    val graph by host.graph.collectAsState()
    key(graph) { AppContent(graph, host::setSimulator) }
}

@Composable
fun AppContent(graph: AppGraph, setSimulator: (Boolean) -> Unit) {
    val snap by graph.controller.snapshot.collectAsState()
    val now by graph.clock.collectAsState(initial = graph.nowMs())
    var screen by rememberSaveable { mutableStateOf(Screen.CONTROL) }
    val registered = snap.link != LinkState.NOT_PAIRED

    ReleaseWhenOffScreen(graph)
    BackHandler(enabled = screen == Screen.SETTINGS) { screen = Screen.CONTROL }
    val scroll = rememberScrollState()
    // A request for confirmation, a command in flight and its result are drawn at the top.
    // Bring them into view whenever one changes, wherever the person had scrolled to.
    LaunchedEffect(snap.inProgress, snap.lastOutcome, screen) {
        if (screen == Screen.CONTROL) scroll.scrollTo(0)
    }

    Scaffold(
        topBar = { if (graph.isSimulator) SimulatorBanner() },
        bottomBar = { if (registered) OffBar(graph) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxWidth()
                    .verticalScroll(scroll)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when {
                    screen == Screen.SETTINGS ->
                        SettingsScreen(graph, snap, now, setSimulator) { screen = Screen.CONTROL }
                    !registered -> PairingScreen(graph, now) { screen = Screen.SETTINGS }
                    else -> ControlScreen(graph, snap, now, scroll) { screen = Screen.SETTINGS }
                }
            }
        }
    }
}

/** Connects when on screen; after a grace period off screen, releases the bed's one slot. */
@Composable
private fun ReleaseWhenOffScreen(graph: AppGraph) {
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, graph) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    graph.pendingStop?.cancel()
                    graph.pendingStop = null
                    graph.controller.start()
                }
                Lifecycle.Event.ON_STOP -> {
                    graph.pendingStop?.cancel()
                    // Owned by the graph's scope on purpose: it must outlive this composition.
                    graph.pendingStop = graph.scope.launch {
                        delay(graph.stopGraceMs)
                        // Once the release has begun it runs to the end; coming back then
                        // starts a fresh link after it (the controller waits for the old one).
                        withContext(NonCancellable) {
                            graph.pairing.cancel()
                            graph.controller.stop()
                        }
                    }
                }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
}

/** Whether the screen is at least started; scans only run while it is. */
@Composable
fun rememberStarted(): State<Boolean> {
    val owner = LocalLifecycleOwner.current
    val started = remember { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, _ ->
            started.value = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return started
}

@Composable
private fun SimulatorBanner() {
    Box(
        Modifier
            .fillMaxWidth()
            .background(Color(0xFFB00020))
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("simulator-banner"),
    ) {
        Text(
            "SIMULATOR: no Bluetooth is used. Nothing here reaches a real bed, OFF included. " +
                "A real bed carries on as it was.",
            color = Color.White,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** One tap, every screen, never disabled, never covered: no dialogs exist in this app. */
@Composable
private fun OffBar(graph: AppGraph) {
    Surface(color = MaterialTheme.colorScheme.background, tonalElevation = 3.dp) {
        Box(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                // Above the keyboard too: OFF is never covered.
                .imePadding()
                .padding(12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Button(
                onClick = { graph.controller.request(BedCommand.Off) },
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .testTag("off-button"),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Text("OFF", fontSize = 26.sp, fontWeight = FontWeight.ExtraBold)
            }
        }
    }
}
