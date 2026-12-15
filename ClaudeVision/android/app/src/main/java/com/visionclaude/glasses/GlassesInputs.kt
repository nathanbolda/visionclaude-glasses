package com.visionclaude.glasses

import android.util.Log
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.inputs.addInputs
import com.meta.wearable.dat.inputs.removeInputs
import com.meta.wearable.dat.inputs.types.InputEvent
import com.meta.wearable.dat.inputs.types.InputsConfiguration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The glasses' capture button, through the SDK's experimental Inputs capability:
 * a single press means "listen", a double press means "look and listen".
 *
 * Inputs is experimental in Meta's SDK. If it isn't available, the on-screen
 * buttons still work.
 */
class GlassesInputs(
    private val scope: CoroutineScope,
    private val onPress: (look: Boolean) -> Unit,
) {
    private var session: DeviceSession? = null
    private var job: Job? = null

    fun attach(s: DeviceSession) {
        if (session === s) return // a resumed session keeps its capabilities
        detach()
        session = s
        // consumeBack = false: leave the glasses' own back gesture alone.
        s.addInputs(InputsConfiguration(consumeBack = false))
            .onSuccess { inputs ->
                job = scope.launch {
                    inputs.events.collect { event ->
                        if (event is InputEvent.Capture) {
                            // Matched by name so this keeps working if Meta adds press types.
                            val press = event.pressType.toString().uppercase()
                            Log.i(TAG, "capture button: $press")
                            when {
                                press.contains("DOUBLE") -> onPress(true)
                                press.contains("SHORT") || press.contains("SINGLE") -> onPress(false)
                            }
                        }
                    }
                }
            }
            .onFailure { error, _ -> Log.w(TAG, "glasses button unavailable: ${error.description}") }
    }

    fun detach() {
        job?.cancel()
        job = null
        session?.let { runCatching { it.removeInputs() } }
        session = null
    }

    private companion object { const val TAG = "GlassesInputs" }
}
