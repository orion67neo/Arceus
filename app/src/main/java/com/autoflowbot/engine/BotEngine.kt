package com.autoflowbot.engine

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityNodeInfo
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.autoflowbot.data.BotRepository
import com.autoflowbot.data.LinkMode
import com.autoflowbot.data.RemoteConfigClient
import com.autoflowbot.installer.ApkInstallerHelper
import com.autoflowbot.model.BotConfig
import com.autoflowbot.model.BotSchemaParser
import com.autoflowbot.model.BotStatus
import com.autoflowbot.model.BotStep
import com.autoflowbot.service.FloatingLogOverlayManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

object BotEngine {

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var currentJob: Job? = null

    @Volatile
    private var pauseRequested = false

    @Volatile
    private var isPaused = false

    @Volatile
    private var savedQuickCode: String = ""

    private val installerPackageMarkers = listOf(
        "packageinstaller",
        "appinstaller",
        "com.android.vending",
        "com.huawei.appmarket",
        "com.xiaomi.market"
    )

    private val launchButtonIds = listOf(
        "com.android.packageinstaller:id/launch_button",
        "com.google.android.packageinstaller:id/launch_button",
        "com.miui.packageinstaller:id/launch_button",
        "com.samsung.android.packageinstaller:id/launch_button"
    )

    private const val INSTALL_CONFIRM_LABELS =
        "Cài đặt|Install|Cập nhật|Update|Tiếp tục|Continue|Vẫn cài đặt|Install anyway|Cho phép|Allow|Đồng ý|OK|Tin cậy|Trust"

    private const val INSTALL_DONE_OPEN_LABELS = "Mở|Open|Mở ứng dụng|Open app|Khởi chạy|Launch"

    private const val INSTALL_DONE_BANNER_LABELS = "Ứng dụng đã được cài đặt|App installed"

    private data class InstallMonitorResult(
        val openedByButton: Boolean = false,
        val detectedPackage: String? = null
    )

    fun start(
        context: Context,
        serviceProvider: () -> AccessibilityService?,
        configOverride: BotConfig? = null
    ) {
        if (currentJob?.isActive == true) {
            BotRepository.logWarn("Bot đang chạy, bỏ qua yêu cầu chạy mới.")
            return
        }

        val appContext = context.applicationContext
        pauseRequested = false
        isPaused = false
        savedQuickCode = ""
        currentJob = engineScope.launch {
            try {
                runPipeline(appContext, serviceProvider, configOverride)
            } catch (_: CancellationException) {
                BotRepository.updateRuntimeState(
                    isRunning = false,
                    isPaused = false,
                    pauseRequested = false,
                    status = BotStatus.STOPPED,
                    currentStepDescription = "Đã dừng khẩn cấp"
                )
                BotRepository.logWarn("Đã dừng khẩn cấp chuỗi tự động hóa.")
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                BotRepository.updateRuntimeState(
                    isRunning = false,
                    isPaused = false,
                    pauseRequested = false,
                    status = BotStatus.ERROR,
                    currentStepDescription = "Lỗi: $msg"
                )
                BotRepository.logError("Lỗi thực thi: $msg")
                com.autoflowbot.data.TelegramNotifier.sendErrorAlert(
                    errorMessage = msg,
                    accountName = (configOverride ?: BotRepository.config.value).accountUsername,
                    stepDescription = BotRepository.runtimeState.value.currentStepDescription
                )
            } finally {
                pauseRequested = false
                isPaused = false
                currentJob = null
            }
        }
    }

    fun togglePause() {
        val job = currentJob
        if (job == null || !job.isActive) return

        if (isPaused) {
            isPaused = false
            pauseRequested = false
            BotRepository.updateRuntimeState(
                isPaused = false,
                pauseRequested = false,
                status = BotStatus.RUNNING_STEPS
            )
            BotRepository.logInfo("Tiếp tục chạy bước tiếp theo.")
        } else {
            pauseRequested = !pauseRequested
            BotRepository.updateRuntimeState(pauseRequested = pauseRequested)
            if (pauseRequested) {
                BotRepository.logWarn("Đã yêu cầu tạm dừng: sẽ dừng sau khi hoàn thành bước hiện tại.")
            } else {
                BotRepository.logInfo("Đã hủy yêu cầu tạm dừng.")
            }
        }
    }

    fun emergencyStop() {
        pauseRequested = false
        isPaused = false
        val job = currentJob
        if (job != null && job.isActive) {
            BotRepository.logWarn("Đang gửi lệnh dừng khẩn cấp...")
            job.cancel()
        } else {
            BotRepository.updateRuntimeState(
                isRunning = false,
                isPaused = false,
                pauseRequested = false,
                status = BotStatus.IDLE,
                currentStepDescription = "Đã sẵn sàng"
            )
        }
    }

    private suspend fun waitIfPausedBeforeNextStep(nextStepLabel: String) {
        if (!pauseRequested) return
        isPaused = true
        BotRepository.updateRuntimeState(
            isPaused = true,
            pauseRequested = false,
            status = BotStatus.PAUSED,
            currentStepDescription = "Đang tạm dừng (chờ trước: $nextStepLabel)"
        )
        BotRepository.logWarn("Đã tạm dừng trước khi vào: $nextStepLabel")
        while (coroutineContext.isActive && isPaused) {
            delay(250L)
        }
    }

    private suspend fun pauseForManualVerification(
        reason: String,
        accountName: String,
        stepDescription: String
    ) {
        isPaused = true
        pauseRequested = false
        BotRepository.updateRuntimeState(
            isPaused = true,
            pauseRequested = false,
            status = BotStatus.PAUSED,
            currentStepDescription = "Tạm dừng: $reason (xác minh tay rồi bấm Tiếp tục)"
        )
        BotRepository.logWarn("Phát hiện '$reason' — bot tự tạm dừng và báo Telegram. Hãy tự xác minh trên màn hình rồi bấm 'Tiếp tục' trên PiP.")
        com.autoflowbot.data.TelegramNotifier.sendActionRequiredAlert(
            message = reason,
            accountName = accountName,
            stepDescription = stepDescription
        )
        while (coroutineContext.isActive && isPaused) {
            delay(250L)
        }
        BotRepository.logInfo("Đã tiếp tục chạy sau khi xác minh thủ công.")
    }

    private suspend fun pauseOnStepFailure(
        stepLabel: String,
        errorMsg: String,
        accountName: String = ""
    ) {
        coroutineContext.ensureActive()
        isPaused = true
        pauseRequested = false
        val cleanErr = errorMsg.ifBlank { "Thao tác không thành công" }
        BotRepository.updateRuntimeState(
            isPaused = true,
            pauseRequested = false,
            status = BotStatus.PAUSED,
            currentStepDescription = "Dừng tại '$stepLabel': ${cleanErr.take(120)} (sửa tay rồi bấm Tiếp tục)"
        )
        BotRepository.logWarn("[$stepLabel] Thất bại: $cleanErr — bot TẠM DỪNG ngay tại bước này và báo Telegram. Hãy sửa tay rồi bấm 'Tiếp tục' trên PiP để làm lại bước này.")
        com.autoflowbot.data.TelegramNotifier.sendActionRequiredAlert(
            message = "Thao tác thất bại: $cleanErr\nHãy sửa tay trên màn hình rồi bấm 'Tiếp tục' trên PiP để bot làm lại bước này.",
            accountName = accountName,
            stepDescription = stepLabel
        )
        while (coroutineContext.isActive && isPaused) {
            delay(250L)
        }
        coroutineContext.ensureActive()
        BotRepository.updateRuntimeState(
            isPaused = false,
            pauseRequested = false,
            status = BotStatus.RUNNING_STEPS,
            currentStepDescription = "Đang làm lại: $stepLabel"
        )
        BotRepository.logInfo("[$stepLabel] Đang thực hiện lại bước sau khi người dùng bấm Tiếp tục...")
    }

