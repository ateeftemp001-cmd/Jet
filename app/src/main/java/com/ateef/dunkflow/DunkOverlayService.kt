package com.ateef.dunkflow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.abs

class DunkOverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val brain = JetRushAutoBrain()

    private lateinit var windowManager: WindowManager
    private lateinit var overlayLayoutParams: WindowManager.LayoutParams
    private var overlayRoot: LinearLayout? = null

    private lateinit var autoToggleBtn: TextView
    private lateinit var speedToggleBtn: TextView
    private lateinit var statusTextView: TextView
    private lateinit var closeBtn: TextView

    private lateinit var autoOnBg: GradientDrawable
    private lateinit var autoOffBg: GradientDrawable
    private lateinit var speedFastBg: GradientDrawable
    private lateinit var speedNormBg: GradientDrawable

    private var autoLoopJob: Job? = null
    private var isAutoEnabled = false
    private var isFastMode = false
    private var currentStatus = "LEVEL"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning.value = true
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        startForegroundCompat()
        attachFloatingBar()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAutoPlay(status = "LEVEL")
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopAutoPlay(status = "LEVEL")
        brain.release()
        removeFloatingBar()
        serviceScope.cancel()
        isRunning.value = false
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        createNotificationChannelIfNeeded()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannelIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "SlashPad Overlay",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Keeps the Jet Rush auto-steer overlay bar active"
                    setShowBadge(false)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("SlashPad Overlay Active")
            .setContentText("Jet Rush hands-free control bar ready")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
    }

    private fun attachFloatingBar() {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#EB0D1321"))
                setStroke(dp(1), Color.parseColor("#5538BDF8"))
            }
            elevation = dp(8).toFloat()
        }

        autoOnBg = createPillBg(dp(16), Color.parseColor("#34D399"))
        autoOffBg = createPillBg(dp(16), Color.parseColor("#1E293B"))
        speedFastBg = createPillBg(dp(16), Color.parseColor("#FBBF24"))
        speedNormBg = createPillBg(dp(16), Color.parseColor("#1E293B"))

        autoToggleBtn = createPillButton("AUTO: OFF").apply {
            setOnClickListener { toggleAutoPlay() }
        }

        speedToggleBtn = createPillButton("SPD: NORM").apply {
            setOnClickListener { toggleSpeedMode() }
        }

        statusTextView = TextView(this).apply {
            text = currentStatus
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minWidth = dp(52)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setTextColor(Color.parseColor("#94A3B8"))
        }

        closeBtn = TextView(this).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(Typeface.DEFAULT_BOLD)
            gravity = Gravity.CENTER
            minWidth = dp(32)
            minHeight = dp(32)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setTextColor(Color.parseColor("#FCA5A5"))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor("#33EF4444"))
            }
            setOnClickListener {
                stopAutoPlay(status = "LEVEL")
                stopSelf()
            }
        }

        val btnParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginEnd = dp(6)
        }

        val statusParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginEnd = dp(6)
        }

        root.addView(autoToggleBtn, btnParams)
        root.addView(speedToggleBtn, btnParams)
        root.addView(statusTextView, statusParams)
        root.addView(closeBtn)

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        overlayLayoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = dp(36)
        }

        installDragBehavior(root)
        installDragBehavior(statusTextView)

        overlayRoot = root
        windowManager.addView(root, overlayLayoutParams)
        refreshUi()
    }

    private fun createPillBg(cornerRadiusPx: Int, fillColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx.toFloat()
            setColor(fillColor)
        }
    }

    private fun createPillButton(label: String): TextView {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        return TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = dp(34)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isClickable = true
            isFocusable = false
        }
    }

    private fun installDragBehavior(targetView: View) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        targetView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = overlayLayoutParams.x
                    initialY = overlayLayoutParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) {
                        moved = true
                        overlayLayoutParams.x = initialX + dx
                        overlayLayoutParams.y = (initialY + dy).coerceAtLeast(0)
                        overlayRoot?.let { windowManager.updateViewLayout(it, overlayLayoutParams) }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> moved
                else -> false
            }
        }
    }

    private fun removeFloatingBar() {
        overlayRoot?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Throwable) {
            }
        }
        overlayRoot = null
    }

    private fun toggleSpeedMode() {
        isFastMode = !isFastMode
        refreshUi()
    }

    private fun toggleAutoPlay() {
        if (isAutoEnabled) {
            stopAutoPlay(status = "LEVEL")
        } else {
            startAutoPlay()
        }
    }

    private fun startAutoPlay() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Toast.makeText(
                this,
                "Auto-play screenshot requires Android 11 (API 30) or higher",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val accessibility = HoldAccessibilityService.instance
        if (accessibility == null) {
            Toast.makeText(
                this,
                "Enable SlashPad Accessibility Service in Settings",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        brain.reset()
        isAutoEnabled = true
        currentStatus = "LEVEL"
        refreshUi()

        autoLoopJob?.cancel()
        autoLoopJob = serviceScope.launch {
            while (isActive && isAutoEnabled) {
                val frameStartMs = SystemClock.uptimeMillis()
                val service = HoldAccessibilityService.instance
                if (service == null) {
                    stopAutoPlay(status = "LEVEL")
                    break
                }

                val decision = captureAndAnalyzeFrame(service, isFastMode)
                if (!isActive || !isAutoEnabled) {
                    service.releaseHold()
                    break
                }

                if (decision != null) {
                    if (decision.action == JetRushAutoBrain.SteerAction.DONE) {
                        service.releaseHold()
                        stopAutoPlay(status = "DONE")
                        break
                    }

                    val (screenW, screenH) = getScreenDimensions()
                    val steerY = screenH * 0.78f

                    when (decision.action) {
                        JetRushAutoBrain.SteerAction.LEFT -> {
                            updateStatusText("LEFT")
                            service.holdSteer(
                                HoldAccessibilityService.SteerSide.LEFT,
                                screenW * 0.20f,
                                steerY,
                                decision.pulseDurationMs
                            )
                        }

                        JetRushAutoBrain.SteerAction.RIGHT -> {
                            updateStatusText("RIGHT")
                            service.holdSteer(
                                HoldAccessibilityService.SteerSide.RIGHT,
                                screenW * 0.80f,
                                steerY,
                                decision.pulseDurationMs
                            )
                        }

                        JetRushAutoBrain.SteerAction.LEVEL -> {
                            updateStatusText("LEVEL")
                            service.releaseHold()
                        }

                        JetRushAutoBrain.SteerAction.DONE -> {
                            service.releaseHold()
                            stopAutoPlay(status = "DONE")
                            break
                        }
                    }
                }

                val targetInterval = if (isFastMode) FAST_SCAN_INTERVAL_MS else NORM_SCAN_INTERVAL_MS
                val elapsed = SystemClock.uptimeMillis() - frameStartMs
                val sleepMs = (targetInterval - elapsed).coerceAtLeast(10L)
                delay(sleepMs)
            }
        }
    }

    private fun stopAutoPlay(status: String) {
        isAutoEnabled = false
        autoLoopJob?.cancel()
        autoLoopJob = null
        HoldAccessibilityService.instance?.releaseHold()
        currentStatus = status
        refreshUi()
    }

    private suspend fun captureAndAnalyzeFrame(
        accessibility: HoldAccessibilityService,
        fastMode: Boolean
    ): JetRushAutoBrain.AutoDecision? = withContext(Dispatchers.Default) {
        suspendCancellableCoroutine { cont ->
            accessibility.captureAndProcess(
                onBitmap = { bitmap ->
                    val decision = try {
                        brain.analyzeBitmap(bitmap, fastMode)
                    } catch (_: Throwable) {
                        null
                    }
                    if (cont.isActive) {
                        cont.resume(decision)
                    }
                },
                onFailure = {
                    if (cont.isActive) {
                        cont.resume(null)
                    }
                }
            )
        }
    }

    private fun getScreenDimensions(): Pair<Float, Float> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width().toFloat() to bounds.height().toFloat()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels.toFloat() to metrics.heightPixels.toFloat()
        }
    }

    private fun updateStatusText(status: String) {
        if (currentStatus == status || overlayRoot == null) return
        currentStatus = status
        statusTextView.text = status
        val statusColor = when (status) {
            "LEFT", "RIGHT" -> Color.parseColor("#38BDF8")
            "DONE" -> Color.parseColor("#FBBF24")
            else -> Color.parseColor("#94A3B8")
        }
        statusTextView.setTextColor(statusColor)
    }

    private fun refreshUi() {
        if (overlayRoot == null) return

        if (isAutoEnabled) {
            autoToggleBtn.text = "AUTO: ON"
            autoToggleBtn.setTextColor(Color.parseColor("#042F2E"))
            autoToggleBtn.background = autoOnBg
        } else {
            autoToggleBtn.text = "AUTO: OFF"
            autoToggleBtn.setTextColor(Color.parseColor("#CBD5E1"))
            autoToggleBtn.background = autoOffBg
        }

        if (isFastMode) {
            speedToggleBtn.text = "SPD: FAST"
            speedToggleBtn.setTextColor(Color.parseColor("#451A03"))
            speedToggleBtn.background = speedFastBg
        } else {
            speedToggleBtn.text = "SPD: NORM"
            speedToggleBtn.setTextColor(Color.parseColor("#CBD5E1"))
            speedToggleBtn.background = speedNormBg
        }

        statusTextView.text = currentStatus
        val statusColor = when (currentStatus) {
            "LEFT", "RIGHT" -> Color.parseColor("#38BDF8")
            "DONE" -> Color.parseColor("#FBBF24")
            else -> Color.parseColor("#94A3B8")
        }
        statusTextView.setTextColor(statusColor)
    }

    companion object {
        val isRunning = MutableStateFlow(false)

        const val ACTION_START = "com.ateef.dunkflow.ACTION_START"
        const val ACTION_STOP = "com.ateef.dunkflow.ACTION_STOP"

        private const val CHANNEL_ID = "slashpad_overlay_channel"
        private const val NOTIFICATION_ID = 4107
        private const val NORM_SCAN_INTERVAL_MS = 80L
        private const val FAST_SCAN_INTERVAL_MS = 65L

        fun start(context: Context) {
            val intent = Intent(context, DunkOverlayService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, DunkOverlayService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
