package com.autoflowbot.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.autoflowbot.config.DefaultConfig
import com.autoflowbot.model.BotConfig
import com.autoflowbot.model.BotLogEntry
import com.autoflowbot.model.BotRuntimeState
import com.autoflowbot.model.BotSchemaParser
import com.autoflowbot.model.BotStatus
import com.autoflowbot.model.LogLevel
import com.autoflowbot.model.RemoteConfigPayload
import com.autoflowbot.model.SavedAccount
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

private val Context.botDataStore: DataStore<Preferences> by preferencesDataStore(name = "autoflow_bot_prefs")

object BotRepository {
    private const val MAX_LOGS = 300

    private val KEY_INITIALIZED = booleanPreferencesKey("initialized")
    private val KEY_BUNDLED_CONFIG_VERSION = intPreferencesKey("bundled_config_version")
    private val KEY_REMOTE_CONFIG_URL = stringPreferencesKey("remote_config_url")
    private val KEY_DOWNLOAD_URL = stringPreferencesKey("download_url")
    private val KEY_TARGET_PACKAGE = stringPreferencesKey("target_package")
    private val KEY_STEP_DELAY_MS = longPreferencesKey("step_delay_ms")
    private val KEY_INSTALL_TIMEOUT_SEC = intPreferencesKey("install_timeout_sec")
    private val KEY_AUTO_SYNC_ON_RUN = booleanPreferencesKey("auto_sync_on_run")
    private val KEY_AUTO_CONFIRM_INSTALL = booleanPreferencesKey("auto_confirm_install")
    private val KEY_AUTO_LAUNCH_AND_RUN = booleanPreferencesKey("auto_launch_and_run")
    private val KEY_SHOW_FLOATING_LOG = booleanPreferencesKey("show_floating_log")
    private val KEY_ACCOUNT_USERNAME = stringPreferencesKey("account_username")
    private val KEY_ACCOUNT_PASSWORD = stringPreferencesKey("account_password")
    private val KEY_AUTO_FILL_LOGIN = booleanPreferencesKey("auto_fill_login")
    private val KEY_START_STAGE = intPreferencesKey("start_stage")
    private val KEY_SAVED_ACCOUNTS_JSON = stringPreferencesKey("saved_accounts_json")
    private val KEY_ACCOUNT_SERVER_URL = stringPreferencesKey("account_server_url")
    private val KEY_ACCOUNT_SERVER_API_KEY = stringPreferencesKey("account_server_api_key")
    private val KEY_STEPS_JSON = stringPreferencesKey("steps_json")

    private val accountJson = Json { ignoreUnknownKeys = true; prettyPrint = false }

    private lateinit var appContext: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logIdCounter = AtomicLong(1L)
    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    private val _config = MutableStateFlow(BotConfig())
    val config: StateFlow<BotConfig> = _config.asStateFlow()

    private val _runtimeState = MutableStateFlow(BotRuntimeState())
    val runtimeState: StateFlow<BotRuntimeState> = _runtimeState.asStateFlow()

    private val _logs = MutableStateFlow<List<BotLogEntry>>(emptyList())
    val logs: StateFlow<List<BotLogEntry>> = _logs.asStateFlow()

    @Volatile
    private var loaded = false

    fun init(context: Context) {
        if (!::appContext.isInitialized) {
            appContext = context.applicationContext
            scope.launch {
                ensureLoaded()
            }
        }
    }

