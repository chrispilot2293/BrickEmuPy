package com.brickemupy.android.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.brickemupy.android.wearsync.AdbInstallProgress
import com.brickemupy.android.wearsync.DiscoveredAdbEndpoint
import com.brickemupy.android.wearsync.WearAdbInstaller
import kotlinx.coroutines.launch

/**
 * Guided, user-friendly 3-step Wireless ADB installer dialog that walks the user through
 * enabling Wireless Debugging on their Wear OS watch, pairing with the 6-digit code, and
 * installing + launching the embedded BrickEmuPy Wear OS companion APK directly from the phone.
 */
@Composable
fun WearAdbInstallDialog(
    onDismiss: () -> Unit,
    onInstallSucceeded: () -> Unit
) {
    val context = LocalContext.current
    val installer = remember { WearAdbInstaller(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme

    // Step 0 = Setup guide, Step 1 = Pair with code, Step 2 = Connect & Install APK
    var step by remember { mutableIntStateOf(0) }
    var watchIp by remember { mutableStateOf(installer.lastWatchIp) }
    var pairingPort by remember { mutableStateOf("") }
    var pairingCode by remember { mutableStateOf("") }
    var connectPort by remember { mutableStateOf(installer.lastConnectPort) }

    var scanning by remember { mutableStateOf(false) }
    var discovered by remember { mutableStateOf<List<DiscoveredAdbEndpoint>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<AdbInstallProgress?>(null) }
    var statusOk by remember { mutableStateOf<String?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var installComplete by remember { mutableStateOf(false) }

    fun scanNetwork() {
        if (scanning || busy) return
        scope.launch {
            scanning = true
            errorMsg = null
            val eps = installer.discoverEndpoints(3200L)
            discovered = eps
            eps.firstOrNull { it.isPairing }?.let { ep ->
                watchIp = ep.host
                pairingPort = ep.port.toString()
            }
            eps.firstOrNull { !it.isPairing }?.let { ep ->
                if (watchIp.isBlank()) watchIp = ep.host
                connectPort = ep.port.toString()
            }
            if (eps.isEmpty()) {
                statusOk = "No watch auto-detected yet — you can type the IP & port shown on your watch."
            } else {
                statusOk = "Found ${eps.size} wireless ADB endpoint(s) on your Wi-Fi!"
            }
            scanning = false
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        icon = { Icon(Icons.Rounded.Watch, contentDescription = null, tint = cs.primary) },
        title = {
            Text(
                when (step) {
                    0 -> "Install on Watch (Step 1 of 3)"
                    1 -> "Pair Watch via Wireless ADB (2 of 3)"
                    else -> "Install Wear OS App (3 of 3)"
                }
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Step progress pill row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("1. Prepare", "2. Pair", "3. Install").forEachIndexed { idx, label ->
                        val active = idx == step
                        val done = idx < step || installComplete
                        Surface(
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(50),
                            color = when {
                                active -> cs.primaryContainer
                                done -> cs.secondaryContainer
                                else -> cs.surfaceContainerHighest
                            }
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                color = if (active) cs.onPrimaryContainer else cs.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 5.dp, horizontal = 8.dp)
                            )
                        }
                    }
                }

                when (step) {
                    0 -> {
                        Card(
                            shape = MaterialTheme.shapes.large,
                            colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow)
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    "Because BrickEmuPy isn't on Google Play, this wizard installs the companion directly onto your watch over Wi-Fi:",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                                GuideStepRow("1", "Connect your Watch & Phone to the same Wi-Fi network (on Watch: Settings → Connectivity → Wi-Fi).")
                                GuideStepRow("2", "Unlock Developer options on Watch: Settings → About watch → Software info → tap Build number 7 times.")
                                GuideStepRow("3", "Open Settings → Developer options → enable ADB debugging and Wireless debugging.")
                                GuideStepRow("4", "Inside Wireless debugging, tap Pair new device — keep that screen open to read the IP, port & 6-digit code.")
                            }
                        }
                    }

                    1 -> {
                        Text(
                            "Enter the IP address, Pairing Port, and 6-digit Pairing Code shown on your watch's \"Pair new device\" screen:",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )

                        FilledTonalButton(
                            onClick = { scanNetwork() },
                            enabled = !scanning && !busy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (scanning) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Rounded.Radar, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(if (scanning) "Scanning Wi-Fi for watch…" else "Auto-Scan Wi-Fi for Watch")
                        }

                        OutlinedTextField(
                            value = watchIp,
                            onValueChange = { watchIp = it },
                            label = { Text("Watch IP Address") },
                            placeholder = { Text("e.g. 192.168.1.42") },
                            singleLine = true,
                            enabled = !busy,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = pairingPort,
                                onValueChange = { pairingPort = it.filter(Char::isDigit).take(5) },
                                label = { Text("Pairing Port") },
                                placeholder = { Text("37421") },
                                singleLine = true,
                                enabled = !busy,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = pairingCode,
                                onValueChange = { pairingCode = it.filter(Char::isDigit).take(6) },
                                label = { Text("6-Digit Code") },
                                placeholder = { Text("123456") },
                                singleLine = true,
                                enabled = !busy,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f)
                            )
                        }

                        Button(
                            onClick = {
                                scope.launch {
                                    busy = true
                                    errorMsg = null
                                    statusOk = null
                                    val portInt = pairingPort.toIntOrNull() ?: -1
                                    val res = installer.pairWatch(watchIp, portInt, pairingCode)
                                    busy = false
                                    res.onSuccess { msg ->
                                        statusOk = msg
                                        step = 2
                                        // Automatically scan for the connection port right after pairing!
                                        scanNetwork()
                                    }.onFailure { err ->
                                        errorMsg = err.message ?: "Pairing failed"
                                    }
                                }
                            },
                            enabled = !busy && watchIp.isNotBlank() && pairingPort.isNotBlank() && pairingCode.length == 6,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Rounded.Wifi, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (busy) "Pairing…" else "Pair Watch Now")
                        }
                    }

                    else -> {
                        Text(
                            "On your watch, go back one screen to the main Wireless debugging page and enter the IP & Connection Port shown under \"IP address & Port\" (different from the pairing port):",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )

                        FilledTonalButton(
                            onClick = { scanNetwork() },
                            enabled = !scanning && !busy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (scanning) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Rounded.Radar, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(if (scanning) "Scanning for connection port…" else "Auto-Detect Connection Port")
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = watchIp,
                                onValueChange = { watchIp = it },
                                label = { Text("Watch IP") },
                                placeholder = { Text("192.168.1.42") },
                                singleLine = true,
                                enabled = !busy,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                modifier = Modifier.weight(1.3f)
                            )
                            OutlinedTextField(
                                value = connectPort,
                                onValueChange = { connectPort = it.filter(Char::isDigit).take(5) },
                                label = { Text("Connect Port") },
                                placeholder = { Text("41235") },
                                singleLine = true,
                                enabled = !busy,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f)
                            )
                        }

                        progress?.let { p ->
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    "${p.phase}: ${p.detail}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = cs.primary
                                )
                                LinearProgressIndicator(
                                    progress = { p.fraction.coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }

                        if (!installComplete) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        errorMsg = null
                                        statusOk = null
                                        val portInt = connectPort.toIntOrNull() ?: -1
                                        val res = installer.installEmbeddedWearApk(watchIp, portInt) { p ->
                                            progress = p
                                        }
                                        busy = false
                                        res.onSuccess { msg ->
                                            installComplete = true
                                            statusOk = msg
                                            onInstallSucceeded()
                                        }.onFailure { err ->
                                            errorMsg = err.message ?: "Install failed"
                                        }
                                    }
                                },
                                enabled = !busy && watchIp.isNotBlank() && connectPort.isNotBlank(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(if (busy) "Installing on Watch…" else "Install & Launch on Watch")
                            }
                        }
                    }
                }

                // Discovered endpoints quick-fill chips
                if (discovered.isNotEmpty() && step > 0 && !busy) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Detected on Wi-Fi (tap to fill):", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                        discovered.forEach { ep ->
                            OutlinedButton(
                                onClick = {
                                    watchIp = ep.host
                                    if (ep.isPairing) pairingPort = ep.port.toString()
                                    else connectPort = ep.port.toString()
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("${if (ep.isPairing) "Pairing" else "Connect"}: ${ep.host}:${ep.port}")
                            }
                        }
                    }
                }

                statusOk?.let { msg ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = cs.primaryContainer),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = cs.primary, modifier = Modifier.size(18.dp))
                            Text(msg, style = MaterialTheme.typography.bodySmall, color = cs.onPrimaryContainer)
                        }
                    }
                }

                errorMsg?.let { err ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = cs.errorContainer),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = cs.error, modifier = Modifier.size(18.dp))
                            Text(err, style = MaterialTheme.typography.bodySmall, color = cs.onErrorContainer)
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                installComplete -> Button(onClick = onDismiss) { Text("Done") }
                step == 0 -> Button(onClick = { step = 1; scanNetwork() }) { Text("Next: Pair Watch") }
                step == 1 -> TextButton(onClick = { step = 2; scanNetwork() }, enabled = !busy) { Text("Already Paired →") }
                else -> TextButton(onClick = { step = 1 }, enabled = !busy) { Text("← Pair Again") }
            }
        },
        dismissButton = {
            if (!busy && !installComplete) {
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        }
    )
}

@Composable
private fun GuideStepRow(number: String, text: String) {
    val cs = MaterialTheme.colorScheme
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top
    ) {
        Surface(
            shape = RoundedCornerShape(50),
            color = cs.primary
        ) {
            Text(
                text = number,
                style = MaterialTheme.typography.labelSmall,
                color = cs.onPrimary,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurface
        )
    }
}
