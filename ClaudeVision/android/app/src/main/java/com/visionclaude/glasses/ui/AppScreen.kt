package com.visionclaude.glasses.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.ui.draw.clip
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.RegistrationState
import com.visionclaude.glasses.Assistant
import com.visionclaude.glasses.ChannelClient
import kotlinx.coroutines.flow.MutableStateFlow

val Orange = Color(0xFFE87B35)
private val Green = Color(0xFF4ADE80)
private val Yellow = Color(0xFFFACC15)
private val Red = Color(0xFFF87171)

@Composable
fun AppScreen(
    assistant: Assistant,
    permissionsOk: MutableStateFlow<Boolean>,
    cameraAllowed: MutableStateFlow<Boolean?>,
    onGrantPermissions: () -> Unit,
    onConnectGlasses: () -> Unit,
    onDisconnectGlasses: () -> Unit,
    onAllowCamera: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    var showSettings by rememberSaveable { mutableStateOf(!assistant.settings.hasUsableHost) }
    MaterialTheme(colorScheme = darkColorScheme(primary = Orange, background = Color(0xFF111111))) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xFF111111))
                .safeDrawingPadding()
                .imePadding(),
        ) {
            if (showSettings) {
                SettingsScreen(
                    initial = assistant.settings,
                    onSave = { assistant.updateSettings(it); showSettings = false },
                    onCancel = { showSettings = false },
                )
            } else {
                MainScreen(
                    assistant, permissionsOk, cameraAllowed, onGrantPermissions, onConnectGlasses,
                    onDisconnectGlasses, onAllowCamera, onStart, onStop, onOpenSettings = { showSettings = true },
                )
            }
        }
    }
}