    private suspend fun runPipeline(
        context: Context,
        serviceProvider: () -> AccessibilityService?,
        configOverride: BotConfig?
    ) {
        val initialService = serviceProvider()
        if (initialService == null) {
            BotRepository.updateRuntimeState(
                isRunning = false,
                status = BotStatus.ERROR,
                currentStepDescription = "Chưa kết nối AccessibilityService"
            )
            BotRepository.logError("Chưa kết nối được BotAccessibilityService. Hãy kiểm tra lại quyền Trợ năng.")
            com.autoflowbot.data.TelegramNotifier.sendErrorAlert(
                errorMessage = "Chưa kết nối được BotAccessibilityService.",
                accountName = (configOverride ?: BotRepository.config.value).accountUsername
            )
            return
        }

        BotRepository.updateRuntimeState(
            isRunning = true,
            status = BotStatus.SYNCING_CONFIG,
            currentStepDescription = "Khởi tạo cấu hình...",
            currentStepIndex = 0,
            totalSteps = 0
        )
        BotRepository.logInfo("Bắt đầu quy trình tự động hóa AutoFlowBot.")

        var activeConfig = configOverride ?: BotRepository.ensureLoaded()

        // Nếu người dùng chọn bắt đầu từ Chặng 3 -> nhảy thẳng sang Chặng 3 (Import config 'event', Load, đợi Level info, gửi Discord)
        if (activeConfig.startStage == 3) {
            BotRepository.logInfo("Bắt đầu trực tiếp từ Chặng 3 (bỏ qua đồng bộ/cài đặt, Chặng 1 và Chặng 2).")
            Stage3Runner.run(
                context = context,
                serviceProvider = serviceProvider,
                accountName = activeConfig.accountUsername.trim(),
                waitIfPaused = { label -> waitIfPausedBeforeNextStep(label) },
                onStepError = { stepLabel, errMsg ->
                    pauseOnStepFailure(stepLabel, errMsg, activeConfig.accountUsername.trim())
                }
            )
            BotRepository.updateRuntimeState(
                isRunning = false,
                status = BotStatus.COMPLETED,
                currentStepDescription = "Đã hoàn tất Chặng 3!",
                currentStepIndex = 7,
                totalSteps = 7
            )
            BotRepository.logSuccess("Hoàn tất toàn bộ Chặng 3!")
            return
        }

        // Nếu người dùng chọn bắt đầu từ Chặng 2 -> chạy Chặng 2 rồi nối tiếp sang Chặng 3
        if (activeConfig.startStage == 2) {
            BotRepository.logInfo("Bắt đầu trực tiếp từ Chặng 2 (bỏ qua đồng bộ/cài đặt và Chặng 1).")
            Stage2Runner.run(
                context = context,
                serviceProvider = serviceProvider,
                waitIfPaused = { label -> waitIfPausedBeforeNextStep(label) },
                onStepError = { stepLabel, errMsg ->
                    pauseOnStepFailure(stepLabel, errMsg, activeConfig.accountUsername.trim())
                }
            )
            coroutineContext.ensureActive()
            Stage3Runner.run(
                context = context,
                serviceProvider = serviceProvider,
                accountName = activeConfig.accountUsername.trim(),
                waitIfPaused = { label -> waitIfPausedBeforeNextStep(label) },
                onStepError = { stepLabel, errMsg ->
                    pauseOnStepFailure(stepLabel, errMsg, activeConfig.accountUsername.trim())
                }
            )
            BotRepository.updateRuntimeState(
                isRunning = false,
                status = BotStatus.COMPLETED,
                currentStepDescription = "Đã hoàn tất Chặng 2 & Chặng 3!",
                currentStepIndex = 7,
                totalSteps = 7
            )
            BotRepository.logSuccess("Hoàn tất toàn bộ Chặng 2 & Chặng 3!")
            return
        }

        // 1. Đồng bộ cấu hình từ server nếu bật
        if (activeConfig.autoSyncOnRun) {
            if (RemoteConfigClient.isPlaceholderOrEmpty(activeConfig.remoteConfigUrl)) {
                BotRepository.logWarn("Bỏ qua đồng bộ server vì URL Remote Config chưa được thiết lập.")
            } else {
                BotRepository.updateRuntimeState(
                    status = BotStatus.SYNCING_CONFIG,
                    currentStepDescription = "Đang tải cấu hình từ server..."
                )
                BotRepository.logInfo("Đang tải Remote Config: ${activeConfig.remoteConfigUrl}")
                val syncResult = RemoteConfigClient.fetchRemoteConfig(activeConfig.remoteConfigUrl)
                val (payload, _) = syncResult.getOrElse { err ->
                    throw IllegalStateException("Đồng bộ server thất bại: ${err.message}", err)
                }
                activeConfig = BotRepository.applyRemoteConfig(payload, activeConfig.remoteConfigUrl)
                BotRepository.logSuccess(
                    "Đã cập nhật cấu hình từ server (v${payload.configVersion}, ${payload.steps.size} bước)."
                )
            }
        }

        coroutineContext.ensureActive()

        // 2. Parse và kiểm tra chuỗi bước (Chặng 1)
        val parsedSteps = BotSchemaParser.parseStepsArray(activeConfig.stepsJson).getOrElse { err ->
            throw IllegalArgumentException("JSON bước thao tác không hợp lệ: ${err.message}", err)
        }

        val targetPackage = activeConfig.targetPackage.trim()
            .takeUnless { RemoteConfigClient.isPlaceholderOrEmpty(it) }
            .orEmpty()

        // 3. Tải / mở link cài đặt ứng dụng nếu có link hợp lệ
        val downloadUrl = activeConfig.downloadUrl.trim()
        val hasDownloadUrl = !RemoteConfigClient.isPlaceholderOrEmpty(downloadUrl)

        var installResult = InstallMonitorResult()

        if (hasDownloadUrl) {
            val launchableBefore = if (targetPackage.isEmpty()) {
                ApkInstallerHelper.getLaunchablePackages(context)
            } else {
                emptySet()
            }
            val wasInstalledBefore = targetPackage.isNotEmpty() &&
                ApkInstallerHelper.isPackageInstalled(context, targetPackage)
            val versionBefore = if (wasInstalledBefore) {
                ApkInstallerHelper.getPackageVersionCode(context, targetPackage)
            } else {
                null
            }

            val linkMode = RemoteConfigClient.probeLinkType(downloadUrl)
            BotRepository.logInfo("Nhận diện chế độ liên kết: $linkMode")

            when (linkMode) {
                LinkMode.DIRECT_APK -> {
                    BotRepository.updateRuntimeState(
                        status = BotStatus.DOWNLOADING,
                        currentStepDescription = "Đang tải file APK..."
                    )
                    BotRepository.logInfo("Đang tải APK từ: $downloadUrl")
                    val apkFile = ApkInstallerHelper.getApkDownloadFile(context)
                    RemoteConfigClient.downloadApk(downloadUrl, apkFile) { percent, downloaded, _ ->
                        val mb = String.format(Locale.US, "%.1f", downloaded / (1024f * 1024f))
                        if (percent >= 0) {
                            BotRepository.updateRuntimeState(
                                currentStepDescription = "Đang tải APK: $percent% ($mb MB)"
                            )
                            BotRepository.logInfo("Tiến độ tải APK: $percent% ($mb MB)")
                        } else {
                            BotRepository.updateRuntimeState(
                                currentStepDescription = "Đang tải APK ($mb MB)..."
                            )
                        }
                    }
                    BotRepository.logSuccess("Tải xong APK (${apkFile.length() / 1024} KB). Đang mở trình cài đặt...")
                    ApkInstallerHelper.launchApkInstaller(context, apkFile)
                }

                LinkMode.MARKET_OR_PLAY_STORE,
                LinkMode.WEB_LINK -> {
                    BotRepository.updateRuntimeState(
                        status = BotStatus.INSTALLING,
                        currentStepDescription = "Đang mở liên kết tải ứng dụng..."
                    )
                    BotRepository.logInfo("Mở liên kết trực tiếp: $downloadUrl")
                    ApkInstallerHelper.openExternalLink(context, downloadUrl)
                }
            }

            coroutineContext.ensureActive()

            if (activeConfig.autoConfirmInstall || activeConfig.autoLaunchAndRun) {
                val effectiveTimeoutSec = if (linkMode == LinkMode.WEB_LINK) {
                    activeConfig.installTimeoutSec.coerceAtLeast(300)
                } else {
                    activeConfig.installTimeoutSec
                }
                installResult = monitorAndConfirmInstall(
                    context = context,
                    serviceProvider = serviceProvider,
                    targetPackage = targetPackage,
                    launchableBefore = launchableBefore,
                    wasInstalledBefore = wasInstalledBefore,
                    versionBefore = versionBefore,
                    autoConfirmInstall = activeConfig.autoConfirmInstall,
                    autoOpenWhenDone = activeConfig.autoLaunchAndRun,
                    timeoutSec = effectiveTimeoutSec
                )
            }
        } else {
            BotRepository.logInfo("Không có link tải ứng dụng, chuyển thẳng sang mở ứng dụng đích & chạy thao tác.")
        }

        coroutineContext.ensureActive()

        // 4. Mở ứng dụng đích & chạy chuỗi thao tác
        if (!activeConfig.autoLaunchAndRun) {
            BotRepository.updateRuntimeState(
                isRunning = false,
                status = BotStatus.COMPLETED,
                currentStepDescription = "Đã hoàn tất cài đặt (tắt tự mở app)"
            )
            BotRepository.logSuccess("Hoàn tất quy trình (tùy chọn tự mở app sau khi cài đang tắt).")
            return
        }

        val effectivePackage = targetPackage.ifEmpty { installResult.detectedPackage.orEmpty() }

        if (installResult.openedByButton) {
            delay(1500L)
            if (effectivePackage.isNotEmpty()) {
                val activeService = serviceProvider()
                val currentForeground = activeService?.let { AccessibilityNodeExt.getActivePackageName(it) }.orEmpty()
                if (currentForeground != effectivePackage) {
                    launchTargetAppWithFallback(context, serviceProvider, effectivePackage)
                }
            }
        } else if (effectivePackage.isNotEmpty()) {
            BotRepository.updateRuntimeState(
                status = BotStatus.LAUNCHING_TARGET,
                currentStepDescription = "Đang mở ứng dụng $effectivePackage..."
            )
            val launched = launchTargetAppWithFallback(context, serviceProvider, effectivePackage)
            if (launched) {
                BotRepository.logSuccess("Đã mở ứng dụng đích: $effectivePackage")
                delay(1500L)
            } else {
                BotRepository.logWarn("Không mở được Launcher cho gói '$effectivePackage'. Tiếp tục chạy danh sách bước...")
            }
        } else {
            BotRepository.logWarn("Chưa xác định được Package Name của ứng dụng đích để tự mở.")
        }

        if (parsedSteps.isEmpty() && !activeConfig.autoFillLogin) {
            BotRepository.updateRuntimeState(
                isRunning = false,
                status = BotStatus.COMPLETED,
                currentStepDescription = "Hoàn tất (không có bước thao tác)"
            )
            BotRepository.logSuccess("Quy trình hoàn tất (danh sách steps rỗng).")
            return
        }

        if (parsedSteps.isNotEmpty()) {
            executeSteps(
                context = context,
                serviceProvider = serviceProvider,
                steps = parsedSteps,
                defaultDelayMs = activeConfig.stepDelayMs,
                config = activeConfig
            )
        }

        if (activeConfig.autoFillLogin) {
            coroutineContext.ensureActive()
            performAutoLogin(
                serviceProvider = serviceProvider,
                username = activeConfig.accountUsername.trim(),
                password = activeConfig.accountPassword
            )
        }

        // Sau khi hoàn tất Chặng 1 (Quick Sign-In) -> kiểm tra chắc chắn đã vào lobby Roblox; nếu còn hiện đăng nhập/lấy code thì đợi và lấy lại code nhập lại
        coroutineContext.ensureActive()
        ensureRobloxLobbyAfterQuickSignIn(
            context = context,
            serviceProvider = serviceProvider,
            config = activeConfig
        )

        // Sau khi hoàn tất Chặng 1 (20 bước) -> nối tiếp sang Chặng 2 -> nối tiếp sang Chặng 3
        coroutineContext.ensureActive()
        Stage2Runner.run(
            context = context,
            serviceProvider = serviceProvider,
            waitIfPaused = { label -> waitIfPausedBeforeNextStep(label) },
            onStepError = { stepLabel, errMsg ->
                pauseOnStepFailure(stepLabel, errMsg, activeConfig.accountUsername.trim())
            }
        )

        coroutineContext.ensureActive()
        Stage3Runner.run(
            context = context,
            serviceProvider = serviceProvider,
            accountName = activeConfig.accountUsername.trim(),
            waitIfPaused = { label -> waitIfPausedBeforeNextStep(label) },
            onStepError = { stepLabel, errMsg ->
                pauseOnStepFailure(stepLabel, errMsg, activeConfig.accountUsername.trim())
            }
        )

        BotRepository.updateRuntimeState(
            isRunning = false,
            status = BotStatus.COMPLETED,
            currentStepDescription = "Đã hoàn tất Chặng 1, 2 & 3!",
            currentStepIndex = 7,
            totalSteps = 7
        )
        BotRepository.logSuccess("Hoàn tất toàn bộ quy trình (Chặng 1 + Chặng 2 + Chặng 3)!")
    }

    private suspend fun launchTargetAppWithFallback(
        appContext: Context,
        serviceProvider: () -> AccessibilityService?,
        packageName: String
    ): Boolean {
        val serviceCtx = serviceProvider()
        if (serviceCtx != null && ApkInstallerHelper.launchTargetApp(serviceCtx, packageName)) {
            return true
        }
        if (ApkInstallerHelper.launchTargetApp(appContext, packageName)) {
            return true
        }
        delay(600L)
        val retryService = serviceProvider()
        return (retryService != null && ApkInstallerHelper.launchTargetApp(retryService, packageName)) ||
            ApkInstallerHelper.launchTargetApp(appContext, packageName)
    }

