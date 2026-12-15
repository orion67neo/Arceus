package com.autoflowbot.engine

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import com.autoflowbot.data.BotRepository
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
 * Chặng 2: Vào Roblox -> tìm game Anime Adventures -> vào lobby game (chờ tối đa 15 phút, quá thì restart Roblox)
 * -> tìm logo nổi Arceus (con ngựa trắng viền xanh) không bấm lung tung -> mở tab </> -> điền script BFLoader
 * -> bấm nút Play xanh lá -> bấm Confirm -> đóng X -> chờ bảng đen/cam BigFroot hiện xong -> kéo thanh trái tìm Settings và bấm.
 */
object Stage2Runner {

    private const val ROBLOX_PACKAGE = "com.roblox.client"
    private const val TARGET_GAME_QUERY = "Anime Adventures"
    private const val BF_LOADER_SCRIPT =
        """loadstring(game:HttpGet("https://raw.githubusercontent.com/hanniii1/Loader/refs/heads/main/BFLoader.lua"))()"""

    private const val MAX_LOBBY_LOAD_MS = 15L * 60L * 1000L // 15 phút
    private const val MAX_GAME_JOIN_RESTARTS = 3

    private val lobbyMenuKeywords = listOf(
        "units", "store", "items", "play", "trade", "summon", "dungeon", "servers",
        "quests", "guild", "profile", "areas"
    )
    private val bigFrootKeywords = listOf(
        "bigfroot", "announcements", "status", "stats", "account",
        "macro", "auto play", "lobby", "webhook", "misc"
    )

    suspend fun run(
        context: Context,
        serviceProvider: () -> AccessibilityService?,
        waitIfPaused: suspend (String) -> Unit,
        onStepError: suspend (stepLabel: String, errorMsg: String) -> Unit = { _, err -> throw IllegalStateException(err) }
    ) {
        BotRepository.logInfo("=== BẮT ĐẦU CHẶNG 2: Anime Adventures & BigFroot ===")

        while (!ScreenOcrHelper.isSupported() && coroutineContext.isActive) {
            onStepError(
                "Chặng 2 - Kiểm tra quyền OCR",
                "Chưa bật quyền 'Đọc chữ màn hình (OCR)'! Hãy bấm nút bật OCR trong bảng quyền của AutoFlowBot rồi bấm Tiếp tục."
            )
        }
        while (serviceProvider() == null && coroutineContext.isActive) {
            onStepError(
                "Chặng 2 - Kết nối Accessibility",
                "Mất kết nối AccessibilityService khi chuẩn bị chạy Chặng 2."
            )
        }

        // Kiểm tra nhanh: nếu đang ở sẵn trong lobby Anime Adventures, bảng NEO hoặc BigFroot thì nhảy thẳng tới bước tương ứng
        // Chờ tối đa ~6s qua giai đoạn xoay màn hình dọc -> ngang để tránh đọc nhầm khung hình đen trống
        var enteredGameLobby = false
        var bigFrootAlreadyOpen = false
        val initialService = requireService(serviceProvider)
        ApkInstallerHelper.launchTargetApp(initialService, ROBLOX_PACKAGE) ||
            ApkInstallerHelper.launchTargetApp(context, ROBLOX_PACKAGE)
        val homeQuickPattern = "For you|Recommended For You|Add Friends|Charts|Avatar"
        for (preCheck in 1..6) {
            delay(1000L)
            val preLines = ScreenOcrHelper.scanScreenLines(initialService)
            if (preLines.isEmpty()) continue

            val preBigFrootCount = bigFrootKeywords.count { kw ->
                preLines.any { line -> line.normalized == kw || line.normalized.contains(kw) }
            }
            val preMenuCount = countWholeWordMatches(preLines, lobbyMenuKeywords)
            val preNeoOpen = ScreenOcrHelper.findTextRectInLines(
                preLines,
                "Arceus Hub|Best Scripts|Keyless|Files|Search scripts|Script n"
            ) != null
            if (preBigFrootCount >= 3) {
                BotRepository.logSuccess("Phát hiện bảng BigFroot đã mở sẵn, nhảy thẳng tới bước kéo tìm Settings!")
                enteredGameLobby = true
                bigFrootAlreadyOpen = true
                break
            } else if (preMenuCount >= 4 || preNeoOpen) {
                BotRepository.logSuccess("Phát hiện đang ở sẵn lobby Anime Adventures / bảng NEO ($preMenuCount mục), nhảy thẳng tới bước 9!")
                enteredGameLobby = true
                break
            } else if (ScreenOcrHelper.findTextRectInLines(preLines, homeQuickPattern) != null) {
                break
            }
        }

        // Bước 1–8: Vòng lặp vào Roblox -> tìm game -> bấm Play -> đợi lobby (tối đa 15 phút, quá thì restart Roblox)
        while (!enteredGameLobby && coroutineContext.isActive) {
            for (joinAttempt in 1..MAX_GAME_JOIN_RESTARTS) {
                coroutineContext.ensureActive()
                if (joinAttempt > 1) {
                    BotRepository.logWarn("Khởi động lại Roblox để vào lại game (lần $joinAttempt/$MAX_GAME_JOIN_RESTARTS)...")
                    try {
                        forceStopRoblox(context, serviceProvider)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onStepError(
                            "Chặng 2 - Khởi động lại Roblox",
                            e.message ?: "Không thể khởi động lại Roblox"
                        )
                    }
                }

                // 1. Mở Roblox & đợi vào lobby chính
                runStepWithManualRetry(1, "Mở Roblox & đợi vào sảnh chính", waitIfPaused, onStepError) {
                    openRobloxAndWaitLobby(context, serviceProvider)
                }

                // 2. Bấm kính lúp mở thanh tìm kiếm game
                runStepWithManualRetry(2, "Bấm kính lúp mở thanh tìm kiếm game", waitIfPaused, onStepError) {
                    openRobloxSearch(context, serviceProvider)
                }

                // 3. Nhập "Anime Adventures" và Enter
                runStepWithManualRetry(3, "Tìm game '$TARGET_GAME_QUERY' và Enter", waitIfPaused, onStepError) {
                    searchAnimeAdventures(context, serviceProvider)
                }

                // 4. Bấm vào kết quả game Anime Adventures
                runStepWithManualRetry(4, "Mở trang chi tiết game Anime Adventures", waitIfPaused, onStepError) {
                    openAnimeAdventuresDetails(context, serviceProvider)
                }

                // 5. Bấm nút tam giác trắng trong khung chữ nhật xanh dương
                runStepWithManualRetry(5, "Bấm nút Play (tam giác trắng nền xanh dương)", waitIfPaused, onStepError) {
                    clickBluePlayButton(context, serviceProvider)
                }

                // 6–8. Đợi tối đa 15 phút cho menu lobby game (Units/Store/Items/Play/Trade/Summon/Dungeon/Servers) hiện đủ
                while (coroutineContext.isActive && !enteredGameLobby) {
                    stageStep(6, "Đợi game load đầy đủ menu lobby (tối đa 15 phút)", waitIfPaused)
                    val lobbyResult = try {
                        waitForAnimeAdventuresLobby(context, serviceProvider, MAX_LOBBY_LOAD_MS)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onStepError(
                            "Chặng 2 - Bước 6/20: Đợi game load đầy đủ menu lobby (tối đa 15 phút)",
                            e.message ?: "Lỗi khi đợi lobby Anime Adventures"
                        )
                        null
                    }
                    if (lobbyResult == true) {
                        enteredGameLobby = true
                        break
                    } else if (lobbyResult == false) {
                        BotRepository.logWarn("Quá 15 phút hoặc bị ngắt kết nối khi đợi lobby Anime Adventures!")
                        break
                    }
                }
                if (enteredGameLobby) break
            }

            if (!enteredGameLobby) {
                onStepError(
                    "Chặng 2 - Bước 6/20: Đợi game load đầy đủ menu lobby",
                    "Không thể vào lobby game Anime Adventures sau $MAX_GAME_JOIN_RESTARTS lần thử."
                )
            }
        }

        // 9–12. Quét toàn màn hình tìm logo con ngựa trắng viền xanh (tuyệt đối không bấm lung tung) & xác nhận mở NEO
        if (!bigFrootAlreadyOpen) {
            runStepWithManualRetry(9, "Quét tìm logo nổi Arceus (con ngựa trắng viền xanh) và mở", waitIfPaused, onStepError) {
                findAndOpenArceusPanel(context, serviceProvider)
            }

            // 13. Chọn tab </> trên thanh công cụ trên cùng
            runStepWithManualRetry(13, "Bấm tab </> mở trình soạn script", waitIfPaused, onStepError) {
                openScriptEditorTab(context, serviceProvider)
            }

            // 14. Điền loadstring (không ghi chữ BFLoader lên log PiP để tránh OCR tự đọc nhầm log PiP)
            runStepWithManualRetry(14, "Click ô nhập & điền mã vào trình soạn thảo", waitIfPaused, onStepError) {
                inputLoaderScript(context, serviceProvider)
            }

            // 15. Bấm nút tam giác xanh lá bên trong đen
            runStepWithManualRetry(15, "Bấm nút Play tam giác xanh lá", waitIfPaused, onStepError) {
                clickGreenExecuteTriangle(context, serviceProvider)
            }

            // 16. Bấm Confirm trên hộp thoại Execute
            runStepWithManualRetry(16, "Bấm Confirm xác nhận chạy script", waitIfPaused, onStepError) {
                clickExecuteConfirm(context, serviceProvider)
            }

            // 17. Bấm dấu X đỏ để đóng bảng NEO
            runStepWithManualRetry(17, "Bấm dấu X đóng bảng công cụ NEO", waitIfPaused, onStepError) {
                closeNeoPanel(context, serviceProvider)
            }

            // 18. Chờ bảng đen pha cam BigFroot hiện đầy đủ
            runStepWithManualRetry(18, "Đợi bảng BigFroot (đen/cam) hiện đầy đủ", waitIfPaused, onStepError) {
                waitForBigFrootPanel(context, serviceProvider)
            }
        }

        // 19–20. Kéo thanh công cụ bên trái xuống tìm Settings và bấm
        runStepWithManualRetry(19, "Kéo thanh công cụ bên trái tìm & bấm Settings", waitIfPaused, onStepError) {
            scrollLeftSidebarAndClickSettings(context, serviceProvider)
        }

        BotRepository.logSuccess("=== HOÀN TẤT CHẶNG 2 (ĐÃ BẤM SETTINGS) ===")
    }

    private suspend fun runStepWithManualRetry(
        stepNum: Int,
        title: String,
        waitIfPaused: suspend (String) -> Unit,
        onStepError: suspend (String, String) -> Unit,
        block: suspend () -> Unit
    ) {
        val label = "Chặng 2 - Bước $stepNum/20: $title"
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
        stepNum: Int,
        title: String,
        waitIfPaused: suspend (String) -> Unit
    ) {
        coroutineContext.ensureActive()
        val label = "Chặng 2 - Bước $stepNum/20: $title"
        waitIfPaused(label)
        coroutineContext.ensureActive()
        BotRepository.updateRuntimeState(
            status = BotStatus.RUNNING_STEPS,
            currentStepIndex = stepNum,
            totalSteps = 20,
            currentStepDescription = label
        )
        BotRepository.logInfo("[$label]")
    }