@Composable
private fun MainScreen(
    assistant: Assistant,
    permissionsOkFlow: MutableStateFlow<Boolean>,
    cameraAllowedFlow: MutableStateFlow<Boolean?>,
    onGrantPermissions: () -> Unit,
    onConnectGlasses: () -> Unit,
    onDisconnectGlasses: () -> Unit,
    onAllowCamera: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val ui by assistant.ui.collectAsStateWithLifecycle()
    val mac by assistant.channel.state.collectAsStateWithLifecycle()
    val glasses by assistant.glasses.status.collectAsStateWithLifecycle()
    val permissionsOk by permissionsOkFlow.collectAsStateWithLifecycle()
    val cameraAllowed by cameraAllowedFlow.collectAsStateWithLifecycle()
    val settings by assistant.settingsFlow.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var phoneCamGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val phoneCamPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        phoneCamGranted = ok
        if (ok) assistant.setUsePhoneCamera(true)
    }

    // Ask the SDK once registered whether the camera is already allowed.
    LaunchedEffect(glasses.isRegistered) {
        if (glasses.isRegistered && cameraAllowedFlow.value == null) {
            cameraAllowedFlow.value = assistant.glasses.cameraPermissionGranted()
        }
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("VisionClaude", color = Orange, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(onClick = onOpenSettings) { Text("Settings") }
        }
        Spacer(Modifier.height(8.dp))

        if (!permissionsOk) {
            Notice("VisionClaude needs Bluetooth (for the glasses) and the microphone.") {
                Button(onClick = onGrantPermissions) { Text("Allow") }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1C1C1C)), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val (macColor, macText) = when (val m = mac) {
                    is ChannelClient.State.Connected -> Green to "Mac connected (${m.route})"
                    is ChannelClient.State.Connecting -> Yellow to ("Connecting to Mac… " + m.note)
                    is ChannelClient.State.Problem -> Red to m.message
                    ChannelClient.State.Off -> Color.Gray to "Not started"
                }
                StatusRow(macColor, macText)

                val (gColor, gText) = when {
                    !glasses.initialized -> Color.Gray to "Glasses: waiting for Bluetooth permission"
                    glasses.registration == RegistrationState.REGISTERING -> Yellow to "Glasses: finish approving in Meta AI"
                    !glasses.isRegistered -> Red to "Glasses: not connected to this app yet"
                    glasses.session == DeviceSessionState.STARTED ->
                        Green to ("Glasses ready" + if (glasses.cameraOn) " · camera on" else "")
                    glasses.session == DeviceSessionState.STARTING -> Yellow to "Glasses: connecting…"
                    glasses.session == DeviceSessionState.PAUSED -> Yellow to "Glasses: paused"
                    else -> Color.Gray to "Glasses: connected to app, session not running"
                }
                StatusRow(gColor, gText)
                if (glasses.message.isNotBlank()) Text(glasses.message, color = Color.Gray, fontSize = 12.sp)

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!glasses.isRegistered) {
                        OutlinedButton(onClick = onConnectGlasses, enabled = glasses.initialized) { Text("Connect glasses (Meta AI)") }
                    } else if (cameraAllowed != true) {
                        OutlinedButton(onClick = onAllowCamera) { Text("Allow glasses camera") }
                    } else {
                        TextButton(onClick = onDisconnectGlasses) { Text("Disconnect glasses", color = Color.Gray) }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Camera:", color = Color.LightGray)
            FilterChip(
                selected = !settings.usePhoneCamera,
                onClick = { assistant.setUsePhoneCamera(false) },
                label = { Text("Glasses") },
            )
            FilterChip(
                selected = settings.usePhoneCamera,
                onClick = {
                    if (phoneCamGranted) assistant.setUsePhoneCamera(true)
                    else phoneCamPermission.launch(Manifest.permission.CAMERA)
                },
                label = { Text("Phone") },
            )
        }
        if (settings.usePhoneCamera && phoneCamGranted) {
            PhoneCameraPreview(assistant)
            Text("Point the back camera at it, then tap Look & talk (or say \"what is this\").",
                color = Color.Gray, fontSize = 12.sp)
        }

        Spacer(Modifier.height(12.dp))
        if (!ui.running) {
            Button(onClick = onStart, enabled = permissionsOk, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text("Start", fontSize = 18.sp)
            }
        } else {
            OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text("Stop") }
        }

        if (ui.error.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(ui.error, color = Red, fontSize = 13.sp)
        }

        Spacer(Modifier.height(12.dp))
        Text(
            when (ui.phase) {
                Assistant.Phase.IDLE -> if (ui.running) "Press the glasses' capture button, or tap Talk." else ""
                Assistant.Phase.LISTENING -> "Listening… " + ui.partial
                Assistant.Phase.THINKING -> "Claude is thinking…"
                Assistant.Phase.SPEAKING -> "Speaking (tap Stop to interrupt)"
            },
            color = Color.LightGray,
        )

        val listState = rememberLazyListState()
        LaunchedEffect(ui.lines.size) { if (ui.lines.isNotEmpty()) listState.animateScrollToItem(ui.lines.size - 1) }
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 8.dp)) {
            items(ui.lines) { line ->
                Text(
                    (if (line.fromUser) "You: " else "Claude: ") + line.text + if (line.hadPhoto) "  📷" else "",
                    color = if (line.fromUser) Color.White else Orange,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
        }

        val busy = ui.phase == Assistant.Phase.LISTENING || ui.phase == Assistant.Phase.SPEAKING
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { if (busy) assistant.cancelTurn() else assistant.talk(look = false) },
                enabled = ui.running,
                modifier = Modifier.weight(1f).height(56.dp),
                shape = RoundedCornerShape(12.dp),
            ) { Text(if (busy) "Stop" else "Talk", fontSize = 18.sp) }
            Button(
                onClick = { assistant.talk(look = true) },
                enabled = ui.running && !busy && (if (settings.usePhoneCamera) phoneCamGranted else glasses.isReady),
                modifier = Modifier.weight(1f).height(56.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF333333)),
            ) { Text("Look & talk", fontSize = 18.sp, color = Color.White) }
        }

        var typed by remember { mutableStateOf("") }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
            OutlinedTextField(
                value = typed,
                onValueChange = { typed = it },
                placeholder = { Text("Or type a message") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            TextButton(
                onClick = { assistant.sendTyped(typed, look = false); typed = "" },
                enabled = ui.running && typed.isNotBlank(),
            ) { Text("Send") }
        }
    }
}

/** Live view from the phone's back camera; the camera runs only while this is on screen. */
@Composable
private fun PhoneCameraPreview(assistant: Assistant) {
    val owner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val view = remember { PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    DisposableEffect(owner) {
        assistant.phoneCamera.bind(owner, view)
        onDispose { assistant.phoneCamera.unbind() }
    }
    AndroidView(
        factory = { view },
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .padding(top = 8.dp)
            .clip(RoundedCornerShape(12.dp)),
    )
}

@Composable
private fun StatusRow(color: Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).background(color, CircleShape))
        Spacer(Modifier.width(8.dp))
        Text(text, color = Color.White, fontSize = 14.sp)
    }
}

@Composable
private fun Notice(text: String, action: @Composable () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF3A2A1A)), modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Column(Modifier.padding(12.dp)) {
            Text(text, color = Color.White)
            Spacer(Modifier.height(8.dp))
            action()
        }
    }
}
