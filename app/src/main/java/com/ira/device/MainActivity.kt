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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
        LinkService.start(this)
        assistRequested(intent)
        // IRA's own voice (made by the brain), or the phone's when that isn't available.
        setContent { IraApp(recognizer, { Speaker.stop() }, { text -> Speaker.stop(); Speaker.say(this, text) }) }
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); assistRequested(intent) }
    /** Opened as the phone's assistant (long-press power or home, like Siri): listen at once, no "IRA" needed. */
    private fun assistRequested(intent: Intent?) {
        if (intent?.action == Intent.ACTION_ASSIST || intent?.action == Intent.ACTION_VOICE_COMMAND) {
            HandsFree.followUpEnds.set(System.currentTimeMillis() + 8_000)
            HandsFree.awake.value = true
        }
    }
    override fun onResume() { super.onResume(); IraLink.appVisible = true }
    override fun onPause() { IraLink.appVisible = false; super.onPause() }
    override fun onInit(status: Int) { if (status == TextToSpeech.SUCCESS) tts?.language = Locale.getDefault() }
    override fun onDestroy() { recognizer?.destroy(); tts?.shutdown(); super.onDestroy() }
}

private data class Line(val who: String, val text: String)
private enum class LinkState { CONNECTED, CONNECTING, OFFLINE, AUTH_FAILED }

/** A confirmation plus how to answer it: over the open connection or by HTTP. */
private data class PendingConfirmation(val confirmation: Confirmation, val viaLink: Boolean)

private fun confirmationPhrase(action: DeviceAction): String = CapabilityPolicy.confirmationPhrase(action)