    private suspend fun openRobloxAndWaitLobby(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val service = requireService(serviceProvider)
        ApkInstallerHelper.launchTargetApp(service, ROBLOX_PACKAGE) ||
            ApkInstallerHelper.launchTargetApp(context, ROBLOX_PACKAGE)

        val lobbyPattern = "For you|Recommended For You|Add Friends|Home|Charts|Avatar|Trang chủ"
        val startMs = System.currentTimeMillis()
        val deadline = startMs + 60_000L
        var pressedBackCount = 0
        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            val s = requireService(serviceProvider)
            val activePkg = AccessibilityNodeExt.getActivePackageName(s)
            if (activePkg.contains("permissioncontroller", ignoreCase = true) ||
                activePkg.contains("packageinstaller", ignoreCase = true)
            ) {
                val permRoots = AccessibilityNodeExt.collectSearchRoots(s)
                val allowBtn = AccessibilityNodeExt.findNodeByTextOptions(
                    roots = permRoots,
                    pattern = "ALLOW|Allow|Cho phép",
                    exactOnly = true
                )
                if (allowBtn != null && AccessibilityNodeExt.performNodeClick(s, allowBtn)) {
                    BotRepository.logInfo("Đã tự bấm cho phép thông báo của Roblox.")
                    delay(800L)
                    continue
                }
            }
            if (activePkg != ROBLOX_PACKAGE) {
                if (System.currentTimeMillis() - startMs > 5_000L) {
                    ApkInstallerHelper.launchTargetApp(s, ROBLOX_PACKAGE) ||
                        ApkInstallerHelper.launchTargetApp(context, ROBLOX_PACKAGE)
                }
                delay(600L)
                continue
            }
            val roots = AccessibilityNodeExt.collectSearchRoots(s).filter {
                it.packageName?.toString() == ROBLOX_PACKAGE
            }
            if (AccessibilityNodeExt.findNodeByTextOptions(roots, lobbyPattern) != null) {
                BotRepository.logSuccess("Đã vào được sảnh chính Roblox.")
                delay(1000L)
                return
            }
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bluePlayOnScreen = if (System.currentTimeMillis() - startMs > 12_000L && bmp != null &&
                ScreenOcrHelper.findTextRectInLines(lines, "Maturity|Gomu") != null
            ) {
                ScreenVisionHelper.findBluePlayButton(bmp)
            } else null
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (bmp != null && !bmp.isRecycled) bmp.recycle()

            if (bluePlayOnScreen != null && bmpW > 0 && bmpH > 0) {
                val (w, h) = AccessibilityNodeExt.realScreenSize(context)
                val (tx, ty) = scalePoint(bluePlayOnScreen.centerX(), bluePlayOnScreen.centerY(), bmpW, bmpH, w, h)
                BotRepository.logWarn("Vẫn còn ở trang chi tiết game, bấm lại nút Play xanh dương ($tx, $ty)...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
                delay(2000L)
                continue
            }
            if (ScreenOcrHelper.findTextRectInLines(lines, lobbyPattern) != null) {
                BotRepository.logSuccess("OCR xác nhận đã vào sảnh chính Roblox.")
                delay(1000L)
                return
            }
            // Nếu Roblox đang mở nhưng kẹt ở trang con (ví dụ trang chi tiết game cũ), bấm Back tối đa 2 lần để về sảnh chính
            val elapsed = System.currentTimeMillis() - startMs
            if (elapsed > 15_000L && pressedBackCount < 2 &&
                AccessibilityNodeExt.getActivePackageName(s) == ROBLOX_PACKAGE &&
                ScreenOcrHelper.findTextRectInLines(lines, "Maturity|Description|Cancel|Try searching for") != null
            ) {
                pressedBackCount++
                BotRepository.logInfo("Roblox đang ở trang con, bấm Back để quay về sảnh chính (lần $pressedBackCount)...")
                s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                delay(1200L)
                continue
            }
            delay(800L)
        }
        throw IllegalStateException("Chờ quá lâu nhưng chưa thấy sảnh chính Roblox.")
    }

    private suspend fun openRobloxSearch(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val deadline = System.currentTimeMillis() + 25_000L
        val portraitCandidates = listOf(
            0.64 to 0.103,
            0.725 to 0.043,
            0.64 to 0.085,
            0.70 to 0.103,
            0.75 to 0.043
        )
        var attempt = 0

        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            attempt++
            val s = requireService(serviceProvider)
            val roots = AccessibilityNodeExt.collectSearchRoots(s)
            val linesNow = ScreenOcrHelper.scanScreenLines(s)
            if (isOnSearchInputScreen(roots, linesNow)) {
                BotRepository.logSuccess("Đã mở thanh tìm kiếm game Roblox.")
                return
            }

            val (w, h) = AccessibilityNodeExt.realScreenSize(context)
            val searchBtn = AccessibilityNodeExt.findNodeByTextOptions(roots, "Search|Tìm kiếm")
            val searchBtnInHeader = searchBtn?.let { node ->
                val r = android.graphics.Rect()
                node.getBoundsInScreen(r)
                if (!r.isEmpty && r.centerY() < (h * 0.16f).toInt()) node else null
            }
            if (searchBtnInHeader != null) {
                AccessibilityNodeExt.performNodeClick(s, searchBtnInHeader)
            } else {
                // Vị trí kính lúp góc trên bên phải thanh header Roblox (cùng hàng ngang với logo ROBLOX)
                val robloxHeader = linesNow.firstOrNull {
                    it.normalized.contains("roblox") && it.bounds.centerY() < (h * 0.18f).toInt()
                }
                val (xPct, yPctDefault) = if (w > h) {
                    0.78 to 0.065
                } else {
                    portraitCandidates[(attempt - 1) % portraitCandidates.size]
                }
                val tx = (w * xPct).toInt()
                val ty = robloxHeader?.bounds?.centerY() ?: (h * yPctDefault).toInt()
                BotRepository.logInfo("Chạm kính lúp tìm kiếm ($tx, $ty) lần $attempt...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
            }

            delay(1200L)
            val afterRoots = AccessibilityNodeExt.collectSearchRoots(s)
            val afterLines = ScreenOcrHelper.scanScreenLines(s)
            if (isOnSearchInputScreen(afterRoots, afterLines)) {
                BotRepository.logSuccess("Đã mở thanh tìm kiếm game Roblox.")
                return
            }
        }
        throw IllegalStateException("Không mở được thanh tìm kiếm (kính lúp) trong Roblox.")
    }

    private fun isOnSearchInputScreen(
        roots: List<AccessibilityNodeInfo>,
        lines: List<OcrLineBox>
    ): Boolean {
        val markers = "Try searching for|Thử tìm kiếm|Cancel|Hủy"
        return AccessibilityNodeExt.findNodeByTextOptions(roots, markers) != null ||
            ScreenOcrHelper.findTextRectInLines(lines, markers) != null
    }

    private suspend fun searchAnimeAdventures(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val deadline = System.currentTimeMillis() + 60_000L
        var sugAttempt = 0

        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            val s = requireService(serviceProvider)
            if (isOnSearchResultsPage(context, s)) {
                BotRepository.logSuccess("Đã hiện danh sách kết quả tìm kiếm Anime Adventures.")
                return
            }

            val roots = AccessibilityNodeExt.collectSearchRoots(s)
            val editNode = AccessibilityNodeExt.findEditableNode(
                roots = roots,
                targetId = null,
                hint = "Search|Tìm kiếm",
                index = 0
            )
            if (editNode != null) {
                val existingText = editNode.text?.toString()?.trim().orEmpty()
                if (!existingText.equals(TARGET_GAME_QUERY, ignoreCase = true)) {
                    AccessibilityNodeExt.performInputText(editNode, TARGET_GAME_QUERY)
                    delay(400L)
                }
                // Thử Enter bằng ACTION_IME_ENTER (API 30+)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    editNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
            } else {
                // Nếu vừa bấm gợi ý mà editNode đã ẩn đi -> Roblox đang tải trang kết quả, kiên nhẫn chờ thêm (KHÔNG bấm lại vào ô Search làm hủy tải!)
                val waitLoadEnd = System.currentTimeMillis() + if (sugAttempt > 0) 8000L else 1500L
                while (coroutineContext.isActive && System.currentTimeMillis() < waitLoadEnd) {
                    delay(700L)
                    if (isOnSearchResultsPage(context, s)) {
                        BotRepository.logSuccess("Đã hiện danh sách kết quả tìm kiếm Anime Adventures.")
                        return
                    }
                }
                // Chỉ chạm lại ô Search nếu vẫn đang ở màn hình nhập (có nút Cancel) và không bị đè bởi PiP
                val checkLines = ScreenOcrHelper.scanScreenLines(s)
                if (ScreenOcrHelper.findTextRectInLines(checkLines, "Cancel|Hủy") != null) {
                    val (w, h) = AccessibilityNodeExt.realScreenSize(context)
                    BotRepository.logInfo("Chạm vào ô Search trên cùng để mở bàn phím...")
                    AccessibilityNodeExt.dispatchTap(s, (w * 0.55).toInt(), (h * 0.068).toInt())
                    delay(700L)
                }
                continue
            }

            delay(1200L)

            // Kiểm tra đã ra kết quả chưa
            if (isOnSearchResultsPage(context, s)) {
                BotRepository.logSuccess("Đã hiện danh sách kết quả tìm kiếm Anime Adventures.")
                return
            }
            sugAttempt++
            val fieldRect = android.graphics.Rect().also { editNode.getBoundsInScreen(it) }

            // Nếu Android 9/10 không hỗ trợ ACTION_IME_ENTER:
            // 1. Ưu tiên bấm node Accessibility khớp CHÍNH XÁC 'anime adventures' nằm dưới ô Search (không bị ảnh hưởng bởi PiP hay icon kính lúp)
            val (w, h) = AccessibilityNodeExt.realScreenSize(context)
            // Đáy ô Search thật (toạ độ màn hình) để chỉ chọn gợi ý nằm PHÍA DƯỚI ô nhập (không dùng ngưỡng % cống cứng)
            val fieldBottom = if (!fieldRect.isEmpty && fieldRect.bottom < h / 3) fieldRect.bottom else (h * 0.085f).toInt()
            val fieldHeight = if (!fieldRect.isEmpty && fieldRect.height() in 20..(h / 8)) fieldRect.height() else (h * 0.045f).toInt()

            // 1. Node Accessibility khớp CHÍNH XÁC 'anime adventures', duyệt nhiều kết quả (bỏ qua chính ô nhập)
            val sugRoots = AccessibilityNodeExt.collectSearchRoots(s)
            var exactSugNode: AccessibilityNodeInfo? = null
            for (idx in 0..5) {
                val n = AccessibilityNodeExt.findNodeByTextOptions(
                    roots = sugRoots,
                    pattern = TARGET_GAME_QUERY,
                    index = idx,
                    exactOnly = true
                ) ?: break
                val r = android.graphics.Rect().also { n.getBoundsInScreen(it) }
                if (!r.isEmpty && !n.isEditable && r.centerY() > fieldBottom) {
                    exactSugNode = n
                    break
                }
            }

            // 2. OCR: dòng 'anime adventures' nằm dưới ô Search (chấp nhận mọi 1-2 ký tự icon kính lúp như Q/O/9/8/C ở đầu, tuyệt đối loại 'modded'/'adventure s'...)
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (dismissGameLobbyPopupsIfPresent(context, s, bmp, lines, bmpW, bmpH)) {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
                continue
            }
            if (bmp != null && !bmp.isRecycled) bmp.recycle()
            val exactSugRegex = Regex("^(?:\\S{1,2}\\s+)?anime adventures$")
            val exactSuggestion = lines
                .filter { line ->
                    val norm = line.normalized.trim()
                    val (_, cy) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, w, h)
                    exactSugRegex.matches(norm) && cy > fieldBottom
                }
                .minByOrNull { it.bounds.top }

