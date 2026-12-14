package com.ira.brain

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

class BrainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { BrainScreen() } }
    }
}

private data class Paired(val id: String, val name: String, val revoked: Boolean)

/** Run a Python call off the main thread. */
private suspend fun <T> python(context: Context, block: (com.chaquo.python.PyObject) -> T): T =
    withContext(Dispatchers.IO) { block(BrainPython.module(context)) }

@SuppressLint("BatteryLife")
@Composable
private fun BrainScreen() {
    val context = LocalContext.current
    val settings = remember { BrainSettings(context) }
    val scope = rememberCoroutineScope()
    val status by BrainState.status.collectAsState()
    var token by remember { mutableStateOf(settings.token) }
    var gemini by remember { mutableStateOf(settings.geminiKey) }
    var autoStart by remember { mutableStateOf(settings.autoStart) }
    var message by remember { mutableStateOf("") }
    var devices by remember { mutableStateOf(listOf<Paired>()) }
    var pairName by remember { mutableStateOf("") }
    var pairId by remember { mutableStateOf("") }
    var newToken by remember { mutableStateOf<Pair<String, String>?>(null) }
    var log by remember { mutableStateOf<String?>(null) }
    var confirmImport by remember { mutableStateOf<Uri?>(null) }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    fun copy(label: String, text: String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))
        message = "$label copied."
    }
    fun refreshDevices() = scope.launch {
        devices = runCatching {
            python(context) { py ->
                val array = JSONArray(py.callAttr("devices", settings.json()).toString())
                (0 until array.length()).map { i -> array.getJSONObject(i).let { Paired(it.getString("id"), it.getString("name"), it.getBoolean("revoked")) } }
            }
        }.getOrElse { message = "Could not read paired devices: ${it.message}"; emptyList() }
    }
    fun save(): Boolean {
        if (token.trim().length < 16) { message = "The admin token must be at least 16 characters."; return false }
        settings.token = token
        settings.geminiKey = gemini
        settings.autoStart = autoStart
        return true
    }
    suspend fun waitStopped() { repeat(40) { if (!python(context) { it.callAttr("is_running").toBoolean() }) return; delay(250) } }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> confirmImport = uri }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.sqlite3")) { uri ->
        if (uri != null) scope.launch {
            message = runCatching {
                val tmp = context.cacheDir.resolve("ira_memory-export.db")
                python(context) { it.callAttr("export", settings.json(), tmp.absolutePath) }
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)!!.use { out -> tmp.inputStream().use { it.copyTo(out) } }
                    tmp.delete()
                }
                "Memory exported."
            }.getOrElse { "Export failed: ${it.message}" }
        }
    }

    LaunchedEffect(Unit) { if (settings.isConfigured) refreshDevices() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("IRA Brain", style = MaterialTheme.typography.headlineMedium)

        // ---- status ----
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val running = status is BrainStatus.Running
                Text(when (val s = status) {
                    BrainStatus.Stopped -> "Stopped"
                    BrainStatus.WaitingForTailscale -> "Waiting for Tailscale. Open the Tailscale app and switch it on."
                    BrainStatus.Starting -> "Starting…"
                    is BrainStatus.Running -> "Running"
                    is BrainStatus.Failed -> "Problem: ${s.message}"
                }, style = MaterialTheme.typography.titleMedium)
                (status as? BrainStatus.Running)?.let { s ->
                    val url = "ws://${s.host}:${s.port}/v1/device"
                    Text("Brain address for your devices (or use this phone's Tailscale name instead of the number):")
                    SelectionContainer { Text(url, fontFamily = FontFamily.Monospace, fontSize = 13.sp) }
                    TextButton(onClick = { copy("Brain address", url) }) { Text("Copy address") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !running && status !is BrainStatus.Starting, onClick = {
                        if (save()) {
                            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                                notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                            BrainService.start(context)
                        }
                    }) { Text("Start") }
                    OutlinedButton(enabled = status !is BrainStatus.Stopped, onClick = { BrainService.stop(context) }) { Text("Stop") }
                    TextButton(onClick = { scope.launch { log = python(context) { it.callAttr("log_tail", settings.json(), 200).toString() } } }) { Text("Log") }
                }
            }
        }

        // ---- battery ----
        val power = context.getSystemService(PowerManager::class.java)
        if (!power.isIgnoringBatteryOptimizations(context.packageName)) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Android may stop the brain to save battery. Allow IRA Brain to run in the background.")
                    Button(onClick = {
                        context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
                    }) { Text("Allow background running") }
                }
            }
        }

        // ---- settings ----
        Text("Settings", style = MaterialTheme.typography.titleLarge)
        OutlinedTextField(token, { token = it }, label = { Text("Admin token (same IRA_TOKEN on every brain)") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { token = BrainSettings.newToken(); message = "New token made. Save, then copy it to your laptop brain." }) { Text("Make a new token") }
            TextButton(enabled = token.isNotBlank(), onClick = { copy("Admin token", token) }) { Text("Copy token") }
        }
        OutlinedTextField(gemini, { gemini = it }, label = { Text("Gemini API key") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Switch(checked = autoStart, onCheckedChange = { autoStart = it })
            Text("Start when the phone turns on")
        }
        Button(onClick = { if (save()) { message = "Saved. Restart the brain to use new keys."; refreshDevices() } }) { Text("Save settings") }

        // ---- devices ----
        Text("Paired devices", style = MaterialTheme.typography.titleLarge)
        devices.filter { !it.revoked }.forEach { d ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${d.name} (${d.id})", Modifier.weight(1f))
                TextButton(onClick = { scope.launch { python(context) { it.callAttr("revoke", settings.json(), d.id) }; refreshDevices() } }) { Text("Revoke") }
            }
        }
        OutlinedTextField(pairName, { pairName = it }, label = { Text("New device name, e.g. Phone") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(pairId, { pairId = it }, label = { Text("Device id (optional), e.g. phone") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Button(enabled = pairName.isNotBlank() && settings.isConfigured, onClick = {
            scope.launch {
                runCatching {
                    val result = JSONArray(python(context) { it.callAttr("pair", settings.json(), pairName, pairId).toString() })
                    newToken = result.getString(0) to result.getString(1)
                    pairName = ""; pairId = ""
                    refreshDevices()
                }.onFailure { message = it.message?.substringAfterLast(": ") ?: "Pairing failed" }
            }
        }) { Text("Pair device") }

        // ---- memory ----
        Text("Memory", style = MaterialTheme.typography.titleLarge)
        Text("Move your memory here from the laptop with an export file, or save a copy of this brain's memory.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { importer.launch(arrayOf("*/*")) }) { Text("Import memory") }
            OutlinedButton(onClick = { exporter.launch("ira_memory-export.db") }) { Text("Export memory") }
        }

        if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.primary)
    }

    newToken?.let { (id, value) ->
        AlertDialog(onDismissRequest = { newToken = null }, title = { Text("Paired \"$id\"") },
            text = { Column { Text("Enter this token in the device's IRA app. It is shown only once."); SelectionContainer { Text(value, fontFamily = FontFamily.Monospace) } } },
            confirmButton = { TextButton(onClick = { copy("Device token", value) }) { Text("Copy") } },
            dismissButton = { TextButton(onClick = { newToken = null }) { Text("Done") } })
    }
    confirmImport?.let { uri ->
        AlertDialog(onDismissRequest = { confirmImport = null }, title = { Text("Replace this brain's memory?") },
            text = { Text("The brain stops, the memory is replaced with the chosen file, and the brain starts again. The current memory is kept as a copy.") },
            confirmButton = { TextButton(onClick = {
                confirmImport = null
                scope.launch {
                    message = runCatching {
                        val wasRunning = status !is BrainStatus.Stopped
                        BrainService.stop(context)
                        waitStopped()
                        val tmp = context.cacheDir.resolve("ira_memory-import.db")
                        withContext(Dispatchers.IO) {
                            context.contentResolver.openInputStream(uri)!!.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                        }
                        val result = python(context) { it.callAttr("restore", settings.json(), tmp.absolutePath).toString() }
                        tmp.delete()
                        refreshDevices()
                        if (wasRunning) BrainService.start(context)
                        result
                    }.getOrElse { "Import failed: ${it.message?.substringAfterLast(": ")}" }
                }
            }) { Text("Replace") } },
            dismissButton = { TextButton(onClick = { confirmImport = null }) { Text("Cancel") } })
    }
    log?.let { text ->
        AlertDialog(onDismissRequest = { log = null }, title = { Text("Brain log") },
            text = { Box(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                SelectionContainer { Text(text.ifBlank { "(empty)" }, fontFamily = FontFamily.Monospace, fontSize = 11.sp) } } },
            confirmButton = { TextButton(onClick = { log = null }) { Text("Close") } })
    }
}
