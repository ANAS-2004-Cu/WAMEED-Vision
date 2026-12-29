package com.wameed.vision

import android.content.Context
import android.graphics.Bitmap
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File

/**
 * Reads printed Arabic and English text on the phone itself (Tesseract). Not thread safe: call it from one
 * worker thread.
 */
internal class DocumentReader(private val context: Context) {
    private val mixed: TessBaseAPI by lazy { createEngine("ara+eng") }
    private val arabicOnly: TessBaseAPI by lazy { createEngine("ara") }

    /** The recognised text, or an empty string when nothing was read with enough confidence. */
    fun read(photo: Bitmap): String {
        val page = if (photo.config == Bitmap.Config.ARGB_8888) photo else photo.copy(Bitmap.Config.ARGB_8888, false)
        val first = recognise(mixed, page)
        // Arabic is read noticeably better without English loaded, so a mostly Arabic page gets a second pass.
        return if (isMostlyArabic(first)) recognise(arabicOnly, page).ifEmpty { first } else first
    }

    private fun recognise(engine: TessBaseAPI, page: Bitmap): String {
        engine.setImage(page)
        return try {
            val text = engine.utF8Text.orEmpty()
            if (engine.meanConfidence() < MIN_CONFIDENCE) "" else cleanReadText(text)
        } finally {
            engine.clear()
        }
    }

    private fun createEngine(languages: String): TessBaseAPI {
        val data = File(context.filesDir, "tessdata").apply { mkdirs() }
        for (name in LANGUAGE_FILES) {
            val target = File(data, name)
            if (target.exists()) continue
            // Written aside first so an interrupted copy is never mistaken for a complete file.
            val partial = File(data, "$name.part")
            context.assets.open("tessdata/$name").use { input ->
                partial.outputStream().use { input.copyTo(it) }
            }
            check(partial.renameTo(target))
        }
        return TessBaseAPI().also {
            check(it.init(context.filesDir.absolutePath, languages)) { "Tesseract could not load $languages" }
            it.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
        }
    }

    private companion object {
        val LANGUAGE_FILES = listOf("ara.traineddata", "eng.traineddata")
        const val MIN_CONFIDENCE = 45
    }
}

internal fun isMostlyArabic(text: String): Boolean {
    val arabic = text.count { it in '\u0621'..'\u064A' }
    return arabic > text.count { it in 'a'..'z' || it in 'A'..'Z' }
}

/** Drops the specks and border marks OCR reports as lines, so they are not read out as symbols. */
internal fun cleanReadText(raw: String): String = raw.lineSequence()
    .map { it.trim() }
    .filter { line -> line.count { it.isLetterOrDigit() } >= 2 }
    .joinToString("\n")