            // Tâm dòng gợi ý #1 thực tế (đo trực tiếp trên màn 900x1600: y = 224..232px = 14.2%, dải dòng 1 là 175..280px; dòng 2 bắt đầu từ 285px)
            val row1GeoY = (h * 0.142f).toInt()
                .coerceAtLeast(fieldBottom + (fieldHeight * 0.85f).toInt())
                .coerceAtMost((h * 0.165f).toInt())

            val method = (sugAttempt - 1) % 4
            var tappedRowY: Int? = null
            when {
                exactSuggestion != null && (method == 0 || method == 1) -> {
                    val (_, sy) = scalePoint(exactSuggestion.bounds.centerX(), exactSuggestion.bounds.centerY(), bmpW, bmpH, w, h)
                    // Luôn bấm ở x=72% (nửa phải dòng gợi ý) để tránh khung PiP ở bên trái
                    val tx = (w * 0.72).toInt()
                    BotRepository.logInfo("Bấm đúng dòng gợi ý OCR '${exactSuggestion.text}' ($tx, $sy) (lần $sugAttempt)...")
                    AccessibilityNodeExt.dispatchTap(s, tx, sy)
                    tappedRowY = sy
                }
                exactSugNode != null && method == 0 -> {
                    BotRepository.logInfo("Bấm gợi ý 'anime adventures' qua Accessibility (lần $sugAttempt)...")
                    AccessibilityNodeExt.performNodeClick(s, exactSugNode)
                    tappedRowY = row1GeoY
                }
                method == 3 -> {
                    // Dự phòng bấm phím Enter/Search góc dưới phải bàn phím (khi bàn phím ảo đang mở)
                    val ex = (w * 0.92).toInt()
                    val ey = (h * 0.94).toInt()
                    BotRepository.logInfo("Thử bấm phím Enter/Search bàn phím ($ex, $ey) (lần $sugAttempt)...")
                    AccessibilityNodeExt.dispatchTap(s, ex, ey)
                }
                else -> {
                    // Fallback hình học: giữ chặt trong dải dòng #1 (14.2% ± 0.8% = 214..240px trên màn 1600, tuyệt đối không xuống dòng #2 ở 285px)
                    val yOffsets = listOf(0, -(h * 0.008f).toInt(), (h * 0.008f).toInt())
                    val ty = (exactSuggestion?.let {
                        scalePoint(it.bounds.centerX(), it.bounds.centerY(), bmpW, bmpH, w, h).second
                    } ?: row1GeoY) + yOffsets[(sugAttempt - 1) % yOffsets.size]
                    val tx = (w * 0.72).toInt()
                    BotRepository.logInfo("Bấm dòng gợi ý #1 'anime adventures' ($tx, $ty) [ô Search đáy=$fieldBottom] (lần $sugAttempt)...")
                    AccessibilityNodeExt.dispatchTap(s, tx, ty)
                    tappedRowY = ty
                }
            }

            // Nếu vừa bấm dòng #1 mà vẫn còn trên trang gợi ý ('Cancel'), bấm thêm lần 2 vào phần chữ (40%, tappedRowY) phòng trường hợp lần 1 chỉ bôi xám dòng
            if (tappedRowY != null) {
                delay(350L)
                if (isOnSearchResultsPage(context, s)) {
                    BotRepository.logSuccess("Đã hiện kết quả tìm kiếm Anime Adventures.")
                    return
                }
                val afterSugLines = ScreenOcrHelper.scanScreenLines(s)
                if (ScreenOcrHelper.findTextRectInLines(afterSugLines, "Cancel|Hủy") != null) {
                    val textX = (w * 0.40).toInt()
                    BotRepository.logInfo("Dòng gợi ý #1 mới chỉ bôi sáng, bấm xác nhận thêm ($textX, $tappedRowY)...")
                    AccessibilityNodeExt.dispatchTap(s, textX, tappedRowY)
                }
            }

