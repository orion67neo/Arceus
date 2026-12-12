package com.autoflowbot.model

import com.autoflowbot.config.DefaultConfig
import kotlinx.serialization.Serializable

@Serializable
data class SavedAccount(
    val username: String,
    val password: String
)

data class BotConfig(
    val remoteConfigUrl: String = DefaultConfig.DEFAULT_REMOTE_CONFIG_URL,
    val downloadUrl: String = DefaultConfig.DEFAULT_DOWNLOAD_URL,
    val targetPackage: String = DefaultConfig.DEFAULT_TARGET_PACKAGE,
    val stepDelayMs: Long = DefaultConfig.DEFAULT_STEP_DELAY_MS,
    val installTimeoutSec: Int = DefaultConfig.DEFAULT_INSTALL_TIMEOUT_SEC,
    val autoSyncOnRun: Boolean = DefaultConfig.DEFAULT_AUTO_SYNC_ON_RUN,
    val autoConfirmInstall: Boolean = DefaultConfig.DEFAULT_AUTO_CONFIRM_INSTALL,
    val autoLaunchAndRun: Boolean = DefaultConfig.DEFAULT_AUTO_LAUNCH_AND_RUN,
    val showFloatingLog: Boolean = DefaultConfig.DEFAULT_SHOW_FLOATING_LOG,
    val accountUsername: String = DefaultConfig.DEFAULT_ACCOUNT_USERNAME,
    val accountPassword: String = DefaultConfig.DEFAULT_ACCOUNT_PASSWORD,
    val autoFillLogin: Boolean = DefaultConfig.DEFAULT_AUTO_FILL_LOGIN,
    val startStage: Int = 1,
    val savedAccounts: List<SavedAccount> = emptyList(),
    val accountServerUrl: String = DefaultConfig.DEFAULT_ACCOUNT_SERVER_URL,
    val accountServerApiKey: String = "",
    val stepsJson: String = DefaultConfig.DEFAULT_STEPS_JSON
)
