package com.autoflowbot.engine

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

    private val installerPackageMarkers = listOf(
        "packageinstaller",
        "appinstaller",
        "com.android.vending",
        "com.huawei.appmarket",
        "com.xiaomi.market"
    )

    private const val INSTALL_CONFIRM_LABELS =
        "Cài đặt|Install|Cập nhật|Update|Tiếp tục|Continue|Vẫn cài đặt|Install anyway|Cho phép|Allow|Đồng ý|OK|Tin cậy|Trust"

    private const val INSTALL_DONE_OPEN_LABELS = "Mở|Open"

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
        currentJob = engineScope.launch {
            try {
                runPipeline(appContext, serviceProvider, configOverride)
            } catch (_: CancellationException) {
                BotRepository.updateRuntimeState(
                    isRunning = false,
                    status = BotStatus.STOPPED,
                    currentStepDescription = "Đã dừng khẩn cấp"
                )
                BotRepository.logWarn("Đã dừng khẩn cấp chuỗi tự động hóa.")
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                BotRepository.updateRuntimeState(
                    isRunning = false,
                    status = BotStatus.ERROR,
                    currentStepDescription = "Lỗi: $msg"
                )
                BotRepository.logError("Lỗi thực thi: $msg")
            } finally {
                currentJob = null
            }
        }
    }

    fun emergencyStop() {
        val job = currentJob
        if (job != null && job.isActive) {
            BotRepository.logWarn("Đang gửi lệnh dừng khẩn cấp...")
            job.cancel()
        } else {
            BotRepository.updateRuntimeState(
                isRunning = false,
                status = BotStatus.IDLE,
                currentStepDescription = "Đã sẵn sàng"
            )
        }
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

        // 2. Parse và kiểm tra chuỗi bước
        val parsedSteps = BotSchemaParser.parseStepsArray(activeConfig.stepsJson).getOrElse { err ->
            throw IllegalArgumentException("JSON bước thao tác không hợp lệ: ${err.message}", err)
        }

        val targetPackage = activeConfig.targetPackage.trim()
            .takeUnless { RemoteConfigClient.isPlaceholderOrEmpty(it) }
            .orEmpty()

        // 3. Tải / mở link cài đặt ứng dụng nếu có link hợp lệ
        val downloadUrl = activeConfig.downloadUrl.trim()
        val hasDownloadUrl = !RemoteConfigClient.isPlaceholderOrEmpty(downloadUrl)

        var openedDirectlyFromInstaller = false

        if (hasDownloadUrl) {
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
                openedDirectlyFromInstaller = monitorAndConfirmInstall(
                    context = context,
                    serviceProvider = serviceProvider,
                    targetPackage = targetPackage,
                    wasInstalledBefore = wasInstalledBefore,
                    versionBefore = versionBefore,
                    autoConfirmInstall = activeConfig.autoConfirmInstall,
                    autoOpenWhenDone = activeConfig.autoLaunchAndRun,
                    timeoutSec = activeConfig.installTimeoutSec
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

        if (targetPackage.isNotEmpty() && !openedDirectlyFromInstaller) {
            BotRepository.updateRuntimeState(
                status = BotStatus.LAUNCHING_TARGET,
                currentStepDescription = "Đang mở ứng dụng $targetPackage..."
            )
            val launched = ApkInstallerHelper.launchTargetApp(context, targetPackage)
            if (launched) {
                BotRepository.logSuccess("Đã mở ứng dụng đích: $targetPackage")
                delay(1500L)
            } else {
                BotRepository.logWarn("Không tìm thấy Launcher cho gói '$targetPackage'. Tiếp tục chạy danh sách bước...")
            }
        } else if (openedDirectlyFromInstaller) {
            delay(1500L)
        }

        if (parsedSteps.isEmpty()) {
            BotRepository.updateRuntimeState(
                isRunning = false,
                status = BotStatus.COMPLETED,
                currentStepDescription = "Hoàn tất (không có bước thao tác)"
            )
            BotRepository.logSuccess("Quy trình hoàn tất (danh sách steps rỗng).")
            return
        }

        executeSteps(
            context = context,
            serviceProvider = serviceProvider,
            steps = parsedSteps,
            defaultDelayMs = activeConfig.stepDelayMs
        )

        BotRepository.updateRuntimeState(
            isRunning = false,
            status = BotStatus.COMPLETED,
            currentStepDescription = "Đã hoàn tất ${parsedSteps.size}/${parsedSteps.size} bước",
            currentStepIndex = parsedSteps.size,
            totalSteps = parsedSteps.size
        )
        BotRepository.logSuccess("Hoàn tất toàn bộ ${parsedSteps.size} bước tự động hóa!")
    }

    private suspend fun monitorAndConfirmInstall(
        context: Context,
        serviceProvider: () -> AccessibilityService?,
        targetPackage: String,
        wasInstalledBefore: Boolean,
        versionBefore: Long?,
        autoConfirmInstall: Boolean,
        autoOpenWhenDone: Boolean,
        timeoutSec: Int
    ): Boolean {
        BotRepository.updateRuntimeState(
            status = BotStatus.INSTALLING,
            currentStepDescription = "Đang chờ xác nhận & cài đặt..."
        )
        BotRepository.logInfo("Theo dõi quá trình cài đặt (tối đa ${timeoutSec}s)...")

        val installedPackageRef = AtomicReference<String?>(null)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val pkg = intent?.data?.schemeSpecificPart ?: return
                if (targetPackage.isEmpty() || pkg == targetPackage) {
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

        val deadlineMs = System.currentTimeMillis() + timeoutSec.coerceAtLeast(10) * 1000L
        var lastClickTimeMs = 0L
        var openedByButton = false

        try {
            // Cho UI hệ thống 1 giây để hiển thị dialog cài đặt
            delay(1000L)

            while (coroutineContext.isActive && System.currentTimeMillis() < deadlineMs) {
                val installedBroadcastPkg = installedPackageRef.get()
                if (installedBroadcastPkg != null) {
                    BotRepository.logSuccess("Phát hiện đã cài đặt xong gói: $installedBroadcastPkg")
                    break
                }

                // Kiểm tra qua PackageManager nếu broadcast bị trễ
                if (targetPackage.isNotEmpty()) {
                    val installedNow = ApkInstallerHelper.isPackageInstalled(context, targetPackage)
                    val versionNow = if (installedNow) {
                        ApkInstallerHelper.getPackageVersionCode(context, targetPackage)
                    } else {
                        null
                    }
                    if (!wasInstalledBefore && installedNow) {
                        BotRepository.logSuccess("Xác nhận gói $targetPackage đã xuất hiện trên thiết bị.")
                        break
                    }
                    if (wasInstalledBefore && versionBefore != null && versionNow != null && versionNow > versionBefore) {
                        BotRepository.logSuccess("Xác nhận gói $targetPackage đã cập nhật lên version $versionNow.")
                        break
                    }
                }

                val service = serviceProvider()
                if (service != null) {
                    val activePkg = AccessibilityNodeExt.getActivePackageName(service).lowercase()
                    val isInstallerWindow = installerPackageMarkers.any { activePkg.contains(it) }

                    if (isInstallerWindow) {
                        val roots = AccessibilityNodeExt.collectSearchRoots(service)
                        val now = System.currentTimeMillis()

                        // Nếu đã có nút "Mở" / "Open" và gói đích đã cài -> hoàn tất
                        val openNode = AccessibilityNodeExt.findNodeByTextOptions(
                            roots = roots,
                            pattern = INSTALL_DONE_OPEN_LABELS,
                            exactOnly = true
                        )
                        val updateOrInstallNode = AccessibilityNodeExt.findNodeByTextOptions(
                            roots = roots,
                            pattern = INSTALL_CONFIRM_LABELS,
                            exactOnly = true
                        )

                        if (updateOrInstallNode != null && autoConfirmInstall && now - lastClickTimeMs > 1200L) {
                            val label = updateOrInstallNode.text?.toString()
                                ?: updateOrInstallNode.contentDescription?.toString()
                                ?: "Xác nhận"
                            if (AccessibilityNodeExt.performNodeClick(service, updateOrInstallNode)) {
                                lastClickTimeMs = now
                                BotRepository.logInfo("Đã tự bấm nút cài đặt: '$label'")
                            }
                        } else if (openNode != null && updateOrInstallNode == null) {
                            val targetReady = targetPackage.isEmpty() ||
                                ApkInstallerHelper.isPackageInstalled(context, targetPackage)
                            if (targetReady) {
                                BotRepository.logSuccess("Trình cài đặt báo hoàn tất (có nút Mở/Open).")
                                if (autoOpenWhenDone) {
                                    if (AccessibilityNodeExt.performNodeClick(service, openNode)) {
                                        openedByButton = true
                                        BotRepository.logInfo("Đã bấm nút Mở ứng dụng từ trình cài đặt.")
                                    }
                                }
                                break
                            }
                        }
                    }
                }

                delay(600L)
            }

            if (System.currentTimeMillis() >= deadlineMs) {
                BotRepository.logWarn("Hết thời gian chờ cài đặt (${timeoutSec}s). Kiểm tra bước tiếp theo...")
            }
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }

        return openedByButton
    }

    private suspend fun executeSteps(
        context: Context,
        serviceProvider: () -> AccessibilityService?,
        steps: List<BotStep>,
        defaultDelayMs: Long
    ) {
        val total = steps.size
        steps.forEachIndexed { idx, step ->
            coroutineContext.ensureActive()
            val stepNum = idx + 1
            val desc = describeStep(step)
            BotRepository.updateRuntimeState(
                status = BotStatus.RUNNING_STEPS,
                currentStepIndex = stepNum,
                totalSteps = total,
                currentStepDescription = "Bước $stepNum/$total: $desc"
            )
            BotRepository.logInfo("[$stepNum/$total] Đang thực hiện: $desc")

            val service = serviceProvider()
                ?: throw IllegalStateException("Mất kết nối AccessibilityService tại bước $stepNum")

            val ok = executeSingleStep(context, service, step)
            if (ok) {
                BotRepository.logSuccess("[$stepNum/$total] Hoàn thành: $desc")
            } else {
                BotRepository.logWarn("[$stepNum/$total] Không tìm thấy phần tử hoặc thao tác thất bại: $desc")
            }

            if (idx < steps.lastIndex && step !is BotStep.Wait && defaultDelayMs > 0) {
                delay(defaultDelayMs)
            }
        }
    }

    private suspend fun executeSingleStep(
        context: Context,
        service: AccessibilityService,
        step: BotStep
    ): Boolean {
        return when (step) {
            is BotStep.Wait -> {
                delay(step.ms)
                true
            }

            is BotStep.ClickText -> {
                val deadline = System.currentTimeMillis() + step.timeoutMs
                while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
                    val roots = AccessibilityNodeExt.collectSearchRoots(service)
                    val node = AccessibilityNodeExt.findNodeByTextOptions(
                        roots = roots,
                        pattern = step.value,
                        index = step.index
                    )
                    if (node != null && AccessibilityNodeExt.performNodeClick(service, node)) {
                        return true
                    }
                    delay(300L)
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
                val deadline = System.currentTimeMillis() + step.timeoutMs
                while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
                    val roots = AccessibilityNodeExt.collectSearchRoots(service)
                    val node = AccessibilityNodeExt.findEditableNode(
                        roots = roots,
                        targetId = step.targetId,
                        index = step.index
                    )
                    if (node != null && AccessibilityNodeExt.performInputText(node, step.value)) {
                        return true
                    }
                    delay(300L)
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
                ApkInstallerHelper.launchTargetApp(context, step.packageName)
            }
        }
    }

    private fun describeStep(step: BotStep): String = when (step) {
        is BotStep.Wait -> "Chờ ${step.ms} ms"
        is BotStep.ClickText -> "Bấm chữ '${step.value}'"
        is BotStep.ClickId -> "Bấm ID '${step.value}'"
        is BotStep.InputText -> "Nhập chữ vào ${step.targetId ?: "ô #${step.index}"}"
        is BotStep.Swipe -> "Vuốt (${step.x1},${step.y1}) → (${step.x2},${step.y2})"
        is BotStep.ClickCoord -> "Chạm tọa độ (${step.x}, ${step.y})"
        is BotStep.Back -> "Bấm Back hệ thống"
        is BotStep.Home -> "Về màn hình Home"
        is BotStep.LaunchApp -> "Mở app '${step.packageName}'"
    }
}
