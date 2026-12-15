package com.autoflowbot.engine

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import com.autoflowbot.config.DefaultConfig
import com.autoflowbot.data.BotRepository
import com.autoflowbot.data.DiscordWebhookClient
import com.autoflowbot.installer.ApkInstallerHelper
import com.autoflowbot.model.BotStatus
import com.autoflowbot.service.FloatingLogOverlayManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Chặng 3 (kết nối sau Chặng 2):
 * 1. Tìm ô 'paste a config code...' trong BigFroot -> Settings -> Configs và dán config 'event'
 * 2. Bấm 'Import code'
 * 3. Đợi thông báo xác nhận ('saved as event, press Load to apply')
 * 4. Kiểm tra dưới 'config name' đã hiện chữ 'event' (tự chọn nếu cần)
 * 5. Bấm 'Set autoload' và bấm nút 'Load'
 * 6. Đợi game load đến khi xuất hiện 'Wave <số>' hoặc thanh UI trận (P / i / FX) ở góc trên phải
 * 7. Gửi thông báo hoàn tất qua Discord Webhook
 */
object Stage3Runner {

    private const val ROBLOX_PACKAGE = "com.roblox.client"
    private const val CONFIG_ASSET_NAME = "bigfroot_event_config.json"
    private const val MATCH_LOAD_TIMEOUT_MS = 5L * 60L * 1000L

    suspend fun run(
        context: Context,
        serviceProvider: () -> AccessibilityService?,
        accountName: String,
        webhookUrl: String = DefaultConfig.DEFAULT_DISCORD_WEBHOOK_URL,
        waitIfPaused: suspend (String) -> Unit,
        onStepError: suspend (stepLabel: String, errorMsg: String) -> Unit = { _, err -> throw IllegalStateException(err) }
    ) {
        BotRepository.logInfo("=== BẮT ĐẦU CHẶNG 3: Import Config, Load & Discord Webhook ===")

        while (!ScreenOcrHelper.isSupported() && coroutineContext.isActive) {
            onStepError(
                "Chặng 3 - Kiểm tra quyền OCR",
                "Chưa bật quyền 'Đọc chữ màn hình (OCR)'! Hãy bấm nút bật OCR trong bảng quyền của AutoFlowBot rồi bấm Tiếp tục."
            )
        }

        val configJson = runCatching {
            context.assets.open(CONFIG_ASSET_NAME).bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
        }.getOrElse { err ->
            throw IllegalStateException("Không đọc được file cấu hình $CONFIG_ASSET_NAME trong APK: ${err.message}", err)
        }
        if (configJson.isEmpty()) {
            throw IllegalStateException("File cấu hình $CONFIG_ASSET_NAME bị rỗng.")
        }

        // Dời PiP lên góc trên phải trước khi tìm/mở Settings -> Configs để không che thanh trái hoặc toast góc dưới phải ở Bước 1–5
        FloatingLogOverlayManager.moveToRightSide(true)
        delay(450L)

        try {
            while (coroutineContext.isActive) {
                try {
                    val (initW, initH) = AccessibilityNodeExt.realScreenSize(context)
                    if (initW <= initH) {
                        throw IllegalStateException("Chưa vào trong game (màn hình đang ở chế độ dọc ${initW}x${initH}), dừng Chặng 3 để tránh thao tác nhầm!")
                    }
                    ensureSettingsConfigsVisible(context, serviceProvider)
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onStepError(
                        "Chặng 3 - Chuẩn bị màn hình Settings -> Configs",
                        e.message ?: "Chưa sẵn sàng ở màn hình Settings -> Configs"
                    )
                }
            }

            // 1. Dán config vào ô 'paste a config code...'
            runStepWithManualRetry(1, "Tìm ô paste config và dán cấu hình 'event'", waitIfPaused, onStepError) {
                pasteConfigCode(context, serviceProvider, configJson)
            }

            // 2–3. Bấm Import code và kiểm tra thông báo hiện lên
            runStepWithManualRetry(2, "Bấm Import code & đợi thông báo xác nhận", waitIfPaused, onStepError) {
                clickImportAndVerifyToast(context, serviceProvider)
            }

            // 4. Kiểm tra dưới phần 'config name' có chữ 'event'
            runStepWithManualRetry(4, "Kiểm tra mục 'event' dưới phần config name", waitIfPaused, onStepError) {
                verifyEventConfigUnderConfigName(context, serviceProvider)
            }

            // 5. Bấm 'Set autoload' và bấm 'Load'
            runStepWithManualRetry(5, "Bấm Set autoload và bấm Load config 'event'", waitIfPaused, onStepError) {
                clickSetAutoloadAndLoad(context, serviceProvider)
            }
        } finally {
            // Trả PiP về bên trái TRƯỚC khi quét 'Wave' / thanh 'P / i / FX'
            FloatingLogOverlayManager.moveToRightSide(false)
        }

        delay(450L)

        // 6. Đợi game load đến khi thấy 'Wave <số>' hoặc UI góc trên phải (P / i / FX)
        runStepWithManualRetry(6, "Đợi vào trận (hiện Wave hoặc thanh P/i/FX)", waitIfPaused, onStepError) {
            waitForMatchLoaded(context, serviceProvider)
        }

        // 7. Gửi thông báo thành công qua Discord Webhook
        runStepWithManualRetry(7, "Gửi thông báo thành công qua Discord Webhook", waitIfPaused, onStepError) {
            sendDiscordNotification(webhookUrl, accountName)
        }

        BotRepository.logSuccess("=== HOÀN TẤT CHẶNG 3 (ĐÃ LOAD EVENT & GỬI DISCORD) ===")
    }