    suspend fun ensureLoaded(): BotConfig {
        if (loaded) return _config.value
        val prefs = appContext.botDataStore.data.first()
        val isInit = prefs[KEY_INITIALIZED] ?: false
        val resolved = if (!isInit) {
            val restoredAccounts = readAccountsBackupFile().ifEmpty {
                if (DefaultConfig.DEFAULT_ACCOUNT_USERNAME.isNotBlank() &&
                    DefaultConfig.DEFAULT_ACCOUNT_PASSWORD.isNotBlank()
                ) {
                    listOf(
                        SavedAccount(
                            username = DefaultConfig.DEFAULT_ACCOUNT_USERNAME,
                            password = DefaultConfig.DEFAULT_ACCOUNT_PASSWORD
                        )
                    )
                } else {
                    emptyList()
                }
            }
            val firstAcc = restoredAccounts.firstOrNull()
            val defaults = BotConfig(
                accountUsername = firstAcc?.username ?: DefaultConfig.DEFAULT_ACCOUNT_USERNAME,
                accountPassword = firstAcc?.password ?: DefaultConfig.DEFAULT_ACCOUNT_PASSWORD,
                savedAccounts = restoredAccounts
            )
            persistConfig(defaults)
            defaults
        } else {
            val savedBundledVersion = prefs[KEY_BUNDLED_CONFIG_VERSION] ?: 0
            val needsBundledStepsUpgrade = savedBundledVersion < DefaultConfig.DEFAULT_CONFIG_VERSION
            val savedDownloadUrl = prefs[KEY_DOWNLOAD_URL] ?: DefaultConfig.DEFAULT_DOWNLOAD_URL
            val resolvedDownloadUrl = if (
                needsBundledStepsUpgrade &&
                savedDownloadUrl.equals("https://v5.spdmteam.com/", ignoreCase = true)
            ) {
                DefaultConfig.DEFAULT_DOWNLOAD_URL
            } else {
                savedDownloadUrl
            }
            val existingUser = prefs[KEY_ACCOUNT_USERNAME].orEmpty()
            val existingPass = prefs[KEY_ACCOUNT_PASSWORD].orEmpty()
            val resolvedUser = if (needsBundledStepsUpgrade && existingUser.isBlank()) {
                DefaultConfig.DEFAULT_ACCOUNT_USERNAME
            } else {
                prefs[KEY_ACCOUNT_USERNAME] ?: DefaultConfig.DEFAULT_ACCOUNT_USERNAME
            }
            val resolvedPass = if (needsBundledStepsUpgrade && existingUser.isBlank() && existingPass.isBlank()) {
                DefaultConfig.DEFAULT_ACCOUNT_PASSWORD
            } else {
                prefs[KEY_ACCOUNT_PASSWORD] ?: DefaultConfig.DEFAULT_ACCOUNT_PASSWORD
            }
            val baseAccounts = decodeSavedAccounts(prefs[KEY_SAVED_ACCOUNTS_JSON])
                .ifEmpty { readAccountsBackupFile() }
            val resolvedAccounts = if (
                needsBundledStepsUpgrade &&
                resolvedUser.isNotBlank() &&
                resolvedPass.isNotBlank() &&
                baseAccounts.none { it.username.equals(resolvedUser, ignoreCase = true) }
            ) {
                mergeAccountIntoList(baseAccounts, resolvedUser, resolvedPass)
            } else {
                baseAccounts
            }
            val loadedConfig = BotConfig(
                remoteConfigUrl = prefs[KEY_REMOTE_CONFIG_URL] ?: DefaultConfig.DEFAULT_REMOTE_CONFIG_URL,
                downloadUrl = resolvedDownloadUrl,
                targetPackage = prefs[KEY_TARGET_PACKAGE] ?: DefaultConfig.DEFAULT_TARGET_PACKAGE,
                stepDelayMs = prefs[KEY_STEP_DELAY_MS] ?: DefaultConfig.DEFAULT_STEP_DELAY_MS,
                installTimeoutSec = if (needsBundledStepsUpgrade) {
                    (prefs[KEY_INSTALL_TIMEOUT_SEC] ?: DefaultConfig.DEFAULT_INSTALL_TIMEOUT_SEC)
                        .coerceAtLeast(DefaultConfig.DEFAULT_INSTALL_TIMEOUT_SEC)
                } else {
                    prefs[KEY_INSTALL_TIMEOUT_SEC] ?: DefaultConfig.DEFAULT_INSTALL_TIMEOUT_SEC
                },
                autoSyncOnRun = prefs[KEY_AUTO_SYNC_ON_RUN] ?: DefaultConfig.DEFAULT_AUTO_SYNC_ON_RUN,
                autoConfirmInstall = prefs[KEY_AUTO_CONFIRM_INSTALL] ?: DefaultConfig.DEFAULT_AUTO_CONFIRM_INSTALL,
                autoLaunchAndRun = prefs[KEY_AUTO_LAUNCH_AND_RUN] ?: DefaultConfig.DEFAULT_AUTO_LAUNCH_AND_RUN,
                showFloatingLog = prefs[KEY_SHOW_FLOATING_LOG] ?: DefaultConfig.DEFAULT_SHOW_FLOATING_LOG,
                accountUsername = resolvedUser,
                accountPassword = resolvedPass,
                autoFillLogin = prefs[KEY_AUTO_FILL_LOGIN] ?: DefaultConfig.DEFAULT_AUTO_FILL_LOGIN,
                startStage = (prefs[KEY_START_STAGE] ?: 1).coerceIn(1, 3),
                savedAccounts = resolvedAccounts,
                accountServerUrl = (prefs[KEY_ACCOUNT_SERVER_URL] ?: "")
                    .ifBlank { DefaultConfig.DEFAULT_ACCOUNT_SERVER_URL },
                accountServerApiKey = prefs[KEY_ACCOUNT_SERVER_API_KEY] ?: "",
                stepsJson = if (needsBundledStepsUpgrade) {
                    DefaultConfig.DEFAULT_STEPS_JSON
                } else {
                    prefs[KEY_STEPS_JSON] ?: DefaultConfig.DEFAULT_STEPS_JSON
                }
            )
            if (needsBundledStepsUpgrade) {
                persistConfig(loadedConfig)
            }
            loadedConfig
        }
        _config.value = resolved
        loaded = true
        return resolved
    }

