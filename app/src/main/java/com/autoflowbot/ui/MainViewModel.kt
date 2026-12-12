package com.autoflowbot.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.autoflowbot.data.AccountSyncClient
import com.autoflowbot.data.BotRepository
import com.autoflowbot.data.RemoteConfigClient
import com.autoflowbot.engine.BotEngine
import com.autoflowbot.model.BotConfig
import com.autoflowbot.model.BotLogEntry
import com.autoflowbot.model.BotRuntimeState
import com.autoflowbot.model.BotSchemaParser
import com.autoflowbot.model.PermissionStatus
import com.autoflowbot.model.SavedAccount
import com.autoflowbot.service.BotAccessibilityService
import com.autoflowbot.util.PermissionUtils
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

data class MainUiState(
    val downloadUrl: String = "",
    val remoteConfigUrl: String = "",
    val targetPackage: String = "",
    val stepDelaySecondsText: String = "2.5",
    val installTimeoutSecondsText: String = "300",
    val autoSyncOnRun: Boolean = false,
    val autoConfirmInstall: Boolean = true,
    val autoLaunchAndRun: Boolean = true,
    val showFloatingLog: Boolean = true,
    val accountUsername: String = "",
    val accountPassword: String = "",
    val autoFillLogin: Boolean = false,
    val startStage: Int = 1,
    val savedAccounts: List<SavedAccount> = emptyList(),
    val accountServerUrl: String = "",
    val accountServerApiKey: String = "",
    val isSyncingAccounts: Boolean = false,
    val stepsJson: String = "",
    val stepsJsonError: String? = null,
    val isFetchingServerConfig: Boolean = false,
    val permissions: PermissionStatus = PermissionStatus()
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    val runtimeState: StateFlow<BotRuntimeState> = BotRepository.runtimeState
    val logs: StateFlow<List<BotLogEntry>> = BotRepository.logs

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    init {
        refreshPermissions()
        viewModelScope.launch {
            val loaded = BotRepository.ensureLoaded()
            applyConfigToUi(loaded)
        }
        viewModelScope.launch {
            BotRepository.config.collect { latest ->
                // Chỉ đồng bộ lại khi cấu hình thay đổi từ luồng chạy nền (ví dụ autoSyncOnRun)
                if (runtimeState.value.isRunning) {
                    applyConfigToUi(latest)
                }
            }
        }
    }

    fun refreshPermissions() {
        val status = PermissionUtils.checkAllPermissions(getApplication())
        _uiState.update { it.copy(permissions = status) }
    }

    fun onDownloadUrlChange(value: String) {
        _uiState.update { it.copy(downloadUrl = value) }
    }

    fun onRemoteConfigUrlChange(value: String) {
        _uiState.update { it.copy(remoteConfigUrl = value) }
    }

    fun onTargetPackageChange(value: String) {
        _uiState.update { it.copy(targetPackage = value) }
    }

    fun onStepDelaySecondsChange(value: String) {
        _uiState.update { it.copy(stepDelaySecondsText = value) }
    }

    fun onInstallTimeoutSecondsChange(value: String) {
        _uiState.update { it.copy(installTimeoutSecondsText = value) }
    }

    fun onAutoSyncOnRunChange(enabled: Boolean) {
        _uiState.update { it.copy(autoSyncOnRun = enabled) }
    }

    fun onAutoConfirmInstallChange(enabled: Boolean) {
        _uiState.update { it.copy(autoConfirmInstall = enabled) }
    }

    fun onAutoLaunchAndRunChange(enabled: Boolean) {
        _uiState.update { it.copy(autoLaunchAndRun = enabled) }
    }

    fun onShowFloatingLogChange(enabled: Boolean) {
        _uiState.update { it.copy(showFloatingLog = enabled) }
    }

    fun onAccountUsernameChange(value: String) {
        _uiState.update { it.copy(accountUsername = value) }
    }

    fun onAccountPasswordChange(value: String) {
        _uiState.update { it.copy(accountPassword = value) }
    }

    fun onAutoFillLoginChange(enabled: Boolean) {
        _uiState.update { it.copy(autoFillLogin = enabled) }
    }

    fun onStartStageChange(stage: Int) {
        _uiState.update { it.copy(startStage = stage.coerceIn(1, 3)) }
    }

    fun saveAccountLocally() {
        val user = _uiState.value.accountUsername.trim()
        val pass = _uiState.value.accountPassword
        if (user.isBlank() || pass.isBlank()) {
            emitMessage("Vui lòng nhập đầy đủ Tài khoản và Mật khẩu trước khi lưu.")
            return
        }
        viewModelScope.launch {
            val updated = BotRepository.saveAccountLocally(user, pass)
            _uiState.update {
                it.copy(
                    accountUsername = updated.accountUsername,
                    accountPassword = updated.accountPassword,
                    savedAccounts = updated.savedAccounts
                )
            }
            BotRepository.logSuccess("Đã lưu tài khoản '$user' vào bộ nhớ cục bộ.")
            emitMessage("Đã lưu tài khoản '$user' lên cục bộ.")
        }
    }

    fun selectSavedAccount(account: SavedAccount) {
        viewModelScope.launch {
            val updated = BotRepository.selectSavedAccount(account)
            _uiState.update {
                it.copy(
                    accountUsername = updated.accountUsername,
                    accountPassword = updated.accountPassword
                )
            }
            emitMessage("Đã chọn tài khoản '${account.username}'.")
        }
    }

    fun deleteSavedAccount(username: String) {
        viewModelScope.launch {
            val updated = BotRepository.deleteSavedAccount(username)
            _uiState.update { it.copy(savedAccounts = updated.savedAccounts) }
            emitMessage("Đã xóa tài khoản '$username' khỏi danh sách lưu.")
        }
    }

    fun clearAccountFields() {
        _uiState.update { it.copy(accountUsername = "", accountPassword = "") }
    }

    fun onAccountServerUrlChange(value: String) {
        _uiState.update { it.copy(accountServerUrl = value) }
    }

    fun onAccountServerApiKeyChange(value: String) {
        _uiState.update { it.copy(accountServerApiKey = value) }
    }

    fun pushAccountsToServer() {
        val state = _uiState.value
        val url = state.accountServerUrl.trim()
        if (url.isBlank()) {
            emitMessage("Vui lòng nhập Link API máy chủ lưu tài khoản.")
            return
        }
        if (state.isSyncingAccounts) return

        viewModelScope.launch {
            _uiState.update { it.copy(isSyncingAccounts = true) }
            BotRepository.saveAccountServerSettings(url, state.accountServerApiKey)

            // Nếu đang nhập dở TK & MK ở ô trên thì lưu luôn vào danh sách trước khi đẩy lên server
            val currentUser = state.accountUsername.trim()
            val currentPass = state.accountPassword
            val latestConfig = if (currentUser.isNotBlank() && currentPass.isNotBlank()) {
                BotRepository.saveAccountLocally(currentUser, currentPass)
            } else {
                BotRepository.ensureLoaded()
            }

            if (latestConfig.savedAccounts.isEmpty()) {
                _uiState.update { it.copy(isSyncingAccounts = false) }
                emitMessage("Chưa có tài khoản nào để đẩy lên máy chủ.")
                return@launch
            }

            _uiState.update { it.copy(savedAccounts = latestConfig.savedAccounts) }
            BotRepository.logInfo("Đang lưu ${latestConfig.savedAccounts.size} tài khoản lên máy chủ...")
            val result = AccountSyncClient.pushAccounts(
                serverUrl = url,
                apiKey = state.accountServerApiKey,
                accounts = latestConfig.savedAccounts
            )
            result.onSuccess {
                BotRepository.logSuccess("Đã lưu ${latestConfig.savedAccounts.size} tài khoản lên máy chủ thành công!")
                emitMessage("Đã lưu ${latestConfig.savedAccounts.size} tài khoản lên máy chủ.")
            }.onFailure { err ->
                val msg = err.message ?: "Lỗi kết nối máy chủ"
                BotRepository.logError("Lưu tài khoản lên máy chủ thất bại: $msg")
                emitMessage("Lưu lên máy chủ thất bại: $msg")
            }
            _uiState.update { it.copy(isSyncingAccounts = false) }
        }
    }

    fun pullAccountsFromServer() {
        val state = _uiState.value
        val url = state.accountServerUrl.trim()
        if (url.isBlank()) {
            emitMessage("Vui lòng nhập Link API máy chủ lưu tài khoản.")
            return
        }
        if (state.isSyncingAccounts) return

        viewModelScope.launch {
            _uiState.update { it.copy(isSyncingAccounts = true) }
            BotRepository.saveAccountServerSettings(url, state.accountServerApiKey)
            BotRepository.logInfo("Đang tải danh sách tài khoản từ máy chủ...")
            val result = AccountSyncClient.pullAccounts(
                serverUrl = url,
                apiKey = state.accountServerApiKey
            )
            result.onSuccess { remoteList ->
                if (remoteList.isEmpty()) {
                    emitMessage("Máy chủ chưa có tài khoản nào.")
                } else {
                    val updated = BotRepository.mergePulledAccounts(remoteList)
                    _uiState.update {
                        it.copy(
                            savedAccounts = updated.savedAccounts,
                            accountUsername = updated.accountUsername,
                            accountPassword = updated.accountPassword
                        )
                    }
                    BotRepository.logSuccess("Đã tải ${remoteList.size} tài khoản từ máy chủ.")
                    emitMessage("Đã tải ${remoteList.size} tài khoản từ máy chủ về máy.")
                }
            }.onFailure { err ->
                val msg = err.message ?: "Lỗi kết nối máy chủ"
                BotRepository.logError("Tải tài khoản từ máy chủ thất bại: $msg")
                emitMessage("Tải từ máy chủ thất bại: $msg")
            }
            _uiState.update { it.copy(isSyncingAccounts = false) }
        }
    }

    fun onStepsJsonChange(value: String) {
        val validation = BotSchemaParser.parseStepsArray(value)
        _uiState.update {
            it.copy(
                stepsJson = value,
                stepsJsonError = validation.exceptionOrNull()?.message
            )
        }
    }

    fun formatStepsJson() {
        val current = _uiState.value.stepsJson
        val formatted = BotSchemaParser.formatStepsJson(current)
        formatted.onSuccess { pretty ->
            _uiState.update { it.copy(stepsJson = pretty, stepsJsonError = null) }
            emitMessage("Đã định dạng lại JSON hợp lệ.")
        }.onFailure { err ->
            _uiState.update { it.copy(stepsJsonError = err.message) }
            emitMessage("JSON không hợp lệ: ${err.message}")
        }
    }

    fun fetchConfigFromServer() {
        val url = _uiState.value.remoteConfigUrl.trim()
        if (url.isBlank() || RemoteConfigClient.isPlaceholderOrEmpty(url)) {
            emitMessage("Vui lòng nhập link Remote Config JSON hợp lệ.")
            return
        }
        if (_uiState.value.isFetchingServerConfig) return

        viewModelScope.launch {
            _uiState.update { it.copy(isFetchingServerConfig = true) }
            BotRepository.logInfo("Đang tải cấu hình từ server: $url")
            val result = RemoteConfigClient.fetchRemoteConfig(url)
            result.onSuccess { (payload, steps) ->
                val updated = BotRepository.applyRemoteConfig(payload, url)
                applyConfigToUi(updated)
                BotRepository.logSuccess(
                    "Đã tải cấu hình từ server (v${payload.configVersion}, ${steps.size} bước)."
                )
                emitMessage("Đã tải & điền cấu hình từ server (${steps.size} bước).")
            }.onFailure { err ->
                val msg = err.message ?: "Lỗi không xác định"
                BotRepository.logError("Lỗi tải cấu hình server: $msg")
                emitMessage("Tải cấu hình thất bại: $msg")
            }
            _uiState.update { it.copy(isFetchingServerConfig = false) }
        }
    }

    fun saveConfig(showToast: Boolean = true): BotConfig? {
        val built = buildValidatedConfig() ?: return null
        viewModelScope.launch {
            BotRepository.saveConfig(built)
            _uiState.update { it.copy(savedAccounts = BotRepository.config.value.savedAccounts) }
            BotRepository.logInfo("Đã lưu cấu hình cục bộ.")
            if (showToast) {
                emitMessage("Đã lưu cấu hình thành công.")
            }
        }
        return built
    }

    fun startBot() {
        refreshPermissions()
        val permissions = _uiState.value.permissions
        if (!permissions.accessibilityEnabled) {
            emitMessage("Chưa bật Quyền Trợ năng (Accessibility Service). Vui lòng bật trước khi chạy!")
            BotRepository.logWarn("Từ chối chạy: chưa bật Quyền Trợ năng.")
            return
        }

        val validatedConfig = buildValidatedConfig() ?: return
        viewModelScope.launch {
            if (BotAccessibilityService.instance == null) {
                BotRepository.logInfo("Đang chờ hệ thống kết nối lại dịch vụ Trợ năng...")
                repeat(10) {
                    if (BotAccessibilityService.instance != null) return@repeat
                    delay(200L)
                }
            }

            if (BotAccessibilityService.instance == null) {
                emitMessage("Android chưa kết nối lại Trợ năng sau khi cập nhật APK. Hãy tắt rồi bật lại AutoFlowBot trong Cài đặt Trợ năng!")
                BotRepository.logWarn("Quyền Trợ năng đang bật nhưng hệ thống chưa gắn lại service. Đang mở Cài đặt Trợ năng...")
                runCatching { PermissionUtils.openAccessibilitySettings(getApplication()) }
                return@launch
            }

            BotRepository.saveConfig(validatedConfig)
            BotEngine.start(
                context = getApplication(),
                serviceProvider = { BotAccessibilityService.instance },
                configOverride = validatedConfig
            )
        }
    }

    fun emergencyStop() {
        BotEngine.emergencyStop()
        emitMessage("Đã gửi lệnh dừng khẩn cấp.")
    }

    fun clearLogs() {
        BotRepository.clearLogs()
    }

    private fun buildValidatedConfig(): BotConfig? {
        val state = _uiState.value

        val delaySec = state.stepDelaySecondsText.trim().replace(',', '.').toDoubleOrNull()
        if (delaySec == null || delaySec < 0.1) {
            emitMessage("Thời gian chờ giữa các bước phải là số >= 0.1 giây.")
            return null
        }

        val installTimeoutSec = state.installTimeoutSecondsText.trim().toIntOrNull()
        if (installTimeoutSec == null || installTimeoutSec < 5) {
            emitMessage("Thời gian chờ tối đa khi cài app phải >= 5 giây.")
            return null
        }

        val stepsResult = BotSchemaParser.parseStepsArray(state.stepsJson)
        if (stepsResult.isFailure) {
            val errMsg = stepsResult.exceptionOrNull()?.message ?: "Cú pháp JSON không hợp lệ"
            _uiState.update { it.copy(stepsJsonError = errMsg) }
            emitMessage("Lỗi JSON bước thao tác: $errMsg")
            return null
        }

        _uiState.update { it.copy(stepsJsonError = null) }

        return BotConfig(
            remoteConfigUrl = state.remoteConfigUrl.trim(),
            downloadUrl = state.downloadUrl.trim(),
            targetPackage = state.targetPackage.trim(),
            stepDelayMs = (delaySec * 1000.0).toLong().coerceAtLeast(100L),
            installTimeoutSec = installTimeoutSec,
            autoSyncOnRun = state.autoSyncOnRun,
            autoConfirmInstall = state.autoConfirmInstall,
            autoLaunchAndRun = state.autoLaunchAndRun,
            showFloatingLog = state.showFloatingLog,
            accountUsername = state.accountUsername.trim(),
            accountPassword = state.accountPassword,
            autoFillLogin = state.autoFillLogin,
            startStage = state.startStage.coerceIn(1, 3),
            savedAccounts = state.savedAccounts,
            accountServerUrl = state.accountServerUrl.trim(),
            accountServerApiKey = state.accountServerApiKey.trim(),
            stepsJson = state.stepsJson.trim()
        )
    }

    private fun applyConfigToUi(config: BotConfig) {
        val secondsStr = if (config.stepDelayMs % 1000L == 0L) {
            (config.stepDelayMs / 1000L).toString()
        } else {
            String.format(Locale.US, "%.1f", config.stepDelayMs / 1000.0)
        }
        val validation = BotSchemaParser.parseStepsArray(config.stepsJson)
        _uiState.update {
            it.copy(
                downloadUrl = config.downloadUrl,
                remoteConfigUrl = config.remoteConfigUrl,
                targetPackage = config.targetPackage,
                stepDelaySecondsText = secondsStr,
                installTimeoutSecondsText = config.installTimeoutSec.toString(),
                autoSyncOnRun = config.autoSyncOnRun,
                autoConfirmInstall = config.autoConfirmInstall,
                autoLaunchAndRun = config.autoLaunchAndRun,
                showFloatingLog = config.showFloatingLog,
                accountUsername = config.accountUsername,
                accountPassword = config.accountPassword,
                autoFillLogin = config.autoFillLogin,
                startStage = config.startStage.coerceIn(1, 2),
                savedAccounts = config.savedAccounts,
                accountServerUrl = config.accountServerUrl,
                accountServerApiKey = config.accountServerApiKey,
                stepsJson = config.stepsJson,
                stepsJsonError = validation.exceptionOrNull()?.message
            )
        }
    }

    private fun emitMessage(msg: String) {
        _messages.tryEmit(msg)
    }
}
