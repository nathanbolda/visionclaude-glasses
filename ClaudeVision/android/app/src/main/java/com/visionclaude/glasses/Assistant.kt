package com.visionclaude.glasses

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Ties it together: listen -> (photo) -> send to Claude on the Mac -> speak the reply.
 * One instance for the whole app (see [VisionClaudeApp]).
 */
class Assistant(private val context: Context, private val scope: CoroutineScope) {

    enum class Phase { IDLE, LISTENING, THINKING, SPEAKING }

    data class Line(val fromUser: Boolean, val text: String, val hadPhoto: Boolean = false)

    data class UiState(
        val phase: Phase = Phase.IDLE,
        val partial: String = "",
        val lines: List<Line> = emptyList(),
        val error: String = "",
        val running: Boolean = false,
    )

    private val _ui = MutableStateFlow(UiState())
    private val _settingsFlow = MutableStateFlow(SettingsStore.load(context))
    /** Current settings, for the screen. */
    val settingsFlow: StateFlow<AppSettings> = _settingsFlow.asStateFlow()
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    var settings: AppSettings = SettingsStore.load(context)
        private set

    val channel = ChannelClient(context, scope)
    val glasses = GlassesManager(context, scope)
    val phoneCamera = PhoneCamera(context)

    /** A "look" photo can be taken right now, from whichever camera is chosen. */
    val canLook: Boolean
        get() = if (settings.usePhoneCamera) phoneCamera.isReady else glasses.status.value.isReady
    private val voice = Voice(context)

    private var turnJob: Job? = null
    private var speakJob: Job? = null
    private var thinkingTimeout: Job? = null
    /** A reply that arrived while the mic was open; spoken when listening ends. */
    private var heldReply: ChannelClient.Reply? = null

    init {
        glasses.onButton = { look -> talk(look) }
        scope.launch {
            channel.replies.collect { reply -> onReply(reply) }
        }
    }

    /** Connects to the Mac and the glasses; called when the background service starts. */
    fun start() {
        _ui.update { it.copy(running = true, error = "") }
        channel.connect(settings)
        glasses.start()
    }

    fun stop() {
        cancelTurn()
        channel.disconnect()
        glasses.stop()
        _ui.update { it.copy(running = false, phase = Phase.IDLE) }
    }

    fun updateSettings(new: AppSettings) {
        // Only a change of address or token needs a new connection to the Mac.
        val reconnect = new.host != settings.host || new.awayHost != settings.awayHost ||
            new.port != settings.port || new.token != settings.token
        settings = new
        _settingsFlow.value = new
        if (!SettingsStore.save(context, new)) {
            showError("Couldn't store the token securely on this phone; it will be used until the app closes.")
        }
        if (_ui.value.running && reconnect) channel.connect(new)
    }

    fun setUsePhoneCamera(on: Boolean) = updateSettings(settings.copy(usePhoneCamera = on))

    /**
     * Glasses button or the on-screen button. While a reply is playing it interrupts
     * and listens instead. [look] also sends a photo from the glasses.
     */
    fun talk(look: Boolean) {
        // Pressing again while listening (glasses button or screen) stops listening.
        if (_ui.value.phase == Phase.LISTENING) {
            cancelTurn()
            voice.chimeStopped()
            return
        }
        cancelTurn()
        thinkingTimeout?.cancel()
        turnJob = scope.launch {
            _ui.update { it.copy(phase = Phase.LISTENING, partial = "", error = "") }
            voice.chimeListening()
            val glassesCam = !settings.usePhoneCamera
            if (look && glassesCam) glasses.prewarmCamera()
            var warmed = look || !glassesCam
            val heard = try {
                // A recognizer that never answers (mic busy, Bluetooth dropped) must not
                // leave it stuck listening with the phone in a pocket.
                withTimeoutOrNull(LISTEN_LIMIT_MS) {
                    voice.listen(settings.useGlassesMic) { partial ->
                        _ui.update { it.copy(partial = partial) }
                        if (!warmed && wantsToLook(partial) && glasses.status.value.isReady) {
                            warmed = true
                            glasses.prewarmCamera()
                        }
                    }
                }
            } catch (e: IllegalStateException) {
                showError(e.message ?: "Speech recognition isn't available.")
                null
            }
            if (heard.isNullOrBlank()) {
                voice.chimeStopped()
                _ui.update { it.copy(phase = Phase.IDLE, partial = "") }
                playHeldReply()
                return@launch
            }
            send(heard, look || wantsToLook(heard))
            playHeldReply()
        }
    }

    /** Speaks a reply that came in while the mic was open (see [onReply]). */
    private fun playHeldReply() {
        val r = heldReply ?: return
        heldReply = null
        speak(r)
    }

