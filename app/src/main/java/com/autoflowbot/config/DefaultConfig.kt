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

    const val DEFAULT_ACCOUNT_USERNAME: String = ""

    const val DEFAULT_ACCOUNT_PASSWORD: String = ""

    const val DEFAULT_AUTO_FILL_LOGIN: Boolean = false

    val DEFAULT_STEPS_JSON: String = """
        [
          { "action": "wait", "ms": 3000 },
          { "action": "click_text", "value": "Cho phép|Allow", "timeout_ms": 8000 },
          { "action": "wait_text", "value": "Đăng nhập|Log In|Tạo Tài khoản|Create Account|Sign Up|Sign In", "timeout_ms": 30000 },
          { "action": "open_url", "value": "https://www.roblox.com/vi", "target_id": "com.android.chrome" },
          { "action": "wait", "ms": 2500 },
          { "action": "click_text", "value": "Tiếp tục trong trình duyệt|Continue in browser", "timeout_ms": 12000 },
          { "action": "wait", "ms": 1500 },
          { "action": "input_text", "value": "{{username}}", "hint": "Tên người dùng|Username|Email", "timeout_ms": 10000 },
          { "action": "input_text", "value": "{{password}}", "hint": "Mật khẩu|Password", "timeout_ms": 10000 },
          { "action": "click_text", "value": "Đăng nhập|Log In|Sign In", "timeout_ms": 8000 },
          { "action": "wait", "ms": 3000 },
          { "action": "click_text", "value": "Continue in browser|Tiếp tục trong trình duyệt", "timeout_ms": 10000 },
          { "action": "wait", "ms": 2500 },
          { "action": "click_text", "value": "Settings|Cài đặt", "target_id": "nav-settings", "timeout_ms": 10000 },
          { "action": "wait", "ms": 1000 },
          { "action": "click_text", "value": "Quick Sign In|Quick Sign-in|Đăng nhập nhanh", "timeout_ms": 8000 },
          { "action": "wait", "ms": 1500 },
          { "action": "home" },
          { "action": "wait", "ms": 1000 },
          { "action": "launch_app", "value": "com.roblox.client" },
          { "action": "wait", "ms": 2500 },
          { "action": "click_text", "value": "Đăng nhập|Log In|Sign In", "timeout_ms": 10000 },
          { "action": "wait", "ms": 1500 },
          { "action": "click_text", "value": "Đăng nhập nhanh|Quick Sign-in|Quick Sign In", "timeout_ms": 10000 },
          { "action": "wait", "ms": 1500 },
          { "action": "read_quick_code", "timeout_ms": 10000 },
          { "action": "launch_app", "value": "com.android.chrome" },
          { "action": "wait", "ms": 1500 },
          { "action": "input_text", "value": "{{quick_code}}", "hint": "Enter code|Nhập mã", "timeout_ms": 10000 },
          { "action": "wait", "ms": 800 },
          { "action": "click_text", "value": "Continue|Tiếp tục", "timeout_ms": 8000 },
          { "action": "wait", "ms": 1500 },
          { "action": "click_text", "value": "Confirm|Xác nhận", "timeout_ms": 8000 },
          { "action": "wait", "ms": 1500 },
          { "action": "click_text", "value": "OK|Đồng ý", "timeout_ms": 8000 }
        ]
    """.trimIndent()
}
