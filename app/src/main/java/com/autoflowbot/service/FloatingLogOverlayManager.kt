package com.autoflowbot.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.autoflowbot.data.BotRepository
import com.autoflowbot.engine.AccessibilityNodeExt
import com.autoflowbot.engine.BotEngine
import com.autoflowbot.model.BotLogEntry
import com.autoflowbot.model.BotRuntimeState
import com.autoflowbot.model.BotStatus
import com.autoflowbot.model.LogLevel

/**
 * Cửa sổ nổi dạng PiP hiển thị trạng thái & nhật ký trực tiếp đè lên các ứng dụng khác
 * thông qua TYPE_ACCESSIBILITY_OVERLAY (không cần xin thêm quyền SYSTEM_ALERT_WINDOW).
 */
class FloatingLogOverlayManager(private val context: Context) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootView: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var bodyContainer: LinearLayout? = null
    private var statusDotView: View? = null
    private var titleTextView: TextView? = null
    private var stepTextView: TextView? = null
    private var logScrollView: ScrollView? = null
    private var logTextView: TextView? = null
    private var collapseButton: TextView? = null
    private var pauseButton: TextView? = null
    private var stopButton: TextView? = null

    private var isAdded = false
    private var isCollapsed = false
    private var dismissedForCurrentRun = false
    private var wasRunning = false

    fun update(
        enabled: Boolean,
        runtimeState: BotRuntimeState,
        logs: List<BotLogEntry>
    ) {
        if (!enabled) {
            removeOverlay()
            wasRunning = runtimeState.isRunning
            return
        }

        if (runtimeState.isRunning && !wasRunning) {
            dismissedForCurrentRun = false
            isCollapsed = false
        }
        wasRunning = runtimeState.isRunning

        val shouldShow = !dismissedForCurrentRun && (
            runtimeState.isRunning ||
                (isAdded && runtimeState.status in setOf(BotStatus.COMPLETED, BotStatus.STOPPED, BotStatus.ERROR))
            )

        if (!shouldShow) {
            removeOverlay()
            return
        }

        if (!isAdded) {
            ensureCreatedAndAdded()
        }

        renderState(runtimeState, logs)
    }

    fun destroy() {
        removeOverlay()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureCreatedAndAdded() {
        if (isAdded) return

        val (screenW, screenH) = AccessibilityNodeExt.realScreenSize(context)
        val overlayWidth = minOf(dp(260), (screenW * 0.54f).toInt().coerceAtLeast(dp(180)))
        val logHeight = minOf(dp(130), (screenH * 0.16f).toInt().coerceAtLeast(dp(80)))

        val params = WindowManager.LayoutParams(
            overlayWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = (screenH - dp(210)).coerceAtLeast(dp(8))
        }

        val cardBg = GradientDrawable().apply {
            setColor(Color.parseColor("#EB111722"))
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), Color.parseColor("#447093C9"))
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            elevation = dp(8).toFloat()
        }

        // Thanh tiêu đề kéo thả được
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(8), dp(7))
            setBackgroundColor(Color.parseColor("#FF1B2436"))
        }

        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#69F0AE"))
            }
        }
        header.addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)).apply {
            marginEnd = dp(6)
        })

        val title = TextView(context).apply {
            text = "AutoFlowBot"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val btnPause = TextView(context).apply {
            text = "Tạm dừng"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FFEF6C00"))
                cornerRadius = dp(6).toFloat()
            }
            setOnClickListener {
                BotEngine.togglePause()
            }
        }
        header.addView(btnPause, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(5) })

        val btnStop = TextView(context).apply {
            text = "Dừng"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FFC62828"))
                cornerRadius = dp(6).toFloat()
            }
            setOnClickListener {
                BotEngine.emergencyStop()
            }
        }
        header.addView(btnStop, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6) })

        val btnCollapse = TextView(context).apply {
            text = "–"
            setTextColor(Color.parseColor("#CFD8DC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            setOnClickListener {
                isCollapsed = !isCollapsed
                applyCollapsedUi()
            }
        }
        header.addView(btnCollapse)

        val btnClose = TextView(context).apply {
            text = "×"
            setTextColor(Color.parseColor("#CFD8DC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(7), dp(2), dp(5), dp(2))
            setOnClickListener {
                dismissedForCurrentRun = true
                removeOverlay()
            }
        }
        header.addView(btnClose)

        // Hỗ trợ kéo cửa sổ PiP trên màn hình (trả true ở ACTION_DOWN để nhận ACTION_MOVE)
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        val dragListener = View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    params.x = startX + dx
                    params.y = startY + dy
                    if (isAdded) {
                        runCatching { windowManager.updateViewLayout(root, params) }
                        updateOverlayBounds(root, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isAdded) updateOverlayBounds(root, params)
                    true
                }
                else -> false
            }
        }
        header.setOnTouchListener(dragListener)
        title.setOnTouchListener(dragListener)

        root.addView(header, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(8))
        }

        val stepText = TextView(context).apply {
            setTextColor(Color.parseColor("#90CAF9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(null, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        body.addView(stepText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(4) })

        val logTv = TextView(context).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setLineSpacing(dp(2).toFloat(), 1f)
        }

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            addView(logTv, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        body.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            logHeight
        ))

        root.addView(body, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        runCatching {
            windowManager.addView(root, params)
        rootView = root
        layoutParams = params
        bodyContainer = body
        statusDotView = dot
        titleTextView = title
        stepTextView = stepText
        logScrollView = scroll
        logTextView = logTv
        collapseButton = btnCollapse
        pauseButton = btnPause
        stopButton = btnStop
        isAdded = true
        activeInstance = this
        activeOverlayView = root
        applyCollapsedUi()
        root.post { updateOverlayBounds(root, params) }
        }.onFailure { err ->
            BotRepository.logWarn("Không thể mở cửa sổ nổi PiP: ${err.message}")
        }
    }

    private fun applyCollapsedUi() {
        bodyContainer?.visibility = if (isCollapsed) View.GONE else View.VISIBLE
        collapseButton?.text = if (isCollapsed) "+" else "–"
    }

    private fun renderState(runtimeState: BotRuntimeState, logs: List<BotLogEntry>) {
        val dotColor = when (runtimeState.status) {
            BotStatus.COMPLETED -> "#69F0AE"
            BotStatus.ERROR -> "#FF8A80"
            BotStatus.STOPPED, BotStatus.PAUSED -> "#FFD54F"
            else -> "#40C4FF"
        }
        (statusDotView?.background as? GradientDrawable)?.setColor(Color.parseColor(dotColor))

        titleTextView?.text = "Bot • ${runtimeState.status.label}"
        stopButton?.visibility = if (runtimeState.isRunning) View.VISIBLE else View.GONE
        pauseButton?.visibility = if (runtimeState.isRunning) View.VISIBLE else View.GONE
        if (runtimeState.isRunning) {
            val pauseBg = pauseButton?.background as? GradientDrawable
            when {
                runtimeState.isPaused -> {
                    pauseButton?.text = "Tiếp tục"
                    pauseBg?.setColor(Color.parseColor("#FF2E7D32"))
                }
                runtimeState.pauseRequested -> {
                    pauseButton?.text = "Chờ dừng..."
                    pauseBg?.setColor(Color.parseColor("#FFF57C00"))
                }
                else -> {
                    pauseButton?.text = "Tạm dừng"
                    pauseBg?.setColor(Color.parseColor("#FFEF6C00"))
                }
            }
        }
        stepTextView?.text = runtimeState.currentStepDescription

        val recent = logs.takeLast(16)
        val ssb = SpannableStringBuilder()
        recent.forEachIndexed { idx, entry ->
            val line = "[${entry.timestamp}] ${entry.message}"
            val start = ssb.length
            ssb.append(line)
            if (idx < recent.lastIndex) ssb.append('\n')
            val colorHex = when (entry.level) {
                LogLevel.INFO -> "#D6E2F5"
                LogLevel.SUCCESS -> "#69F0AE"
                LogLevel.WARN -> "#FFD54F"
                LogLevel.ERROR -> "#FF8A80"
            }
            ssb.setSpan(
                ForegroundColorSpan(Color.parseColor(colorHex)),
                start,
                start + line.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        logTextView?.text = if (ssb.isEmpty()) "Đang khởi tạo..." else ssb
        logScrollView?.post {
            logScrollView?.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun removeOverlay() {
        val view = rootView ?: return
        if (isAdded) {
            runCatching { windowManager.removeViewImmediate(view) }
        }
        rootView = null
        layoutParams = null
        bodyContainer = null
        statusDotView = null
        titleTextView = null
        stepTextView = null
        logScrollView = null
        logTextView = null
        collapseButton = null
        pauseButton = null
        stopButton = null
        isAdded = false
        if (activeInstance === this) activeInstance = null
        activeOverlayView = null
        activeOverlayBounds = null
    }

    private fun moveAwayVertically(tapY: Int) {
        val view = rootView ?: return
        val params = layoutParams ?: return
        view.post {
            if (!isAdded || !view.isAttachedToWindow) return@post
            val (_, screenH) = AccessibilityNodeExt.realScreenSize(context)
            val viewH = if (view.height > 0) view.height else dp(180)
            params.y = if (tapY > screenH / 2) {
                dp(8)
            } else {
                (screenH - viewH - dp(8)).coerceAtLeast(dp(8))
            }
            runCatching { windowManager.updateViewLayout(view, params) }
            updateOverlayBounds(view, params)
        }
    }

    private fun setHorizontalSide(moveRight: Boolean) {
        val view = rootView ?: return
        val params = layoutParams ?: return
        view.post {
            if (!isAdded || !view.isAttachedToWindow) return@post
            val screenW = AccessibilityNodeExt.realScreenSize(context).first
            val viewW = if (view.width > 0) view.width else dp(280)
            params.x = if (moveRight) {
                (screenW - viewW - dp(8)).coerceAtLeast(dp(8))
            } else {
                dp(8)
            }
            params.y = if (moveRight) dp(8) else dp(500)
            runCatching { windowManager.updateViewLayout(view, params) }
            updateOverlayBounds(view, params)
        }
    }

    private fun updateOverlayBounds(view: View, params: WindowManager.LayoutParams) {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val w = if (view.width > 0) view.width else dp(290)
        val h = if (view.height > 0) view.height else dp(240)
        val left = if (loc[0] > 0 || loc[1] > 0) loc[0] else params.x
        val top = if (loc[0] > 0 || loc[1] > 0) loc[1] else params.y
        activeOverlayBounds = Rect(left - 4, top - 4, left + w + 4, top + h + 4)
    }

    companion object {
        @Volatile
        private var activeInstance: FloatingLogOverlayManager? = null

        @Volatile
        private var activeOverlayView: View? = null

        @Volatile
        var activeOverlayBounds: Rect? = null
            private set

        fun moveToRightSide(moveRight: Boolean) {
            activeInstance?.setHorizontalSide(moveRight)
        }

        fun ensureClearOfPoint(x: Int, y: Int): Boolean {
            val rect = currentOverlayRectOnScreen() ?: return false
            if (!rect.contains(x, y)) return false
            activeInstance?.moveAwayVertically(y)
            return true
        }

        fun currentOverlayRectOnScreen(): Rect? {
            val view = activeOverlayView
            if (view != null && view.isAttachedToWindow && view.width > 0 && view.height > 0) {
                val rect = runCatching {
                    val loc = IntArray(2)
                    view.getLocationOnScreen(loc)
                    Rect(loc[0] - 4, loc[1] - 4, loc[0] + view.width + 4, loc[1] + view.height + 4)
                }.getOrNull()
                if (rect != null) {
                    activeOverlayBounds = rect
                    return rect
                }
            }
            return activeOverlayBounds
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
    }
}
