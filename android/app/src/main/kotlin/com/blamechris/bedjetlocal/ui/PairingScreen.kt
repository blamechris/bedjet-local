package com.blamechris.bedjetlocal.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.blamechris.bedjetlocal.control.Candidate
import com.blamechris.bedjetlocal.control.PairingState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val SCAN_PERMISSIONS = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)

@Composable
fun PairingScreen(graph: AppGraph, now: Long, onSettings: () -> Unit) {
    val state by graph.pairing.state.collectAsState()
    val started by rememberStarted()
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(SCAN_PERMISSIONS.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED })
    }
    var denied by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        granted = SCAN_PERMISSIONS.all { result[it] == true }
        denied = !granted
    }
    // The permission may have been granted in system settings while the app was away.
    LaunchedEffect(started) {
        if (started && !granted) {
            granted = SCAN_PERMISSIONS.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
        }
    }
    val rows = remember(graph) { mutableStateListOf<Candidate>() }
    var scanError by remember { mutableStateOf<String?>(null) }
    var scanAttempt by remember { mutableStateOf(0) }

    // The scan runs only while the list is on screen and idle: not while inspecting, not off screen.
    val scanning = granted && started && state is PairingState.Idle
    LaunchedEffect(scanning, graph, scanAttempt) {
        if (!scanning) return@LaunchedEffect
        scanError = null
        try {
            graph.scanner.scan().collect { c ->
                val i = rows.indexOfFirst { it.address == c.address }
                if (i < 0) rows.add(c) else rows[i] = c // first-seen order, never sorted
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            scanError = e.message ?: "The scan stopped."
        }
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Choose your BedJet", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
        TextButton(onClick = onSettings, modifier = Modifier.heightIn(min = 48.dp)) { Text("Settings") }
    }

    when (val s = state) {
        is PairingState.Idle -> {
            Text("1. Close the BedJet app on this phone.")
            Text("2. Unplug YOUR BedJet and watch which row stops being seen, then plug it back in.")
            Text("3. Pick it and check that what it reports matches your bed.")
            if (!granted) {
                Text(
                    if (denied) {
                        "Without Nearby devices permission the app cannot look for your BedJet. " +
                            "Nothing is scanned until you allow it."
                    } else {
                        "The app needs the Nearby devices permission to look for your BedJet."
                    },
                )
                Button(
                    onClick = { launcher.launch(SCAN_PERMISSIONS) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(if (denied) "Try again" else "Allow") }
                if (denied) {
                    // After "Don't ask again" the request above shows nothing; this always works.
                    OutlinedButton(
                        onClick = {
                            try {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.fromParts("package", context.packageName, null),
                                    ),
                                )
                            } catch (_: ActivityNotFoundException) {
                            }
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("Open this app's settings") }
                }
            } else {
                scanError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error)
                    Button(
                        onClick = { scanAttempt++ },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("Scan again") }
                }
                if (rows.isEmpty() && scanError == null) Text("Looking for BedJets…")
                rows.forEach { c -> CandidateRow(c, now) { graph.pairing.inspect(c.address) } }
            }
        }
        is PairingState.Connecting -> {
            Text("Connecting to ${s.address}. Read-only.")
            OutlinedButton(onClick = { graph.scope.launch { graph.pairing.cancel() } }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Cancel")
            }
        }
        is PairingState.Inspecting -> {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(s.address, style = MaterialTheme.typography.titleMedium)
                    val r = s.reading
                    if (r == null) {
                        Text("Waiting for the bed to report…")
                    } else {
                        Text("Bed: ${powerText(r, false)}")
                        Text("Target: ${fmtTemp(r.targetTempC)}")
                        Text("Fan: ${fanText(r)}")
                    }
                }
            }
            Text("Connected read-only. Nothing can be sent from this screen. It is released automatically after 60 seconds.")
            Button(
                onClick = {
                    graph.scope.launch { if (graph.pairing.confirmMine()) graph.controller.start() }
                },
                enabled = s.reading != null,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("This is my BedJet") }
            OutlinedButton(onClick = { graph.scope.launch { graph.pairing.cancel() } }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Not mine / cancel")
            }
        }
        is PairingState.Failed -> {
            Text(s.message, color = MaterialTheme.colorScheme.error)
            Button(onClick = { graph.scope.launch { graph.pairing.cancel() } }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Back to the list")
            }
        }
        is PairingState.Registered -> Text("Saved ${s.address} as your BedJet. Connecting…")
    }
}

@Composable
private fun CandidateRow(c: Candidate, now: Long, onClick: () -> Unit) {
    val old = isRowStale(c.lastSeenMs, now)
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).alpha(if (old) 0.4f else 1f)) {
        Column(Modifier.padding(12.dp)) {
            Text(c.address, style = MaterialTheme.typography.titleMedium)
            Text("${c.name ?: "(no name)"} · ${c.rssi} dBm · seen ${seenSeconds(c.lastSeenMs, now)} s ago")
        }
    }
}