    suspend fun saveConfig(newConfig: BotConfig) {
        val mergedAccounts = mergeAccountIntoList(
            existing = newConfig.savedAccounts,
            username = newConfig.accountUsername.trim(),
            password = newConfig.accountPassword
        )
        val finalConfig = newConfig.copy(savedAccounts = mergedAccounts)
        persistConfig(finalConfig)
        writeAccountsBackupFile(mergedAccounts)
        _config.value = finalConfig
        loaded = true
    }

    suspend fun saveAccountLocally(username: String, password: String): BotConfig {
        val current = ensureLoaded()
        val cleanUser = username.trim()
        val updatedAccounts = mergeAccountIntoList(current.savedAccounts, cleanUser, password)
        val updated = current.copy(
            accountUsername = cleanUser,
            accountPassword = password,
            savedAccounts = updatedAccounts
        )
        persistConfig(updated)
        writeAccountsBackupFile(updatedAccounts)
        _config.value = updated
        loaded = true
        return updated
    }

    suspend fun selectSavedAccount(account: SavedAccount): BotConfig {
        val current = ensureLoaded()
        val updated = current.copy(
            accountUsername = account.username,
            accountPassword = account.password
        )
        persistConfig(updated)
        _config.value = updated
        loaded = true
        return updated
    }

    suspend fun deleteSavedAccount(username: String): BotConfig {
        val current = ensureLoaded()
        val remaining = current.savedAccounts.filterNot { it.username.equals(username, ignoreCase = true) }
        val updated = current.copy(savedAccounts = remaining)
        persistConfig(updated)
        writeAccountsBackupFile(remaining)
        _config.value = updated
        loaded = true
        return updated
    }

    suspend fun saveAccountServerSettings(url: String, apiKey: String): BotConfig {
        val current = ensureLoaded()
        val updated = current.copy(
            accountServerUrl = url.trim(),
            accountServerApiKey = apiKey.trim()
        )
        persistConfig(updated)
        _config.value = updated
        loaded = true
        return updated
    }

    suspend fun mergePulledAccounts(remoteAccounts: List<SavedAccount>): BotConfig {
        val current = ensureLoaded()
        var merged = current.savedAccounts
        for (acc in remoteAccounts.asReversed()) {
            merged = mergeAccountIntoList(merged, acc.username.trim(), acc.password)
        }
        val firstAcc = merged.firstOrNull()
        val updated = current.copy(
            savedAccounts = merged,
            accountUsername = current.accountUsername.ifBlank { firstAcc?.username.orEmpty() },
            accountPassword = current.accountPassword.ifBlank { firstAcc?.password.orEmpty() }
        )
        persistConfig(updated)
        writeAccountsBackupFile(merged)
        _config.value = updated
        loaded = true
        return updated
    }

    private fun mergeAccountIntoList(
        existing: List<SavedAccount>,
        username: String,
        password: String
    ): List<SavedAccount> {
        if (username.isBlank() || password.isBlank()) return existing
        val withoutDup = existing.filterNot { it.username.equals(username, ignoreCase = true) }
        return listOf(SavedAccount(username, password)) + withoutDup
    }