    /** Typed in the app instead of spoken. */
    fun sendTyped(text: String, look: Boolean) {
        if (text.isBlank()) return
        cancelTurn()
        thinkingTimeout?.cancel()
        turnJob = scope.launch { send(text.trim(), look || wantsToLook(text)) }
    }

    private suspend fun send(text: String, look: Boolean) {
        _ui.update { it.copy(phase = Phase.THINKING, partial = "") }
        val fromPhone = settings.usePhoneCamera
        val photo = when {
            !look -> null
            fromPhone && phoneCamera.isReady -> withTimeoutOrNull(8_000) { phoneCamera.takePhoto() }
            fromPhone -> { showError("Open VisionClaude on screen to use the phone camera. Sent without a photo."); null }
            glasses.status.value.isReady -> withTimeoutOrNull(12_000) { glasses.takePhoto() }
            else -> { showError("Glasses aren't connected. Sent without a photo."); null }
        }
        // The server only knows these two names: "iphone" = phone, "rayban" = glasses.
        val source = if (photo != null && !fromPhone) "rayban" else "iphone"
        val id = channel.send(text, photo, source)
        addLine(Line(fromUser = true, text = text, hadPhoto = photo != null))
        if (id == null) {
            _ui.update { it.copy(phase = Phase.IDLE) }
            sayLocally("I can't reach your Mac right now.")
            return
        }
        voice.chimeSent()
        thinkingTimeout?.cancel()
        thinkingTimeout = scope.launch {
            delay(45_000)
            if (_ui.value.phase == Phase.THINKING) {
                _ui.update { it.copy(phase = Phase.IDLE) }
                showError("No answer from Claude. Check the Claude Code window on your Mac.")
            }
        }
    }

    private fun onReply(reply: ChannelClient.Reply) {
        thinkingTimeout?.cancel()
        addLine(Line(fromUser = false, text = reply.text))
        // Don't talk over an open mic: the recognizer would hear Claude's own voice.
        if (_ui.value.phase == Phase.LISTENING) {
            heldReply = reply
            return
        }
        speak(reply)
    }

    private fun speak(reply: ChannelClient.Reply) {
        speakJob?.cancel()
        speakJob = scope.launch {
            _ui.update { it.copy(phase = Phase.SPEAKING) }
            val file = reply.audioPath?.let { channel.downloadAudio(it, context.cacheDir) }
            val played = file != null && voice.play(file)
            if (!played) voice.speak(reply.text)
            // Still waiting on a newer question? Go back to "thinking" rather than idle.
            val waiting = thinkingTimeout?.isActive == true
            _ui.update { it.copy(phase = if (waiting) Phase.THINKING else Phase.IDLE) }
            speakJob = null // finished; talk() below must not cancel this coroutine
            // A question back: listen for the answer without another button press.
            if (!waiting && reply.text.trim().endsWith("?")) talk(look = false)
        }
    }

    private fun sayLocally(text: String) {
        addLine(Line(fromUser = false, text = text))
        speakJob?.cancel()
        speakJob = scope.launch { voice.speak(text) }
    }

    /** Stops listening or speaking (tap on screen). */
    fun cancelTurn() {
        heldReply = null
        turnJob?.cancel()
        speakJob?.cancel()
        voice.stopSpeaking()
        if (_ui.value.phase != Phase.THINKING) _ui.update { it.copy(phase = Phase.IDLE, partial = "") }
    }

    private fun addLine(line: Line) {
        _ui.update { it.copy(lines = (it.lines + line).takeLast(100)) }
    }

    private fun showError(message: String) {
        Log.w(TAG, message)
        _ui.update { it.copy(error = message) }
    }

    fun shutdown() {
        stop()
        voice.shutdown()
    }

    companion object {
        private const val TAG = "Assistant"

        private const val LISTEN_LIMIT_MS = 30_000L

        // Phrases about what's in front of you: "what is this", "look at that", "can you see",
        // "read this", "this lamp". Plain "this"/"see" alone ("remember: this is Sarah",
        // "see you later") don't count, so ordinary questions don't take a photo.
        private val LOOK_WORDS = Regex(
            """\b(what('s| is| are) (this|that|these|those|it)|look(ing)? at|take a look|(can|do) you see|what do you see|read (this|that|it|the)|in front of me|what am i (looking at|holding|seeing)|(this|that) (one|thing|lamp|light|sign|plant|box|screen|label|menu|building|car|dog|cat|bottle|book))\b""",
            RegexOption.IGNORE_CASE,
        )

        fun wantsToLook(text: String): Boolean = LOOK_WORDS.containsMatchIn(text)
    }
}