@Composable
private fun IraApp(recognizer: SpeechRecognizer?, stopSpeech: () -> Unit, speak: (String) -> Unit) {
    val context = LocalContext.current
    val settings = remember { DeviceSettings(context) }
    val client = remember { BrainClient() }
    var url by remember { mutableStateOf(settings.url) }
    var standbyUrl by remember { mutableStateOf(settings.standbyUrl) }
    // A confirmation must be answered by the brain that asked for it.
    var lastUrl by remember { mutableStateOf(settings.url) }
    var token by remember { mutableStateOf(settings.token) }
    var deviceName by remember { mutableStateOf(settings.deviceName) }
    var stayConnected by remember { mutableStateOf(settings.stayConnected) }
    var canReadContacts by remember { mutableStateOf(Contacts.permitted(context)) }
    var canCall by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) }
    val callPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> canCall = granted }
    val contactsPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> canReadContacts = granted }
    var shareLocation by remember { mutableStateOf(settings.shareLocation && PhoneLocation.permitted(context)) }
    val locationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        shareLocation = granted
        settings.shareLocation = granted
    }
    var allowText by remember { mutableStateOf(settings.allowedPackages.joinToString(", ")) }
    var paired by remember { mutableStateOf(settings.isPaired) }
    var showSettings by remember { mutableStateOf(!paired) }
    var state by remember { mutableStateOf(LinkState.OFFLINE) }
    var statusMessage by remember { mutableStateOf("Offline") }
    val linkState by IraLink.state.collectAsState()
    var input by remember { mutableStateOf("") }
    var transcript by remember { mutableStateOf(listOf<Line>()) }
    var listening by remember { mutableStateOf(false) }
    var thinking by remember { mutableStateOf(false) }
    var micLevel by remember { mutableFloatStateOf(0f) }
    var speaking by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { while (true) { speaking = Speaker.speaking; kotlinx.coroutines.delay(100) } }
    var speechError by remember { mutableStateOf("") }
    // Hands-free: listen for "IRA" while the app is on screen, then for follow-ups without it.
    var handsFree by remember { mutableStateOf(settings.handsFree) }
    var onScreen by remember { mutableStateOf(true) }
    var listenInBackground by remember { mutableStateOf(settings.listenInBackground) }
    var readMessages by remember { mutableStateOf(settings.readMessages) }
    val lookFor by Eyes.pending.collectAsState()   // a question waiting for a photo
    // The "IRA" listener runs in HandsFreeService (so it can go on in the background); these mirror it.
    val awake by HandsFree.awake.collectAsState()          // "IRA" was just heard
    val wakeStatus by HandsFree.status.collectAsState()    // getting ready / a problem
    val wakeLevel by HandsFree.level.collectAsState()
    var holding by remember { mutableStateOf(false) }
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) onScreen = true
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) onScreen = false
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var pending by remember { mutableStateOf<DeviceAction?>(null) }
    var pendingPhrase by remember { mutableStateOf("") }
    var pendingCameraAction by remember { mutableStateOf<DeviceAction?>(null) }
    var cameraDialog by remember { mutableStateOf(false) }
    var permissionDialog by remember { mutableStateOf(false) }
    var confirmations by remember { mutableStateOf(listOf<PendingConfirmation>()) }
    val scope = rememberCoroutineScope()
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun addLine(who: String, text: String) { transcript = transcript + Line(who, text) }
    // While the background connection is in use, its state is what the chip shows.
    val shownStatus = if (stayConnected && paired && IraLink.link != null) when (linkState) {
        BrainLink.State.CONNECTED -> "Connected"
        BrainLink.State.CONNECTING -> "Connecting"
        BrainLink.State.AUTH_FAILED -> "Auth failed"
        BrainLink.State.OFFLINE -> "Offline"
    } else statusMessage
    fun runLocal(action: DeviceAction, approved: Boolean = false) {
        // Safety: a send or a call never runs without the owner's yes, whatever path got here.
        if (CapabilityPolicy.requiresConfirmation(action) && !approved) {
            android.util.Log.w("IRA-act", "refused unapproved ${action.capability}", Throwable("unapproved action path"))
            addLine("IRA", "I need your yes first."); speak("I need your yes first.")
            return
        }
        android.util.Log.d("IRA-act", "running ${action.capability} approved=$approved")
        try { val result = CapabilityRegistry(context, settings.allowedPackages).execute(action, settings.deviceId); addLine("IRA", result); speak(result) }
        catch (e: Exception) {
            // our own explanations ("I couldn't find Sonia in your contacts") are said as they are
            val why = (e as? IllegalStateException)?.message ?: "I couldn't complete that action."
            addLine("IRA", why); speak(why)
        }
    }
    /** The owner said yes (tap or voice) to the pending risky action. */
    fun approvePending(action: DeviceAction) {
        pending = null
        if (action.capability == "flashlight" && ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingCameraAction = action
            cameraDialog = true
        } else runLocal(action, approved = true)
    }
    fun savePairing(continueToMain: Boolean = true) {
        if (url.isBlank() || token.isBlank()) {
            statusMessage = "Enter a brain URL and token to pair."
            return
        }
        fun validEndpoint(value: String) = runCatching {
            val endpoint = java.net.URI(value.trim())
            endpoint.scheme in setOf("ws", "wss") && !endpoint.host.isNullOrBlank() &&
                endpoint.path == "/v1/device" && endpoint.rawUserInfo == null && endpoint.rawQuery == null && endpoint.rawFragment == null
        }.getOrDefault(false)
        if (!validEndpoint(url) || (standbyUrl.isNotBlank() && !validEndpoint(standbyUrl))) {
            statusMessage = "Use ws:// or wss:// with the /v1/device path. Keep the token in its field, not the URL."
            return
        }
        settings.url = url
        settings.standbyUrl = standbyUrl
        settings.token = token
        settings.deviceName = deviceName
        settings.stayConnected = stayConnected
        settings.allowedPackages = allowText.split(",").map(String::trim).filter(String::isNotBlank).toSet()
        paired = settings.isPaired
        showSettings = !continueToMain
        state = LinkState.OFFLINE
        if (stayConnected && android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        LinkService.start(context)
    }
    fun answer(item: PendingConfirmation, approve: Boolean) {
        confirmations = confirmations.drop(1)
        scope.launch {
            val link = IraLink.link
            val result = try {
                if (item.viaLink && link != null && link.connected) link.confirm(item.confirmation.id, approve)
                else client.confirm(lastUrl, settings.token, item.confirmation.id, approve, settings.deviceId)
            } catch (_: BrainException) { ServerFrame.ConfirmResult(item.confirmation.id, "failed", "I couldn't reach IRA to send your answer.") }
            val text = when (result.status) {
                "done" -> result.message.ifBlank { "Done." }
                "cancelled" -> "Okay, I won't do that."
                "expired" -> "That request expired."
                else -> result.message.ifBlank { "That didn't work." }
            }
            addLine("IRA", text)
            speak(text)
        }
    }
    fun sendRequest(message: String, test: Boolean = false) {
        if (!paired) { showSettings = true; return }
        if (!test) addLine("You", message)
        speechError = ""
        stopSpeech()
        state = LinkState.CONNECTING
        statusMessage = "Connecting"
        scope.launch {
            thinking = !test
            try {
                val registry = CapabilityRegistry(context, settings.allowedPackages)
                // Simple requests (time, battery, flashlight, alarms, opening apps) are answered here at once.
                val instant = if (test) null else Instant.match(message, settings.deviceId, registry.capabilities)
                if (instant != null) {
                    state = LinkState.CONNECTED
                    statusMessage = shownStatus
                    if (instant.reply.isNotEmpty()) { addLine("IRA", instant.reply); speak(instant.reply) }
                    instant.action?.let { action ->
                        if (action.capability == "flashlight" && ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                            pendingCameraAction = action
                            cameraDialog = true
                        } else runLocal(action)
                    }
                    return@launch
                }
                val link = IraLink.link
                val viaLink = !test && link != null && link.connected
                // the phone's approximate location, only if the owner shares it
                val here = if (test) null else withContext(Dispatchers.IO) { PhoneLocation.current(context) }
                val response = if (viaLink) link!!.request(message, here).also { lastUrl = link.activeUrl ?: settings.url } else {
                    // One request per connection: try the main brain, then the standby.
                    var failure: BrainException? = null
                    var answer: BrainResponse? = null
                    for (candidate in settings.urls) {
                        try {
                            answer = client.request(candidate, settings.token, message, settings.deviceId, location = here, capabilities = registry.capabilities)
                            lastUrl = candidate
                            break
                        } catch (e: BrainException) {
                            if (e.kind == BrainException.Kind.AUTH) throw e
                            failure = e
                        }
                    }
                    answer ?: throw (failure ?: BrainException(BrainException.Kind.UNREACHABLE, "IRA is unreachable"))
                }
                state = LinkState.CONNECTED
                statusMessage = "Connected"
                // No words but something to do (an action waiting for "yes" asks its own question): stay quiet.
                val quietAction = response.reply.isNullOrBlank() && response.error == null &&
                    (response.actions.isNotEmpty() || response.confirmations.isNotEmpty())
                val reply = response.reply ?: response.error?.let { "IRA error: $it" } ?: if (quietAction) "" else "IRA sent an empty reply"
                if (!test && reply.isNotBlank()) addLine("IRA", reply)
                if (test || reply.isNotBlank()) speak(if (test) "Connected to IRA" else reply)
                if (test) return@launch
                confirmations = confirmations + response.confirmations.map { PendingConfirmation(it, viaLink) }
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
                    android.util.Log.d("IRA-act", "brain asked for ${action.capability} confirm=${CapabilityPolicy.requiresConfirmation(action)}")
                    if (CapabilityPolicy.requiresConfirmation(action)) {
                        pending = action
                        pendingPhrase = confirmationPhrase(action)
                        speak(pendingPhrase)
                    } else if (action.capability == "flashlight" && ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                        pendingCameraAction = action
                        cameraDialog = true
                    } else runLocal(action)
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
            } finally { thinking = false }
        }
    }
    fun submit(text: String) { if (text.isNotBlank()) { input = ""; sendRequest(text) } }
    val micGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    // Hands-free: while IRA is on screen the service hands what it heard to this screen, and pauses
    // while Hold to talk, a dialog or the settings are in use (it pauses for speaking and thinking itself).
    // A pending "Send ... ?" doesn't block: hands-free listens for "yes" or "no" to it.
    HandsFree.screenBlocks = showSettings || listening || holding || confirmations.isNotEmpty() ||
        permissionDialog || cameraDialog
    LaunchedEffect(thinking) { HandsFree.busy = thinking }
    DisposableEffect(onScreen) {
        if (onScreen) HandsFree.screen = object : HandsFree.Screen {
            override fun onAwake() {}
            override fun onCommand(text: String) {
                val waiting = pending
                when {
                    waiting != null && WakeWord.isYes(text) -> approvePending(waiting)
                    waiting != null && WakeWord.isNo(text) -> { pending = null; speak("Okay, I won't do that.") }
                    waiting != null -> speak("Say yes or no. $pendingPhrase")
                    WakeWord.isStop(text) -> stopSpeech()
                    else -> sendRequest(text)
                }
            }
            override fun onWakeOnly() {}  // the service chimes and waits for the command
        }
        onDispose { HandsFree.screen = null }
    }
    // Android lets a microphone service start only while IRA is on screen.
    LaunchedEffect(handsFree, onScreen, micGranted) { if (handsFree && onScreen && micGranted) HandsFreeService.start(context) }
    // IRA's eyes: when a question is waiting and IRA is on screen, take one photo and ask the brain about it.
    val lookPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) { Eyes.pending.value = null; addLine("IRA", "I need the camera to look at things."); speak("I need the camera to look at things.") }
    }
    val cameraGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    LaunchedEffect(lookFor, onScreen, cameraGranted) {
        val question = lookFor ?: return@LaunchedEffect
        if (!onScreen) return@LaunchedEffect
        if (!cameraGranted) { lookPermission.launch(Manifest.permission.CAMERA); return@LaunchedEffect }
        Eyes.pending.value = null
        thinking = true
        val reply = try { Eyes.look(context, question) } finally { thinking = false }
        addLine("IRA", reply)
        speak(reply)
    }
    val audioPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) beginListening(recognizer, { listening = true }, { heard -> listening = false; input = heard; submit(heard) }, { message -> listening = false; speechError = message }, { micLevel = it })
        else speechError = "Microphone permission denied. Enable it in Android settings to use voice input."
    }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pendingCameraAction
        pendingCameraAction = null
        if (granted && action != null) runLocal(action)
        else if (!granted) { addLine("IRA", "Camera permission is needed to control the flashlight."); speak("Camera permission is needed to control the flashlight.") }
    }

    val coreState = when {
        listening || (awake && handsFree) -> CoreState.LISTENING
        speaking -> CoreState.SPEAKING
        thinking -> CoreState.THINKING
        state == LinkState.OFFLINE && linkState != BrainLink.State.CONNECTED -> CoreState.OFFLINE
        else -> CoreState.IDLE
    }
    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF38E8FF), onPrimary = Color(0xFF00141A),
        background = Color(0xFF02060A), surface = Color(0xFF02060A))) {
      Surface(Modifier.fillMaxSize(), color = Color(0xFF02060A)) {
        if (showSettings) {
            Column(Modifier.fillMaxSize().verticalScroll(androidx.compose.foundation.rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Pair with IRA", style = MaterialTheme.typography.headlineMedium)
                OutlinedTextField(url, { url = it }, label = { Text("Brain URL (ws:// or wss://)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(standbyUrl, { standbyUrl = it }, label = { Text("Standby brain URL (optional, used when the main one is unreachable)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(token, { token = it }, label = { Text("Token") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(deviceName, { deviceName = it }, label = { Text("This phone's name (used by your other devices)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(allowText, { allowText = it }, label = { Text("Allowed app package names (comma separated)") }, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Switch(checked = stayConnected, onCheckedChange = { stayConnected = it })
                    Text("Stay connected so my other devices can control this phone")
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Switch(checked = shareLocation, onCheckedChange = { on ->
                        if (on && !PhoneLocation.permitted(context)) locationPermission.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                        else { shareLocation = on; settings.shareLocation = on }
                    })
                    Text("Share this phone's approximate location with IRA (for weather where you are and \"where am I?\")")
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Switch(checked = listenInBackground, onCheckedChange = { on -> listenInBackground = on; settings.listenInBackground = on })
                    Text("Keep listening for \"IRA\" when the app is in the background (uses more battery; a notification shows while it listens)")
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Switch(checked = readMessages, onCheckedChange = { on ->
                        readMessages = on; settings.readMessages = on
                        if (on && !Messages.allowed(context)) context.startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    })
                    Text("Read my incoming WhatsApp and text messages aloud (turn on \"IRA\" under notification access); say \"reply ...\" to answer")
                }
                if (!canCall)
                    OutlinedButton(onClick = { callPermission.launch(Manifest.permission.CALL_PHONE) }) {
                        Text("Let IRA place calls by itself (after you say yes)")
                    }
                if (!canReadContacts)
                    OutlinedButton(onClick = { contactsPermission.launch(Manifest.permission.READ_CONTACTS) }) {
                        Text("Let IRA find your contacts' numbers (for calls and messages by name)")
                    }
                if (!WhatsAppSender.enabled(context))
                    OutlinedButton(onClick = { context.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) {
                        Text("Let IRA press Send in WhatsApp (turn on \"IRA\" in Accessibility)")
                    }
                if (listenInBackground && !android.provider.Settings.canDrawOverlays(context))
                    OutlinedButton(onClick = {
                        context.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:${context.packageName}")))
                    }) { Text("Let IRA open apps from the background (\"display over other apps\")") }
                Button(onClick = { savePairing(false); sendRequest("ping", true) }) { Text("Test connection") }
                Button(onClick = { savePairing() }) { Text("Save and continue") }
                Text(statusMessage)
            }
        } else {
            Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AssistChip(onClick = {}, label = { Text(shownStatus) })
                    FilterChip(selected = handsFree, onClick = {
                        if (!handsFree && !micGranted) { permissionDialog = true; return@FilterChip }
                        handsFree = !handsFree
                        settings.handsFree = handsFree
                        if (!handsFree) { HandsFree.followUpEnds.set(0); HandsFreeService.stop(context) }
                        else speak("Say IRA when you need me.")
                    }, label = { Text(if (handsFree) "Say \"IRA\": on" else "Say \"IRA\": off") })
                    TextButton(onClick = { showSettings = true }) { Text("Settings") }
                }
                // The JARVIS core; the conversation stays hidden, only IRA's last words show as a caption.
                IraCore(coreState, if (listening) micLevel else wakeLevel, Modifier.weight(1f).fillMaxWidth())
                val caption = transcript.lastOrNull { it.who == "IRA" }?.text.orEmpty()
                Text(when (coreState) { CoreState.LISTENING -> "Listening…"; CoreState.THINKING -> "Thinking…"; else -> caption },
                    Modifier.fillMaxWidth(), color = CorePalette.of(coreState), textAlign = TextAlign.Center, maxLines = 3,
                    style = MaterialTheme.typography.bodyLarge)
                if (handsFree && wakeStatus.isNotEmpty())
                    Text(wakeStatus, Modifier.fillMaxWidth(), color = Color.White.copy(alpha = 0.5f),
                        textAlign = TextAlign.Center, maxLines = 2, style = MaterialTheme.typography.bodySmall)
                if (speechError.isNotBlank()) Text(speechError, color = MaterialTheme.colorScheme.error)
                Box(Modifier.fillMaxWidth().height(104.dp).pointerInput(recognizer) {
                    detectTapGestures(onPress = {
                        holding = true
                        stopSpeech()
                        if (recognizer != null) {
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                beginListening(recognizer, { listening = true }, { heard -> listening = false; input = heard; if (heard.isNotBlank()) sendRequest(heard) }, { message -> listening = false; speechError = message }, { micLevel = it })
                            } else permissionDialog = true
                        } else speechError = "Speech recognition is unavailable on this device. Type your message instead."
                        val released = tryAwaitRelease()
                        holding = false
                        if (released && recognizer != null && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) runCatching { recognizer.stopListening() }
                        // A very quick tap can leave the speech service without an answer: give up
                        // after 6 s so IRA (and hands-free) never stays stuck on "Listening...".
                        scope.launch {
                            kotlinx.coroutines.delay(6_000)
                            if (listening && !holding) { runCatching { recognizer?.cancel() }; listening = false }
                        }
                    })
                }, contentAlignment = Alignment.Center) {
                    Surface(color = CorePalette.of(coreState).copy(alpha = if (listening) 0.35f else 0.16f), contentColor = CorePalette.of(coreState),
                        border = BorderStroke(1.dp, CorePalette.of(coreState).copy(alpha = 0.7f)),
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
        val local = pending
        if (local != null) {
            AlertDialog(onDismissRequest = { pending = null }, title = { Text("Confirm action") }, text = { Text(pendingPhrase) },
                confirmButton = {
                    TextButton(onClick = { approvePending(local) }) { Text("Yes") }
                },
                dismissButton = { TextButton(onClick = { pending = null; speak("Okay, I won't do that.") }) { Text("No") } })
        } else confirmations.firstOrNull()?.let { item ->
            // A risky action on another device: only an explicit Yes approves it.
            LaunchedEffect(item.confirmation.id) { speak(item.confirmation.question) }
            AlertDialog(onDismissRequest = { answer(item, false) }, title = { Text("Confirm action") }, text = { Text(item.confirmation.question) },
                confirmButton = { TextButton(onClick = { answer(item, true) }) { Text("Yes") } },
                dismissButton = { TextButton(onClick = { answer(item, false) }) { Text("No") } })
        }
        if (permissionDialog) {
            AlertDialog(onDismissRequest = { permissionDialog = false }, title = { Text("Microphone access") },
                text = { Text("IRA uses the microphone while you hold the talk button, and, if you turn on Say \"IRA\", while the app is on screen to hear its name. Your speech is transcribed by the phone's speech service and only the resulting text is sent to your configured brain.") },
                confirmButton = { TextButton(onClick = { permissionDialog = false; audioPermission.launch(Manifest.permission.RECORD_AUDIO) }) { Text("Continue") } },
                dismissButton = { TextButton(onClick = { permissionDialog = false; speechError = "Microphone permission was not requested." }) { Text("Cancel") } })
        }
        if (cameraDialog) {
            AlertDialog(onDismissRequest = { cameraDialog = false; pendingCameraAction = null }, title = { Text("Flashlight access") },
                text = { Text("Android requires camera permission to switch the phone's torch on or off. IRA does not capture or store camera images.") },
                confirmButton = { TextButton(onClick = { cameraDialog = false; cameraPermission.launch(Manifest.permission.CAMERA) }) { Text("Continue") } },
                dismissButton = { TextButton(onClick = { cameraDialog = false; pendingCameraAction = null }) { Text("Cancel") } })
        }
      }
    }
}

private fun beginListening(recognizer: SpeechRecognizer?, started: () -> Unit, result: (String) -> Unit, failed: (String) -> Unit, level: (Float) -> Unit = {}) {
    if (recognizer == null) return
    runCatching { recognizer.cancel() }
    // Some phones (realme's on-device recognizer) return an empty final result, so the live
    // (partial) words are kept and used instead.
    var partial = ""
    var finished = false
    fun finish(text: String?, error: String) {
        if (finished) return
        finished = true
        val words = text?.takeIf { it.isNotBlank() } ?: partial.takeIf { it.isNotBlank() }
        if (words != null) result(words) else failed(error)
    }
    recognizer.setRecognitionListener(object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { started() }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) { level(((rmsdB + 2f) / 12f).coerceIn(0f, 1f)) }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onError(error: Int) { finish(null, when (error) {
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_NO_MATCH -> "I didn't hear anything. Hold the talk button and try again."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required for voice input."
            else -> "Speech recognition failed. Please try again or type your message."
        }) }
        override fun onResults(results: Bundle?) {
            finish(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull(), "I didn't hear anything. Hold the talk button and try again.")
        }
        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { partial = it }
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    })
    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        // expect IRA's name, so the recognizer writes "IRA" instead of a similar word (Android 13+)
        if (android.os.Build.VERSION.SDK_INT >= 33)
            putExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, arrayListOf("IRA", "Hey IRA"))
    }
    recognizer.startListening(intent)
}