    private fun decodeSavedAccounts(raw: String?): List<SavedAccount> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            accountJson.decodeFromString<List<SavedAccount>>(raw)
        }.getOrDefault(emptyList())
    }

    private fun accountsBackupFile(): File = File(appContext.filesDir, "saved_accounts.json")

    private fun writeAccountsBackupFile(accounts: List<SavedAccount>) {
        runCatching {
            accountsBackupFile().writeText(accountJson.encodeToString(accounts))
        }
    }

    private fun readAccountsBackupFile(): List<SavedAccount> {
        return runCatching {
            val f = accountsBackupFile()
            if (f.exists()) decodeSavedAccounts(f.readText()) else emptyList()
        }.getOrDefault(emptyList())
    }

    suspend fun applyRemoteConfig(payload: RemoteConfigPayload, remoteUrl: String? = null): BotConfig {
        val current = ensureLoaded()
        val encodedSteps = BotSchemaParser.encodeSteps(payload.steps)
        val updated = current.copy(
            remoteConfigUrl = remoteUrl ?: current.remoteConfigUrl,
            downloadUrl = payload.downloadUrl.ifBlank { current.downloadUrl },
            targetPackage = payload.targetPackage.ifBlank { current.targetPackage },
            stepDelayMs = payload.defaultDelayMs.coerceAtLeast(100L),
            stepsJson = encodedSteps
        )
        saveConfig(updated)
        return updated
    }

    suspend fun resetToDefaults(): BotConfig {
        val defaults = BotConfig()
        saveConfig(defaults)
        return defaults
    }

    private suspend fun persistConfig(config: BotConfig) {
        appContext.botDataStore.edit { prefs ->
            prefs[KEY_INITIALIZED] = true
            prefs[KEY_BUNDLED_CONFIG_VERSION] = DefaultConfig.DEFAULT_CONFIG_VERSION
            prefs[KEY_REMOTE_CONFIG_URL] = config.remoteConfigUrl
            prefs[KEY_DOWNLOAD_URL] = config.downloadUrl
            prefs[KEY_TARGET_PACKAGE] = config.targetPackage
            prefs[KEY_STEP_DELAY_MS] = config.stepDelayMs
            prefs[KEY_INSTALL_TIMEOUT_SEC] = config.installTimeoutSec
            prefs[KEY_AUTO_SYNC_ON_RUN] = config.autoSyncOnRun
            prefs[KEY_AUTO_CONFIRM_INSTALL] = config.autoConfirmInstall
            prefs[KEY_AUTO_LAUNCH_AND_RUN] = config.autoLaunchAndRun
            prefs[KEY_SHOW_FLOATING_LOG] = config.showFloatingLog
            prefs[KEY_ACCOUNT_USERNAME] = config.accountUsername
            prefs[KEY_ACCOUNT_PASSWORD] = config.accountPassword
            prefs[KEY_AUTO_FILL_LOGIN] = config.autoFillLogin
            prefs[KEY_START_STAGE] = config.startStage.coerceIn(1, 3)
            prefs[KEY_SAVED_ACCOUNTS_JSON] = runCatching {
                accountJson.encodeToString(config.savedAccounts)
            }.getOrDefault("[]")
            prefs[KEY_ACCOUNT_SERVER_URL] = config.accountServerUrl
            prefs[KEY_ACCOUNT_SERVER_API_KEY] = config.accountServerApiKey
            prefs[KEY_STEPS_JSON] = config.stepsJson
        }
    }

    fun setServiceConnected(connected: Boolean) {
        _runtimeState.update { it.copy(serviceConnected = connected) }
    }

    fun updateRuntimeState(
        isRunning: Boolean? = null,
        isPaused: Boolean? = null,
        pauseRequested: Boolean? = null,
        status: BotStatus? = null,
        currentStepDescription: String? = null,
        currentStepIndex: Int? = null,
        totalSteps: Int? = null
    ) {
        _runtimeState.update { current ->
            current.copy(
                isRunning = isRunning ?: current.isRunning,
                isPaused = isPaused ?: current.isPaused,
                pauseRequested = pauseRequested ?: current.pauseRequested,
                status = status ?: current.status,
                currentStepDescription = currentStepDescription ?: current.currentStepDescription,
                currentStepIndex = currentStepIndex ?: current.currentStepIndex,
                totalSteps = totalSteps ?: current.totalSteps
            )
        }
    }

    fun logInfo(message: String) = appendLog(LogLevel.INFO, message)
    fun logSuccess(message: String) = appendLog(LogLevel.SUCCESS, message)
    fun logWarn(message: String) = appendLog(LogLevel.WARN, message)
    fun logError(message: String) = appendLog(LogLevel.ERROR, message)

    fun appendLog(level: LogLevel, message: String) {
        val entry = BotLogEntry(
            id = logIdCounter.getAndIncrement(),
            timestamp = LocalTime.now().format(timeFormatter),
            level = level,
            message = message
        )
        _logs.update { current ->
            val next = current + entry
            if (next.size > MAX_LOGS) next.drop(next.size - MAX_LOGS) else next
        }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }
}
