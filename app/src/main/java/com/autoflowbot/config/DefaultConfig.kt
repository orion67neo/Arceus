package com.autoflowbot.config

/**
 * Cấu hình mặc định được đóng gói sẵn trong APK.
 * Chỉnh sửa các hằng số tại đây trước khi build APK để cài sang máy mới chạy ngay.
 */
object DefaultConfig {
    const val DEFAULT_CONFIG_VERSION: Int = 85

    const val DEFAULT_TELEGRAM_BOT_TOKEN: String = "9210026790:AAHshORdvP-u2yUC874TILzb-gtySHglf-Y"

    const val DEFAULT_TELEGRAM_CHAT_ID: String = "7393955366"

    const val DEFAULT_DISCORD_WEBHOOK_URL: String =
        "https://discord.com/api/webhooks/1045997054486401024/2Nn8cYrcVFDCf1JOngZ6oEwN00ONFyiuS1XMPfjm0NzmUzodqwg8N-S-YdF8d3SI4K-7"

    const val DEFAULT_REMOTE_CONFIG_URL: String =
        "https://raw.githubusercontent.com/orion67neo/Arceus/main/bot-config.json"

    const val DEFAULT_ACCOUNT_SERVER_URL: String =
        "https://raw.githubusercontent.com/orion67neo/Arceus/main/accounts.json"

    const val DEFAULT_DOWNLOAD_URL: String = "https://android.spdmteam.com/"

    const val DEFAULT_TARGET_PACKAGE: String = "[VÍ DỤ: com.example.targetapp]"

    const val DEFAULT_STEP_DELAY_MS: Long = 800L

    const val DEFAULT_INSTALL_TIMEOUT_SEC: Int = 300

    const val DEFAULT_AUTO_SYNC_ON_RUN: Boolean = false

    const val DEFAULT_AUTO_CONFIRM_INSTALL: Boolean = true

    const val DEFAULT_AUTO_LAUNCH_AND_RUN: Boolean = true

    const val DEFAULT_SHOW_FLOATING_LOG: Boolean = true

    const val DEFAULT_ACCOUNT_USERNAME: String = "Pleta1212"

    const val DEFAULT_ACCOUNT_PASSWORD: String = "qweasdzxc123"

    const val DEFAULT_AUTO_FILL_LOGIN: Boolean = false

    val DEFAULT_STEPS_JSON: String = """
        [
          { "action": "wait", "ms": 2000 },
          { "action": "click_text", "value": "Cho phép|Allow", "timeout_ms": 6000 },
          { "action": "close_app", "value": "com.roblox.client" },
          { "action": "wait", "ms": 2000 },
          { "action": "open_url", "value": "https://www.roblox.com/vi", "target_id": "com.android.chrome" },
          { "action": "click_text", "value": "Tiếp tục trong trình duyệt|Continue in browser", "expect_text": "Đăng nhập vào Roblox|Login to Roblox|Mật khẩu|Password|Finish Account Set Up|Friends (|Bạn bè (", "timeout_ms": 30000 },
          { "action": "ensure_web_login", "index": 10 },
          { "action": "click_text", "value": "Settings|Cài đặt", "target_id": "navbar-settings|nav-settings", "expect_text": "Quick Sign In|Quick Sign-in|Đăng nhập nhanh|Logout", "timeout_ms": 30000, "x_pct": 0.928, "y_pct": 0.176 },
          { "action": "click_text", "value": "Quick Sign In|Quick Sign-in|Đăng nhập nhanh", "expect_text": "Enter code|Sign in on another device|Nhập mã", "timeout_ms": 20000 },
          { "action": "wait", "ms": 1000 },
          { "action": "home" },
          { "action": "launch_app", "value": "com.roblox.client" },
          { "action": "wait", "ms": 2000 },
          { "action": "click_text", "value": "Đăng nhập|Log In|Sign In", "expect_text": "Đăng nhập nhanh|Quick Sign-in|Quick Sign In|Tiếp theo|HOẶC", "timeout_ms": 20000, "x_pct": 0.5, "y_pct": 0.865 },
          { "action": "wait", "ms": 1200 },
          { "action": "read_quick_code", "timeout_ms": 30000 },
          { "action": "launch_app", "value": "com.android.chrome" },
          { "action": "input_text", "value": "{{quick_code}}", "hint": "Enter code|Nhập mã", "timeout_ms": 25000 },
          { "action": "click_text", "value": "Continue|Tiếp tục", "expect_text": "Confirm|Xác nhận", "timeout_ms": 20000 },
          { "action": "click_text", "value": "Confirm|Xác nhận", "expect_text": "OK|Đồng ý", "timeout_ms": 20000 },
          { "action": "click_text", "value": "OK|Đồng ý", "timeout_ms": 20000 }
        ]
    """.trimIndent()
}