            // Chờ tối đa 7s xem đã sang trang kết quả chưa (dời PiP tránh che tiêu đề Top/Games/People)
            FloatingLogOverlayManager.ensureClearOfPoint(200, 180)
            val waitRes = System.currentTimeMillis() + 7000L
            while (coroutineContext.isActive && System.currentTimeMillis() < waitRes) {
                delay(700L)
                if (isOnSearchResultsPage(context, s)) {
                    BotRepository.logSuccess("Đã hiện kết quả tìm kiếm Anime Adventures.")
                    return
                }
            }
        }
        throw IllegalStateException("Không tải được kết quả tìm kiếm cho '$TARGET_GAME_QUERY'.")
    }

    /**
     * Nhận diện trang KẾT QUẢ tìm kiếm Roblox (khác trang gợi ý):
     * - Có tab 'People' / 'Games' ở phần trên, hoặc 'By Gomu' / 'Items For You' / 'UPD'
     * - Và KHÔNG còn danh sách gợi ý ('anime adventure modded', 'anime defenders x', 'Cancel')
     */
    private suspend fun isOnSearchResultsPage(context: Context, service: AccessibilityService): Boolean {
        val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(service)
        val bmpH = bmp?.height ?: 0
        if (bmp != null && !bmp.isRecycled) bmp.recycle()
        val (_, h) = AccessibilityNodeExt.realScreenSize(context)
        val topLimit = if (bmpH > 0) (bmpH * 0.30f).toInt() else (h * 0.30f).toInt()

        if (ScreenOcrHelper.findTextRectInLines(lines, "Recommended For You|Add Friends|Add friends|For you") != null) {
            return false
        }
        if (ScreenOcrHelper.findTextRectInLines(lines, "Cancel|Hủy") != null) {
            return false
        }

        val suggestionMarkers = lines.count { line ->
            val n = stripLeadingIconArtifact(line.normalized)
            n.contains("modded") || n == "anime defenders x" || n == "anime adventure s" ||
                n == "anime adventure" || n == "cancel" || n == "try searching for"
        }
        if (suggestionMarkers >= 2) return false

        val hasTabs = lines.any { line ->
            val n = stripLeadingIconArtifact(line.normalized)
            (matchesWholeWord(n, "people") || n.contains("people") || n.contains("eople") ||
                n == "games" || n.startsWith("games ")) &&
                line.bounds.top < topLimit
        }
        val hasResultText = ScreenOcrHelper.findTextRectInLines(lines, "By Gomu|Items For You|Style your avatar|Sponsored") != null
        val ratingCardsCount = lines.count { Regex("\\b\\d{2,3}%").containsMatchIn(it.text) }
        if (hasTabs || hasResultText || ratingCardsCount >= 2) return true

        val roots = AccessibilityNodeExt.collectSearchRoots(service)
        return AccessibilityNodeExt.findNodeByTextOptions(roots, "By Gomu|Items For You|People") != null
    }

    private fun isAnimeAdventuresDetailsLines(lines: List<OcrLineBox>): Boolean {
        return lines.any {
            it.normalized.contains("anime adventures") || it.normalized.contains("gomu")
        } && lines.none {
            it.normalized.contains("anime pixel") ||
                it.normalized.contains("fairsgames") ||
                it.normalized.contains("snipe")
        }
    }

    private suspend fun openAnimeAdventuresDetails(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val detailsPattern = "Maturity|Description|Notify|active"
        val deadline = System.currentTimeMillis() + 35_000L
        var attempt = 0
        FloatingLogOverlayManager.moveToRightSide(true)
        delay(350L)

        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            attempt++
            val s = requireService(serviceProvider)
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val hasPlayBtn = bmp?.let { ScreenVisionHelper.findBluePlayButton(it) != null } == true
            if (hasPlayBtn || verifyAnyPresent(s, detailsPattern)) {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
                if (isAnimeAdventuresDetailsLines(lines)) {
                    BotRepository.logSuccess("Đã vào trang chi tiết game Anime Adventures.")
                    return
                }
                BotRepository.logWarn("Mở nhầm trang game khác, bấm Back quay lại kết quả tìm kiếm...")
                s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                delay(1200L)
                continue
            }
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (bmp != null && !bmp.isRecycled) bmp.recycle()
            val (w, h) = AccessibilityNodeExt.realScreenSize(context)
            val minTop = if (bmpH > 0) (bmpH * 0.15f).toInt() else (h * 0.15f).toInt()

            val maxResultY = if (bmpH > 0) (bmpH * 0.65f).toInt() else (h * 0.65f).toInt()
            val maxThumbY = if (bmpH > 0) (bmpH * 0.55f).toInt() else (h * 0.55f).toInt()
            // Ưu tiên: đúng 'anime adventures' -> 'anime adve' -> 'by gomu' -> '[UPDATE] Ani...' -> 'SUMMON' thumbnail -> 'upd'
            val titleLine = lines.firstOrNull {
                it.normalized.contains("anime adventures") &&
                    !it.normalized.contains("modded") &&
                    it.bounds.top > minTop
            } ?: lines.firstOrNull {
                it.normalized.contains("anime adve") &&
                    !it.normalized.contains("modded") &&
                    it.bounds.top > minTop
            } ?: lines.firstOrNull {
                it.normalized.contains("by gomu") &&
                    it.bounds.top > minTop
            } ?: lines.firstOrNull {
                val updIdx = it.normalized.indexOf("update")
                val pixIdx = it.normalized.indexOf("pixel")
                updIdx >= 0 &&
                    it.normalized.contains("ani") &&
                    (pixIdx < 0 || updIdx < pixIdx) &&
                    !it.normalized.contains("modded") &&
                    it.bounds.top > minTop &&
                    it.bounds.top < maxResultY
            } ?: lines.firstOrNull {
                it.normalized.contains("summon") &&
                    !it.normalized.contains("legends") &&
                    it.bounds.top > minTop &&
                    it.bounds.top < maxThumbY
            } ?: lines.firstOrNull {
                it.normalized.contains("upd") &&
                    !it.normalized.contains("update") &&
                    !it.normalized.contains("modded") &&
                    it.bounds.top > minTop
            }

            if (titleLine != null) {
                // Nếu OCR gộp 2 cột ngang thành 1 dòng (vd: "[Pokemon...] [UPD 21.5] Anime Adve..."), tính đúng cột X của Anime Adventures
                val targetIdx = listOf("anime adventures", "anime adve", "by gomu", "update", "summon")
                    .map { titleLine.normalized.indexOf(it) }
                    .firstOrNull { it >= 0 } ?: -1
                val rawX = if (targetIdx >= 0 && titleLine.bounds.width() > (if (bmpW > 0) bmpW else w) * 0.60f) {
                    val ratio = targetIdx.toFloat() / titleLine.normalized.length.coerceAtLeast(1)
                    when {
                        ratio > 0.42f -> titleLine.bounds.left + (titleLine.bounds.width() * 0.78f).toInt()
                        ratio < 0.25f -> titleLine.bounds.left + (titleLine.bounds.width() * 0.25f).toInt()
                        else -> titleLine.bounds.centerX()
                    }
                } else {
                    titleLine.bounds.centerX()
                }
                val (cx, cy) = scalePoint(rawX, titleLine.bounds.centerY(), bmpW, bmpH, w, h)
                val (_, topY) = scalePoint(rawX, titleLine.bounds.top, bmpW, bmpH, w, h)
                if (attempt % 2 == 1) {
                    val imgY = (topY - h * 0.11).toInt().coerceAtLeast((h * 0.22).toInt())
                    BotRepository.logInfo("Bấm ảnh game Anime Adventures ($cx, $imgY)...")
                    AccessibilityNodeExt.dispatchTap(s, cx, imgY)
                } else {
                    BotRepository.logInfo("Bấm tên game '${titleLine.text}' ($cx, $cy)...")
                    AccessibilityNodeExt.dispatchTap(s, cx, cy)
                }
            } else {
                // Fallback bấm cột trái (nơi hiển thị thẻ đầu tiên của Anime Adventures) vì PiP đã dời sang phải
                val tx = (w * 0.26).toInt()
                val ty = if (attempt % 2 == 1) (h * 0.36).toInt() else (h * 0.46).toInt()
                BotRepository.logInfo("Fallback bấm ảnh game Anime Adventures ($tx, $ty) lần $attempt...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
            }

            val waitEnd = System.currentTimeMillis() + 3500L
            while (coroutineContext.isActive && System.currentTimeMillis() < waitEnd) {
                val (checkBmp, checkLines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
                val playFound = checkBmp?.let { ScreenVisionHelper.findBluePlayButton(it) != null } == true
                if (checkBmp != null && !checkBmp.isRecycled) checkBmp.recycle()
                if (playFound || verifyAnyPresent(s, detailsPattern)) {
                    if (isAnimeAdventuresDetailsLines(checkLines)) {
                        BotRepository.logSuccess("Đã mở trang chi tiết game Anime Adventures.")
                        return
                    }
                    BotRepository.logWarn("Mở nhầm trang game khác, bấm Back quay lại kết quả tìm kiếm...")
                    s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    delay(1200L)
                    break
                }
                delay(400L)
            }
        }
        throw IllegalStateException("Không mở được trang chi tiết game Anime Adventures.")
    }

    private suspend fun clickBluePlayButton(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val detailsPattern = "Maturity|Description|Notify"
        val deadline = System.currentTimeMillis() + 35_000L
        var attempt = 0

        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            attempt++
            val s = requireService(serviceProvider)
            val (w, h) = AccessibilityNodeExt.realScreenSize(context)

            // 1. Thử tìm nút Play bằng AccessibilityNode trước (nếu Roblox hiển thị node Play/Tham gia)
            if (attempt == 1 || attempt == 3) {
                val roots = AccessibilityNodeExt.collectSearchRoots(s)
                val playNode = AccessibilityNodeExt.findNodeByTextOptions(roots, "Play|Tham gia|Chơi|Join")
                if (playNode != null) {
                    val r = android.graphics.Rect()
                    playNode.getBoundsInScreen(r)
                    if (!r.isEmpty && r.centerY() > (h * 0.20f).toInt()) {
                        BotRepository.logInfo("Thấy nút Play qua Accessibility tại (${r.centerX()}, ${r.centerY()}), đang bấm...")
                        AccessibilityNodeExt.performNodeClick(s, playNode)
                        if (waitLeaveDetailsPage(s, detailsPattern)) return
                        continue
                    }
                }
            }

            // 2. Quét Bitmap tìm nút chữ nhật xanh dương có tam giác trắng (luân phiên ưu tiên nút trên và nút dưới màn hình)
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: w
            val bmpH = bmp?.height ?: h
            val preferBottom = (attempt % 2 == 0)
            val blueRect = try {
                bmp?.let { ScreenVisionHelper.findBluePlayButton(it, preferBottom = preferBottom) }
            } finally {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
            }

            if (blueRect != null) {
                val tx = (blueRect.centerX() * w.toFloat() / bmpW.coerceAtLeast(1)).toInt().coerceIn(1, w - 1)
                val ty = (blueRect.centerY() * h.toFloat() / bmpH.coerceAtLeast(1)).toInt().coerceIn(1, h - 1)
                val posLabel = if (ty > h * 0.65f) "dưới màn hình" else "phía trên"
                BotRepository.logInfo("Phát hiện nút Play xanh dương ($posLabel) tại ($tx, $ty) [bmp ${bmpW}x${bmpH}], đang bấm...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
            } else {
                // 3. Fallback luân phiên: nút Play trên (dưới chữ Gomu / 34.5%) và nút Play dưới màn hình (93% / 89%)
                val gomuLine = lines.firstOrNull { it.normalized.contains("gomu") }
                val scaledGomuBottom = gomuLine?.let {
                    (it.bounds.bottom * h.toFloat() / bmpH.coerceAtLeast(1)).toInt()
                }
                val (tx, ty, posLabel) = when ((attempt - 1) % 4) {
                    0 -> Triple(
                        (w * 0.76).toInt(),
                        scaledGomuBottom?.let { it + (h * 0.055).toInt() } ?: (h * 0.345).toInt(),
                        "trên (dưới Gomu)"
                    )
                    1 -> Triple((w * 0.50).toInt(), (h * 0.93).toInt(), "dưới màn hình (93%)")
                    2 -> Triple((w * 0.76).toInt(), (h * 0.355).toInt(), "trên (35.5%)")
                    else -> Triple((w * 0.50).toInt(), (h * 0.89).toInt(), "dưới màn hình (89%)")
                }
                BotRepository.logInfo("Fallback bấm nút Play xanh dương $posLabel ($tx, $ty) [màn ${w}x${h}, bmp ${bmpW}x${bmpH}] lần $attempt...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
            }

            if (waitLeaveDetailsPage(s, detailsPattern)) return
        }
        throw IllegalStateException("Bấm nút Play xanh dương không thành công.")
    }

    private suspend fun waitLeaveDetailsPage(
        service: AccessibilityService,
        detailsPattern: String
    ): Boolean {
        val waitLeaveEnd = System.currentTimeMillis() + 6000L
        var leftCount = 0
        while (coroutineContext.isActive && System.currentTimeMillis() < waitLeaveEnd) {
            delay(650L)
            val (bmp, afterLines) = ScreenOcrHelper.scanScreenBitmapAndLines(service)
            val hasBluePlay = bmp?.let { ScreenVisionHelper.findBluePlayButton(it) != null } == true
            if (bmp != null && !bmp.isRecycled) bmp.recycle()
            if (afterLines.isEmpty() && !hasBluePlay) {
                leftCount = 0
                continue
            }
            val stillOnDetails = hasBluePlay || ScreenOcrHelper.findTextRectInLines(afterLines, detailsPattern) != null
            if (!stillOnDetails) {
                val joiningVisible = ScreenOcrHelper.findTextRectInLines(afterLines, "Joining|Loading|Đang tham gia") != null
                leftCount++
                if (joiningVisible || leftCount >= 2) {
                    BotRepository.logSuccess("Đã bấm nút Play, game đang bắt đầu tải...")
                    return true
                }
            } else {
                leftCount = 0
            }
        }
        return false
    }

    private suspend fun waitForAnimeAdventuresLobby(
        context: Context,
        serviceProvider: () -> AccessibilityService?,
        timeoutMs: Long
    ): Boolean {
        val startMs = System.currentTimeMillis()
        val deadline = startMs + timeoutMs
        var lastLogMinute = -1L
        var offRobloxSinceMs = 0L
        val disconnectPattern = "Disconnected|Unable to join|Error Code|Same account launched|Bị ngắt kết nối"

        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            val s = requireService(serviceProvider)
            val activePkg = AccessibilityNodeExt.getActivePackageName(s)
            if (activePkg.isNotEmpty() && activePkg != ROBLOX_PACKAGE) {
                if (offRobloxSinceMs == 0L) {
                    offRobloxSinceMs = System.currentTimeMillis()
                } else if (System.currentTimeMillis() - offRobloxSinceMs >= 30_000L) {
                    BotRepository.logWarn("Roblox bị thoát ra nền (app hiện tại: $activePkg), đang mở lại Roblox...")
                    ApkInstallerHelper.launchTargetApp(s, ROBLOX_PACKAGE) ||
                        ApkInstallerHelper.launchTargetApp(context, ROBLOX_PACKAGE)
                    offRobloxSinceMs = 0L
                    delay(2000L)
                }
            } else {
                offRobloxSinceMs = 0L
            }

            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bluePlayOnScreen = if (System.currentTimeMillis() - startMs > 12_000L && bmp != null &&
                ScreenOcrHelper.findTextRectInLines(lines, "Maturity|Gomu") != null
            ) {
                ScreenVisionHelper.findBluePlayButton(bmp)
            } else null
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (bmp != null && !bmp.isRecycled) bmp.recycle()

            if (bluePlayOnScreen != null && bmpW > 0 && bmpH > 0) {
                val (w, h) = AccessibilityNodeExt.realScreenSize(context)
                val (tx, ty) = scalePoint(bluePlayOnScreen.centerX(), bluePlayOnScreen.centerY(), bmpW, bmpH, w, h)
                BotRepository.logWarn("Vẫn còn ở trang chi tiết game, bấm lại nút Play xanh dương ($tx, $ty)...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
                delay(2000L)
                continue
            }

            // Nếu Roblox báo Disconnected / Error Code -> restart ngay, không đợi hết 15 phút
            if (ScreenOcrHelper.findTextRectInLines(lines, disconnectPattern) != null) {
                BotRepository.logWarn("Phát hiện lỗi ngắt kết nối (Disconnected/Error Code) khi vào game -> khởi động lại Roblox ngay!")
                return false
            }

            val matchedMenu = lobbyMenuKeywords.filter { kw ->
                lines.any { line -> matchesWholeWord(line.normalized, kw) }
            }

            if (matchedMenu.size >= 4) {
                BotRepository.logSuccess("Phát hiện đầy đủ menu lobby Anime Adventures (${matchedMenu.size}/8: ${matchedMenu.joinToString()}).")
                delay(2000L)
                // Xác nhận lại lần 2 để chắc chắn UI đã ổn định hoàn toàn
                val confirmLines = ScreenOcrHelper.scanScreenLines(s)
                val confirmCount = countWholeWordMatches(confirmLines, lobbyMenuKeywords)
                if (confirmCount >= 4) {
                    return true
                }
            }

            val elapsedMin = (System.currentTimeMillis() - startMs) / 60_000L
            if (elapsedMin != lastLogMinute) {
                lastLogMinute = elapsedMin
                BotRepository.logInfo("Đang đợi lobby Anime Adventures (${elapsedMin}/15 phút, đã thấy ${matchedMenu.size}/8 mục)...")
            }

            delay(3500L)
        }
        return false
    }

    private suspend fun forceStopRoblox(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val s = requireService(serviceProvider)
        s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        delay(800L)

        val settingsIntent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$ROBLOX_PACKAGE")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { s.startActivity(settingsIntent) }
            .onFailure { runCatching { context.startActivity(settingsIntent) } }

        delay(1500L)
        val forceStopPattern = "Buộc dừng|Force stop|FORCE STOP"
        val confirmPattern = "OK|Buộc dừng|Force stop|Đồng ý"

        val stopDeadline = System.currentTimeMillis() + 8000L
        while (coroutineContext.isActive && System.currentTimeMillis() < stopDeadline) {
            val roots = AccessibilityNodeExt.collectSearchRoots(s)
            val stopNode = AccessibilityNodeExt.findNodeByTextOptions(roots, forceStopPattern)
            if (stopNode != null && stopNode.isEnabled) {
                AccessibilityNodeExt.performNodeClick(s, stopNode)
                delay(800L)
                val confirmRoots = AccessibilityNodeExt.collectSearchRoots(s)
                val okNode = AccessibilityNodeExt.findNodeByTextOptions(confirmRoots, confirmPattern, index = -1)
                if (okNode != null) {
                    AccessibilityNodeExt.performNodeClick(s, okNode)
                }
                BotRepository.logInfo("Đã buộc dừng app Roblox.")
                delay(1500L)
                return
            }
            delay(400L)
        }
        BotRepository.logWarn("Không bấm được Buộc dừng Roblox, sẽ mở lại trực tiếp.")
    }

    private suspend fun findAndOpenArceusPanel(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        // Không dùng chữ 'NEO' đứng một mình để tránh nhận nhầm tên người chơi trong lobby (ví dụ orion67neo)
        val neoPanelPattern = "Arceus Hub|Best Scripts|Gravity|Keyless|Files|Search scripts|Script n"
        val deadline = System.currentTimeMillis() + 50_000L
        var defaultSpotAttempts = 0
        var scanAttempt = 0
        var clickCount = 0

        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            scanAttempt++
            val s = requireService(serviceProvider)
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0

            // Nếu giao diện NEO đã mở sẵn thì xong ngay
            if (ScreenOcrHelper.findTextRectInLines(lines, neoPanelPattern) != null) {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
                BotRepository.logSuccess("Đã xác nhận giao diện Arceus X NEO đang mở.")
                return
            }

            if (dismissGameLobbyPopupsIfPresent(context, s, bmp, lines, bmpW, bmpH)) {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
                continue
            }

            // 1. Thử bấm vào vị trí mặc định quen thuộc của logo con ngựa (74.5%, 74.5%) ở lần đầu và mỗi 3 lần quét nếu chưa thấy
            if (defaultSpotAttempts < 4 && (scanAttempt == 1 || scanAttempt % 3 == 0)) {
                defaultSpotAttempts++
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
                val (w, h) = AccessibilityNodeExt.realScreenSize(context)
                val defX = (w * 0.745).toInt()
                val defY = (h * 0.745).toInt()
                BotRepository.logInfo("Thử bấm vị trí mặc định logo con ngựa ($defX, $defY) lần $defaultSpotAttempts...")
                AccessibilityNodeExt.dispatchTap(s, defX, defY)

                val verifyDefaultEnd = System.currentTimeMillis() + 3500L
                while (coroutineContext.isActive && System.currentTimeMillis() < verifyDefaultEnd) {
                    val verifyLines = ScreenOcrHelper.scanScreenLines(s)
                    if (ScreenOcrHelper.findTextRectInLines(verifyLines, neoPanelPattern) != null) {
                        BotRepository.logSuccess("Xác nhận đã mở bảng giao diện Arceus X NEO từ vị trí mặc định!")
                        return
                    }
                    delay(500L)
                }
                BotRepository.logInfo("Vị trí mặc định chưa mở được NEO, tiếp tục quét tìm logo con ngựa...")
                continue
            }

            // 2. Quét toàn màn hình tìm logo con ngựa trắng viền xanh ở bất kỳ đâu (không bấm lung tung)
            val iconRect = try {
                bmp?.let { ScreenVisionHelper.findArceusFloatingIcon(it, lines) }
            } finally {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
            }

            if (iconRect != null) {
                val (w, h) = AccessibilityNodeExt.realScreenSize(context)
                val (tx, ty) = scalePoint(iconRect.centerX(), iconRect.centerY(), bmpW, bmpH, w, h)
                if (isInForbiddenGameUiZone(tx, ty, w, h)) {
                    BotRepository.logInfo("Bỏ qua vùng trùng UI game ($tx, $ty), tiếp tục quét logo con ngựa...")
                    delay(1000L)
                    continue
                }
                clickCount++
                BotRepository.logInfo(
                    "Quét thấy logo Arceus (con ngựa trắng viền xanh) tại ($tx, $ty), kích thước ${iconRect.width()}x${iconRect.height()}, bấm lần $clickCount..."
                )
                AccessibilityNodeExt.dispatchTap(s, tx, ty)

                // Đợi tối đa 4s xem bảng NEO có hiện lên không
                val verifyEnd = System.currentTimeMillis() + 4000L
                while (coroutineContext.isActive && System.currentTimeMillis() < verifyEnd) {
                    val verifyLines = ScreenOcrHelper.scanScreenLines(s)
                    if (ScreenOcrHelper.findTextRectInLines(verifyLines, neoPanelPattern) != null) {
                        BotRepository.logSuccess("Xác nhận đã mở bảng giao diện Arceus X NEO!")
                        return
                    }
                    delay(500L)
                }

                if (clickCount >= 4) {
                    throw IllegalStateException("Đã bấm logo Arceus $clickCount lần nhưng không thấy giao diện NEO mở lên.")
                }
            } else {
                // Tuyệt đối KHÔNG bấm lung tung khi chưa phát hiện chắc chắn logo Arceus
                BotRepository.logInfo("Đang quét tìm logo con ngựa trắng viền xanh (không bấm lung tung)...")
                delay(1200L)
            }
        }
        throw IllegalStateException("Không tìm thấy logo Arceus (con ngựa trắng viền xanh) trên màn hình để mở bảng NEO.")
    }

    private suspend fun openScriptEditorTab(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val editorPattern = "Files|Search scripts|Script n"
        val deadline = System.currentTimeMillis() + 20_000L
        val jitters = listOf(0, -18, 18)
        var attempt = 0

        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            attempt++
            val s = requireService(serviceProvider)
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (ScreenOcrHelper.findTextRectInLines(lines, editorPattern) != null) {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
                BotRepository.logSuccess("Đã mở tab </> trình soạn thảo script.")
                return
            }

            val refH = if (bmpH > 0) bmpH else AccessibilityNodeExt.realScreenSize(context).second
            val neoLine = lines.firstOrNull {
                stripLeadingIconArtifact(it.normalized) == "neo" &&
                    it.bounds.centerY() < (refH * 0.45f).toInt()
            }

            val redXRect = try {
                bmp?.let { b ->
                    neoLine?.let {
                        ScreenVisionHelper.findRedCloseButtonNearRow(b, it.bounds.centerY(), it.bounds.right + 80)
                    } ?: ScreenVisionHelper.findRedCloseButton(b)
                }
            } finally {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
            }

            val (w, h) = AccessibilityNodeExt.realScreenSize(context)
            val codeTabRect = ScreenOcrHelper.findTextRectInLines(lines, "</>")
            if (codeTabRect != null) {
                val (tx, ty) = scalePoint(codeTabRect.centerX(), codeTabRect.centerY(), bmpW, bmpH, w, h)
                BotRepository.logInfo("OCR thấy '</>' tại ($tx, $ty), đang bấm...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
            } else if (neoLine != null && redXRect != null) {
                val jitter = jitters[(attempt - 1) % jitters.size]
                val rawX = neoLine.bounds.left + ((redXRect.centerX() - neoLine.bounds.left) * 0.53f).toInt() + jitter
                val rawY = redXRect.centerY()
                val (tx, ty) = scalePoint(rawX, rawY, bmpW, bmpH, w, h)
                BotRepository.logInfo("Neo theo thanh tiêu đề NEO -> bấm tab </> tại ($tx, $ty) lần $attempt...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
            } else {
                val (tx, ty) = if (attempt % 2 == 1) {
                    (w * 0.523).toInt() to (h * 0.282).toInt()
                } else {
                    (w * 0.545).toInt() to (h * 0.068).toInt()
                }
                BotRepository.logInfo("Fallback chạm tab </> ($tx, $ty) lần $attempt...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
            }

            delay(1200L)
            val afterLines = ScreenOcrHelper.scanScreenLines(s)
            if (ScreenOcrHelper.findTextRectInLines(afterLines, editorPattern) != null) {
                BotRepository.logSuccess("Xác nhận đã mở tab </> trình soạn thảo script.")
                return
            }
        }
        throw IllegalStateException("Không mở được tab </> trên thanh công cụ NEO.")
    }

    private suspend fun fillAndVerifyLoaderScriptNode(
        service: AccessibilityService,
        initialNode: AccessibilityNodeInfo
    ) {
        val clearArgs = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
        }
        initialNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
        delay(150L)

        val setOk = AccessibilityNodeExt.performInputText(initialNode, BF_LOADER_SCRIPT)
        if (!setOk) {
            initialNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            initialNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }
        delay(300L)

        val verifyRoots = AccessibilityNodeExt.collectSearchRoots(service)
        var latestNode = AccessibilityNodeExt.findNodeByViewId(verifyRoots, "com.roblox.client:id/gl_edit_text")
            ?: initialNode
        var actualText = latestNode.text?.toString()?.trim().orEmpty()
        if (actualText != BF_LOADER_SCRIPT) {
            BotRepository.logWarn(
                "Phát hiện script trong ô nhập bị sai lệch (${actualText.length}/${BF_LOADER_SCRIPT.length} ký tự), xóa và điền lại..."
            )
            latestNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
            delay(150L)
            val retryOk = AccessibilityNodeExt.performInputText(latestNode, BF_LOADER_SCRIPT)
            if (!retryOk) {
                latestNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                latestNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
            delay(300L)
            val recheckRoots = AccessibilityNodeExt.collectSearchRoots(service)
            latestNode = AccessibilityNodeExt.findNodeByViewId(recheckRoots, "com.roblox.client:id/gl_edit_text")
                ?: latestNode
            actualText = latestNode.text?.toString()?.trim().orEmpty()
        }
        if (actualText == BF_LOADER_SCRIPT) {
            BotRepository.logSuccess("Xác nhận nội dung script chính xác 100%.")
        }

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            latestNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            delay(350L)
        }
    }

    private suspend fun inputLoaderScript(
        context: Context,
        serviceProvider: () -> AccessibilityService?,
        forceRepaste: Boolean = false
    ) {
        // Chỉ khớp các từ chỉ có trong mã nguồn script (không bao giờ xuất hiện trong log PiP)
        val scriptVerifyPattern = "loadstring|hanniii1|HttpGet|githubusercontent"

        // Luôn chép sẵn script vào Clipboard hệ thống trên Main Thread (Android 8-10 yêu cầu có Looper)
        withContext(Dispatchers.Main) {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("loader_code", BF_LOADER_SCRIPT))
            }
        }

        val deadline = System.currentTimeMillis() + 30_000L
        var attempt = 0
        var didRepaste = !forceRepaste

        // Dời PiP lên góc trên phải để bấm ô nhập code NEO ở vùng giữa-trái không bao giờ chạm nhầm nút 'Dừng' trên PiP
        FloatingLogOverlayManager.moveToRightSide(true)
        delay(350L)
        try {
            while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
                attempt++
                val s = requireService(serviceProvider)
                val preRoots = AccessibilityNodeExt.collectSearchRoots(s)
                val translateCancel = AccessibilityNodeExt.findNodeByTextOptions(preRoots, "Cancel|Hủy")
                    ?.takeIf { AccessibilityNodeExt.findNodeByTextOptions(preRoots, "Using Google Translate") != null }
                if (translateCancel != null) {
                    AccessibilityNodeExt.performNodeClick(s, translateCancel)
                    delay(400L)
                }
                val existingGlEdit = AccessibilityNodeExt.findNodeByViewId(preRoots, "com.roblox.client:id/gl_edit_text")
                if (existingGlEdit != null) {
                    BotRepository.logInfo("Phát hiện ô nhập hệ thống gl_edit_text đang mở sẵn, xóa & điền lại script...")
                    fillAndVerifyLoaderScriptNode(s, existingGlEdit)
                    didRepaste = true
                    s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    delay(650L)
                } else {
                    val hasImeBeforeScan = runCatching {
                        s.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                    }.getOrDefault(false)
                    if (hasImeBeforeScan) {
                        s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        delay(450L)
                    }
                }

                val (bmp, currentLines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
                val bmpW = bmp?.width ?: 0
                val bmpH = bmp?.height ?: 0
                val (w, h) = AccessibilityNodeExt.realScreenSize(context)

                val greenRect = try {
                    bmp?.let { ScreenVisionHelper.findGreenPlayTriangle(it) }
                } finally {
                    if (bmp != null && !bmp.isRecycled) bmp.recycle()
                }

                val scaledGreen = greenRect?.let { scalePoint(it.centerX(), it.centerY(), bmpW, bmpH, w, h) }
                val editorMaxX = (scaledGreen?.first ?: (w * 0.62f).toInt()) + 20
                val editorMaxY = scaledGreen?.second ?: (h * 0.70).toInt()

                // Chỉ cho phép bỏ qua khi đã dán lại (hoặc không ở chế độ forceRepaste)
                val scriptFoundInEditor = currentLines.any { line ->
                    val (lx, ly) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, w, h)
                    lx <= editorMaxX &&
                        ly in (h * 0.12).toInt()..editorMaxY &&
                        ScreenOcrHelper.findTextRectInLines(listOf(line), scriptVerifyPattern) != null
                }
                if (didRepaste && scriptFoundInEditor) {
                    BotRepository.logSuccess("Xác nhận mã đã hiển thị bên trong khung soạn thảo NEO.")
                    return
                }

                if (forceRepaste && !didRepaste && scaledGreen != null) {
                    val clearBtnX = (scaledGreen.first - (w * 0.155f).toInt()).coerceAtLeast((w * 0.25f).toInt())
                    val clearBtnY = scaledGreen.second
                    BotRepository.logInfo("Đang xóa sạch script cũ trong khung NEO trước khi dán lại ($clearBtnX, $clearBtnY)...")
                    AccessibilityNodeExt.dispatchTap(s, clearBtnX, clearBtnY)
                    delay(450L)
                }

                // Tính vị trí trung tâm khung nhập code (nằm phía trên và bên trái nút tam giác xanh lá, hỗ trợ cả NEO nổi giữa màn hình lẫn toàn màn hình)
                val editorX = if (scaledGreen != null) {
                    (scaledGreen.first - (w * 0.14f).toInt()).coerceIn((w * 0.28f).toInt(), (w * 0.72f).toInt())
                } else {
                    (w * 0.42f).toInt()
                }
                val editorY = if (scaledGreen != null) {
                    (scaledGreen.second - (h * 0.21f).toInt()).coerceIn((h * 0.22f).toInt(), (h * 0.40f).toInt())
                } else {
                    (h * 0.28f).toInt()
                }

                // BẮT BUỘC click vào bên trong ô nhập code trước tiên
                BotRepository.logInfo("Click vào khung nhập code NEO ($editorX, $editorY) lần $attempt...")
                AccessibilityNodeExt.dispatchTap(s, editorX, editorY)

                // Đợi tối đa 1.5s cho gl_edit_text hoặc EditText hệ thống bật lên
                var editNode: AccessibilityNodeInfo? = null
                val editDeadline = System.currentTimeMillis() + 1500L
                while (coroutineContext.isActive && System.currentTimeMillis() < editDeadline) {
                    delay(250L)
                    val roots = AccessibilityNodeExt.collectSearchRoots(s)
                    editNode = AccessibilityNodeExt.findNodeByViewId(roots, "com.roblox.client:id/gl_edit_text")
                        ?: AccessibilityNodeExt.findEditableNode(roots, targetId = null, hint = null, index = 0)
                            ?.takeIf { node ->
                                val hint = node.hintText?.toString().orEmpty()
                                val r = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                                !hint.contains("search", ignoreCase = true) && !r.isEmpty && r.centerX() <= editorMaxX
                            }
                    if (editNode != null) break
                }
                if (editNode != null) {
                    BotRepository.logInfo("Đã mở ô nhập hệ thống, đang xóa & điền script mới...")
                    fillAndVerifyLoaderScriptNode(s, editNode)
                    didRepaste = true
                    // Chạm vào tiêu đề trung tính 'Files' để đóng bàn phím mềm mà không bấm ra UI game
                    val filesRect = ScreenOcrHelper.findTextRectInLines(currentLines, "Files")
                    if (filesRect != null) {
                        val (fx, fy) = scalePoint(filesRect.centerX(), filesRect.centerY(), bmpW, bmpH, w, h)
                        AccessibilityNodeExt.dispatchTap(s, fx, fy)
                    } else {
                        AccessibilityNodeExt.dispatchTap(s, (w * 0.94f).toInt(), (h * 0.20f).toInt())
                    }
                    delay(750L)
                } else if (scaledGreen != null) {
                    // Chỉ bấm nút Paste khi tìm thấy chắc chắn nút tam giác xanh lá trong cửa sổ NEO (không bao giờ bấm xuống vùng UI game)
                    val pasteX = (scaledGreen.first - (w * 0.080f).toInt()).coerceAtLeast((w * 0.34f).toInt())
                    val pasteY = scaledGreen.second
                    BotRepository.logInfo("Bấm nút dán Clipboard trong khung NEO ($pasteX, $pasteY)...")
                    AccessibilityNodeExt.dispatchTap(s, pasteX, pasteY)
                    didRepaste = true
                    delay(1000L)
                } else {
                    BotRepository.logWarn("Chưa thấy khung EditText hoặc nút xanh trong NEO, thử chạm lại khung code...")
                    delay(800L)
                }

                val (vBmp, verifyLines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
                val vW = vBmp?.width ?: 0
                val vH = vBmp?.height ?: 0
                if (vBmp != null && !vBmp.isRecycled) vBmp.recycle()
                val verified = verifyLines.any { line ->
                    val (lx, ly) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), vW, vH, w, h)
                    lx <= editorMaxX &&
                        ly in (h * 0.12).toInt()..editorMaxY &&
                        ScreenOcrHelper.findTextRectInLines(listOf(line), scriptVerifyPattern) != null
                }
                if (verified) {
                    BotRepository.logSuccess("Xác nhận mã đã hiển thị bên trong khung soạn thảo NEO!")
                    return
                }
            }
        } finally {
            FloatingLogOverlayManager.moveToRightSide(false)
        }
        throw IllegalStateException("Không điền được mã vào khung soạn thảo NEO.")
    }

    private fun isBigFrootAlreadyVisible(lines: List<OcrLineBox>): Boolean {
        val matched = bigFrootKeywords.count { kw ->
            lines.any { line -> line.normalized == kw || line.normalized.contains(kw) }
        }
        return matched >= 3 ||
            ScreenOcrHelper.findTextRectInLines(lines, "building game|building Priority|elements") != null
    }

    private suspend fun clickGreenExecuteTriangle(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val confirmDialogPattern = "Execute|Confirm"
        val deadline = System.currentTimeMillis() + 20_000L
        var attempt = 0

        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            attempt++
            val s = requireService(serviceProvider)
            val imeOpen = runCatching {
                s.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            }.getOrDefault(false)
            if (imeOpen) {
                BotRepository.logInfo("Đang ẩn bàn phím trước khi bấm nút Execute xanh lá...")
                s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                delay(650L)
                continue
            }
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (isBigFrootAlreadyVisible(lines)) {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
                BotRepository.logSuccess("Bảng BigFroot đã hiện lên, bỏ qua bước bấm Execute.")
                return
            }
            if (ScreenOcrHelper.findTextRectInLines(lines, confirmDialogPattern) != null) {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
                BotRepository.logSuccess("Hộp thoại Execute / Confirm đã hiện.")
                return
            }

            val greenRect = try {
                bmp?.let { ScreenVisionHelper.findGreenPlayTriangle(it) }
            } finally {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
            }

            val (w, h) = AccessibilityNodeExt.realScreenSize(context)
            if (greenRect != null) {
                val (tx, ty) = scalePoint(greenRect.centerX(), greenRect.centerY(), bmpW, bmpH, w, h)
                BotRepository.logInfo("Phát hiện nút tam giác xanh lá tại ($tx, $ty), đang bấm...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
            } else {
                val (tx, ty) = if (attempt % 2 == 1) {
                    (w * 0.565).toInt() to (h * 0.675).toInt()
                } else {
                    (w * 0.854).toInt() to (h * 0.620).toInt()
                }
                BotRepository.logInfo("Fallback bấm nút tam giác xanh lá ($tx, $ty) lần $attempt...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
            }

            delay(1500L)
            val afterLines = ScreenOcrHelper.scanScreenLines(s)
            if (ScreenOcrHelper.findTextRectInLines(afterLines, confirmDialogPattern) != null) {
                BotRepository.logSuccess("Xác nhận hộp thoại Execute / Confirm đã xuất hiện!")
                return
            }
        }
        throw IllegalStateException("Bấm nút tam giác xanh lá nhưng không thấy hộp thoại Confirm.")
    }

    private suspend fun clickExecuteConfirm(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val startMs = System.currentTimeMillis()
        val deadline = startMs + 20_000L
        var clickedConfirm = false
        var retappedExecute = false
        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            val s = requireService(serviceProvider)
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            val greenRect = bmp?.let { ScreenVisionHelper.findGreenPlayTriangle(it) }
            if (dismissGameLobbyPopupsIfPresent(context, s, bmp, lines, bmpW, bmpH)) {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
                continue
            }
            if (bmp != null && !bmp.isRecycled) bmp.recycle()
            if (isBigFrootAlreadyVisible(lines)) {
                BotRepository.logSuccess("Bảng BigFroot đã hiện lên, xác nhận script đã chạy thành công!")
                return
            }
            val (w, h) = AccessibilityNodeExt.realScreenSize(context)

            val confirmRect = ScreenOcrHelper.findTextRectInLines(lines, "Confirm|Xác nhận|onfirm|Confir")
            if (confirmRect != null) {
                val (tx, ty) = scalePoint(confirmRect.centerX(), confirmRect.centerY(), bmpW, bmpH, w, h)
                BotRepository.logInfo("OCR thấy 'Confirm' tại ($tx, $ty), đang bấm...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
                clickedConfirm = true
                delay(1500L)
                val afterLines = ScreenOcrHelper.scanScreenLines(s)
                if (ScreenOcrHelper.findTextRectInLines(afterLines, "Execute Script|Confirm") == null) {
                    BotRepository.logSuccess("Đã bấm Confirm chạy script thành công!")
                    return
                }
            } else if (clickedConfirm && ScreenOcrHelper.findTextRectInLines(lines, "Execute Script") == null) {
                BotRepository.logSuccess("Hộp thoại Confirm đã đóng sau khi bấm.")
                return
            } else if (System.currentTimeMillis() - startMs > 4000L) {
                // Nếu nền mờ/PiP làm OCR bỏ sót chữ 'Confirm' nhưng vẫn thấy 'Execute Script', bấm đúng tọa độ nút Confirm ở dưới (~65.5%h)
                val execRect = ScreenOcrHelper.findTextRectInLines(lines, "Execute Script|Execute")
                if (execRect != null) {
                    val (ex, ey) = scalePoint(execRect.centerX(), execRect.bottom, bmpW, bmpH, w, h)
                    val ty = (h * 0.655f).toInt()
                        .coerceAtLeast(ey + (h * 0.28f).toInt())
                        .coerceAtMost((h * 0.78f).toInt())
                    BotRepository.logInfo("Fallback bấm nút Confirm phía dưới 'Execute' ($ex, $ty)...")
                    AccessibilityNodeExt.dispatchTap(s, ex, ty)
                    clickedConfirm = true
                    delay(1500L)
                } else if (!clickedConfirm && !retappedExecute && greenRect != null) {
                    retappedExecute = true
                    val (gx, gy) = scalePoint(greenRect.centerX(), greenRect.centerY(), bmpW, bmpH, w, h)
                    BotRepository.logInfo("Hộp thoại Confirm bị ẩn do popup, bấm lại nút tam giác xanh ($gx, $gy)...")
                    AccessibilityNodeExt.dispatchTap(s, gx, gy)
                    delay(1200L)
                }
            }
            delay(500L)
        }
        throw IllegalStateException("Không bấm được nút Confirm xác nhận chạy script.")
    }

    private suspend fun closeNeoPanel(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        // Không dùng chữ 'NEO' đơn lẻ để tránh nhận nhầm tên người chơi trong lobby sau khi bảng đã đóng
        val neoOpenPattern = "Files|Search scripts|Arceus Hub|Best Scripts|Keyless|Script n"
        val deadline = System.currentTimeMillis() + 20_000L
        var attempt = 0

        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            attempt++
            val s = requireService(serviceProvider)
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (ScreenOcrHelper.findTextRectInLines(lines, neoOpenPattern) == null) {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
                BotRepository.logSuccess("Đã đóng bảng công cụ NEO.")
                return
            }

            val refH = if (bmpH > 0) bmpH else AccessibilityNodeExt.realScreenSize(context).second
            val neoLine = lines.firstOrNull {
                stripLeadingIconArtifact(it.normalized) == "neo" &&
                    it.bounds.centerY() < (refH * 0.45f).toInt()
            }

            val redXRect = try {
                bmp?.let { b ->
                    neoLine?.let {
                        ScreenVisionHelper.findRedCloseButtonNearRow(b, it.bounds.centerY(), it.bounds.right + 80)
                    } ?: ScreenVisionHelper.findRedCloseButton(b)
                }
            } finally {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
            }

            val (w, h) = AccessibilityNodeExt.realScreenSize(context)
            if (redXRect != null) {
                val (tx, ty) = scalePoint(redXRect.centerX(), redXRect.centerY(), bmpW, bmpH, w, h)
                BotRepository.logInfo("Phát hiện nút X đỏ tại ($tx, $ty), đang bấm...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
            } else {
                val (tx, ty) = if (attempt % 2 == 1) {
                    (w * 0.731).toInt() to (h * 0.282).toInt()
                } else {
                    (w * 0.958).toInt() to (h * 0.068).toInt()
                }
                BotRepository.logInfo("Fallback bấm nút X đóng bảng NEO ($tx, $ty) lần $attempt...")
                AccessibilityNodeExt.dispatchTap(s, tx, ty)
            }

            delay(1200L)
            val afterLines = ScreenOcrHelper.scanScreenLines(s)
            if (ScreenOcrHelper.findTextRectInLines(afterLines, neoOpenPattern) == null) {
                BotRepository.logSuccess("Xác nhận đã đóng bảng công cụ NEO.")
                return
            }
        }
        throw IllegalStateException("Không đóng được bảng công cụ NEO bằng nút X.")
    }

    private suspend fun waitForBigFrootPanel(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val startMs = System.currentTimeMillis()
        val deadline = startMs + 240_000L // Tối đa 4 phút vì script có thể tải hơi lâu
        var pollCount = 0
        var pillFirstSeenAt = 0L
        var lastPillTapAt = 0L
        var neoRetryCount = 0

        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            pollCount++
            val s = requireService(serviceProvider)
            val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
            val bmpW = bmp?.width ?: 0
            val bmpH = bmp?.height ?: 0
            if (dismissGameLobbyPopupsIfPresent(context, s, bmp, lines, bmpW, bmpH)) {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
                continue
            }
            if (bmp != null && !bmp.isRecycled) bmp.recycle()

            val matched = bigFrootKeywords.filter { kw ->
                lines.any { line -> line.normalized == kw || line.normalized.contains(kw) }
            }

            if (matched.size >= 3) {
                BotRepository.logInfo("Phát hiện bảng BigFroot (${matched.size} mục: ${matched.joinToString()}), đang xác nhận load xong...")
                delay(1800L)
                val confirmLines = ScreenOcrHelper.scanScreenLines(s)
                val confirmMatched = bigFrootKeywords.count { kw ->
                    confirmLines.any { line -> line.normalized == kw || line.normalized.contains(kw) }
                }
                if (confirmMatched >= 3) {
                    BotRepository.logSuccess("Xác nhận bảng BigFroot (đen/cam) đã hiện hoàn chỉnh!")
                    return
                }
            } else {
                val isBuilding = ScreenOcrHelper.findTextRectInLines(lines, "building game|elements") != null
                if (isBuilding) {
                    pillFirstSeenAt = 0L
                } else {
                    val (w, h) = AccessibilityNodeExt.realScreenSize(context)
                    val refH = if (bmpH > 0) bmpH else h
                    val topPillLine = lines.firstOrNull { line ->
                        line.normalized.contains("bigfroot") &&
                            line.bounds.centerY() < (refH * 0.25f).toInt()
                    }
                    if (topPillLine != null) {
                        val now = System.currentTimeMillis()
                        if (pillFirstSeenAt == 0L) pillFirstSeenAt = now
                        if (now - pillFirstSeenAt >= 8_000L && now - lastPillTapAt >= 6_000L) {
                            val (tx, ty) = scalePoint(
                                topPillLine.bounds.centerX(),
                                topPillLine.bounds.centerY(),
                                bmpW,
                                bmpH,
                                w,
                                h
                            )
                            lastPillTapAt = now
                            BotRepository.logInfo("Bảng BigFroot đang thu gọn ở thanh trên ($tx, $ty), bấm mở bảng...")
                            AccessibilityNodeExt.dispatchTap(s, tx, ty)
                            delay(1500L)
                            continue
                        }
                    } else {
                        pillFirstSeenAt = 0L
                        val elapsed = System.currentTimeMillis() - startMs
                        if (matched.isEmpty() && ((neoRetryCount == 0 && elapsed >= 45_000L) || (neoRetryCount == 1 && elapsed >= 110_000L))) {
                            neoRetryCount++
                            BotRepository.logWarn(
                                "Chưa thấy BigFroot sau ${elapsed / 1000}s — mở lại NEO, xóa sạch script, dán lại & kiểm tra mã rồi bấm Execute (lần $neoRetryCount/2)..."
                            )
                            runCatching {
                                findAndOpenArceusPanel(context, serviceProvider)
                                openScriptEditorTab(context, serviceProvider)
                                inputLoaderScript(context, serviceProvider, forceRepaste = true)
                                clickGreenExecuteTriangle(context, serviceProvider)
                                clickExecuteConfirm(context, serviceProvider)
                                closeNeoPanel(context, serviceProvider)
                            }.onFailure { err ->
                                BotRepository.logWarn("Thử chạy lại script NEO không thành công: ${err.message}")
                            }
                            continue
                        }
                    }
                }
            }

            if (pollCount % 5 == 0) {
                BotRepository.logInfo("Đang đợi bảng BigFroot xuất hiện (đã thấy ${matched.size} dấu hiệu)...")
            }
            delay(2000L)
        }
        throw IllegalStateException("Quá 4 phút nhưng bảng BigFroot chưa hiện lên (đã xóa script, dán lại và chạy lại 2 lần).")
    }

    private suspend fun scrollLeftSidebarAndClickSettings(
        context: Context,
        serviceProvider: () -> AccessibilityService?
    ) {
        val (w, h) = AccessibilityNodeExt.realScreenSize(context)
        val sidebarMaxX = (w * 0.20).toInt()
        val sidebarMinX = (w * 0.02).toInt()
        val safeMaxY = (h * 0.85).toInt() // Tránh chạm nhầm thanh tài khoản 'pl*******' dưới cùng
        var tappedOtherToExpand = false
        val sidebarAnchorLabels = setOf(
            "macro", "auto play", "join", "priority", "lobby", "webhook", "misc", "other", "home"
        )

        FloatingLogOverlayManager.moveToRightSide(true)
        delay(400L)
        try {
            for (swipeAttempt in 1..10) {
                coroutineContext.ensureActive()
                val s = requireService(serviceProvider)
                val (bmp, lines) = ScreenOcrHelper.scanScreenBitmapAndLines(s)
                val bmpW = bmp?.width ?: 0
                val bmpH = bmp?.height ?: 0
                if (bmp != null && !bmp.isRecycled) bmp.recycle()

                // Chỉ tìm chữ 'Settings' nằm ở thanh công cụ bên trái (loại bỏ ký tự icon bánh răng đọc nhầm phía trước)
                val settingsLine = lines.firstOrNull { line ->
                    val cleaned = stripLeadingIconArtifact(line.normalized)
                    val (sx, _) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, w, h)
                    (cleaned == "settings" || cleaned == "setting") && sx in sidebarMinX..sidebarMaxX
                }

                if (settingsLine != null) {
                    val (tx, ty) = scalePoint(settingsLine.bounds.centerX(), settingsLine.bounds.centerY(), bmpW, bmpH, w, h)
                    if (ty <= safeMaxY) {
                        BotRepository.logInfo(
                            "Tìm thấy 'Settings' trên thanh trái tại ($tx, $ty), đang bấm..."
                        )
                        AccessibilityNodeExt.dispatchTap(s, tx, ty)
                        delay(1200L)
                        // Xác nhận bảng bên phải đã chuyển khỏi trang Home/Announcements
                        val afterLines = ScreenOcrHelper.scanScreenLines(s)
                        val announcementsGone = ScreenOcrHelper.findTextRectInLines(afterLines, "Announcements") == null
                        val settingsOnRight = afterLines.any {
                            val cleaned = stripLeadingIconArtifact(it.normalized)
                            (cleaned == "settings" || cleaned == "setting") &&
                                scalePoint(it.bounds.centerX(), it.bounds.centerY(), bmpW, bmpH, w, h).first > sidebarMaxX
                        }
                        if (announcementsGone || settingsOnRight) {
                            BotRepository.logSuccess("Xác nhận đã mở mục Settings trên BigFroot!")
                            return
                        }
                        BotRepository.logWarn("Bấm Settings nhưng giao diện chưa đổi, thử bấm lại...")
                        continue
                    }
                }

                // Nếu đã vuốt >= 4 lần mà thấy chữ 'Other' nhưng chưa thấy 'Settings', thử bấm 'Other' để mở rộng mục con
                if (swipeAttempt >= 4 && !tappedOtherToExpand) {
                    val otherLine = lines.firstOrNull { line ->
                        val cleaned = stripLeadingIconArtifact(line.normalized)
                        val (ox, oy) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, w, h)
                        cleaned == "other" && ox in sidebarMinX..sidebarMaxX && oy <= safeMaxY
                    }
                    if (otherLine != null) {
                        tappedOtherToExpand = true
                        val (ox, oy) = scalePoint(otherLine.bounds.centerX(), otherLine.bounds.centerY(), bmpW, bmpH, w, h)
                        BotRepository.logInfo("Chạm mục 'Other' ($ox, $oy) để mở rộng danh sách con...")
                        AccessibilityNodeExt.dispatchTap(s, ox, oy)
                        delay(800L)
                        continue
                    }
                }

                // Tự động định vị X của thanh menu trái BigFroot theo nhãn sidebar ngoài cùng bên trái
                val sidebarLabelX = lines.mapNotNull { line ->
                    val cleaned = stripLeadingIconArtifact(line.normalized)
                    if (cleaned in sidebarAnchorLabels) {
                        val (lx, _) = scalePoint(line.bounds.centerX(), line.bounds.centerY(), bmpW, bmpH, w, h)
                        if (lx in sidebarMinX..sidebarMaxX) lx else null
                    } else null
                }.minOrNull()
                val swipeX = sidebarLabelX ?: (w * 0.09).toInt()
                val startY = (h * 0.72).toInt()
                val endY = (h * 0.26).toInt()
                BotRepository.logInfo("Kéo thanh công cụ bên trái tại x=$swipeX xuống tìm Settings (lần $swipeAttempt/10)...")
                AccessibilityNodeExt.dispatchSwipe(s, swipeX, startY, swipeX, endY, 450L)
                delay(900L)
            }
            throw IllegalStateException("Không tìm thấy hoặc không mở được mục Settings sau 10 lần kéo thanh công cụ bên trái.")
        } finally {
            FloatingLogOverlayManager.moveToRightSide(false)
        }
    }

    private suspend fun dismissGameLobbyPopupsIfPresent(
        context: Context,
        service: AccessibilityService,
        bmp: android.graphics.Bitmap?,
        lines: List<OcrLineBox>,
        bmpW: Int,
        bmpH: Int
    ): Boolean {
        val (w, h) = AccessibilityNodeExt.realScreenSize(context)

        // 1. Bảng HOLIDAY CALENDAR / DAILY LOGIN REWARDS -> bấm nút 'Claim' để nhận thưởng và đóng bảng
        val isHolidayCalendar = ScreenOcrHelper.findTextRectInLines(
            lines,
            "Holiday Calendar|Next Rewards|Daily Login Rewards|Login Rewards"
        ) != null
        if (isHolidayCalendar) {
            val claimLine = lines.firstOrNull { line ->
                val norm = line.normalized.trim()
                norm == "claim" || norm.startsWith("claim ") || norm.endsWith(" claim")
            }
            val (cx, cy) = if (claimLine != null) {
                scalePoint(claimLine.bounds.centerX(), claimLine.bounds.centerY(), bmpW, bmpH, w, h)
            } else {
                (w * 0.50).toInt() to (h * 0.89).toInt()
            }
            BotRepository.logInfo("Phát hiện bảng Holiday Calendar, bấm 'Claim' ($cx, $cy) để tắt...")
            AccessibilityNodeExt.dispatchTap(service, cx, cy)
            delay(850L)
            return true
        }

        // 2. Bảng "Don't Miss Out!" (Tournament) -> tuyệt đối không bấm Accept, bấm nút X đỏ góc trên phải bảng
        val dontMissLine = ScreenOcrHelper.findTextRectInLines(
            lines,
            "Don't Miss Out|Dont Miss Out|played this week"
        )
        if (dontMissLine != null) {
            val (scaledRight, scaledTop) = scalePoint(dontMissLine.right, dontMissLine.top, bmpW, bmpH, w, h)
            val (scaledLeft, scaledBottom) = scalePoint(dontMissLine.left, dontMissLine.bottom, bmpW, bmpH, w, h)

            // Quét nút X đỏ xung quanh góc trên phải tiêu đề "Don't Miss Out!" nếu có bitmap
            var redXPoint: Pair<Int, Int>? = null
            if (bmp != null && !bmp.isRecycled && bmpW > 0 && bmpH > 0) {
                val redRect = ScreenVisionHelper.findRedCloseButton(bmp)
                if (redRect != null) {
                    val (rx, ry) = scalePoint(redRect.centerX(), redRect.centerY(), bmpW, bmpH, w, h)
                    if (rx >= scaledLeft && ry in (scaledTop - (h * 0.14).toInt())..(scaledBottom + (h * 0.06).toInt())) {
                        redXPoint = rx to ry
                    }
                }
            }

            val (tx, ty) = redXPoint ?: (
                (scaledRight + (w * 0.035)).toInt().coerceAtMost(w - 14) to
                    (scaledTop - (h * 0.015)).toInt().coerceAtLeast(14)
                )
            BotRepository.logInfo("Phát hiện bảng 'Don't Miss Out!', bấm nút X ($tx, $ty) để tắt...")
            AccessibilityNodeExt.dispatchTap(service, tx, ty)
            delay(800L)
            return true
        }

        return false
    }

    /**
     * Các vùng UI của game Anime Adventures TUYỆT ĐỐI KHÔNG ĐƯỢC BẤM NHẦM khi ở ngoài sảnh:
     * 1. Menu trái (Units/Store/Items/Play/Trade/Summon/Dungeon/Servers): x 0..14%, y 30..78%
     * 2. Bánh răng cài đặt góc dưới trái: x 0..8%, y 87..100%
     * 3. Thanh Roblox / Chat / Mic góc trên trái: x 0..21%, y 0..16%
     * 4. Quà tặng / UPD 21.5.0 / Party góc trên phải: x 67..100%, y 0..38%
     * 5. Menu phải (Quests/Battlepass/Guild/Profile/Areas): x 91..100%, y 28..82%
     * 6. Thanh nhân vật 6 ô + tiền tệ + thanh Level phía dưới: x 18..82%, y 76..100%
     */
    private fun isInForbiddenGameUiZone(x: Int, y: Int, w: Int, h: Int): Boolean {
        if (w <= 0 || h <= 0) return false
        val xp = x.toFloat() / w
        val yp = y.toFloat() / h
        if (xp <= 0.14f && yp in 0.30f..0.78f) return true
        if (xp <= 0.08f && yp >= 0.87f) return true
        if (xp <= 0.21f && yp <= 0.16f) return true
        if (xp >= 0.67f && yp <= 0.38f) return true
        if (xp >= 0.91f && yp in 0.28f..0.82f) return true
        if (xp in 0.18f..0.82f && yp >= 0.76f) return true
        return false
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

    private fun matchesWholeWord(text: String, keyword: String): Boolean {
        if (text == keyword) return true
        return Regex("(^|\\W)${Regex.escape(keyword)}($|\\W)").containsMatchIn(text)
    }

    private fun countWholeWordMatches(lines: List<OcrLineBox>, keywords: List<String>): Int {
        return keywords.count { kw ->
            lines.any { line -> matchesWholeWord(line.normalized, kw) }
        }
    }

    private suspend fun verifyAnyPresent(service: AccessibilityService, pattern: String): Boolean {
        val roots = AccessibilityNodeExt.collectSearchRoots(service)
        if (AccessibilityNodeExt.findNodeByTextOptions(roots, pattern) != null) return true
        val lines = ScreenOcrHelper.scanScreenLines(service)
        return ScreenOcrHelper.findTextRectInLines(lines, pattern) != null
    }

    private fun requireService(serviceProvider: () -> AccessibilityService?): AccessibilityService {
        return serviceProvider()
            ?: throw IllegalStateException("Mất kết nối AccessibilityService trong Chặng 2.")
    }
}
