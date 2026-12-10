package com.autoflowbot.config

/**
 * Cấu hình mặc định được đóng gói sẵn trong APK.
 * Chỉnh sửa các hằng số tại đây trước khi build APK để cài sang máy mới chạy ngay.
 */
object DefaultConfig {
    const val DEFAULT_REMOTE_CONFIG_URL: String =
        "https://raw.githubusercontent.com/orion67neo/Arceus/main/bot-config.json"

    const val DEFAULT_DOWNLOAD_URL: String = "https://v5.spdmteam.com/"

    const val DEFAULT_TARGET_PACKAGE: String = "[VÍ DỤ: com.example.targetapp]"

    const val DEFAULT_STEP_DELAY_MS: Long = 2500L

    const val DEFAULT_INSTALL_TIMEOUT_SEC: Int = 300

    const val DEFAULT_AUTO_SYNC_ON_RUN: Boolean = false

    const val DEFAULT_AUTO_CONFIRM_INSTALL: Boolean = true

    const val DEFAULT_AUTO_LAUNCH_AND_RUN: Boolean = true

    const val DEFAULT_SHOW_FLOATING_LOG: Boolean = true

    val DEFAULT_STEPS_JSON: String = """
        [
          {
            "action": "wait",
            "ms": 3000
          },
          {
            "action": "click_text",
            "value": "Cho phép|Allow",
            "timeout_ms": 8000
          },
          {
            "action": "click_id",
            "value": "com.example.targetapp:id/btn_next",
            "timeout_ms": 8000
          },
          {
            "action": "input_text",
            "value": "noi_dung_can_dien",
            "target_id": "com.example.targetapp:id/edt_input",
            "index": 0
          },
          {
            "action": "swipe",
            "x1": 500,
            "y1": 1500,
            "x2": 500,
            "y2": 400,
            "duration_ms": 400
          },
          {
            "action": "click_coord",
            "x": 540,
            "y": 1200
          },
          {
            "action": "back"
          },
          {
            "action": "home"
          },
          {
            "action": "launch_app",
            "value": "com.example.targetapp"
          }
        ]
    """.trimIndent()
}