    private suspend fun monitorAndConfirmInstall(
        context: Context,
        serviceProvider: () -> AccessibilityService?,
        targetPackage: String,
        launchableBefore: Set<String>,
        wasInstalledBefore: Boolean,
        versionBefore: Long?,
        autoConfirmInstall: Boolean,
        autoOpenWhenDone: Boolean,
        timeoutSec: Int
    ): InstallMonitorResult {
        BotRepository.updateRuntimeState(
            status = BotStatus.INSTALLING,
            currentStepDescription = "Đang chờ xác nhận & cài đặt..."
        )
        BotRepository.logInfo("Theo dõi quá trình cài đặt (tối đa ${timeoutSec}s)...")

        val installedPackageRef = AtomicReference<String?>(null)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val pkg = intent?.data?.schemeSpecificPart ?: return
                if (pkg != context.packageName && (targetPackage.isEmpty() || pkg == targetPackage)) {
                    installedPackageRef.set(pkg)
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)

        var deadlineMs = System.currentTimeMillis() + timeoutSec.coerceAtLeast(10) * 1000L
        var lastClickTimeMs = 0L
        var openClickAttempts = 0
        var openedByButton = false
        var detectedPackage: String? = null
        var installConfirmedAtMs: Long? = null
        var loopCount = 0

        try {
            // Cho UI hệ thống 1 giây để hiển thị dialog cài đặt
            delay(1000L)

            while (coroutineContext.isActive && System.currentTimeMillis() < deadlineMs) {
                loopCount++

                val installedBroadcastPkg = installedPackageRef.get()
                if (installedBroadcastPkg != null && detectedPackage == null) {
                    detectedPackage = installedBroadcastPkg
                    installConfirmedAtMs = System.currentTimeMillis()
                    BotRepository.logSuccess("Phát hiện đã cài đặt xong gói: $installedBroadcastPkg")
                    if (!autoOpenWhenDone) break
                }

                // Kiểm tra qua PackageManager nếu broadcast bị trễ hoặc bị bỏ lỡ
                if (detectedPackage == null) {
                    if (targetPackage.isNotEmpty()) {
                        val installedNow = ApkInstallerHelper.isPackageInstalled(context, targetPackage)
                        val versionNow = if (installedNow) {
                            ApkInstallerHelper.getPackageVersionCode(context, targetPackage)
                        } else {
                            null
                        }
                        if (!wasInstalledBefore && installedNow) {
                            detectedPackage = targetPackage
                            installConfirmedAtMs = System.currentTimeMillis()
                            BotRepository.logSuccess("Xác nhận gói $targetPackage đã xuất hiện trên thiết bị.")
                            if (!autoOpenWhenDone) break
                        } else if (wasInstalledBefore && versionBefore != null && versionNow != null && versionNow > versionBefore) {
                            detectedPackage = targetPackage
                            installConfirmedAtMs = System.currentTimeMillis()
                            BotRepository.logSuccess("Xác nhận gói $targetPackage đã cập nhật lên version $versionNow.")
                            if (!autoOpenWhenDone) break
                        }
                    } else if (loopCount % 4 == 0) {
                        val newlyAdded = ApkInstallerHelper.getLaunchablePackages(context) - launchableBefore - context.packageName
                        if (newlyAdded.isNotEmpty()) {
                            detectedPackage = newlyAdded.first()
                            installConfirmedAtMs = System.currentTimeMillis()
                            BotRepository.logSuccess("Phát hiện ứng dụng mới vừa cài: $detectedPackage")
                            if (!autoOpenWhenDone) break
                        }
                    }
                }

                val service = serviceProvider()
                if (service != null) {
                    val allRoots = AccessibilityNodeExt.collectSearchRoots(service)
                    var installerRoots = allRoots.filter { root ->
                        val pkg = root.packageName?.toString()?.lowercase().orEmpty()
                        installerPackageMarkers.any { pkg.contains(it) }
                    }

                    // Fallback cho các trình cài đặt OEM có package name lạ
                    if (installerRoots.isEmpty()) {
                        val fallbackRoot = allRoots.firstOrNull { root ->
                            val single = listOf(root)
                            AccessibilityNodeExt.findFirstByAnyViewId(single, launchButtonIds) != null ||
                                AccessibilityNodeExt.findNodeByTextOptions(
                                    roots = single,
                                    pattern = INSTALL_DONE_BANNER_LABELS,
                                    exactOnly = false
                                ) != null
                        }
                        if (fallbackRoot != null) {
                            installerRoots = listOf(fallbackRoot)
                        }
                    }

                    if (installerRoots.isNotEmpty()) {
                        // Không để hết timeout giữa chừng khi màn hình trình cài đặt vẫn đang mở
                        val now = System.currentTimeMillis()
                        if (deadlineMs - now < 20_000L) {
                            deadlineMs = now + 30_000L
                        }

                        val openNode = AccessibilityNodeExt.findFirstByAnyViewId(installerRoots, launchButtonIds)
                            ?: AccessibilityNodeExt.findNodeByTextOptions(
                                roots = installerRoots,
                                pattern = INSTALL_DONE_OPEN_LABELS,
                                exactOnly = true
                            )
                        val installedBanner = AccessibilityNodeExt.findNodeByTextOptions(
                            roots = installerRoots,
                            pattern = INSTALL_DONE_BANNER_LABELS,
                            exactOnly = false
                        )

                        if (openNode != null || installedBanner != null) {
                            if (detectedPackage == null && targetPackage.isEmpty()) {
                                val newlyAdded = ApkInstallerHelper.getLaunchablePackages(context) -
                                    launchableBefore - context.packageName
                                if (newlyAdded.isNotEmpty()) {
                                    detectedPackage = newlyAdded.first()
                                }
                            }

                            val targetReady = targetPackage.isEmpty() ||
                                detectedPackage != null ||
                                ApkInstallerHelper.isPackageInstalled(context, targetPackage)

                            if (openNode != null && targetReady) {
                                BotRepository.logSuccess("Trình cài đặt báo hoàn tất (có nút Mở/Open).")
                                if (!autoOpenWhenDone) {
                                    break
                                }

                                if (openClickAttempts < 3) {
                                    openClickAttempts++
                                    // Thử ACTION_CLICK trước, sau đó kiểm tra nếu màn hình cài đặt chưa thoát thì chạm tọa độ trực tiếp
                                    AccessibilityNodeExt.performNodeClick(service, openNode)
                                    delay(800L)

                                    val stillOnInstaller = AccessibilityNodeExt.collectSearchRoots(service).any { root ->
                                        val pkg = root.packageName?.toString()?.lowercase().orEmpty()
                                        installerPackageMarkers.any { pkg.contains(it) } &&
                                            (AccessibilityNodeExt.findFirstByAnyViewId(listOf(root), launchButtonIds) != null ||
                                                AccessibilityNodeExt.findNodeByTextOptions(listOf(root), INSTALL_DONE_OPEN_LABELS, exactOnly = true) != null)
                                    }

                                    if (stillOnInstaller) {
                                        BotRepository.logInfo("Thử chạm trực tiếp vào tọa độ nút Mở (lần $openClickAttempts)...")
                                        AccessibilityNodeExt.tapNodeCenter(service, openNode)
                                        delay(800L)
                                    } else {
                                        openedByButton = true
                                        BotRepository.logInfo("Đã bấm nút Mở ứng dụng từ trình cài đặt.")
                                        break
                                    }

                                    val stillAfterTap = AccessibilityNodeExt.collectSearchRoots(service).any { root ->
                                        val pkg = root.packageName?.toString()?.lowercase().orEmpty()
                                        installerPackageMarkers.any { pkg.contains(it) } &&
                                            AccessibilityNodeExt.findNodeByTextOptions(listOf(root), INSTALL_DONE_BANNER_LABELS) != null
                                    }
                                    if (!stillAfterTap) {
                                        openedByButton = true
                                        BotRepository.logInfo("Đã mở ứng dụng thành công bằng thao tác chạm nút Mở.")
                                        break
                                    }
                                } else {
                                    // Đã thử bấm Mở 3 lần vẫn chưa thoát -> thoát vòng lặp để launch trực tiếp bằng Package Name
                                    break
                                }
                            }
                        } else if (autoConfirmInstall && now - lastClickTimeMs > 1200L) {
                            val updateOrInstallNode = AccessibilityNodeExt.findNodeByTextOptions(
                                roots = installerRoots,
                                pattern = INSTALL_CONFIRM_LABELS,
                                exactOnly = true
                            )
                            if (updateOrInstallNode != null) {
                                val label = updateOrInstallNode.text?.toString()
                                    ?: updateOrInstallNode.contentDescription?.toString()
                                    ?: "Xác nhận"
                                if (AccessibilityNodeExt.performNodeClick(service, updateOrInstallNode)) {
                                    lastClickTimeMs = now
                                    BotRepository.logInfo("Đã tự bấm nút cài đặt: '$label'")
                                }
                            }
                        }
                    }
                }

                // Nếu đã xác nhận cài xong từ broadcast/PackageManager, đợi tối đa 4s để bấm nút "Mở" nếu có,
                // sau đó thoát vòng lặp để launch trực tiếp bằng Package Name.
                val confirmedAt = installConfirmedAtMs
                if (confirmedAt != null && System.currentTimeMillis() - confirmedAt >= 4000L) {
                    break
                }

                delay(450L)
            }

            if (detectedPackage == null && !openedByButton && System.currentTimeMillis() >= deadlineMs) {
                BotRepository.logWarn("Hết thời gian chờ cài đặt (${timeoutSec}s). Kiểm tra bước tiếp theo...")
            }
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }

        return InstallMonitorResult(
            openedByButton = openedByButton,
            detectedPackage = detectedPackage
        )
    }

