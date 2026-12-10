package com.autoflowbot.engine

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.view.Display
import androidx.annotation.RequiresApi
import com.autoflowbot.data.BotRepository
import com.autoflowbot.service.FloatingLogOverlayManager
import com.autoflowbot.service.MediaProjectionCapture
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.Normalizer
import kotlin.coroutines.resume

data class OcrLineBox(
    val text: String,
    val normalized: String,
    val bounds: Rect
)

object ScreenOcrHelper {

    private const val MIN_SHOT_INTERVAL_MS = 700L

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val shotMutex = Mutex()

    @Volatile
    private var lastShotAtMs = 0L

    @Volatile
    private var lastLoggedError = Int.MIN_VALUE

    private class ShotResult(val bitmap: Bitmap?, val errorCode: Int)

    fun isSupported(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || MediaProjectionCapture.isReady()

    suspend fun captureBitmapForVision(service: AccessibilityService): Bitmap? {
        return shotMutex.withLock {
            captureBitmapLocked(service)
        }
    }

    suspend fun scanScreenLines(service: AccessibilityService): List<OcrLineBox> {
        return shotMutex.withLock {
            val bmp = captureBitmapLocked(service) ?: return@withLock emptyList()
            try {
                recognizeLinesFromBitmap(bmp)
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    }

    suspend fun scanScreenBitmapAndLines(service: AccessibilityService): Pair<Bitmap?, List<OcrLineBox>> {
        return shotMutex.withLock {
            val bmp = captureBitmapLocked(service) ?: return@withLock (null to emptyList())
            val lines = recognizeLinesFromBitmap(bmp)
            bmp to lines
        }
    }

    private suspend fun recognizeLinesFromBitmap(bmp: Bitmap): List<OcrLineBox> {
        val visionText = recognizeText(bmp) ?: return emptyList()
        val overlayRect = FloatingLogOverlayManager.currentOverlayRectOnScreen()
        val results = mutableListOf<OcrLineBox>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                if (overlayRect != null && Rect.intersects(overlayRect, box)) {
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
        return results
    }

    private suspend fun captureBitmapLocked(service: AccessibilityService): Bitmap? {
        var bitmap: Bitmap? = null

        // 1. Ưu tiên MediaProjection nếu đã bật (tự xoay lại VirtualDisplay nếu màn hình đổi dọc/ngang)
        if (MediaProjectionCapture.isReady()) {
            val resized = MediaProjectionCapture.ensureOrientationMatches(service)
            if (resized) {
                delay(350L)
            }
            bitmap = MediaProjectionCapture.captureBitmap()
            if (bitmap == null) {
                delay(350L)
                bitmap = MediaProjectionCapture.captureBitmap()
            }
        }

        // 2. Nếu chưa có bitmap và đang ở Android 11+ (API 30+), dùng AccessibilityService.takeScreenshot
        if (bitmap == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            for (attempt in 1..4) {
                val wait = MIN_SHOT_INTERVAL_MS - (System.currentTimeMillis() - lastShotAtMs)
                if (wait > 0) delay(wait)
                lastShotAtMs = System.currentTimeMillis()

                val shot = captureScreenshot(service)
                if (shot.bitmap != null) {
                    bitmap = shot.bitmap
                    lastLoggedError = Int.MIN_VALUE
                    break
                }
                if (shot.errorCode == 3) {
                    continue
                }
                logShotErrorOnce(shot.errorCode)
                break
            }
        } else if (bitmap == null && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            logShotErrorOnce(-2)
        }
        return bitmap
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

        // Bỏ qua các dòng dạng URL trên thanh địa chỉ trình duyệt (vd: roblox.com/crossdevicelogin/ConfirmCode)
        val contentLines = lines.filterNot { isUrlLine(it.normalized) }

        val exactMatches = contentLines.filter { line ->
            options.any { opt -> line.normalized == opt }
        }
        val containsMatches = contentLines.filter { line ->
            options.any { opt -> matchesOption(line.normalized, opt) }
        }

        val combined = if (exactMatches.isNotEmpty()) exactMatches else containsMatches
        val picked = if (index < 0) {
            combined.lastOrNull()
        } else {
            combined.getOrNull(index) ?: combined.firstOrNull()
        }
        return picked?.bounds
    }

    fun describeLines(lines: List<OcrLineBox>, max: Int = 8): String {
        if (lines.isEmpty()) return "(không đọc được chữ nào)"
        return lines.take(max).joinToString(" | ") { it.text }
    }

    fun findQuickCodeInLines(lines: List<OcrLineBox>): String? {
        // Bắt buộc phải thấy 'Tùy Chọn 2' / 'Option 2' trên màn hình mới được đọc mã
        // để tránh đọc nhầm chữ trên poster game nền (như DRIVING/JRIVNG, RIVALS, EMPIRE...)
        val option2 = lines.firstOrNull { line ->
            line.normalized.contains("tuy chon 2") || line.normalized.contains("option 2")
        } ?: return null

        val option2Bottom = option2.bounds.bottom
        val exactSixRegex = Regex("^[A-Z0-9]{6}$")
        val nearSixRegex = Regex("^[A-Z0-9]{6,8}$")

        val exactBelow = mutableListOf<String>()
        val nearBelow = mutableListOf<String>()

        for (line in lines) {
            if (line.bounds.top < option2Bottom) continue
            val compact = line.text.replace("\\s+".toRegex(), "").uppercase()
            if (exactSixRegex.matches(compact)) {
                exactBelow.add(compact)
            } else if (nearSixRegex.matches(compact)) {
                nearBelow.add(compact)
            }
        }

        exactBelow.firstOrNull()?.let { return it }

        // Sửa lỗi OCR tách nhầm chữ W/M in đậm (vd: W -> WV/VW/VV, M -> RN) khi độ dài 7-8 ký tự ngay dưới Tùy Chọn 2
        for (raw in nearBelow) {
            val repaired = repairBoldOcrCode(raw)
            if (exactSixRegex.matches(repaired)) {
                return repaired
            }
        }

        return nearBelow.firstOrNull()?.take(6)
    }

    internal fun isUrlLine(normalized: String): Boolean {
        return normalized.contains("http://") ||
            normalized.contains("https://") ||
            normalized.contains(".com/") ||
            normalized.contains("roblox.com")
    }

    internal fun matchesOption(normalizedLine: String, normalizedOpt: String): Boolean {
        return if (normalizedOpt.length <= 3) {
            Regex("\\b${Regex.escape(normalizedOpt)}\\b").containsMatchIn(normalizedLine)
        } else {
            normalizedLine.contains(normalizedOpt)
        }
    }

    internal fun repairBoldOcrCode(raw: String): String {
        var code = raw
        val replacements = listOf("WV" to "W", "VW" to "W", "VV" to "W", "RN" to "M")
        for ((bad, good) in replacements) {
            while (code.length > 6 && code.contains(bad)) {
                code = code.replaceFirst(bad, good)
            }
        }
        return code
    }

    private fun logShotErrorOnce(code: Int) {
        if (code == lastLoggedError) return
        lastLoggedError = code
        val reason = when (code) {
            1 -> "lỗi nội bộ Android"
            2 -> "dịch vụ Trợ năng chưa có quyền chụp màn hình — hãy TẮT rồi BẬT lại AutoFlowBot trong Cài đặt Trợ năng sau khi cập nhật APK"
            4 -> "màn hình không hợp lệ"
            5 -> "cửa sổ không hợp lệ"
            6 -> "ứng dụng đang chặn chụp màn hình (FLAG_SECURE)"
            -1 -> "bị từ chối quyền chụp màn hình — hãy TẮT rồi BẬT lại AutoFlowBot trong Cài đặt Trợ năng"
            -2 -> "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) cần bật 'Quyền Quét màn hình OCR' ở mục 2 trước khi chạy"
            else -> "mã lỗi $code"
        }
        BotRepository.logWarn("OCR không chụp được màn hình: $reason")
    }

    internal fun normalizeText(input: String): String {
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
    private suspend fun captureScreenshot(service: AccessibilityService): ShotResult =
        suspendCancellableCoroutine { cont ->
            try {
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
                            if (cont.isActive) cont.resume(ShotResult(bitmap, if (bitmap == null) 1 else 0))
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(ShotResult(null, errorCode))
                        }
                    }
                )
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume(ShotResult(null, -1))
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
