package app.commandcenter.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import app.commandcenter.core.Prefs
import java.util.Locale

/** Push-to-talk speech-to-text + text-to-speech using Android's built-in engines (no always-on listening). */
class Voice(private val ctx: Context) {
    private var rec: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    fun locale(): Locale = Prefs.voiceLang.takeIf { it.isNotBlank() }?.let { Locale.forLanguageTag(it) } ?: Locale.getDefault()

    fun recognitionAvailable() = SpeechRecognizer.isRecognitionAvailable(ctx)

    /** Call after RECORD_AUDIO is granted. Prefers offline recognition when a language pack is installed. */
    fun listen(onPartial: (String) -> Unit, onFinal: (String) -> Unit, onError: (String) -> Unit) {
        stopListening()
        val r = SpeechRecognizer.createSpeechRecognizer(ctx); rec = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(b: Bundle?) { onFinal(b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()) }
            override fun onPartialResults(b: Bundle?) { b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let(onPartial) }
            override fun onError(e: Int) { onError(when (e) { SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't catch that."; SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "No connection and no offline speech pack. Install one in Android Settings → Language → Speech."; else -> "Speech error $e" }) }
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(t: Int, b: Bundle?) {}
        })
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        })
    }

    fun stopListening() { rec?.stopListening(); rec?.destroy(); rec = null }

    fun speak(text: String) {
        val speakIt = {
            tts?.language = locale()
            tts?.speak(text.take(1500), TextToSpeech.QUEUE_FLUSH, null, "cc")
        }
        if (tts != null && ttsReady) { speakIt(); return }
        tts = TextToSpeech(ctx.applicationContext) { st -> if (st == TextToSpeech.SUCCESS) { ttsReady = true; speakIt() } }
    }

    fun stopSpeaking() { tts?.stop() }
    fun release() { stopListening(); tts?.shutdown(); tts = null; ttsReady = false }
}
