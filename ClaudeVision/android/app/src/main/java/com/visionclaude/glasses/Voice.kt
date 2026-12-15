package com.visionclaude.glasses

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Speech in (Android's speech recognizer) and out (reply audio from the Mac, or the
 * phone's own voice), routed through the glasses when they're connected.
 * Everything here runs on the main thread, as SpeechRecognizer requires.
 */
class Voice(private val context: Context) {

    private val audio = context.getSystemService(AudioManager::class.java)
    private var recognizer: SpeechRecognizer? = null
    private var player: MediaPlayer? = null
    private val tones = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 70) }.getOrNull()

    private val ttsReady = CompletableDeferred<Boolean>()
    private val tts = TextToSpeech(context) { status ->
        ttsReady.complete(status == TextToSpeech.SUCCESS)
    }.apply {
        setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
    }

    val canRecognize: Boolean get() = SpeechRecognizer.isRecognitionAvailable(context)

    // MARK: - Chimes (same meaning as on iPhone)

    fun chimeListening() { tones?.startTone(ToneGenerator.TONE_PROP_BEEP, 120) }
    fun chimeSent() { tones?.startTone(ToneGenerator.TONE_PROP_ACK, 150) }
    fun chimeStopped() { tones?.startTone(ToneGenerator.TONE_PROP_NACK, 150) }

    // MARK: - Listening

    /**
     * Listens for one sentence and returns it, or null if nothing was said.
     * [onPartial] gets the words so far (used to switch the camera on early on "look").
     */
    suspend fun listen(useGlassesMic: Boolean, onPartial: (String) -> Unit): String? {
        if (!canRecognize) throw IllegalStateException("No speech recognizer on this phone. Install or enable Google's speech services.")
        var routed = false
        try {
            routed = useGlassesMic && routeToBluetoothMic()
            if (routed) delay(300) // let the Bluetooth mic link come up
            return suspendCancellableCoroutine { cont ->
                val r = SpeechRecognizer.createSpeechRecognizer(context)
                recognizer = r
                r.setRecognitionListener(object : RecognitionListener {
                    override fun onResults(results: Bundle?) {
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                        if (cont.isActive) cont.resume(text?.takeIf { it.isNotBlank() })
                    }
                    override fun onPartialResults(partial: Bundle?) {
                        partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                            ?.takeIf { it.isNotBlank() }?.let(onPartial)
                    }
                    override fun onError(error: Int) {
                        Log.i(TAG, "recognizer error $error")
                        if (cont.isActive) cont.resume(null)
                    }
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                    // Wait for a ~2 s pause before deciding you're done (not every recognizer obeys).
                    .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
                    .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
                r.startListening(intent)
                cont.invokeOnCancellation { r.cancel() }
            }
        } finally {
            recognizer?.destroy()
            recognizer = null
            if (routed) audio.clearCommunicationDevice()
        }
    }

    /** Points recording at the glasses' Bluetooth headset mic, if they're connected. */
    private fun routeToBluetoothMic(): Boolean {
        val bt = audio.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        } ?: return false
        return runCatching { audio.setCommunicationDevice(bt) }.getOrDefault(false)
    }

    // MARK: - Speaking

    /** Plays a reply file (ElevenLabs voice from the Mac). Returns false if it couldn't play. */
    suspend fun play(file: File): Boolean {
        stopSpeaking()
        return suspendCancellableCoroutine { cont ->
            val mp = MediaPlayer()
            player = mp
            try {
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                mp.setDataSource(file.absolutePath)
                mp.setOnCompletionListener { release(it); if (cont.isActive) cont.resume(true) }
                mp.setOnErrorListener { p, _, _ -> release(p); if (cont.isActive) cont.resume(false); true }
                mp.prepare()
                mp.start()
            } catch (e: Exception) {
                release(mp)
                if (cont.isActive) cont.resume(false)
            }
            cont.invokeOnCancellation { release(mp) }
        }
    }

    private fun release(mp: MediaPlayer) {
        runCatching { mp.stop() }
        mp.release()
        if (player === mp) player = null
    }

    /** Says [text] in the phone's voice and returns when it's finished. */
    suspend fun speak(text: String) {
        stopSpeaking()
        if (!ttsReady.await()) return
        val id = "reply-${System.nanoTime()}"
        suspendCancellableCoroutine { cont ->
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { if (utteranceId == id && cont.isActive) cont.resume(Unit) }
                @Suppress("OVERRIDE_DEPRECATION") // still required by the abstract class
                override fun onError(utteranceId: String?) { if (utteranceId == id && cont.isActive) cont.resume(Unit) }
                override fun onError(utteranceId: String?, errorCode: Int) { if (utteranceId == id && cont.isActive) cont.resume(Unit) }
                override fun onStop(utteranceId: String?, interrupted: Boolean) { if (utteranceId == id && cont.isActive) cont.resume(Unit) }
            })
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
            cont.invokeOnCancellation { tts.stop() }
        }
    }

    fun stopSpeaking() {
        player?.let { release(it) }
        tts.stop()
    }

    fun shutdown() {
        stopSpeaking()
        recognizer?.destroy()
        tts.shutdown()
        tones?.release()
    }

    private companion object { const val TAG = "Voice" }
}
