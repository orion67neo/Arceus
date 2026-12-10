package com.autoflowbot.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import com.autoflowbot.data.BotRepository
import com.autoflowbot.engine.BotEngine

class BotAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        BotRepository.setServiceConnected(true)
        BotRepository.logSuccess("Dịch vụ Trợ năng (AccessibilityService) đã kết nối.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Các bước tự động hóa được xử lý bất đồng bộ trên luồng nền trong BotEngine
        // để đảm bảo không bao giờ chặn Main Thread.
    }

    override fun onInterrupt() {
        BotRepository.logWarn("Dịch vụ Trợ năng bị hệ thống tạm ngắt.")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearInstance()
        super.onDestroy()
    }

    private fun clearInstance() {
        if (instance === this) {
            instance = null
        }
        BotRepository.setServiceConnected(false)
        if (BotRepository.runtimeState.value.isRunning) {
            BotEngine.emergencyStop()
        }
    }

    companion object {
        @Volatile
        var instance: BotAccessibilityService? = null
            private set
    }
}