    private suspend fun runStepWithManualRetry(
        stepNum: Int,
        title: String,
        waitIfPaused: suspend (String) -> Unit,
        onStepError: suspend (String, String) -> Unit,
        block: suspend () -> Unit
    ) {
        val label = "Chặng 3 - Bước $stepNum/7: $title"
        while (coroutineContext.isActive) {
            stageStep(stepNum, title, waitIfPaused)
            try {
                block()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onStepError(label, e.message ?: "Lỗi không xác định ở $label")
            }
        }
    }

    private suspend fun stageStep(
        stepNumber: Int,
        label: String,
        waitIfPaused: suspend (String) -> Unit
    ) {
        coroutineContext.ensureActive()
        val desc = "Chặng 3 - Bước $stepNumber/7: $label"
        waitIfPaused(desc)
        BotRepository.updateRuntimeState(
            status = BotStatus.RUNNING_STEPS,
            currentStepDescription = desc,
            currentStepIndex = stepNumber,
            totalSteps = 7
        )
        BotRepository.logInfo("[$desc]")
    }

    private suspend fun ensureSettingsConfigsVisible(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val initialService = requireService(serviceProvider)
        val activePkg = AccessibilityNodeExt.getActivePackageName(initialService)
        if (activePkg != ROBLOX_PACKAGE) {
            BotRepository.logInfo("Chuyển về Roblox để mở bảng BigFroot Settings...")
            ApkInstallerHelper.launchTargetApp(context, ROBLOX_PACKAGE)
            val deadline = System.currentTimeMillis() + 10_000L
            while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
                val (w, h) = AccessibilityNodeExt.realScreenSize(context)
                if (w > h && AccessibilityNodeExt.getActivePackageName(requireService(serviceProvider)) == ROBLOX_PACKAGE) {
                    break
                }
                delay(700L)
            }
            delay(800L)
        }

        // Kiểm tra xem mục Settings/Configs đã mở sẵn chưa; nếu đang thu gọn BigFroot hoặc ở tab khác thì tự mở Settings
        for (attempt in 1..6) {
            coroutineContext.ensureActive()
            val s = requireService(serviceProvider)
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (bmp != null && !bmp.isRecycled) bmp.recycle()
            val (w, h) = AccessibilityNodeExt.realScreenSize(context)

            val hasConfigsUi = ScreenOcrHelper.findTextRectInLines(
                lines,
                "Configs|paste a config code|Import code|Set autoload|config name|Dim background|Weather area|Reset card layout|Unload"
            ) != null
            if (hasConfigsUi) return

            // Nếu bảng BigFroot đang thu gọn thành thanh pill ở trên -> bấm mở bảng
            val topPill = lines.firstOrNull { line ->
                line.normalized.contains("bigfroot") &&
                    line.bounds.centerY() < ((if (bmpH > 0) bmpH else h) * 0.25f).toInt()
            }
            val anySidebarWord = lines.any { stripLeadingIconArtifact(it.normalized) in setOf("home", "macro", "settings") }
            if (!anySidebarWord && topPill != null) {
                val (tx, ty) = scalePoint(topPill.bounds.centerX(), topPill.bounds.centerY(), bmpW, bmpH, w, h)
                BotRepository.logInfo("Chạm thanh BigFroot ($tx, $ty) để mở bảng...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
                delay(1200L)
                continue
            }

            // Nếu thấy chữ 'Settings' trên thanh trái -> chạm mở mục Settings
            val settingsLine = lines.firstOrNull { line ->
                val cleaned = stripLeadingIconArtifact(line.normalized)
                val (sx, _) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, w, h)
                (cleaned == "settings" || cleaned == "setting") && sx in (w * 0.08).toInt()..(w * 0.34).toInt()
            }
            if (settingsLine != null) {
                val (tx, ty) = scalePoint(settingsLine.bounds.centerX(), settingsLine.bounds.centerY(), bmpW, bmpH, w, h)
                BotRepository.logInfo("Chạm mục Settings ($tx, $ty) để vào Configs...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
                delay(1200L)
                continue
            }

            // Vuốt nhẹ thanh menu trái xuống nếu chưa thấy Settings
            if (anySidebarWord) {
                AccessibilityNodeExt.dispatchSwipe(s, (w * 0.22).toInt(), (h * 0.72).toInt(), (w * 0.22).toInt(), (h * 0.26).toInt(), 400L)
            }
            delay(1000L)
        }
    }

