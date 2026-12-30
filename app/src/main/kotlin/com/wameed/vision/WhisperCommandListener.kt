package com.wameed.vision

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Push-to-talk recognition with Whisper running inside the app (no Google services, no network).
 * A beep marks the moment to speak; recording stops by itself after a short silence.
 */
internal class WhisperCommandListener(private val context: Context) {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "wameed-whisper").apply { isDaemon = true }
    }
    private val listening = AtomicBoolean(false)

    // Loading takes seconds, so it happens once on the worker thread. A failure is kept to show it to the user.
    private val recognizer: Result<OfflineRecognizer> by lazy {
        runCatching(::createRecognizer).onFailure { Log.e(TAG, "speech model failed to load", it) }
    }

    fun preload() {
        worker.execute { recognizer }
    }

    /** [onUnavailable] says why the model or microphone cannot be used, in words that can be reported back. */
    fun listen(onText: (String) -> Unit, onSilence: () -> Unit, onUnavailable: (String) -> Unit) {
        if (!listening.compareAndSet(false, true)) return
        worker.execute {
            try {
                val engine = recognizer.getOrElse { error("speech model: ${it.javaClass.simpleName} ${it.message}") }
                val samples = record()
                val text = if (samples.isEmpty()) "" else transcribe(engine, louder(samples))
                if (text.isBlank()) onSilence() else onText(text)
            } catch (expected: IllegalStateException) {
                Log.e(TAG, "listening failed", expected)
                onUnavailable(expected.message.orEmpty())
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

    /** Empty if nobody spoke. RECORD_AUDIO is checked by the caller. */
    private fun record(): FloatArray {
        beep()
        // Some phones refuse the recognition source, so the plain microphone is tried after it.
        return runCatching { record(MediaRecorder.AudioSource.VOICE_RECOGNITION) }
            .getOrElse { record(MediaRecorder.AudioSource.MIC) }
    }

    @SuppressLint("MissingPermission")
    private fun record(source: Int): FloatArray {
        val recorder = AudioRecord(
            source,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            SAMPLE_RATE * Short.SIZE_BYTES,
        )
        return try {
            check(recorder.state == AudioRecord.STATE_INITIALIZED) { "microphone did not open" }
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "microphone did not start" }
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
            check(read > 0) { "microphone read error $read" }
            for (i in 0 until read) collected.add(chunk[i] / PCM_SCALE)
        } while (!endpointer.accept(chunk, read))
        check(collected.any { it != 0f }) { "microphone gives only silence (muted by the phone)" }
        val peak = collected.maxOf { abs(it) }
        ThinkingLog.add(
            "المايك: ${collected.size / SAMPLE_RATE_PER_TENTH / CHUNKS_PER_SECOND.toFloat()} ثانية، " +
                "أعلى صوت ${(peak * PERCENT).toInt()}%، ${if (endpointer.heardSpeech) "فيه كلام" else "مفيش كلام"}",
        )
        return if (endpointer.heardSpeech) collected.toFloatArray() else FloatArray(0)
    }

    /** Some phones record very quietly; the recognizer does much better at a normal level. */
    private fun louder(samples: FloatArray): FloatArray {
        val gain = (TARGET_PEAK / samples.maxOf { abs(it) }).coerceIn(1f, MAX_GAIN)
        return FloatArray(samples.size) { samples[it] * gain }
    }

    private fun beep() {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, BEEP_VOLUME)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, BEEP_MS)
            Thread.sleep((BEEP_MS + BEEP_SETTLE_MS).toLong())
            tone.release()
        }
    }

    /** The Egyptian fine-tune is converted locally (tools/convert_egyptian_whisper.py), so it may be absent. */
    private fun modelName(): String {
        val files = context.assets.list(MODEL_DIR).orEmpty()
        return if ("$EGYPTIAN-encoder.int8.onnx" in files) EGYPTIAN else "base"
    }

    private fun createRecognizer(): OfflineRecognizer = createRecognizer("$MODEL_DIR/${modelName()}")

    private fun createRecognizer(model: String): OfflineRecognizer = OfflineRecognizer(
        assetManager = context.assets,
        config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = FEATURE_DIM),
            modelConfig = OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = "$model-encoder.int8.onnx",
                    decoder = "$model-decoder.int8.onnx",
                    language = "ar",
                    task = "transcribe",
                ),
                tokens = "$model-tokens.txt",
                modelType = "whisper",
                numThreads = DECODE_THREADS,
            ),
        ),
    )

    private companion object {
        const val TAG = "WameedSpeech"
        const val MODEL_DIR = "models/whisper"
        const val EGYPTIAN = "egyptian-small"
        const val SAMPLE_RATE = 16_000
        const val FEATURE_DIM = 80
        const val CHUNKS_PER_SECOND = 10
        const val DECODE_THREADS = 4
        const val PCM_SCALE = 32_768f
        const val SAMPLE_RATE_PER_TENTH = 1_600
        const val PERCENT = 100
        const val TARGET_PEAK = 0.9f
        const val MAX_GAIN = 20f
        const val BEEP_VOLUME = 80
        const val BEEP_MS = 150
        const val BEEP_SETTLE_MS = 100
    }
}
