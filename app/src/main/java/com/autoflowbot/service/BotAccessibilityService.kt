package com.autoflowbot.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import com.autoflowbot.data.BotRepository
import com.autoflowbot.engine.BotEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class BotAccessibilityService : AccessibilityService() {

    private var serviceScope: CoroutineScope? = null
    private var overlayManager: FloatingLogOverlayManager? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        BotRepository.setServiceConnected(true)
        BotRepository.logSuccess("Dịch vụ Trợ năng (AccessibilityService) đã kết nối.")

        startOverlayObserver()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Các bước tự động hóa được xử lý bất đồng bộ trên luồng nền trong BotEngine
        // để đảm bảo không bao giờ chặn Main Thread.
    }

    override fun onInterrupt() {
        BotRepository.logWarn("Dịch vụ Trợ năng bị hệ thống tạm ngắt.")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanup()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    private fun startOverlayObserver() {
        serviceScope?.cancel()
        overlayManager?.destroy()

        val manager = FloatingLogOverlayManager(this)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        overlayManager = manager
        serviceScope = scope

        scope.launch {
            combine(
                BotRepository.config,
                BotRepository.runtimeState,
                BotRepository.logs
            ) { config, runtimeState, logs ->
                Triple(config.showFloatingLog, runtimeState, logs)
            }.collect { (enabled, runtimeState, logs) ->
                manager.update(
                    enabled = enabled,
                    runtimeState = runtimeState,
                    logs = logs
                )
            }
        }
    }

    private fun cleanup() {
        if (instance === this) {
            instance = null
        }
        serviceScope?.cancel()
        serviceScope = null
        overlayManager?.destroy()
        overlayManager = null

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
