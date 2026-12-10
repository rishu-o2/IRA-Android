package com.ira.device

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        if (SpeechRecognizer.isRecognitionAvailable(this)) {
            recognizer = if (android.os.Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this))
                SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            else SpeechRecognizer.createSpeechRecognizer(this)
        }
        setContent { IraApp(this, recognizer, { tts?.stop() }, { text -> tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ira-reply") }) }
    }
    override fun onInit(status: Int) { if (status == TextToSpeech.SUCCESS) tts?.language = Locale.getDefault() }
    override fun onDestroy() { recognizer?.destroy(); tts?.shutdown(); super.onDestroy() }
}

private data class Line(val who: String, val text: String)
private enum class LinkState { CONNECTED, CONNECTING, OFFLINE, AUTH_FAILED }

@Composable
private fun IraApp(activity: ComponentActivity, recognizer: SpeechRecognizer?, stopSpeech: () -> Unit, speak: (String) -> Unit) {
    val context = LocalContext.current
    val settings = remember { DeviceSettings(context) }
    val client = remember { BrainClient() }
    var url by remember { mutableStateOf(settings.url) }
    var token by remember { mutableStateOf(settings.token) }
    var allowText by remember { mutableStateOf(settings.allowedPackages.joinToString(", ")) }
    var paired by remember { mutableStateOf(settings.url.isNotBlank() && settings.token.isNotBlank()) }
    var showSettings by remember { mutableStateOf(!paired) }
    var state by remember { mutableStateOf(LinkState.OFFLINE) }
    var statusMessage by remember { mutableStateOf("Offline") }
    var input by remember { mutableStateOf("") }
    var transcript by remember { mutableStateOf(listOf<Line>()) }
    var listening by remember { mutableStateOf(false) }
    var speechError by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<DeviceAction?>(null) }
    var pendingPhrase by remember { mutableStateOf("") }
    var pendingCameraAction by remember { mutableStateOf<DeviceAction?>(null) }
    var cameraDialog by remember { mutableStateOf(false) }
    var permissionDialog by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun addLine(who: String, text: String) { transcript = transcript + Line(who, text) }
    fun savePairing(continueToMain: Boolean = true) {
        if (url.isBlank() || token.isBlank()) {
            statusMessage = "Enter a brain URL and token to pair."
            return
        }
        val validEndpoint = runCatching {
            val endpoint = java.net.URI(url.trim())
            endpoint.scheme in setOf("ws", "wss") && !endpoint.host.isNullOrBlank() &&
                endpoint.path == "/v1/device" && endpoint.rawUserInfo == null && endpoint.rawQuery == null && endpoint.rawFragment == null
        }.getOrDefault(false)
        if (!validEndpoint) {
            statusMessage = "Use ws:// or wss:// with the /v1/device path. Keep the token in its field, not the URL."
            return
        }
        settings.url = url
        settings.token = token
        settings.allowedPackages = allowText.split(",").map(String::trim).filter(String::isNotBlank).toSet()
        paired = url.isNotBlank() && token.isNotBlank()
        showSettings = !continueToMain
        state = LinkState.OFFLINE
    }
    fun sendRequest(message: String, test: Boolean = false) {
        if (!paired) { showSettings = true; return }
        if (!test) addLine("You", message)
        stopSpeech()
        state = LinkState.CONNECTING
        statusMessage = "Connecting"
        scope.launch {
            try {
                val registry = CapabilityRegistry(context, settings.allowedPackages)
                val response = client.request(settings.url, settings.token, message, settings.deviceId, registry.capabilities)
                state = LinkState.CONNECTED
                statusMessage = "Connected"
                val reply = response.reply ?: response.error?.let { "IRA error: $it" } ?: "IRA sent an empty reply"
                if (!test) addLine("IRA", reply)
                speak(if (test) "Connected to IRA" else reply)
                if (test) statusMessage = "Connected"
                Protocol.actionsForDevice(response.actions, settings.deviceId).forEach { action ->
                    if (action.capability !in registry.capabilities) {
                        addLine("IRA", "I refused an unsupported action.")
                        speak("I refused an action I cannot execute.")
                        return@forEach
                    }
                    try { registry.validate(action, settings.deviceId) }
                    catch (_: Exception) {
                        addLine("IRA", "I refused an action with invalid arguments or permissions.")
                        speak("I refused that action because it was not valid or allowed.")
                        return@forEach
                    }
                    if (CapabilityPolicy.requiresConfirmation(action)) {
                        pending = action
                        pendingPhrase = when (action.capability) {
                            "set_volume" -> "Do you want me to set the media volume to ${action.args.getInt("level")} percent?"
                            "flashlight" -> "Do you want me to turn the flashlight ${if (action.args.getBoolean("on")) "on" else "off"}?"
                            "open_app" -> "Do you want me to open ${action.args.getString("package_name")}?"
                            else -> "Do you want me to ${action.capability.replace('_', ' ')}?"
                        }
                        speak(pendingPhrase)
                    } else if (action.capability == "flashlight" && ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                        pendingCameraAction = action
                        cameraDialog = true
                    } else {
                        try { val result = registry.execute(action, settings.deviceId); addLine("IRA", result); speak(result) }
                        catch (_: Exception) { addLine("IRA", "I couldn't run ${action.capability} with those arguments."); speak("I couldn't run that action because its arguments or required permission were invalid.") }
                    }
                }
            } catch (e: BrainException) {
                val messageText = when (e.kind) {
                    BrainException.Kind.AUTH -> { state = LinkState.AUTH_FAILED; statusMessage = "Auth failed"; "The token was rejected. Please re-pair in settings." }
                    BrainException.Kind.TIMEOUT -> { state = LinkState.OFFLINE; statusMessage = "Offline"; "IRA timed out. Please try again." }
                    else -> { state = LinkState.OFFLINE; statusMessage = "Offline"; "IRA is unreachable. Check the connection and try again." }
                }
                if (!test) addLine("IRA", messageText)
                speak(messageText)
                if (test) statusMessage = messageText
            }
        }
    }
    fun submit(text: String) { if (text.isNotBlank()) { input = ""; sendRequest(text) } }
    val audioPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) beginListening(recognizer, { listening = true }, { heard -> listening = false; input = heard; submit(heard) }, { message -> listening = false; speechError = message })
        else speechError = "Microphone permission denied. Enable it in Android settings to use voice input."
    }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pendingCameraAction
        pendingCameraAction = null
        if (granted && action != null) {
            try { val result = CapabilityRegistry(context, settings.allowedPackages).execute(action, settings.deviceId); addLine("IRA", result); speak(result) }
            catch (_: Exception) { addLine("IRA", "I couldn't complete that action."); speak("I couldn't complete that action.") }
        } else if (!granted) { addLine("IRA", "Camera permission is needed to control the flashlight."); speak("Camera permission is needed to control the flashlight.") }
    }

    MaterialTheme {
        if (showSettings) {
            Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Pair with IRA", style = MaterialTheme.typography.headlineMedium)
                OutlinedTextField(url, { url = it }, label = { Text("Brain URL (ws:// or wss://)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(token, { token = it }, label = { Text("Token") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(allowText, { allowText = it }, label = { Text("Allowed app package names (comma separated)") }, modifier = Modifier.fillMaxWidth())
                Button(onClick = { savePairing(false); sendRequest("ping", true) }) { Text("Test connection") }
                Button(onClick = { savePairing() }) { Text("Save and continue") }
                Text(statusMessage)
            }
        } else {
            Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AssistChip(onClick = {}, label = { Text(statusMessage) })
                    TextButton(onClick = { showSettings = true }) { Text("Settings") }
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    items(transcript) { line -> Text("${line.who}: ${line.text}", Modifier.padding(vertical = 6.dp)) }
                }
                if (speechError.isNotBlank()) Text(speechError, color = MaterialTheme.colorScheme.error)
                Box(Modifier.fillMaxWidth().height(104.dp).pointerInput(recognizer) {
                    detectTapGestures(onPress = {
                        stopSpeech()
                        if (recognizer != null) {
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                beginListening(recognizer, { listening = true }, { heard -> listening = false; input = heard; if (heard.isNotBlank()) sendRequest(heard) }, { message -> listening = false; speechError = message })
                            } else permissionDialog = true
                        } else speechError = "Speech recognition is unavailable on this device. Type your message instead."
                        val released = tryAwaitRelease()
                        if (released && recognizer != null && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) runCatching { recognizer.stopListening() }
                    })
                }, contentAlignment = Alignment.Center) {
                    Surface(color = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary,
                        shape = MaterialTheme.shapes.extraLarge, modifier = Modifier.fillMaxSize()) {
                        Box(contentAlignment = Alignment.Center) { Text(if (listening) "Listening..." else "Hold to talk", style = MaterialTheme.typography.headlineSmall) }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(input, { input = it }, label = { Text("Type a message") }, modifier = Modifier.weight(1f))
                    Button(onClick = { submit(input) }) { Text("Send") }
                }
            }
        }
        pending?.let { action ->
            AlertDialog(onDismissRequest = { pending = null }, title = { Text("Confirm action") }, text = { Text(pendingPhrase) },
                confirmButton = { TextButton(onClick = {
                    pending = null
                    if (action.capability == "flashlight" && ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                        pendingCameraAction = action
                        cameraDialog = true
                    } else {
                        try { val result = CapabilityRegistry(context, settings.allowedPackages).execute(action, settings.deviceId); addLine("IRA", result); speak(result) }
                        catch (_: Exception) { addLine("IRA", "I couldn't complete that action."); speak("I couldn't complete that action.") }
                    }
                }) { Text("Yes") },
                dismissButton = { TextButton(onClick = { pending = null; speak("Okay, I won't do that.") }) { Text("No") } })
        }
        if (permissionDialog) AlertDialog(onDismissRequest = { permissionDialog = false }, title = { Text("Microphone access") },
            text = { Text("IRA uses the microphone only while you hold the talk button. Your speech is transcribed on this phone and only the resulting text is sent to your configured brain.") },
            confirmButton = { TextButton(onClick = { permissionDialog = false; audioPermission.launch(Manifest.permission.RECORD_AUDIO) }) { Text("Continue") } },
            dismissButton = { TextButton(onClick = { permissionDialog = false; speechError = "Microphone permission was not requested." }) { Text("Cancel") } })
        if (cameraDialog) AlertDialog(onDismissRequest = { cameraDialog = false; pendingCameraAction = null }, title = { Text("Flashlight access") },
            text = { Text("Android requires camera permission to switch the phone's torch on or off. IRA does not capture or store camera images.") },
            confirmButton = { TextButton(onClick = { cameraDialog = false; cameraPermission.launch(Manifest.permission.CAMERA) }) { Text("Continue") } },
            dismissButton = { TextButton(onClick = { cameraDialog = false; pendingCameraAction = null }) { Text("Cancel") } })
    }
}

private fun beginListening(recognizer: SpeechRecognizer?, started: () -> Unit, result: (String) -> Unit, failed: (String) -> Unit) {
    if (recognizer == null) return
    recognizer.setRecognitionListener(object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { started() }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onError(error: Int) { failed(when (error) {
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_NO_MATCH -> "I didn't hear anything. Hold the talk button and try again."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required for voice input."
            else -> "Speech recognition failed. Please try again or type your message."
        }) }
        override fun onResults(results: Bundle?) {
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (text.isNullOrBlank()) failed("I didn't hear anything. Hold the talk button and try again.") else result(text)
        }
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    })
    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
    }
    recognizer.startListening(intent)
}
