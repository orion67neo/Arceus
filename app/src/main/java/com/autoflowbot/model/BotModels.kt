package com.autoflowbot.model

enum class BotStatus(val label: String) {
    IDLE("Sẵn sàng"),
    SYNCING_CONFIG("Đang đồng bộ cấu hình"),
    DOWNLOADING("Đang tải APK"),
    INSTALLING("Đang chờ cài đặt"),
    LAUNCHING_TARGET("Đang mở ứng dụng đích"),
    RUNNING_STEPS("Đang chạy thao tác"),
    PAUSED("Đang tạm dừng"),
    COMPLETED("Hoàn tất"),
    STOPPED("Đã dừng"),
    ERROR("Gặp lỗi")
}

data class BotRuntimeState(
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val pauseRequested: Boolean = false,
    val status: BotStatus = BotStatus.IDLE,
    val currentStepDescription: String = "Chưa chạy",
    val currentStepIndex: Int = 0,
    val totalSteps: Int = 0,
    val serviceConnected: Boolean = false
)

enum class LogLevel {
    INFO,
    SUCCESS,
    WARN,
    ERROR
}

data class BotLogEntry(
    val id: Long,
    val timestamp: String,
    val level: LogLevel,
    val message: String
)

data class PermissionStatus(
    val accessibilityEnabled: Boolean = false,
    val canInstallPackages: Boolean = false,
    val ignoringBatteryOptimizations: Boolean = false
)