    private suspend fun pasteConfigCode(
        context: Context,
        serviceProvider: () -> AccessibilityService?,
        configJson: String
    ) {
        withContext(Dispatchers.Main) {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("bigfroot_config", configJson))
            }
        }

        val (w, h) = AccessibilityNodeExt.realScreenSize(context)
        val colMinX = (w * 0.17).toInt()
        val colMaxX = (w * 0.44).toInt()
        val configsSwipeX = (w * 0.30).toInt()
        FloatingLogOverlayManager.moveToRightSide(true)

        for (attempt in 1..6) {
            coroutineContext.ensureActive()
            val s = requireService(serviceProvider)
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (bmp != null && !bmp.isRecycled) bmp.recycle()

            val pasteLine = findLineInRegion(
                lines = lines,
                pattern = "paste a config code|paste a config|config code",
                minX = colMinX,
                maxX = colMaxX,
                bmpW = bmpW,
                bmpH = bmpH,
                screenW = w,
                screenH = h
            )
            val copyLine = findLineInRegion(
                lines = lines,
                pattern = "Copy code",
                minX = colMinX,
                maxX = colMaxX,
                bmpW = bmpW,
                bmpH = bmpH,
                screenW = w,
                screenH = h
            )
            val importLine = findLineInRegion(
                lines = lines,
                pattern = "Import code",
                minX = colMinX,
                maxX = colMaxX,
                bmpW = bmpW,
                bmpH = bmpH,
                screenW = w,
                screenH = h
            )

            if (pasteLine == null && copyLine == null && importLine == null) {
                val belowConfigsVisible = findLineInRegion(
                    lines = lines,
                    pattern = "Dim background|Weather area|Weather amount|Reset card layout|Unload",
                    minX = colMinX,
                    maxX = colMaxX,
                    bmpW = bmpW,
                    bmpH = bmpH,
                    screenW = w,
                    screenH = h
                ) != null
                if (belowConfigsVisible) {
                    BotRepository.logInfo("Cột Configs đang cuộn quá sâu, kéo ngược lên để tìm 'Copy code / Import code' (lần $attempt)...")
                    AccessibilityNodeExt.dispatchSwipe(s, configsSwipeX, (h * 0.30).toInt(), configsSwipeX, (h * 0.74).toInt(), 420L)
                } else {
                    BotRepository.logInfo("Cuộn cột Configs xuống để lộ ô 'paste a config code...' (lần $attempt)...")
                    AccessibilityNodeExt.dispatchSwipe(s, configsSwipeX, (h * 0.70).toInt(), configsSwipeX, (h * 0.44).toInt(), 400L)
                }
                delay(850L)
                continue
            }

            val (boxX, boxY) = when {
                pasteLine != null -> scalePoint(pasteLine.bounds.centerX(), pasteLine.bounds.centerY(), bmpW, bmpH, w, h)
                copyLine != null && importLine != null -> {
                    val (cx, copyBottomY) = scalePoint(copyLine.bounds.centerX(), copyLine.bounds.bottom, bmpW, bmpH, w, h)
                    val (_, importTopY) = scalePoint(importLine.bounds.centerX(), importLine.bounds.top, bmpW, bmpH, w, h)
                    val midY = if (importTopY > copyBottomY + 8) {
                        (copyBottomY + importTopY) / 2
                    } else {
                        copyBottomY + (h * 0.056).toInt()
                    }
                    cx to midY
                }
                copyLine != null -> {
                    val (cx, cy) = scalePoint(copyLine.bounds.centerX(), copyLine.bounds.centerY(), bmpW, bmpH, w, h)
                    cx to (cy + (h * 0.056).toInt()).coerceAtMost(h - 10)
                }
                else -> {
                    val (ix, iy) = scalePoint(importLine!!.bounds.centerX(), importLine.bounds.centerY(), bmpW, bmpH, w, h)
                    ix to (iy - (h * 0.056).toInt()).coerceAtLeast(10)
                }
            }

            // Nếu ô nằm quá sát mép dưới (>90% chiều cao), cuộn nhẹ lên một chút để bấm chuẩn và nhìn rõ nút Import code
            if (boxY > (h * 0.90).toInt()) {
                BotRepository.logInfo("Ô 'paste a config code...' sát mép dưới ($boxY), cuộn nhẹ lên...")
                AccessibilityNodeExt.dispatchSwipe(s, configsSwipeX, (h * 0.72).toInt(), configsSwipeX, (h * 0.52).toInt(), 380L)
                delay(850L)
                continue
            }

            BotRepository.logInfo("Chạm ô 'paste a config code...' tại ($boxX, $boxY) (lần $attempt)...")
            AccessibilityNodeExt.dispatchTap(s, boxX, boxY)
            delay(650L)

            val roots = AccessibilityNodeExt.collectSearchRoots(s)
            val editNode = AccessibilityNodeExt.findEditableNode(roots, targetId = null, hint = null, index = 0)
            if (editNode != null) {
                if (!editNode.text.isNullOrEmpty()) {
                    val clearArgs = android.os.Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                    }
                    editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
                    delay(150L)
                }
                val setOk = AccessibilityNodeExt.performInputText(editNode, configJson)
                BotRepository.logInfo("Điền config (${configJson.length} ký tự) vào ô nhập: setOk=$setOk")
                if (!setOk) {
                    editNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    editNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }
                delay(350L)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    editNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
                delay(450L)
            } else {
                BotRepository.logWarn("Không thấy EditText hệ thống khi chạm ô paste config, thử lại...")
            }

            // Chạm tiêu đề trung tính 'share' hoặc 'Settings' (bên trái thanh BigFroot ở đỉnh) để đóng bàn phím & giữ nguyên bảng BigFroot đang mở
            val shareHeader = lines.firstOrNull { line ->
                val (lx, _) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, w, h)
                stripLeadingIconArtifact(line.normalized) == "share" && lx in colMinX..colMaxX
            }
            val settingsHeader = lines.firstOrNull { line ->
                val (lx, ly) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, w, h)
                stripLeadingIconArtifact(line.normalized) == "settings" &&
                    lx in (w * 0.28).toInt()..(w * 0.40).toInt() &&
                    ly in (h * 0.06).toInt()..(h * 0.17).toInt()
            }
            val defocusTarget = shareHeader ?: settingsHeader
            if (defocusTarget != null) {
                val (hx, hy) = scalePoint(defocusTarget.bounds.centerX(), defocusTarget.bounds.centerY(), bmpW, bmpH, w, h)
                AccessibilityNodeExt.dispatchTap(s, hx, hy)
            } else {
                // Điểm an toàn ngay vùng tiêu đề 'Settings' bên trái (tránh tuyệt đối nút pill 'BigFroot' ở đỉnh giữa x=42..58%)
                AccessibilityNodeExt.dispatchTap(s, (w * 0.34).toInt(), (h * 0.125).toInt())
            }
            delay(800L)
            val hasIme = runCatching {
                s.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            }.getOrDefault(false)
            if (hasIme) {
                s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                delay(450L)
            }

            val (vBmp, afterLines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val vW = vBmp?.width ?: 0
            val vH = vBmp?.height ?: 0
            if (vBmp != null && !vBmp.isRecycled) vBmp.recycle()

            val placeholderStillThere = findLineInRegion(
                lines = afterLines,
                pattern = "paste a config code|paste a config",
                minX = colMinX,
                maxX = colMaxX,
                bmpW = vW,
                bmpH = vH,
                screenW = w,
                screenH = h
            ) != null

            val jsonSeenInBox = findLineInRegion(
                lines = afterLines,
                pattern = "Folder|BigFroot|DShop|AutoWeather|SwordBlood|blush|Dropdown|Use",
                minX = colMinX,
                maxX = colMaxX,
                bmpW = vW,
                bmpH = vH,
                screenW = w,
                screenH = h,
                minY = (boxY - (h * 0.14).toInt()).coerceAtLeast(0),
                maxY = (boxY + (h * 0.14).toInt()).coerceAtMost(h)
            ) != null || afterLines.any { line ->
                val (lx, ly) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), vW, vH, w, h)
                lx in colMinX..colMaxX &&
                    ly in (boxY - (h * 0.14).toInt())..(boxY + (h * 0.14).toInt()) &&
                    line.text.contains('{')
            }

            if (!placeholderStillThere || jsonSeenInBox) {
                BotRepository.logSuccess("Xác nhận đã dán config 'event' vào ô nhập.")
                return
            }
            BotRepository.logWarn("Placeholder 'paste a config code...' vẫn còn, thử dán lại...")
        }
        throw IllegalStateException("Không dán được config vào ô 'paste a config code...'.")
    }

    private suspend fun clickImportAndVerifyToast(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val (w, h) = AccessibilityNodeExt.realScreenSize(context)
        val colMinX = (w * 0.17).toInt()
        val colMaxX = (w * 0.44).toInt()
        val configsSwipeX = (w * 0.30).toInt()
        FloatingLogOverlayManager.moveToRightSide(true)

        var tapCount = 0
        for (attempt in 1..6) {
            coroutineContext.ensureActive()
            val s = requireService(serviceProvider)
            val hasIme = runCatching {
                s.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            }.getOrDefault(false)
            if (hasIme) {
                s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                delay(450L)
            }
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (bmp != null && !bmp.isRecycled) bmp.recycle()

            val importLine = findLineInRegion(
                lines = lines,
                pattern = "Import code",
                minX = colMinX,
                maxX = colMaxX,
                bmpW = bmpW,
                bmpH = bmpH,
                screenW = w,
                screenH = h
            )
            if (importLine == null) {
                if (reopenBigFrootIfMinimized(context, s, lines, bmpW, bmpH)) continue
                BotRepository.logInfo("Cuộn cột Configs lên để tìm nút 'Import code' (lần $attempt)...")
                AccessibilityNodeExt.dispatchSwipe(s, configsSwipeX, (h * 0.72).toInt(), configsSwipeX, (h * 0.42).toInt(), 650L)
                delay(1200L)
                continue
            }

            val (tx, ty) = scalePoint(importLine.bounds.centerX(), importLine.bounds.centerY(), bmpW, bmpH, w, h)
            if (ty > (h * 0.94).toInt()) {
                BotRepository.logInfo("Nút 'Import code' sát mép dưới ($ty), cuộn chậm lên để lộ rõ...")
                AccessibilityNodeExt.dispatchSwipe(s, configsSwipeX, (h * 0.72).toInt(), configsSwipeX, (h * 0.52).toInt(), 650L)
                delay(1200L)
                continue
            }

            tapCount++
            BotRepository.logInfo("Bấm nút 'Import code' tại ($tx, $ty) (lần bấm $tapCount)...")
            AccessibilityNodeExt.dispatchTap(s, tx, ty)

            // Quét nhanh liên tục trong ~6 giây vì toast BigFroot ở góc dưới phải tự biến mất sau vài giây
            val toastDeadline = System.currentTimeMillis() + 6_500L
            var lastToastSnippet = ""
            while (coroutineContext.isActive && System.currentTimeMillis() < toastDeadline) {
                delay(350L)
                val (tBmp, pollLines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
                val tW = tBmp?.width ?: 0
                val tH = tBmp?.height ?: 0
                if (tBmp != null && !tBmp.isRecycled) tBmp.recycle()

                val toastRect = ScreenOcrHelper.findTextRectInLines(
                    pollLines,
                    "saved as event|press load to apply|saved as|imported|press load"
                )
                if (toastRect != null) {
                    BotRepository.logSuccess("Nhận thông báo import thành công: 'saved as event, press Load to apply'!")
                    return
                }
                val bottomRightTexts = pollLines.mapNotNull { line ->
                    val (lx, ly) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), tW, tH, w, h)
                    if (lx > (w * 0.62).toInt() && ly > (h * 0.72).toInt()) line.text else null
                }
                if (bottomRightTexts.isNotEmpty()) {
                    lastToastSnippet = bottomRightTexts.joinToString(" | ")
                }
            }
            if (lastToastSnippet.isNotBlank()) {
                BotRepository.logWarn("Toast BigFroot: $lastToastSnippet")
            }
            BotRepository.logWarn("Chưa thấy toast 'saved as event' sau khi bấm Import code (lần bấm $tapCount)...")
            if (tapCount < 3) {
                BotRepository.logInfo("Bấm lại 'Import code' thêm lần nữa để chắc chắn đã nhận lệnh...")
                continue
            }
            return
        }
        throw IllegalStateException("Không bấm được nút 'Import code'.")
    }

    private suspend fun verifyEventConfigUnderConfigName(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val (w, h) = AccessibilityNodeExt.realScreenSize(context)
        val colMinX = (w * 0.17).toInt()
        val colMaxX = (w * 0.44).toInt()

        ensureConfigTopControlsVisible(context, serviceProvider)

        for (attempt in 1..4) {
            coroutineContext.ensureActive()
            val s = requireService(serviceProvider)
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (bmp != null && !bmp.isRecycled) bmp.recycle()

            val configNameLine = findLineInRegion(
                lines = lines,
                pattern = "config name",
                minX = colMinX,
                maxX = colMaxX,
                bmpW = bmpW,
                bmpH = bmpH,
                screenW = w,
                screenH = h
            )
            if (configNameLine == null) {
                if (reopenBigFrootIfMinimized(context, s, lines, bmpW, bmpH)) continue
                ensureConfigTopControlsVisible(context, serviceProvider)
                continue
            }

            val (_, cfgBottomY) = scalePoint(configNameLine.bounds.centerX(), configNameLine.bounds.bottom, bmpW, bmpH, w, h)
            val createOrLoadLine = lines.firstOrNull { line ->
                val (lx, _) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, w, h)
                stripLeadingIconArtifact(line.normalized) in setOf("create", "load") && lx in colMinX..colMaxX
            }
            val buttonsTopY = if (createOrLoadLine != null) {
                scalePoint(createOrLoadLine.bounds.centerX(), createOrLoadLine.bounds.top, bmpW, bmpH, w, h).second
            } else {
                (cfgBottomY + (h * 0.16).toInt()).coerceAtMost(h)
            }

            // Chỉ chấp nhận chữ 'event' nằm đúng giữa 'config name' và hàng nút 'Create'/'Load' (tuyệt đối bỏ qua 'autoload: event')
            val eventInDropdown = lines.firstOrNull { line ->
                val cleaned = stripLeadingIconArtifact(line.normalized)
                val (lx, ly) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, w, h)
                (cleaned == "event" || (cleaned.contains("event") && !cleaned.contains("autoload") && !cleaned.contains("saved"))) &&
                    lx in colMinX..colMaxX &&
                    ly in (cfgBottomY - 6)..(buttonsTopY + 6)
            }

            if (eventInDropdown != null) {
                BotRepository.logSuccess("Xác nhận dưới mục 'config name' đã hiển thị config 'event'!")
                return
            }

            // Nếu dropdown vẫn là '--' hoặc tên khác -> mở dropdown và chọn 'event'
            val dropdownX = scalePoint(configNameLine.bounds.centerX(), configNameLine.bounds.centerY(), bmpW, bmpH, w, h).first
            val dropdownY = ((cfgBottomY + buttonsTopY) / 2).coerceIn(cfgBottomY + 8, buttonsTopY - 6)
            BotRepository.logInfo("Dưới 'config name' chưa thấy 'event', chạm mở danh sách ($dropdownX, $dropdownY) (lần $attempt)...")
            AccessibilityNodeExt.dispatchTap(s, dropdownX, dropdownY)
            delay(800L)

            val (dBmp, dLines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val dW = dBmp?.width ?: 0
            val dH = dBmp?.height ?: 0
            if (dBmp != null && !dBmp.isRecycled) dBmp.recycle()

            val optionEvent = dLines.firstOrNull { line ->
                val cleaned = stripLeadingIconArtifact(line.normalized)
                val (ox, oy) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), dW, dH, w, h)
                (cleaned == "event" || (cleaned.contains("event") && !cleaned.contains("autoload") && !cleaned.contains("saved"))) &&
                    ox in colMinX..colMaxX &&
                    oy > cfgBottomY &&
                    oy < (h * 0.80).toInt()
            }
            if (optionEvent != null) {
                val (ex, ey) = scalePoint(optionEvent.bounds.centerX(), optionEvent.bounds.centerY(), dW, dH, w, h)
                BotRepository.logInfo("Chọn mục 'event' trong danh sách ($ex, $ey)...")
                AccessibilityNodeExt.dispatchTap(s, ex, ey)
                delay(750L)
            }
        }
        throw IllegalStateException("Không thấy chữ 'event' dưới phần 'config name' sau khi Import config.")
    }

    private suspend fun clickSetAutoloadAndLoad(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val (w, h) = AccessibilityNodeExt.realScreenSize(context)
        val colMinX = (w * 0.17).toInt()
        val colMaxX = (w * 0.44).toInt()
        val leftBtnMaxX = (w * 0.32).toInt()

        ensureConfigTopControlsVisible(context, serviceProvider)

        // 5a. Bấm nút 'Set autoload'
        var clickedAutoload = false
        for (attempt in 1..4) {
            coroutineContext.ensureActive()
            val s = requireService(serviceProvider)
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (bmp != null && !bmp.isRecycled) bmp.recycle()

            val autoloadBtn = lines.firstOrNull { line ->
                val cleaned = stripLeadingIconArtifact(line.normalized)
                val (lx, _) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, w, h)
                cleaned == "set autoload" && lx in colMinX..leftBtnMaxX
            } ?: findLineInRegion(
                lines = lines,
                pattern = "Set autoload",
                minX = colMinX,
                maxX = colMaxX,
                bmpW = bmpW,
                bmpH = bmpH,
                screenW = w,
                screenH = h
            )

            if (autoloadBtn != null) {
                val (ax, ay) = scalePoint(autoloadBtn.bounds.centerX(), autoloadBtn.bounds.centerY(), bmpW, bmpH, w, h)
                BotRepository.logInfo("Bấm nút 'Set autoload' tại ($ax, $ay)...")
                AccessibilityNodeExt.dispatchTap(s, ax, ay)
                delay(1000L)
                clickedAutoload = true
                break
            }
            if (reopenBigFrootIfMinimized(context, s, lines, bmpW, bmpH)) continue
            ensureConfigTopControlsVisible(context, serviceProvider)
        }
        if (!clickedAutoload) {
            throw IllegalStateException("Không tìm thấy nút 'Set autoload'.")
        }

        // 5b. Bấm chính xác nút 'Load' (bên trái nút 'Delete', phía trên 'Set autoload'; không bấm nhầm 'Clear autoload' hay 'Autoload mode')
        for (attempt in 1..4) {
            coroutineContext.ensureActive()
            val s = requireService(serviceProvider)
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (bmp != null && !bmp.isRecycled) bmp.recycle()

            val setAutoloadLine = findLineInRegion(
                lines = lines,
                pattern = "Set autoload",
                minX = colMinX,
                maxX = colMaxX,
                bmpW = bmpW,
                bmpH = bmpH,
                screenW = w,
                screenH = h
            )
            val autoloadTopY = setAutoloadLine?.let {
                scalePoint(it.bounds.centerX(), it.bounds.top, bmpW, bmpH, w, h).second
            } ?: (h * 0.65).toInt()

            val loadBtn = lines.firstOrNull { line ->
                val cleaned = stripLeadingIconArtifact(line.normalized)
                val (lx, ly) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, w, h)
                cleaned == "load" && lx in colMinX..leftBtnMaxX && ly < autoloadTopY
            }

            if (loadBtn != null) {
                val (lx, ly) = scalePoint(loadBtn.bounds.centerX(), loadBtn.bounds.centerY(), bmpW, bmpH, w, h)
                BotRepository.logInfo("Bấm nút 'Load' tại ($lx, $ly) (lần $attempt)...")
                AccessibilityNodeExt.dispatchTap(s, lx, ly)
                delay(1500L)
                BotRepository.logSuccess("Đã bấm 'Set autoload' và 'Load' cho config 'event'!")
                return
            }
            if (reopenBigFrootIfMinimized(context, s, lines, bmpW, bmpH)) continue
            ensureConfigTopControlsVisible(context, serviceProvider)
        }
        throw IllegalStateException("Không tìm thấy nút 'Load' để nạp cấu hình 'event'.")
    }

    private suspend fun ensureConfigTopControlsVisible(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val (w, h) = AccessibilityNodeExt.realScreenSize(context)
        val colMinX = (w * 0.17).toInt()
        val colMaxX = (w * 0.44).toInt()
        val configsSwipeX = (w * 0.30).toInt()
        FloatingLogOverlayManager.moveToRightSide(true)

        for (scrollAttempt in 1..4) {
            coroutineContext.ensureActive()
            val s = requireService(serviceProvider)
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (bmp != null && !bmp.isRecycled) bmp.recycle()

            val hasConfigName = findLineInRegion(
                lines = lines,
                pattern = "config name",
                minX = colMinX,
                maxX = colMaxX,
                bmpW = bmpW,
                bmpH = bmpH,
                screenW = w,
                screenH = h
            ) != null
            val hasSetAutoload = findLineInRegion(
                lines = lines,
                pattern = "Set autoload",
                minX = colMinX,
                maxX = colMaxX,
                bmpW = bmpW,
                bmpH = bmpH,
                screenW = w,
                screenH = h
            ) != null

            if (hasConfigName && hasSetAutoload) return
            if (reopenBigFrootIfMinimized(context, s, lines, bmpW, bmpH)) continue

            val configsHeader = findLineInRegion(
                lines = lines,
                pattern = "Configs",
                minX = colMinX,
                maxX = colMaxX,
                bmpW = bmpW,
                bmpH = bmpH,
                screenW = w,
                screenH = h
            )
            val hasMenuSection = findLineInRegion(
                lines = lines,
                pattern = "Menu",
                minX = colMinX,
                maxX = colMaxX,
                bmpW = bmpW,
                bmpH = bmpH,
                screenW = w,
                screenH = h
            ) != null
            if (configsHeader != null && hasMenuSection && !hasConfigName && !hasSetAutoload) {
                val (cx, cy) = scalePoint(configsHeader.bounds.centerX(), configsHeader.bounds.centerY(), bmpW, bmpH, w, h)
                BotRepository.logInfo("Mục 'Configs' đang thu gọn, bấm mở rộng tại ($cx, $cy)...")
                AccessibilityNodeExt.dispatchTap(s, cx, cy)
                delay(800L)
                continue
            }

            BotRepository.logInfo("Cuộn cột Configs lên đầu để thấy 'config name' & 'Load' (lần $scrollAttempt)...")
            // Vuốt từ trên xuống dưới ở cột giữa -> kéo phần đầu Configs trở lại khung nhìn
            AccessibilityNodeExt.dispatchSwipe(s, configsSwipeX, (h * 0.30).toInt(), configsSwipeX, (h * 0.74).toInt(), 420L)
            delay(850L)
        }
    }

    private suspend fun reopenBigFrootIfMinimized(
        context: Context,
        service: AccessibilityService,
        lines: List<OcrLineBox>,
        bmpW: Int,
        bmpH: Int
    ): Boolean {
        val panelKeywords = listOf(
            "home", "macro", "configs", "settings", "copy code",
            "import code", "create", "autoload", "theme", "preset", "dim background"
        )
        val hasOpenPanel = lines.any { line ->
            val cleaned = stripLeadingIconArtifact(line.normalized)
            panelKeywords.any { kw -> cleaned == kw || line.normalized.contains(kw) }
        }
        if (hasOpenPanel) return false

        val (w, h) = AccessibilityNodeExt.realScreenSize(context)
        val refH = if (bmpH > 0) bmpH else h
        val topPill = lines.firstOrNull { line ->
            line.normalized.contains("bigfroot") &&
                line.bounds.centerY() < (refH * 0.25f).toInt()
        } ?: return false

        val (tx, ty) = scalePoint(topPill.bounds.centerX(), topPill.bounds.centerY(), bmpW, bmpH, w, h)
        BotRepository.logInfo("Phát hiện bảng BigFroot bị thu gọn, chạm pill ($tx, $ty) để mở lại...")
        AccessibilityNodeExt.dispatchTap(service, tx, ty)
        delay(1200L)
        return true
    }

    private suspend fun waitForMatchLoaded(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val deadline = System.currentTimeMillis() + MATCH_LOAD_TIMEOUT_MS
        var pollCount = 0

        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            pollCount++
            val s = requireService(serviceProvider)
            val (w, h) = AccessibilityNodeExt.realScreenSize(context)
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (bmp != null && !bmp.isRecycled) bmp.recycle()

            val detected = detectMatchLoadedReason(lines, bmpW, bmpH, w, h)
            if (detected != null) {
                BotRepository.logInfo("Phát hiện $detected, đang xác nhận vào trận...")
                delay(1500L)
                val (cBmp, confirmLines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
                val cW = cBmp?.width ?: 0
                val cH = cBmp?.height ?: 0
                if (cBmp != null && !cBmp.isRecycled) cBmp.recycle()
                val confirmed = detectMatchLoadedReason(confirmLines, cW, cH, w, h)
                if (confirmed != null) {
                    BotRepository.logSuccess("Xác nhận đã vào trận thành công ($confirmed)!")
                    return
                }
            }

            if (pollCount % 5 == 0) {
                BotRepository.logInfo("Đang đợi game load tới khi hiện Wave hoặc thanh P/i/FX...")
            }
            delay(2000L)
        }
        throw IllegalStateException("Quá 5 phút sau khi Load nhưng chưa thấy Wave hoặc thanh P/i/FX.")
    }

    private fun detectMatchLoadedReason(
        lines: List<OcrLineBox>,
        bmpW: Int,
        bmpH: Int,
        screenW: Int,
        screenH: Int
    ): String? {
        val inLobbyUpd = lines.any { line ->
            val (sx, sy) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, screenW, screenH)
            sx >= (screenW * 0.70).toInt() &&
                sy <= (screenH * 0.22).toInt() &&
                line.normalized.contains("upd ")
        }
        if (inLobbyUpd) return null

        val waveRegex = Regex("\\bwave\\s*\\d+")
        val waveLine = lines.firstOrNull { line ->
            val (_, sy) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, screenW, screenH)
            sy <= (screenH * 0.45).toInt() && waveRegex.containsMatchIn(line.normalized)
        }
        if (waveLine != null) {
            return "Wave (${waveLine.text})"
        }

        val fxRegex = Regex("(^|\\W)fx($|\\W)")
        val fxLine = lines.firstOrNull { line ->
            val (sx, sy) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, screenW, screenH)
            sx >= (screenW * 0.74).toInt() &&
                sy <= (screenH * 0.22).toInt() &&
                fxRegex.containsMatchIn(line.normalized)
        }
        if (fxLine != null) {
            return "UI trận (P/i/FX)"
        }

        return null
    }

    private suspend fun sendDiscordNotification(
        webhookUrl: String,
        accountName: String
    ) {
        BotRepository.logInfo("Đang gửi thông báo hoàn tất qua Discord Webhook...")
        DiscordWebhookClient.sendSuccessNotification(
            webhookUrl = webhookUrl,
            accountName = accountName
        ).onSuccess {
            BotRepository.logSuccess("Đã gửi thông báo thành công qua Discord Webhook!")
        }.onFailure { err ->
            throw IllegalStateException("Gửi Discord Webhook thất bại: ${err.message}", err)
        }
    }

    private fun findLineInRegion(
        lines: List<OcrLineBox>,
        pattern: String,
        minX: Int,
        maxX: Int,
        bmpW: Int,
        bmpH: Int,
        screenW: Int,
        screenH: Int,
        minY: Int = 0,
        maxY: Int = screenH
    ): OcrLineBox? {
        return lines.firstOrNull { line ->
            val (sx, sy) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, screenW, screenH)
            sx in minX..maxX &&
                sy in minY..maxY &&
                ScreenOcrHelper.findTextRectInLines(listOf(line), pattern) != null
        }
    }

    private fun scalePoint(
        x: Int,
        y: Int,
        bmpW: Int,
        bmpH: Int,
        screenW: Int,
        screenH: Int
    ): Pair<Int, Int> {
        val sx = if (bmpW > 0 && bmpW != screenW) {
            (x * screenW.toFloat() / bmpW).toInt()
        } else {
            x
        }
        val sy = if (bmpH > 0 && bmpH != screenH) {
            (y * screenH.toFloat() / bmpH).toInt()
        } else {
            y
        }
        return sx.coerceIn(1, (screenW - 1).coerceAtLeast(1)) to
            sy.coerceIn(1, (screenH - 1).coerceAtLeast(1))
    }

    private fun stripLeadingIconArtifact(normalized: String): String {
        return normalized.replace(Regex("^[qo0a@*+\\W]+\\s+"), "").trim()
    }

    private fun requireService(serviceProvider: () -> AccessibilityService?): AccessibilityService {
        return serviceProvider()
            ?: throw IllegalStateException("Mất kết nối AccessibilityService trong Chặng 3.")
    }
}
