package com.wameed.vision

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Push-to-talk recognition with Whisper running inside the app (no Google services, no network).
 * A beep marks the moment to speak; recording stops by itself after a short silence.
 */
internal class WhisperCommandListener(private val context: Context) {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "wameed-whisper").apply { isDaemon = true }
    }
    private val listening = AtomicBoolean(false)

    // Loading takes seconds, so it happens once on the worker thread. Null means this device cannot run it.
    private val recognizer: OfflineRecognizer? by lazy { runCatching(::createRecognizer).getOrNull() }

    fun preload() {
        worker.execute { recognizer }
    }

    /** [onUnavailable] is called when the model or microphone cannot be used, so the caller can fall back. */
    fun listen(onText: (String) -> Unit, onSilence: () -> Unit, onUnavailable: () -> Unit) {
        if (!listening.compareAndSet(false, true)) return
        worker.execute {
            try {
                val engine = recognizer
                val samples = if (engine == null) null else record()
                when {
                    engine == null || samples == null -> onUnavailable()
                    samples.isEmpty() -> onSilence()
                    else -> {
                        val text = transcribe(engine, samples)
                        if (text.isBlank()) onSilence() else onText(text)
                    }
                }
            } finally {
                listening.set(false)
            }
        }
    }

    private fun transcribe(engine: OfflineRecognizer, samples: FloatArray): String {
        val stream = engine.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            engine.decode(stream)
            engine.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    /** Null if the microphone cannot be opened, empty if nobody spoke. RECORD_AUDIO is checked by the caller. */
    @SuppressLint("MissingPermission")
    private fun record(): FloatArray? {
        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                SAMPLE_RATE * Short.SIZE_BYTES,
            )
        }.getOrNull()
        if (recorder?.state != AudioRecord.STATE_INITIALIZED) {
            recorder?.release()
            return null
        }
        return try {
            beep()
            recorder.startRecording()
            capture(recorder)
        } finally {
            recorder.release()
        }
    }

    private fun capture(recorder: AudioRecord): FloatArray {
        val endpointer = SpeechEndpointer()
        val chunk = ShortArray(SAMPLE_RATE / CHUNKS_PER_SECOND)
        val collected = ArrayList<Float>()
        do {
            val read = recorder.read(chunk, 0, chunk.size)
            for (i in 0 until read) collected.add(chunk[i] / PCM_SCALE)
        } while (read > 0 && !endpointer.accept(chunk, read))
        return if (endpointer.heardSpeech) collected.toFloatArray() else FloatArray(0)
    }

    private fun beep() {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, BEEP_VOLUME)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, BEEP_MS)
            Thread.sleep((BEEP_MS + BEEP_SETTLE_MS).toLong())
            tone.release()
        }
    }

    private fun createRecognizer(): OfflineRecognizer = OfflineRecognizer(
        assetManager = context.assets,
        config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = FEATURE_DIM),
            modelConfig = OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = "models/whisper/base-encoder.int8.onnx",
                    decoder = "models/whisper/base-decoder.int8.onnx",
                    language = "ar",
                    task = "transcribe",
                ),
                tokens = "models/whisper/base-tokens.txt",
                modelType = "whisper",
                numThreads = DECODE_THREADS,
            ),
        ),
    )

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val FEATURE_DIM = 80
        const val CHUNKS_PER_SECOND = 10
        const val DECODE_THREADS = 4
        const val PCM_SCALE = 32_768f
        const val BEEP_VOLUME = 80
        const val BEEP_MS = 150
        const val BEEP_SETTLE_MS = 100
    }
}
