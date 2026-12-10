package com.autoflowbot.engine

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.view.Display
import androidx.annotation.RequiresApi
import com.autoflowbot.service.FloatingLogOverlayManager
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.text.Normalizer
import kotlin.coroutines.resume

data class OcrLineBox(
    val text: String,
    val normalized: String,
    val bounds: Rect
)

object ScreenOcrHelper {

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    suspend fun scanScreenLines(service: AccessibilityService): List<OcrLineBox> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        val bitmap = captureScreenshotBitmap(service) ?: return emptyList()
        return try {
            val visionText = recognizeText(bitmap) ?: return emptyList()
            val overlayRect = FloatingLogOverlayManager.activeOverlayBounds
            val results = mutableListOf<OcrLineBox>()
            for (block in visionText.textBlocks) {
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    if (overlayRect != null && overlayRect.contains(box.centerX(), box.centerY())) {
                        continue
                    }
                    val raw = line.text.trim()
                    if (raw.isNotEmpty()) {
                        results.add(
                            OcrLineBox(
                                text = raw,
                                normalized = normalizeText(raw),
                                bounds = Rect(box)
                            )
                        )
                    }
                }
            }
            results
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    suspend fun findTextRectOnScreen(
        service: AccessibilityService,
        pattern: String,
        index: Int = 0
    ): Rect? {
        val lines = scanScreenLines(service)
        return findTextRectInLines(lines, pattern, index)
    }

    fun findTextRectInLines(
        lines: List<OcrLineBox>,
        pattern: String,
        index: Int = 0
    ): Rect? {
        val options = pattern.split("|")
            .map { normalizeText(it) }
            .filter { it.isNotEmpty() }
        if (options.isEmpty()) return null

        val exactMatches = lines.filter { line ->
            options.any { opt -> line.normalized == opt }
        }
        val containsMatches = lines.filter { line ->
            options.any { opt -> line.normalized.contains(opt) }
        }

        val combined = if (exactMatches.isNotEmpty()) exactMatches else containsMatches
        val picked = if (index < 0) {
            combined.lastOrNull()
        } else {
            combined.getOrNull(index) ?: combined.firstOrNull()
        }
        return picked?.bounds
    }

    fun findQuickCodeInLines(lines: List<OcrLineBox>): String? {
        val option2 = lines.firstOrNull { line ->
            line.normalized.contains("tuy chon 2") || line.normalized.contains("option 2")
        }
        val option2Bottom = option2?.bounds?.bottom ?: Int.MIN_VALUE
        val codeRegex = Regex("^[A-Z0-9]{6}$")

        val belowCandidates = mutableListOf<String>()
        val anyCandidates = mutableListOf<String>()

        for (line in lines) {
            val compact = line.text.replace("\\s+".toRegex(), "").uppercase()
            if (codeRegex.matches(compact)) {
                if (line.bounds.top >= option2Bottom) {
                    belowCandidates.add(compact)
                } else {
                    anyCandidates.add(compact)
                }
            }
        }
        return belowCandidates.firstOrNull() ?: anyCandidates.firstOrNull()
    }

    private fun normalizeText(input: String): String {
        val decomposed = Normalizer.normalize(input, Normalizer.Form.NFD)
        return decomposed
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace('đ', 'd')
            .replace('Đ', 'D')
            .lowercase()
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun captureScreenshotBitmap(service: AccessibilityService): Bitmap? =
        suspendCancellableCoroutine { cont ->
            runCatching {
                service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    service.mainExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            val buffer = screenshot.hardwareBuffer
                            val bitmap = try {
                                val hw = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                                hw?.recycle()
                                soft
                            } catch (_: Throwable) {
                                null
                            } finally {
                                runCatching { buffer.close() }
                            }
                            if (cont.isActive) cont.resume(bitmap)
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            }.onFailure {
                if (cont.isActive) cont.resume(null)
            }
        }

    private suspend fun recognizeText(bitmap: Bitmap): Text? =
        suspendCancellableCoroutine { cont ->
            val image = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result)
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume(null)
                }
        }
}