    private suspend fun waitForRobloxLobbyOrDetectLogin(
        serviceProvider: () -> AccessibilityService?,
        waitMs: Long
    ): Boolean {
        val deadline = System.currentTimeMillis() + waitMs
        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            val s = serviceProvider() ?: break
            if (isRobloxAppLoggedIn(s)) {
                return true
            }
            delay(1200L)
        }
        return false
    }

    private suspend fun ensureRobloxLobbyAfterQuickSignIn(
        context: Context,
        serviceProvider: () -> AccessibilityService?,
        config: BotConfig
    ) {
        var initialService = serviceProvider()
        while (initialService == null && coroutineContext.isActive) {
            pauseOnStepFailure(
                stepLabel = "Chặng 1 - Kiểm tra đăng nhập Roblox",
                errorMsg = "Mất kết nối AccessibilityService khi kiểm tra đăng nhập Roblox.",
                accountName = config.accountUsername.trim()
            )
            initialService = serviceProvider()
        }
        val readyInitialService = initialService ?: return

        if (isRobloxAppLoggedIn(readyInitialService)) {
            BotRepository.logSuccess("Đã xác nhận vào sảnh chính Roblox.")
            return
        }

        // Quay lại app Roblox và đợi lâu hơn (14s) để Roblox kịp load vào lobby sau khi bấm Confirm/OK
        BotRepository.logInfo("Quay lại app Roblox và đợi tải vào sảnh chính (tối đa 14s)...")
        ApkInstallerHelper.launchTargetApp(readyInitialService, "com.roblox.client") ||
            ApkInstallerHelper.launchTargetApp(context, "com.roblox.client")

        if (waitForRobloxLobbyOrDetectLogin(serviceProvider, 14_000L)) {
            BotRepository.logSuccess("Xác nhận đã vào sảnh chính Roblox sau Quick Sign-In!")
            return
        }

        val maxRetries = 8
        while (coroutineContext.isActive) {
            try {
                for (attempt in 1..maxRetries) {
            coroutineContext.ensureActive()
            waitIfPausedBeforeNextStep("Kiểm tra & lấy lại mã Quick Sign-In (lần $attempt/$maxRetries)")
            coroutineContext.ensureActive()

            val s = serviceProvider()
                ?: throw IllegalStateException("Mất kết nối AccessibilityService khi lấy lại mã Quick Sign-In.")

            if (isRobloxAppLoggedIn(s)) {
                BotRepository.logSuccess("Đã vào sảnh chính Roblox!")
                return
            }

            BotRepository.logWarn("Chưa vào được sảnh chính Roblox (vẫn còn màn hình đăng nhập/lấy code) — thử lấy lại code lần $attempt/$maxRetries...")

            val prevCode = savedQuickCode
            val overlay = FloatingLogOverlayManager.activeOverlayBounds
            val lines = ScreenOcrHelper.scanScreenLines(s).filter { line ->
                overlay == null || !overlay.contains(line.bounds.centerX(), line.bounds.centerY())
            }

            val onCodeScreen = ScreenOcrHelper.findTextRectInLines(
                lines,
                "Option 2|Tùy chọn 2|One-Time Code|Mã một lần|Quick Sign-in|Quick Sign In|Đăng nhập nhanh"
            ) != null

            if (onCodeScreen && prevCode.isNotBlank()) {
                // Thoát màn hình code cũ để Roblox tạo mã mới, tránh nhập lại mã cũ đã hết hạn
                s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                delay(1200L)
            }

            // Đảm bảo đang ở màn hình lấy mã Quick Sign-In (nếu đang ở màn Đăng nhập chính thì bấm vào Đăng nhập -> Đăng nhập nhanh)
            val afterBackService = serviceProvider() ?: s
            if (isRobloxAppLoggedIn(afterBackService)) {
                BotRepository.logSuccess("Đã vào sảnh chính Roblox!")
                return
            }
            val afterBackLines = ScreenOcrHelper.scanScreenLines(afterBackService)
            val alreadyShowingCode = ScreenOcrHelper.findTextRectInLines(
                afterBackLines,
                "Option 2|Tùy chọn 2|One-Time Code|Mã một lần"
            ) != null
            if (!alreadyShowingCode) {
                executeSingleStep(
                    context,
                    afterBackService,
                    BotStep.ClickText(
                        value = "Đăng nhập|Log In|Sign In",
                        expectText = "Đăng nhập nhanh|Quick Sign-in|Quick Sign In|Tiếp theo|HOẶC",
                        timeoutMs = 10_000L,
                        fallbackXPct = 0.5,
                        fallbackYPct = 0.865,
                        required = false
                    ),
                    config
                )
                delay(1200L)
            }

            // Đọc mã Quick Sign-In mới
            savedQuickCode = ""
            val readService = serviceProvider()
                ?: throw IllegalStateException("Mất kết nối AccessibilityService khi đọc mã mới.")
            val readOk = executeSingleStep(
                context,
                readService,
                BotStep.ReadQuickCode(timeoutMs = 25_000L),
                config
            )
            if (!readOk || savedQuickCode.isBlank()) {
                BotRepository.logWarn("Chưa đọc được mã Quick Sign-In mới ở lần $attempt/$maxRetries, đợi 4s rồi thử lại...")
                delay(4000L)
                continue
            }

            // Chuyển sang Chrome để nhập mã mới
            val chromeService = serviceProvider()
                ?: throw IllegalStateException("Mất kết nối AccessibilityService khi mở Chrome.")
            ApkInstallerHelper.launchTargetApp(chromeService, "com.android.chrome") ||
                ApkInstallerHelper.launchTargetApp(context, "com.android.chrome")
            delay(2000L)

            // Nếu Chrome đã chuyển về trang khác (không còn ô Enter code), mở thẳng trang cross-device-login
            val checkChromeService = serviceProvider() ?: chromeService
            val chromeRoots = AccessibilityNodeExt.collectSearchRoots(checkChromeService)
            val hasEnterCodeBox = AccessibilityNodeExt.findNodeByTextOptions(
                chromeRoots,
                "Enter code|Nhập mã|Quick Sign-In|Đăng nhập nhanh"
            ) != null
            if (!hasEnterCodeBox) {
                executeSingleStep(
                    context,
                    checkChromeService,
                    BotStep.OpenUrl("https://www.roblox.com/cross-device-login"),
                    config
                )
                delay(2500L)
            }

            val inputSvc = serviceProvider() ?: chromeService
            val inputOk = executeSingleStep(
                context,
                inputSvc,
                BotStep.InputText(value = "{{quick_code}}", hint = "Enter code|Nhập mã", timeoutMs = 20_000L),
                config
            )
            if (!inputOk) {
                BotRepository.logWarn("Không nhập được mã vào Chrome ở lần $attempt/$maxRetries, thử lại...")
                ApkInstallerHelper.launchTargetApp(inputSvc, "com.roblox.client")
                delay(3000L)
                continue
            }

            executeSingleStep(
                context,
                serviceProvider() ?: inputSvc,
                BotStep.ClickText(value = "Continue|Tiếp tục", expectText = "Confirm|Xác nhận", timeoutMs = 15_000L, required = false),
                config
            )
            executeSingleStep(
                context,
                serviceProvider() ?: inputSvc,
                BotStep.ClickText(value = "Confirm|Xác nhận", expectText = "OK|Đồng ý", timeoutMs = 15_000L, required = false),
                config
            )
            executeSingleStep(
                context,
                serviceProvider() ?: inputSvc,
                BotStep.ClickText(value = "OK|Đồng ý", timeoutMs = 15_000L, required = false),
                config
            )

            // Quay lại app Roblox và đợi đủ lâu (14s) để game load vào lobby, tránh spam quá nhiều code
            val backRobloxSvc = serviceProvider() ?: inputSvc
            BotRepository.logInfo("Đã xác nhận mã mới, quay lại Roblox và đợi load vào sảnh chính (14s)...")
            ApkInstallerHelper.launchTargetApp(backRobloxSvc, "com.roblox.client") ||
                ApkInstallerHelper.launchTargetApp(context, "com.roblox.client")

            if (waitForRobloxLobbyOrDetectLogin(serviceProvider, 14_000L)) {
                BotRepository.logSuccess("Đã vào sảnh chính Roblox thành công ở lần thử $attempt!")
                return
            }
                }
                pauseOnStepFailure(
                    stepLabel = "Chặng 1 - Kiểm tra & nhập lại mã Quick Sign-In",
                    errorMsg = "Đã thử lấy lại và nhập mã Quick Sign-In $maxRetries lần nhưng vẫn chưa vào được sảnh chính Roblox.",
                    accountName = config.accountUsername.trim()
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pauseOnStepFailure(
                    stepLabel = "Chặng 1 - Kiểm tra & nhập lại mã Quick Sign-In",
                    errorMsg = e.message ?: "Lỗi khi kiểm tra Quick Sign-In",
                    accountName = config.accountUsername.trim()
                )
            }
        }
    }

    private fun isRobloxWebHomeLoggedIn(service: AccessibilityService): Boolean {
        val roots = AccessibilityNodeExt.collectSearchRoots(service)
        val hasChrome = roots.any { it.packageName?.toString()?.contains("chrome", ignoreCase = true) == true }
        if (!hasChrome) return false

        val hasLoginPrompt = AccessibilityNodeExt.findNodeByTextOptions(
            roots = roots,
            pattern = "Tiếp tục trong trình duyệt|Continue in browser|Đăng nhập|Log In|Log in|Sign Up|Đăng ký",
            exactOnly = true
        ) != null
        if (hasLoginPrompt) return false

        val hasSettingsNav = (AccessibilityNodeExt.findNodeByViewId(roots, "navbar-settings")
            ?: AccessibilityNodeExt.findNodeByViewId(roots, "nav-settings")) != null
        if (hasSettingsNav) return true

        val hasHome = AccessibilityNodeExt.findNodeByTextOptions(roots, "Home|Trang chủ", exactOnly = true) != null
        val hasNavItem = AccessibilityNodeExt.findNodeByTextOptions(roots, "Create|Tạo|Robux|Friends|Bạn bè", exactOnly = true) != null
        return hasHome && hasNavItem
    }

    private suspend fun isRobloxAppLoggedIn(service: AccessibilityService): Boolean {
        if (AccessibilityNodeExt.getActivePackageName(service) != "com.roblox.client") return false
        val roots = AccessibilityNodeExt.collectSearchRoots(service).filter {
            it.packageName?.toString() == "com.roblox.client"
        }
        val loginPattern = "Đăng nhập|Log In|Log in|Sign In|Sign in|Sign Up|Đăng ký|Quick Login|Đăng nhập nhanh"
        if (AccessibilityNodeExt.findNodeByTextOptions(roots = roots, pattern = loginPattern, exactOnly = true) != null) {
            return false
        }
        val overlay = FloatingLogOverlayManager.activeOverlayBounds
        val lines = ScreenOcrHelper.scanScreenLines(service).filter { line ->
            val inOverlay = overlay != null && overlay.contains(line.bounds.centerX(), line.bounds.centerY())
            val isBotText = line.normalized.contains("buoc ") ||
                line.normalized.contains("bước ") ||
                line.normalized.contains("tam dung") ||
                line.normalized.contains("tạm dừng") ||
                line.normalized.contains("dang nhap|log in")
            !inOverlay && !isBotText
        }
        if (ScreenOcrHelper.findTextRectInLines(lines, loginPattern) != null) {
            return false
        }
        val lobbyPattern = "Charts|Avatar|Recommended For You|Add friends|Add Friends"
        return AccessibilityNodeExt.findNodeByTextOptions(roots = roots, pattern = lobbyPattern, exactOnly = true) != null ||
            ScreenOcrHelper.findTextRectInLines(lines, lobbyPattern) != null
    }

    private suspend fun executeSteps(
        context: Context,
        serviceProvider: () -> AccessibilityService?,
        steps: List<BotStep>,
        defaultDelayMs: Long,
        config: BotConfig
    ) {
        val total = steps.size
        var idx = 0
        while (idx < steps.size) {
            val step = steps[idx]
            coroutineContext.ensureActive()
            val stepNum = idx + 1
            val desc = describeStep(step)
            waitIfPausedBeforeNextStep("Bước $stepNum/$total: $desc")
            coroutineContext.ensureActive()

            BotRepository.updateRuntimeState(
                status = BotStatus.RUNNING_STEPS,
                currentStepIndex = stepNum,
                totalSteps = total,
                currentStepDescription = "Bước $stepNum/$total: $desc"
            )
            BotRepository.logInfo("[$stepNum/$total] Đang thực hiện: $desc")

            val stepLabel = "Chặng 1 - Bước $stepNum/$total: $desc"
            var stepCompleted = false
            var jumpToIdx: Int? = null
            var stage1FinishedEarly = false

            try {
                val service = serviceProvider()
                    ?: throw IllegalStateException("Mất kết nối AccessibilityService tại bước $stepNum")

                if (step is BotStep.ClickText &&
                    step.value.contains("Continue in browser", ignoreCase = true) &&
                    isRobloxWebHomeLoggedIn(service)
                ) {
                    val settingsIdx = steps.indexOfFirst { s ->
                        s is BotStep.ClickText &&
                            (s.targetId?.contains("navbar-settings", ignoreCase = true) == true ||
                                s.value.contains("Settings", ignoreCase = true))
                    }
                    if (settingsIdx > idx) {
                        BotRepository.logInfo("Chrome đã đăng nhập Roblox sẵn -> bỏ qua bước đăng nhập web, chuyển thẳng tới bước ${settingsIdx + 1}/$total.")
                        jumpToIdx = settingsIdx
                    }
                }

                if (jumpToIdx == null &&
                    step is BotStep.ClickText &&
                    step.value.contains("Log In", ignoreCase = true) &&
                    step.value.contains("Sign In", ignoreCase = true)
                ) {
                    val readyDeadline = System.currentTimeMillis() + 15_000L
                    while (coroutineContext.isActive && System.currentTimeMillis() < readyDeadline) {
                        if (isRobloxAppLoggedIn(service)) {
                            BotRepository.logSuccess("App Roblox đã đăng nhập sẵn -> hoàn tất Chặng 1, chuyển sang Chặng 2.")
                            stage1FinishedEarly = true
                            break
                        }
                        if (AccessibilityNodeExt.getActivePackageName(service) == "com.roblox.client") {
                            val overlay = FloatingLogOverlayManager.activeOverlayBounds
                            val lines = ScreenOcrHelper.scanScreenLines(service).filter { line ->
                                overlay == null || !overlay.contains(line.bounds.centerX(), line.bounds.centerY())
                            }
                            if (ScreenOcrHelper.findTextRectInLines(lines, "Đăng nhập|Log In|Sign In|Sign Up|Quick Login") != null) {
                                break
                            }
                        }
                        delay(800L)
                    }
                }

                if (jumpToIdx == null && !stage1FinishedEarly) {
                    val ok = executeSingleStep(context, service, step, config)
                    if (ok) {
                        BotRepository.logSuccess("[$stepNum/$total] Hoàn thành: $desc")
                        stepCompleted = true
                    } else if (step is BotStep.ClickText &&
                        step.value.contains("Continue in browser", ignoreCase = true) &&
                        isRobloxWebHomeLoggedIn(service)
                    ) {
                        val settingsIdx = steps.indexOfFirst { s ->
                            s is BotStep.ClickText &&
                                (s.targetId?.contains("navbar-settings", ignoreCase = true) == true ||
                                    s.value.contains("Settings", ignoreCase = true))
                        }
                        if (settingsIdx > idx) {
                            BotRepository.logInfo("Chrome đã đăng nhập Roblox sẵn -> bỏ qua bước đăng nhập web, chuyển thẳng tới bước ${settingsIdx + 1}/$total.")
                            jumpToIdx = settingsIdx
                        } else {
                            stepCompleted = true
                        }
                    } else if (step is BotStep.ClickText &&
                        step.value.contains("Log In", ignoreCase = true) &&
                        isRobloxAppLoggedIn(service)
                    ) {
                        BotRepository.logSuccess("App Roblox đã đăng nhập sẵn -> hoàn tất Chặng 1, chuyển sang Chặng 2.")
                        stage1FinishedEarly = true
                    } else {
                        val isCritical = (step is BotStep.ClickText && step.required) ||
                            step is BotStep.InputText ||
                            step is BotStep.EnsureWebLogin ||
                            step is BotStep.ReadQuickCode
                        if (isCritical) {
                            pauseOnStepFailure(
                                stepLabel = stepLabel,
                                errorMsg = "Bước $stepNum/$total chưa hoàn thành ($desc).",
                                accountName = config.accountUsername.trim()
                            )
                        } else {
                            BotRepository.logWarn("[$stepNum/$total] Không tìm thấy phần tử (bước tùy chọn): $desc")
                            stepCompleted = true
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pauseOnStepFailure(
                    stepLabel = stepLabel,
                    errorMsg = e.message ?: "Lỗi không xác định tại bước $stepNum/$total ($desc)",
                    accountName = config.accountUsername.trim()
                )
            }

            if (stage1FinishedEarly) return
            if (jumpToIdx != null) {
                idx = jumpToIdx
                continue
            }
            if (!stepCompleted) {
                continue
            }

            if (idx < steps.lastIndex && step !is BotStep.Wait && defaultDelayMs > 0) {
                delay(defaultDelayMs)
            }
            idx++
        }
    }

    private suspend fun performAutoLogin(
        serviceProvider: () -> AccessibilityService?,
        username: String,
        password: String
    ) {
        if (username.isBlank() && password.isBlank()) {
            BotRepository.logWarn("Bỏ qua tự điền đăng nhập vì chưa nhập Tài khoản và Mật khẩu.")
            return
        }

        BotRepository.updateRuntimeState(
            status = BotStatus.RUNNING_STEPS,
            currentStepDescription = "Đang tìm màn hình đăng nhập..."
        )
        BotRepository.logInfo("Đang tìm ô nhập Tài khoản & Mật khẩu...")

        val requiredFields = if (username.isNotBlank() && password.isNotBlank()) 2 else 1
        val loginEntryLabels = "Đăng nhập|Log In|Log in|Sign in|Sign In|Login"
        val loginSubmitLabels = "Đăng nhập|Log In|Log in|Sign in|Sign In|Login|Tiếp tục|Continue|Xác nhận|Confirm"

        val deadline = System.currentTimeMillis() + 10_000L
        var clickedEntryButton = false
        var formReady = false

        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            val service = serviceProvider() ?: break
            val roots = AccessibilityNodeExt.collectSearchRoots(service)
            val editableCount = AccessibilityNodeExt.countEditableNodes(roots)

            if (editableCount >= requiredFields) {
                formReady = true
                break
            }

            if (!clickedEntryButton) {
                val entryBtn = AccessibilityNodeExt.findNodeByTextOptions(
                    roots = roots,
                    pattern = loginEntryLabels,
                    exactOnly = true
                )
                if (entryBtn != null && AccessibilityNodeExt.performNodeClick(service, entryBtn)) {
                    clickedEntryButton = true
                    BotRepository.logInfo("Đã bấm nút mở form Đăng nhập.")
                    delay(1500L)
                    continue
                }
            }
            delay(400L)
        }

        if (!formReady) {
            BotRepository.logWarn("Không tìm thấy đủ $requiredFields ô nhập Tài khoản/Mật khẩu trên màn hình.")
            return
        }

        val service = serviceProvider() ?: return
        var roots = AccessibilityNodeExt.collectSearchRoots(service)

        if (username.isNotBlank()) {
            val userNode = AccessibilityNodeExt.findEditableNode(roots, targetId = null, index = 0)
            if (userNode != null && AccessibilityNodeExt.performInputText(userNode, username)) {
                BotRepository.logSuccess("Đã điền Tài khoản: $username")
            } else {
                BotRepository.logWarn("Không điền được vào ô Tài khoản.")
            }
            delay(450L)
        }

        if (password.isNotBlank()) {
            roots = AccessibilityNodeExt.collectSearchRoots(service)
            val passIndex = if (username.isNotBlank()) 1 else 0
            val passNode = AccessibilityNodeExt.findEditableNode(roots, targetId = null, index = passIndex)
            if (passNode != null && AccessibilityNodeExt.performInputText(passNode, password)) {
                BotRepository.logSuccess("Đã điền Mật khẩu (******).")
            } else {
                BotRepository.logWarn("Không điền được vào ô Mật khẩu.")
            }
            delay(550L)
        }

        roots = AccessibilityNodeExt.collectSearchRoots(service)
        val submitBtn = AccessibilityNodeExt.findNodeByTextOptions(
            roots = roots,
            pattern = loginSubmitLabels,
            exactOnly = true
        )
        if (submitBtn != null && AccessibilityNodeExt.performNodeClick(service, submitBtn)) {
            BotRepository.logSuccess("Đã bấm nút xác nhận Đăng nhập.")
        } else {
            BotRepository.logInfo("Đã điền xong thông tin (không thấy nút Đăng nhập để tự bấm).")
        }
    }

    private suspend fun executeSingleStep(
        context: Context,
        service: AccessibilityService,
        step: BotStep,
        config: BotConfig
    ): Boolean {
        return when (step) {
            is BotStep.Wait -> {
                delay(step.ms)
                true
            }

            is BotStep.ClickText -> {
                val expect = step.expectText
                if (expect != null && verifyTextPresent(service, expect, waitMs = 350L)) {
                    BotRepository.logSuccess("Đã ở sẵn màn hình '${expect}', bỏ qua bấm '${step.value}'.")
                    return true
                }

                val deadline = System.currentTimeMillis() + step.timeoutMs
                var pollCount = 0
                while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
                    pollCount++
                    var clicked = false

                    if (dismissChromeFirstRunIfPresent(service)) {
                        delay(1200L)
                        continue
                    }

                    val roots = AccessibilityNodeExt.collectSearchRoots(service)
                    if (expect != null && AccessibilityNodeExt.findNodeByTextOptions(roots, expect) != null) {
                        BotRepository.logSuccess("Đã xuất hiện '$expect', hoàn tất bước '${step.value}'.")
                        return true
                    }
                    val node = step.targetId?.let { id ->
                        AccessibilityNodeExt.findNodeByViewId(roots = roots, viewId = id)
                    } ?: AccessibilityNodeExt.findNodeByTextOptions(
                        roots = roots,
                        pattern = step.value,
                        index = step.index
                    )
                    if (node == null && pollCount % 3 == 0) {
                        val hasIme = runCatching {
                            service.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                        }.getOrDefault(false)
                        if (hasIme) {
                            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                            delay(400L)
                        }
                    }
                    if (node != null) {
                        val nodeRect = android.graphics.Rect()
                        node.getBoundsInScreen(nodeRect)
                        val useTapDirectly = (pollCount >= 2 && expect != null) ||
                            (node.packageName?.toString() == "com.android.chrome" && !nodeRect.isEmpty)
                        clicked = if (useTapDirectly && !nodeRect.isEmpty && nodeRect.centerX() >= 0 && nodeRect.centerY() >= 0) {
                            AccessibilityNodeExt.dispatchTap(service, nodeRect.centerX(), nodeRect.centerY())
                        } else {
                            AccessibilityNodeExt.performNodeClick(service, node)
                        }
                    }

                    // Nếu Accessibility không thấy (ví dụ màn hình SurfaceView của Roblox), quét toàn màn hình bằng OCR
                    if (!clicked && ScreenOcrHelper.isSupported() && (pollCount == 1 || pollCount % 3 == 0)) {
                        val ocrRect = ScreenOcrHelper.findTextRectOnScreen(service, step.value, step.index)
                        if (ocrRect != null) {
                            BotRepository.logInfo(
                                "OCR thấy '${step.value}' tại (${ocrRect.centerX()}, ${ocrRect.centerY()}), đang bấm..."
                            )
                            clicked = AccessibilityNodeExt.dispatchTap(service, ocrRect.centerX(), ocrRect.centerY())
                        }
                    }

                    // Nếu vẫn chưa bấm được và có tọa độ fallback (sau 3 lần quét)
                    if (!clicked && pollCount % 4 == 0 && step.fallbackXPct != null && step.fallbackYPct != null) {
                        val (screenW, screenH) = AccessibilityNodeExt.realScreenSize(context)
                        val tapX = (screenW * step.fallbackXPct).toInt()
                        val tapY = (screenH * step.fallbackYPct).toInt()
                        clicked = AccessibilityNodeExt.dispatchTap(service, tapX, tapY)
                        BotRepository.logInfo("Fallback chạm ($tapX, $tapY / màn ${screenW}x${screenH}) cho '${step.value}' -> ${if (clicked) "OK" else "bị hủy"}")
                    }

                    if (clicked) {
                        if (expect == null) {
                            return true
                        }
                        if (verifyTextPresent(service, expect, waitMs = 3500L)) {
                            BotRepository.logSuccess("Xác nhận thành công: đã xuất hiện '$expect'.")
                            return true
                        }
                        BotRepository.logWarn("Đã bấm '${step.value}' nhưng chưa thấy '$expect', thử bấm lại...")
                    }
                    if (expect?.contains("Đăng nhập nhanh", ignoreCase = true) == true &&
                        pollCount % 5 == 0
                    ) {
                        BotRepository.logWarn("Không bấm được Login / chưa vào màn Đăng nhập nhanh sau $pollCount lần, tắt tab Roblox và mở lại...")
                        reopenAppFresh(service, context, "com.roblox.client")
                        continue
                    }
                    delay(350L)
                }
                false
            }

            is BotStep.WaitText -> {
                val deadline = System.currentTimeMillis() + step.timeoutMs
                while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
                    val roots = AccessibilityNodeExt.collectSearchRoots(service)
                    val node = AccessibilityNodeExt.findNodeByTextOptions(
                        roots = roots,
                        pattern = step.value
                    )
                    if (node != null) {
                        return true
                    }
                    delay(350L)
                }
                false
            }

            is BotStep.ClickId -> {
                val deadline = System.currentTimeMillis() + step.timeoutMs
                while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
                    val roots = AccessibilityNodeExt.collectSearchRoots(service)
                    val node = AccessibilityNodeExt.findNodeByViewId(
                        roots = roots,
                        viewId = step.value,
                        index = step.index
                    )
                    if (node != null && AccessibilityNodeExt.performNodeClick(service, node)) {
                        return true
                    }
                    delay(300L)
                }
                false
            }

            is BotStep.InputText -> {
                val isQuickCode = step.value.contains("{{quick_code}}")
                if (isQuickCode && savedQuickCode.isBlank()) {
                    BotRepository.logError("Chưa có mã Quick Sign-In để điền vào ô nhập.")
                    return false
                }
                val resolvedText = step.value
                    .replace("{{username}}", config.accountUsername)
                    .replace("{{password}}", config.accountPassword)
                    .replace("{{quick_code}}", savedQuickCode)
                var deadline = System.currentTimeMillis() + step.timeoutMs
                var attempt = 0
                var reloadedTabCount = 0
                var pasteFailSinceReload = 0
                var missingNodeSinceReload = 0

                suspend fun hideImeIfOpen() {
                    val hasIme = runCatching {
                        service.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                    }.getOrDefault(false)
                    if (hasIme) {
                        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        delay(350L)
                    }
                }

                while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
                    attempt++
                    val roots = AccessibilityNodeExt.collectSearchRoots(service)
                    val node = AccessibilityNodeExt.findEditableNode(
                        roots = roots,
                        targetId = step.targetId,
                        hint = step.hint,
                        index = step.index
                    )
                    if (node != null) {
                        missingNodeSinceReload = 0
                        val nodeRect = android.graphics.Rect()
                        node.getBoundsInScreen(nodeRect)
                        if (!nodeRect.isEmpty && nodeRect.centerX() >= 0 && nodeRect.centerY() >= 0) {
                            AccessibilityNodeExt.dispatchTap(service, nodeRect.centerX(), nodeRect.centerY())
                            delay(250L)
                        }
                        val freshNode = AccessibilityNodeExt.findEditableNode(
                            roots = AccessibilityNodeExt.collectSearchRoots(service),
                            targetId = step.targetId,
                            hint = step.hint,
                            index = step.index
                        ) ?: node
                        val setOk = AccessibilityNodeExt.performInputText(freshNode, resolvedText)
                        delay(450L)

                        val verifyNode = AccessibilityNodeExt.findEditableNode(
                            roots = AccessibilityNodeExt.collectSearchRoots(service),
                            targetId = step.targetId,
                            hint = step.hint,
                            index = step.index
                        )
                        val verifyText = verifyNode?.text?.toString()?.trim().orEmpty()
                        val isConfirmed = if (isQuickCode) {
                            verifyText.equals(resolvedText, ignoreCase = true) ||
                                verifyText.contains(resolvedText, ignoreCase = true)
                        } else {
                            setOk && verifyText.isNotEmpty() &&
                                !verifyText.equals("Enter code", ignoreCase = true) &&
                                !verifyText.equals("Nhập mã", ignoreCase = true)
                        }
                        if (isConfirmed) {
                            if (isQuickCode) hideImeIfOpen()
                            BotRepository.logSuccess("Đã điền và xác nhận nội dung vào ô nhập (lần $attempt).")
                            return true
                        }

                        // Fallback dán qua Clipboard nếu ACTION_SET_TEXT chưa ăn trên WebView
                        withContext(Dispatchers.Main) {
                            runCatching {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("input_text", resolvedText))
                            }
                        }
                        verifyNode?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        verifyNode?.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                        delay(450L)
                        val afterPasteNode = AccessibilityNodeExt.findEditableNode(
                            roots = AccessibilityNodeExt.collectSearchRoots(service),
                            targetId = step.targetId,
                            hint = step.hint,
                            index = step.index
                        )
                        val afterPasteText = afterPasteNode?.text?.toString()?.trim().orEmpty()
                        if (afterPasteText.contains(resolvedText, ignoreCase = true)) {
                            if (isQuickCode) hideImeIfOpen()
                            BotRepository.logSuccess("Đã dán xác nhận nội dung qua Clipboard (lần $attempt).")
                            return true
                        }

                        pasteFailSinceReload++
                        BotRepository.logWarn("Ô nhập chưa nhận '$resolvedText' (hiện tại: '$afterPasteText'), thử lại...")
                        if (isQuickCode && pasteFailSinceReload >= 3 && reloadedTabCount < 2) {
                            reloadedTabCount++
                            pasteFailSinceReload = 0
                            BotRepository.logWarn(
                                "Không dán được mã vào Chrome sau 3 lần thử -> tải lại tab rồi nhập lại mã (lần reload $reloadedTabCount/2)..."
                            )
                            reloadChromeQuickSignInTab(service, context, reloadedTabCount)
                            deadline = maxOf(deadline, System.currentTimeMillis() + 15_000L)
                            continue
                        }
                    } else {
                        missingNodeSinceReload++
                        if (isQuickCode && missingNodeSinceReload >= 12 && reloadedTabCount < 2) {
                            reloadedTabCount++
                            missingNodeSinceReload = 0
                            pasteFailSinceReload = 0
                            BotRepository.logWarn(
                                "Chưa thấy ô nhập mã trên Chrome -> tải lại tab rồi nhập mã (lần reload $reloadedTabCount/2)..."
                            )
                            reloadChromeQuickSignInTab(service, context, reloadedTabCount)
                            deadline = maxOf(deadline, System.currentTimeMillis() + 15_000L)
                            continue
                        }
                    }
                    delay(350L)
                }
                false
            }

            is BotStep.Swipe -> {
                AccessibilityNodeExt.dispatchSwipe(
                    service = service,
                    x1 = step.x1,
                    y1 = step.y1,
                    x2 = step.x2,
                    y2 = step.y2,
                    durationMs = step.durationMs
                )
            }

            is BotStep.ClickCoord -> {
                AccessibilityNodeExt.dispatchTap(service, step.x, step.y)
            }

            is BotStep.Back -> {
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            }

            is BotStep.Home -> {
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            }

            is BotStep.LaunchApp -> {
                ApkInstallerHelper.launchTargetApp(service, step.packageName) ||
                    ApkInstallerHelper.launchTargetApp(context, step.packageName)
            }

            is BotStep.CloseApp -> {
                closeAppProcess(service, context, step.packageName)
                true
            }

            is BotStep.OpenUrl -> {
                ApkInstallerHelper.openUrlInPackage(service, step.url, step.packageName) ||
                    ApkInstallerHelper.openUrlInPackage(context, step.url, step.packageName)
            }

            is BotStep.ReadQuickCode -> {
                val maxAttempts = 12
                val yFallbacks = listOf(0.75, 0.93, 0.72, 0.78)
                val quickBtnPattern = "Đăng nhập nhanh|Quick Sign-in|Quick Sign In|Use Another Device"
                val quickScreenPattern = "Tùy Chọn 1|Tùy Chọn 2|Option 1|Option 2"

                for (attempt in 1..maxAttempts) {
                    coroutineContext.ensureActive()
                    val roots = AccessibilityNodeExt.collectSearchRoots(service)
                    val ocrLines = ScreenOcrHelper.scanScreenLines(service)
                    if (attempt == 1 || attempt % 4 == 0) {
                        BotRepository.logInfo("OCR (lần $attempt): ${ScreenOcrHelper.describeLines(ocrLines)}")
                    }

                    // 1. Kiểm tra nếu đã thấy mã 6 ký tự (qua Accessibility hoặc OCR toàn màn hình)
                    val codeNow = AccessibilityNodeExt.findQuickSignInCode(roots)
                        ?: ScreenOcrHelper.findQuickCodeInLines(ocrLines)
                    if (!codeNow.isNullOrBlank()) {
                        savedQuickCode = codeNow
                        runCatching {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("quick_code", codeNow))
                        }
                        BotRepository.logSuccess("Đã lấy được mã Quick Sign-In: $codeNow")
                        return true
                    }

                    // 2. Nếu chưa thấy màn hình Tùy Chọn 1/2 -> quét chữ và bấm 'Đăng nhập nhanh'
                    val alreadyOnQuickScreen =
                        AccessibilityNodeExt.findNodeByTextOptions(roots, quickScreenPattern) != null ||
                            ScreenOcrHelper.findTextRectInLines(ocrLines, quickScreenPattern) != null

                    if (!alreadyOnQuickScreen) {
                        BotRepository.logInfo("Tìm & bấm 'Đăng nhập nhanh' (lần $attempt/$maxAttempts)...")
                        val quickBtn = AccessibilityNodeExt.findNodeByTextOptions(roots, quickBtnPattern)
                        val ocrQuickRect = ScreenOcrHelper.findTextRectInLines(ocrLines, quickBtnPattern)
                        when {
                            quickBtn != null -> {
                                AccessibilityNodeExt.performNodeClick(service, quickBtn)
                            }
                            ocrQuickRect != null -> {
                                BotRepository.logInfo(
                                    "OCR phát hiện 'Đăng nhập nhanh' tại (${ocrQuickRect.centerX()}, ${ocrQuickRect.centerY()}), đang bấm..."
                                )
                                AccessibilityNodeExt.dispatchTap(service, ocrQuickRect.centerX(), ocrQuickRect.centerY())
                            }
                            else -> {
                                val (screenW, screenH) = AccessibilityNodeExt.realScreenSize(context)
                                val yPct = yFallbacks[(attempt - 1) % yFallbacks.size]
                                val tapX = (screenW * 0.5).toInt()
                                val tapY = (screenH * yPct).toInt()
                                val tapped = AccessibilityNodeExt.dispatchTap(service, tapX, tapY)
                                BotRepository.logInfo("Fallback chạm ($tapX, $tapY / màn ${screenW}x${screenH}) cho 'Đăng nhập nhanh' (lần $attempt) -> ${if (tapped) "OK" else "bị hủy"}")
                            }
                        }
                    }

                    // 3. Chờ tối đa 3s sau mỗi lần bấm để kiểm tra mã bằng cả Accessibility và OCR
                    val checkDeadline = System.currentTimeMillis() + 3000L
                    var checkIter = 0
                    while (coroutineContext.isActive && System.currentTimeMillis() < checkDeadline) {
                        checkIter++
                        val checkRoots = AccessibilityNodeExt.collectSearchRoots(service)
                        var code = AccessibilityNodeExt.findQuickSignInCode(checkRoots)
                        if (code.isNullOrBlank() && ScreenOcrHelper.isSupported() && checkIter % 2 == 0) {
                            val freshOcr = ScreenOcrHelper.scanScreenLines(service)
                            code = ScreenOcrHelper.findQuickCodeInLines(freshOcr)
                        }
                        if (!code.isNullOrBlank()) {
                            savedQuickCode = code
                            runCatching {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("quick_code", code))
                            }
                            BotRepository.logSuccess("Đã lấy được mã Quick Sign-In: $code")
                            return true
                        }
                        delay(450L)
                    }

                    if (attempt % 5 == 0 && attempt < maxAttempts) {
                        BotRepository.logWarn("Chưa lấy được mã Quick Sign-In sau $attempt lần, tắt tab Roblox và mở lại để thử lại...")
                        reopenAppFresh(service, context, "com.roblox.client")
                        val retryRoots = AccessibilityNodeExt.collectSearchRoots(service)
                        val loginBtn = AccessibilityNodeExt.findNodeByTextOptions(retryRoots, "Đăng nhập|Log In|Sign In")
                        if (loginBtn != null) {
                            AccessibilityNodeExt.performNodeClick(service, loginBtn)
                        } else {
                            val (sw, sh) = AccessibilityNodeExt.realScreenSize(context)
                            AccessibilityNodeExt.dispatchTap(service, (sw * 0.5).toInt(), (sh * 0.865).toInt())
                        }
                        delay(1500L)
                    }
                }
                BotRepository.logWarn("Không đọc được mã Quick Sign-In sau $maxAttempts lần thử bấm.")
                false
            }

            is BotStep.EnsureWebLogin -> {
                ensureWebLoginLoop(service, config, step.maxAttempts)
            }
        }
    }

    private suspend fun verifyTextPresent(
        service: AccessibilityService,
        pattern: String,
        waitMs: Long
    ): Boolean {
        val deadline = System.currentTimeMillis() + waitMs
        var iter = 0
        while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
            iter++
            val roots = AccessibilityNodeExt.collectSearchRoots(service)
            if (AccessibilityNodeExt.findNodeByTextOptions(roots, pattern) != null) {
                return true
            }
            if (ScreenOcrHelper.isSupported() && (iter == 1 || iter % 3 == 0)) {
                if (ScreenOcrHelper.findTextRectOnScreen(service, pattern) != null) {
                    return true
                }
            }
            delay(350L)
        }
        return false
    }

    private suspend fun dismissChromeFirstRunIfPresent(service: AccessibilityService): Boolean {
        val activePkg = AccessibilityNodeExt.getActivePackageName(service)
        if (!activePkg.equals("com.android.chrome", ignoreCase = true)) return false
        val roots = AccessibilityNodeExt.collectSearchRoots(service)
        val freScreenPattern =
            "Make Chrome your own|Chrome notifications|Welcome to Chrome|Turn on sync|Sign in to Chrome|Chào mừng bạn đến với Chrome"
        if (AccessibilityNodeExt.findNodeByTextOptions(roots, freScreenPattern) == null) return false

        val dismissPattern =
            "Use without an account|Stay signed out|Continue without an account|Accept & continue|No, thanks|No thanks|Not now|Got it|Tiếp tục không cần tài khoản|Không, cảm ơn"
        val btn = AccessibilityNodeExt.findNodeByTextOptions(roots, dismissPattern) ?: return false
        val label = btn.text?.toString()?.trim().orEmpty().ifBlank { "Chrome FRE" }
        BotRepository.logInfo("Tự động bỏ qua màn hình chào mừng Chrome ('$label')...")
        return AccessibilityNodeExt.performNodeClick(service, btn)
    }

    private suspend fun reloadChromeQuickSignInTab(
        service: AccessibilityService,
        context: Context,
        attemptNum: Int
    ) {
        val hasIme = runCatching {
            service.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        }.getOrDefault(false)
        if (hasIme) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            delay(400L)
        }

        if (attemptNum == 1) {
            val roots = AccessibilityNodeExt.collectSearchRoots(service)
            val directRefresh = AccessibilityNodeExt.findNodeByViewId(
                roots,
                "com.android.chrome:id/refresh_button|com.android.chrome:id/reload_button"
            )
            if (directRefresh != null && AccessibilityNodeExt.performNodeClick(service, directRefresh)) {
                BotRepository.logInfo("Đã bấm nút tải lại tab Chrome...")
                delay(3000L)
                return
            }

            val menuBtn = AccessibilityNodeExt.findNodeByViewId(roots, "com.android.chrome:id/menu_button")
            if (menuBtn != null && AccessibilityNodeExt.performNodeClick(service, menuBtn)) {
                delay(600L)
                val menuRoots = AccessibilityNodeExt.collectSearchRoots(service)
                val reloadItem = AccessibilityNodeExt.findNodeByViewId(menuRoots, "com.android.chrome:id/button_five")
                    ?: AccessibilityNodeExt.findNodeByTextOptions(menuRoots, "Refresh|Reload|Tải lại")
                if (reloadItem != null && AccessibilityNodeExt.performNodeClick(service, reloadItem)) {
                    BotRepository.logInfo("Đã chọn tải lại trang trong menu Chrome...")
                    delay(3000L)
                    return
                }
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                delay(300L)
            }

            val (w, h) = AccessibilityNodeExt.realScreenSize(context)
            BotRepository.logInfo("Vuốt kéo xuống để tải lại tab Chrome...")
            AccessibilityNodeExt.dispatchSwipe(service, w / 2, (h * 0.25).toInt(), w / 2, (h * 0.72).toInt(), 420L)
            delay(3000L)
            return
        }

        BotRepository.logInfo("Mở lại https://www.roblox.com/cross-device-login trên Chrome...")
        val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.roblox.com/cross-device-login")).apply {
            setPackage("com.android.chrome")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }.onFailure {
            val fallback = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.roblox.com/cross-device-login")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(fallback) }
        }
        delay(3500L)
    }

    private suspend fun ensureWebLoginLoop(
        service: AccessibilityService,
        config: BotConfig,
        maxAttempts: Int
    ): Boolean {
        val loginFormPattern = "Đăng nhập vào Roblox|Login to Roblox|Bạn quên Mật khẩu|Forgot Password"
        val accountRecoveryPattern = "Roblox account recovery|account recovery|forgot-password|Khôi phục tài khoản"
        val continueBrowserPattern = "Continue in browser|Tiếp tục trong trình duyệt"
        val loggedInHomePattern = "Finish Account Set Up|Friends (|Bạn bè (|Recommended For You|Đề xuất cho bạn|Continue Playing|Tiếp tục chơi"
        val notLoggedInMarkerPattern = "Sign Up|Đăng ký|Đăng nhập|Log In"
        val humanVerifyPattern = "Verify you're human|Verify you are human|Hold the button to confirm|Press and hold|2-Step Verification|To approve or reject this attempt"
        val username = config.accountUsername.trim()
        val password = config.accountPassword

        if (username.isBlank() || password.isBlank()) {
            BotRepository.logError("Chưa nhập Tài khoản hoặc Mật khẩu ở mục 4! Hãy nhập và bấm Lưu cấu hình trước khi chạy.")
            return false
        }

        fun isOnAccountRecovery(roots: List<android.view.accessibility.AccessibilityNodeInfo>): Boolean {
            return AccessibilityNodeExt.findNodeByTextOptions(roots, accountRecoveryPattern) != null
        }

        fun isOnLoginForm(roots: List<android.view.accessibility.AccessibilityNodeInfo>): Boolean {
            if (isOnAccountRecovery(roots)) return false
            return AccessibilityNodeExt.findNodeByTextOptions(roots, loginFormPattern) != null
        }

        fun isOnLoggedInHome(roots: List<android.view.accessibility.AccessibilityNodeInfo>): Boolean {
            if (isOnAccountRecovery(roots) || isOnLoginForm(roots)) return false
            if (AccessibilityNodeExt.findNodeByTextOptions(roots, continueBrowserPattern) != null) return false
            if (AccessibilityNodeExt.findNodeByTextOptions(roots, notLoggedInMarkerPattern, exactOnly = true) != null) return false
            return AccessibilityNodeExt.findNodeByViewId(roots, "navbar-settings|nav-settings") != null ||
                AccessibilityNodeExt.findNodeByTextOptions(roots, loggedInHomePattern) != null
        }

        suspend fun detectHumanVerification(
            roots: List<android.view.accessibility.AccessibilityNodeInfo>,
            allowOcr: Boolean
        ): String? {
            if (AccessibilityNodeExt.findNodeByTextOptions(roots, humanVerifyPattern) != null) {
                return "Yêu cầu xác minh con người / 2-Step Verification trên web Roblox"
            }
            if (allowOcr && ScreenOcrHelper.isSupported()) {
                val lines = ScreenOcrHelper.scanScreenLines(service)
                if (ScreenOcrHelper.findTextRectInLines(lines, humanVerifyPattern) != null) {
                    return "Yêu cầu xác minh con người / 2-Step Verification trên web Roblox"
                }
            }
            return null
        }

        suspend fun resetAndReopenRobloxWeb() {
            BotRepository.logWarn("Đang tắt tab Chrome và mở lại roblox.com/vi...")
            closeAppProcess(service, service.applicationContext, "com.android.chrome")
            val freshIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.roblox.com/vi")).apply {
                setPackage("com.android.chrome")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            runCatching { service.startActivity(freshIntent) }.onFailure {
                val fallback = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.roblox.com/vi")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
                runCatching { service.startActivity(fallback) }
            }
            delay(3000L)
        }

        // Chờ tối đa 30s cho trang web tải xong (hiện form đăng nhập, nút Tiếp tục trong trình duyệt, hoặc trang Home)
        BotRepository.logInfo("Đang chờ trang web Roblox tải xong...")
        val pageLoadDeadline = System.currentTimeMillis() + 30_000L
        while (coroutineContext.isActive && System.currentTimeMillis() < pageLoadDeadline) {
            if (dismissChromeFirstRunIfPresent(service)) {
                delay(1200L)
                continue
            }
            val r = AccessibilityNodeExt.collectSearchRoots(service)
            if (isOnAccountRecovery(r)) {
                resetAndReopenRobloxWeb()
                continue
            }
            val ready = isOnLoginForm(r) ||
                isOnLoggedInHome(r) ||
                AccessibilityNodeExt.findNodeByTextOptions(r, continueBrowserPattern) != null ||
                AccessibilityNodeExt.findEditableNode(r, targetId = null, hint = "Tên người dùng|Username|Email", index = 0) != null
            if (ready) break
            delay(500L)
        }

        for (attempt in 1..maxAttempts) {
            coroutineContext.ensureActive()
            if (dismissChromeFirstRunIfPresent(service)) {
                delay(1200L)
            }
            var rootsNow = AccessibilityNodeExt.collectSearchRoots(service)
            if (isOnAccountRecovery(rootsNow)) {
                resetAndReopenRobloxWeb()
                continue
            }
            val preVerifyReason = detectHumanVerification(rootsNow, allowOcr = true)
            if (preVerifyReason != null) {
                pauseForManualVerification(preVerifyReason, username, "Bước 7/21: Đăng nhập web")
                delay(1500L)
                continue
            }

            // Nếu đang ở màn hình hỏi "Continue in browser" / "Tiếp tục trong trình duyệt" thì bấm trước
            if (!isOnLoginForm(rootsNow)) {
                val continueBtn = AccessibilityNodeExt.findNodeByTextOptions(rootsNow, continueBrowserPattern)
                if (continueBtn != null) {
                    BotRepository.logInfo("Thấy nút Tiếp tục trong trình duyệt, đang bấm...")
                    val btnRect = android.graphics.Rect()
                    continueBtn.getBoundsInScreen(btnRect)
                    if (!btnRect.isEmpty && btnRect.centerX() >= 0 && btnRect.centerY() >= 0) {
                        AccessibilityNodeExt.dispatchTap(service, btnRect.centerX(), btnRect.centerY())
                    } else {
                        AccessibilityNodeExt.performNodeClick(service, continueBtn)
                    }
                    delay(2500L)
                    rootsNow = AccessibilityNodeExt.collectSearchRoots(service)
                }
            }

            // Kiểm tra chắc chắn đã vào trang Home đã đăng nhập (không còn form đăng nhập)
            if (isOnLoggedInHome(rootsNow)) {
                delay(1200L)
                val confirmRoots = AccessibilityNodeExt.collectSearchRoots(service)
                if (isOnLoggedInHome(confirmRoots)) {
                    BotRepository.logSuccess("Xác nhận đã đăng nhập web thành công và sẵn sàng tìm nút bánh răng.")
                    return true
                }
                BotRepository.logWarn("Web bị thoát lại màn hình đăng nhập, sẽ đăng nhập lại...")
                rootsNow = confirmRoots
            }

            BotRepository.logInfo("Đăng nhập web lần $attempt/$maxAttempts...")

            val userNode = AccessibilityNodeExt.findEditableNode(
                roots = rootsNow,
                targetId = null,
                hint = "Tên người dùng|Username|Email",
                index = 0
            )
            if (userNode != null) {
                AccessibilityNodeExt.performInputText(userNode, username)
                delay(350L)
            } else {
                BotRepository.logWarn("Chưa thấy ô nhập Tài khoản trên web (lần $attempt).")
            }

            val rootsAfterUser = AccessibilityNodeExt.collectSearchRoots(service)
            if (isOnAccountRecovery(rootsAfterUser)) {
                resetAndReopenRobloxWeb()
                continue
            }
            val userNodeAfter = AccessibilityNodeExt.findEditableNode(
                roots = rootsAfterUser,
                targetId = null,
                hint = "Tên người dùng|Username|Email",
                index = 0
            )
            val passNode = AccessibilityNodeExt.findPasswordNodeBelow(
                roots = rootsAfterUser,
                userNode = userNodeAfter ?: userNode
            ) ?: if (AccessibilityNodeExt.countEditableNodes(rootsAfterUser) >= 2) {
                AccessibilityNodeExt.findEditableNode(
                    roots = rootsAfterUser,
                    targetId = null,
                    hint = "Mật khẩu|Password",
                    index = 1
                )
            } else {
                null
            }
            if (passNode != null) {
                AccessibilityNodeExt.performInputText(passNode, password)
                delay(450L)
            } else {
                BotRepository.logWarn("Chưa thấy ô nhập Mật khẩu trên web (lần $attempt).")
            }

            // Luôn ẩn bàn phím ảo (nếu đang mở) để tránh che nút Log In trên màn hình nhỏ (720x1280)
            val hasIme = runCatching {
                service.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            }.getOrDefault(false)
            if (hasIme) {
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                delay(500L)
            }

            val rootsSubmit = AccessibilityNodeExt.collectSearchRoots(service)
            val loginBtn = AccessibilityNodeExt.findNodeByTextOptions(
                roots = rootsSubmit,
                pattern = "Đăng nhập|Log In|Sign In",
                index = -1
            )
            if (loginBtn != null) {
                val loginRect = android.graphics.Rect()
                loginBtn.getBoundsInScreen(loginRect)
                if (!loginRect.isEmpty && loginRect.centerX() >= 0 && loginRect.centerY() >= 0) {
                    AccessibilityNodeExt.dispatchTap(service, loginRect.centerX(), loginRect.centerY())
                } else {
                    AccessibilityNodeExt.performNodeClick(service, loginBtn)
                }
            }

            // Chờ tối đa 15s để theo dõi phản hồi sau khi bấm Đăng nhập
            var pausedThisAttempt = false
            var lastOcrCheckMs = 0L
            val checkDeadline = System.currentTimeMillis() + 15_000L
            while (coroutineContext.isActive && System.currentTimeMillis() < checkDeadline) {
                val checkRoots = AccessibilityNodeExt.collectSearchRoots(service)
                val nowMs = System.currentTimeMillis()
                val shouldRunOcr = nowMs - lastOcrCheckMs >= 2000L
                if (shouldRunOcr) lastOcrCheckMs = nowMs
                val verifyReason = detectHumanVerification(checkRoots, allowOcr = shouldRunOcr)
                if (verifyReason != null) {
                    pausedThisAttempt = true
                    pauseForManualVerification(verifyReason, username, "Bước 7/21: Đăng nhập web")
                    delay(1500L)
                    val resumedRoots = AccessibilityNodeExt.collectSearchRoots(service)
                    if (isOnLoggedInHome(resumedRoots)) {
                        BotRepository.logSuccess("Đăng nhập web thành công sau khi xác minh thủ công!")
                        return true
                    }
                    break
                }
                if (isOnAccountRecovery(checkRoots)) {
                    resetAndReopenRobloxWeb()
                    break
                }
                if (!isOnLoginForm(checkRoots)) {
                    val continueAfter = AccessibilityNodeExt.findNodeByTextOptions(checkRoots, continueBrowserPattern)
                    if (continueAfter != null) {
                        BotRepository.logInfo("Sau đăng nhập thấy nút Tiếp tục trong trình duyệt, đang bấm...")
                        val afterRect = android.graphics.Rect()
                        continueAfter.getBoundsInScreen(afterRect)
                        if (!afterRect.isEmpty && afterRect.centerX() >= 0 && afterRect.centerY() >= 0) {
                            AccessibilityNodeExt.dispatchTap(service, afterRect.centerX(), afterRect.centerY())
                        } else {
                            AccessibilityNodeExt.performNodeClick(service, continueAfter)
                        }
                        delay(2500L)
                        val afterContinueRoots = AccessibilityNodeExt.collectSearchRoots(service)
                        if (isOnLoggedInHome(afterContinueRoots)) {
                            BotRepository.logSuccess("Đăng nhập web thành công ở lần $attempt!")
                            return true
                        }
                        if (isOnLoginForm(afterContinueRoots)) {
                            BotRepository.logWarn("Sau khi bấm Tiếp tục trong trình duyệt web quay lại đăng nhập (lần $attempt).")
                            break
                        }
                    } else if (isOnLoggedInHome(checkRoots)) {
                        delay(1200L)
                        val verifyRoots = AccessibilityNodeExt.collectSearchRoots(service)
                        if (isOnLoggedInHome(verifyRoots)) {
                            BotRepository.logSuccess("Đăng nhập web thành công ở lần $attempt!")
                            return true
                        }
                        break
                    }
                }
                delay(500L)
            }

            BotRepository.logWarn("Web vẫn còn màn hình đăng nhập (lần $attempt), thử đăng nhập lại...")
            if (!pausedThisAttempt && attempt % 5 == 0 && attempt < maxAttempts) {
                BotRepository.logWarn("Đăng nhập web chưa thành công sau $attempt lần, tắt tab Chrome và mở lại...")
                resetAndReopenRobloxWeb()
            } else {
                delay(1500L)
            }
        }

        BotRepository.logError("Đăng nhập web thất bại sau $maxAttempts lần thử.")
        return false
    }

    private fun describeStep(step: BotStep): String = when (step) {
        is BotStep.Wait -> "Chờ ${step.ms} ms"
        is BotStep.WaitText -> "Đợi chữ '${step.value}'"
        is BotStep.ClickText -> "Bấm chữ '${step.value}'"
        is BotStep.ClickId -> "Bấm ID '${step.value}'"
        is BotStep.InputText -> "Nhập chữ vào ${step.targetId ?: "ô #${step.index}"}"
        is BotStep.Swipe -> "Vuốt (${step.x1},${step.y1}) → (${step.x2},${step.y2})"
        is BotStep.ClickCoord -> "Chạm tọa độ (${step.x}, ${step.y})"
        is BotStep.Back -> "Bấm Back hệ thống"
        is BotStep.Home -> "Về màn hình Home"
        is BotStep.LaunchApp -> "Mở app '${step.packageName}'"
        is BotStep.CloseApp -> "Tắt app '${step.packageName}'"
        is BotStep.OpenUrl -> "Mở link '${step.url}'"
        is BotStep.ReadQuickCode -> "Đọc mã Quick Sign-In (Tùy chọn 2)"
        is BotStep.EnsureWebLogin -> "Đăng nhập web (tối đa ${step.maxAttempts} lần)"
    }

    private suspend fun closeAppProcess(
        service: AccessibilityService,
        context: Context,
        packageName: String
    ) {
        if (packageName.isBlank()) return
        BotRepository.logInfo("Đang tắt tab/tiến trình '$packageName'...")
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        delay(500L)
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            am?.killBackgroundProcesses(packageName)
        }
        delay(500L)
    }

    private suspend fun reopenAppFresh(
        service: AccessibilityService,
        context: Context,
        packageName: String
    ) {
        closeAppProcess(service, context, packageName)
        val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
        if (launchIntent != null) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            runCatching { service.startActivity(launchIntent) }.onFailure {
                runCatching { context.startActivity(launchIntent) }
            }
        } else {
            ApkInstallerHelper.launchTargetApp(service, packageName)
        }
        delay(2500L)
    }
}
