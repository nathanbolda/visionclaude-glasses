package com.visionclaude.glasses

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class VisionClaudeApp : Application() {
    /** Main-thread scope for the app's lifetime (speech APIs need the main thread). */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var assistant: Assistant
        private set

    override fun onCreate() {
        super.onCreate()
        assistant = Assistant(this, appScope)
    }
}
