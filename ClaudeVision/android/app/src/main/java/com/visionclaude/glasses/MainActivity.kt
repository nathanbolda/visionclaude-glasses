package com.visionclaude.glasses

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.core.content.ContextCompat
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.visionclaude.glasses.ui.AppScreen
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {

    private val assistant get() = (application as VisionClaudeApp).assistant

    /** Android permissions the app can't work without. */
    private val needed: Array<String>
        get() = buildList {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.toTypedArray()

    private val permissionsOk = MutableStateFlow(false)
    private val cameraAllowed = MutableStateFlow<Boolean?>(null)

    private val androidPermissions = registerForActivityResult(RequestMultiplePermissions()) { result ->
        onPermissionsChanged(result.filterKeys { it != Manifest.permission.POST_NOTIFICATIONS }.values.all { it })
    }

    // Glasses camera permission is granted in the Meta AI app, not by Android.
    private val glassesCameraPermission = registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
        cameraAllowed.value = result.getOrDefault(PermissionStatus.Denied) == PermissionStatus.Granted
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val have = needed.filter { it != Manifest.permission.POST_NOTIFICATIONS }
            .all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
        if (have) onPermissionsChanged(true) else androidPermissions.launch(needed)

        setContent {
            AppScreen(
                assistant = assistant,
                permissionsOk = permissionsOk,
                cameraAllowed = cameraAllowed,
                onGrantPermissions = { androidPermissions.launch(needed) },
                onConnectGlasses = { assistant.glasses.register(this) },
                onDisconnectGlasses = { assistant.glasses.unregister(this) },
                onAllowCamera = { glassesCameraPermission.launch(Permission.CAMERA) },
                onStart = { AssistantService.start(this) },
                onStop = { AssistantService.stop(this) },
            )
        }
    }

    private fun onPermissionsChanged(ok: Boolean) {
        permissionsOk.value = ok
        // The glasses SDK must start after the Bluetooth permission is granted.
        if (ok) assistant.glasses.initialize()
    }
}
