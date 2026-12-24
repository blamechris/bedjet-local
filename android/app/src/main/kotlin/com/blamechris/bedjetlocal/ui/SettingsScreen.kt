package com.blamechris.bedjetlocal.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.blamechris.bedjetlocal.control.BedSnapshot
import com.blamechris.bedjetlocal.control.LinkState
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(
    graph: AppGraph,
    snap: BedSnapshot,
    now: Long,
    setSimulator: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    var address by remember { mutableStateOf(graph.settings.daemonAddress.orEmpty()) }
    var addressError by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf(false) }
    var confirmForget by remember { mutableStateOf(false) }
    val registered = graph.ownership.registeredAddress()

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Settings", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
        TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back") }
    }

    if (snap.link != LinkState.NOT_PAIRED) CommandFeedback(snap, now)

    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Simulator (no Bluetooth)", modifier = Modifier.weight(1f))
        Switch(checked = graph.isSimulator, onCheckedChange = setSimulator, modifier = Modifier.testTag("simulator-switch"))
    }

    Text("Mac daemon address (ip:port)", style = MaterialTheme.typography.titleMedium)
    Text("Optional. Used only to open the daemon's page in your browser. This app makes no network request itself.")
    OutlinedTextField(
        value = address,
        onValueChange = { address = it; addressError = null; saved = false },
        singleLine = true,
        isError = addressError != null,
        supportingText = { addressError?.let { Text(it) } },
        placeholder = { Text("192.168.1.20:8080") },
        modifier = Modifier.fillMaxWidth().testTag("daemon-address"),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = {
                val t = address.trim()
                when {
                    t.isEmpty() -> { graph.settings.daemonAddress = null; saved = true }
                    isValidDaemonAddress(t) -> { graph.settings.daemonAddress = t; saved = true }
                    else -> addressError = "Use an IPv4 address and port, like 192.168.1.20:8080."
                }
            },
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text("Save address") }
        if (saved) Text("Saved.", modifier = Modifier.align(Alignment.CenterVertically))
    }

    Text("Your BedJet", style = MaterialTheme.typography.titleMedium)
    Text(registered ?: "None chosen yet.")
    if (registered != null) {
        if (!confirmForget) {
            OutlinedButton(onClick = { confirmForget = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Forget this BedJet")
            }
        } else {
            Card(
                Modifier.fillMaxWidth().testTag("forget-confirm"),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF4A3B12), contentColor = Color(0xFFFFE9A8)),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Forget this BedJet? The app will disconnect and you will need to choose a BedJet again. " +
                            "The bed itself is not changed: if it is running, press OFF first. " +
                            "Once it is forgotten this app cannot switch it off.",
                    )
                    Button(
                        onClick = {
                            confirmForget = false
                            graph.scope.launch {
                                // Also resets the pairing screen (PairingInspector.forgotten).
                                graph.controller.forgetDevice()
                                onBack()
                            }
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("Forget it") }
                    OutlinedButton(onClick = { confirmForget = false }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("Cancel")
                    }
                }
            }
        }
    }

    Text("Safety", style = MaterialTheme.typography.titleMedium)
    Text("Unplugging the BedJet at the wall always works.")
    Text("The BedJet accepts one Bluetooth connection at a time: the BedJet app, the Mac daemon and this app take turns.")
    Text("Turbo and extended heat are locked. This app cannot send them.")
    Text("OFF is on every screen once a BedJet is chosen. Before that, nothing can be sent at all.")
}
