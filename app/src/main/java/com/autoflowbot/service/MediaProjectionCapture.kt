package com.autoflowbot.service

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import com.autoflowbot.data.BotRepository
import com.autoflowbot.engine.AccessibilityNodeExt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object MediaProjectionCapture {

    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    @Volatile
    private var mediaProjection: MediaProjection? = null

    @Volatile
    private var virtualDisplay: VirtualDisplay? = null

    @Volatile
    private var imageReader: ImageReader? = null

    @Volatile
    private var handlerThread: HandlerThread? = null

    @Volatile
    private var captureHandler: Handler? = null

    @Volatile
    private var captureWidth: Int = 0

    @Volatile
    private var captureHeight: Int = 0

    @Volatile
    private var latestFrame: Bitmap? = null

    private val lock = Any()

    fun isReady(): Boolean = _ready.value && imageReader != null && mediaProjection != null

    fun start(context: Context, resultCode: Int, data: Intent) {
        synchronized(lock) {
            stopInternal()
            val pm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                ?: return
            val projection = runCatching { pm.getMediaProjection(resultCode, data) }.getOrNull()
            if (projection == null) {
                BotRepository.logError("Không khởi tạo được MediaProjection để quét OCR.")
                return
            }

            val (w, h) = AccessibilityNodeExt.realScreenSize(context)
            val density = context.resources.displayMetrics.densityDpi
            captureWidth = w.coerceAtLeast(1)
            captureHeight = h.coerceAtLeast(1)

            val thread = HandlerThread("AutoFlowOcrCapture").apply { start() }
            val handler = Handler(thread.looper)

            val reader = createReader(captureWidth, captureHeight, handler)

            projection.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        stop()
                    }
                },
                handler
            )

            val display = runCatching {
                projection.createVirtualDisplay(
                    "AutoFlowBotOcr",
                    captureWidth,
                    captureHeight,
                    density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.surface,
                    null,
                    handler
                )
            }.getOrNull()

            if (display == null) {
                runCatching { reader.close() }
                runCatching { projection.stop() }
                runCatching { thread.quitSafely() }
                BotRepository.logError("Không tạo được VirtualDisplay để chụp màn hình OCR.")
                return
            }

            mediaProjection = projection
            virtualDisplay = display
            imageReader = reader
            handlerThread = thread
            captureHandler = handler
            _ready.value = true
            BotRepository.logSuccess("Đã bật quyền quét màn hình OCR (${captureWidth}x${captureHeight}).")
        }
    }

    fun ensureOrientationMatches(context: Context): Boolean {
        synchronized(lock) {
            val display = virtualDisplay ?: return false
            val handler = captureHandler ?: return false
            val (curW, curH) = AccessibilityNodeExt.realScreenSize(context)
            val targetW = curW.coerceAtLeast(1)
            val targetH = curH.coerceAtLeast(1)
            if (targetW == captureWidth && targetH == captureHeight) return false

            val density = context.resources.displayMetrics.densityDpi
            val newReader = createReader(targetW, targetH, handler)
            val oldReader = imageReader
            runCatching {
                display.resize(targetW, targetH, density)
                display.surface = newReader.surface
            }.onFailure {
                runCatching { newReader.close() }
                return false
            }

            runCatching { oldReader?.setOnImageAvailableListener(null, null) }
            runCatching { oldReader?.close() }

            val oldFrame = latestFrame
            latestFrame = null
            if (oldFrame != null && !oldFrame.isRecycled) oldFrame.recycle()

            imageReader = newReader
            captureWidth = targetW
            captureHeight = targetH
            BotRepository.logInfo("Đã xoay lại khung chụp OCR sang ${targetW}x${targetH}.")
            return true
        }
    }

    fun captureBitmap(): Bitmap? {
        synchronized(lock) {
            val reader = imageReader
            if (reader != null) {
                val fresh = runCatching { reader.acquireLatestImage() }.getOrNull()
                if (fresh != null) {
                    val bmp = imageToBitmap(fresh)
                    if (bmp != null) {
                        val old = latestFrame
                        latestFrame = bmp
                        if (old != null && !old.isRecycled) old.recycle()
                    }
                }
            }
            val current = latestFrame ?: return null
            if (current.isRecycled) return null
            return runCatching { current.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        }
    }

    fun stop() {
        synchronized(lock) {
            stopInternal()
        }
    }

    private fun stopInternal() {
        _ready.value = false
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.setOnImageAvailableListener(null, null) }
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        runCatching { handlerThread?.quitSafely() }
        handlerThread = null
        captureHandler = null
        captureWidth = 0
        captureHeight = 0
        val old = latestFrame
        latestFrame = null
        if (old != null && !old.isRecycled) old.recycle()
    }

    private fun createReader(width: Int, height: Int, handler: Handler): ImageReader {
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            val bmp = imageToBitmap(img)
            if (bmp != null) {
                synchronized(lock) {
                    val old = latestFrame
                    latestFrame = bmp
                    if (old != null && !old.isRecycled) old.recycle()
                }
            }
        }, handler)
        return reader
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width

            val paddedWidth = image.width + rowPadding / pixelStride
            val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(buffer)
            if (paddedWidth == image.width) {
                padded
            } else {
                val cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
                padded.recycle()
                cropped
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { image.close() }
        }
    }
}
