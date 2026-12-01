package com.ateef.dunkflow

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.Executors

class HoldAccessibilityService : AccessibilityService() {

    enum class SteerSide {
        NONE,
        LEFT,
        RIGHT
    }

    private enum class HoldState {
        IDLE,
        HOLDING_IN_FLIGHT,
        HOLDING_PAUSED,
        LIFTING_IN_FLIGHT
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val screenshotExecutor = Executors.newSingleThreadExecutor()

    private var holdState = HoldState.IDLE
    private var currentSide = SteerSide.NONE
    private var desiredSide = SteerSide.NONE
    private var currentX = 0f
    private var currentY = 0f
    private var desiredX = 0f
    private var desiredY = 0f
    private var strokeStartUptimeMs = 0L
    private var holdDeadlineUptimeMs = 0L
    private var activeStroke: StrokeDescription? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not needed; frame analysis is driven by DunkOverlayService via takeScreenshot().
    }

    override fun onInterrupt() {
        releaseHold()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        releaseHoldImmediate()
        instance = null
        isConnected.value = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        releaseHoldImmediate()
        screenshotExecutor.shutdownNow()
        instance = null
        isConnected.value = false
        super.onDestroy()
    }

    fun captureAndProcess(
        onBitmap: (Bitmap) -> Unit,
        onFailure: () -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onFailure()
            return
        }
        captureScreenshotApi30(onBitmap, onFailure)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun captureScreenshotApi30(
        onBitmap: (Bitmap) -> Unit,
        onFailure: () -> Unit
    ) {
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hardwareBuffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        var hwBitmap: Bitmap? = null
                        var softBitmap: Bitmap? = null
                        try {
                            hwBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                            if (hwBitmap != null) {
                                softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            }
                        } catch (_: Throwable) {
                            softBitmap = null
                        } finally {
                            hwBitmap?.let {
                                if (!it.isRecycled) it.recycle()
                            }
                            hardwareBuffer.close()
                        }

                        if (softBitmap == null) {
                            onFailure()
                            return
                        }

                        try {
                            onBitmap(softBitmap)
                        } finally {
                            if (!softBitmap.isRecycled) {
                                softBitmap.recycle()
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        onFailure()
                    }
                }
            )
        } catch (_: Throwable) {
            onFailure()
        }
    }

    fun holdSteer(side: SteerSide, x: Float, y: Float, pulseDurationMs: Long) {
        if (side == SteerSide.NONE) {
            releaseHold()
            return
        }
        val clampedPulse = pulseDurationMs.coerceIn(MIN_PULSE_MS, MAX_PULSE_MS)
        mainHandler.post {
            val now = SystemClock.uptimeMillis()
            desiredSide = side
            desiredX = x.coerceAtLeast(1f)
            desiredY = y.coerceAtLeast(1f)
            holdDeadlineUptimeMs = now + clampedPulse

            when (holdState) {
                HoldState.IDLE -> {
                    startNewHoldStroke(desiredSide, desiredX, desiredY, clampedPulse)
                }

                HoldState.HOLDING_PAUSED -> {
                    val heldTooLong = (now - strokeStartUptimeMs) >= MAX_CONTINUOUS_HOLD_MS
                    if (currentSide == side && !heldTooLong) {
                        continueHoldStroke(clampedPulse, willContinue = true)
                    } else {
                        // Lift cleanly before switching side or re-pressing to stay under ~1.1s limit
                        continueHoldStroke(LIFT_SEGMENT_MS, willContinue = false)
                    }
                }

                HoldState.HOLDING_IN_FLIGHT,
                HoldState.LIFTING_IN_FLIGHT -> {
                    // Wait for current segment callback; onCompleted will immediately transition
                }
            }
        }
    }

    fun releaseHold() {
        mainHandler.post {
            desiredSide = SteerSide.NONE
            holdDeadlineUptimeMs = 0L
            if (holdState == HoldState.HOLDING_PAUSED) {
                continueHoldStroke(LIFT_SEGMENT_MS, willContinue = false)
            }
        }
    }

    private fun releaseHoldImmediate() {
        desiredSide = SteerSide.NONE
        holdDeadlineUptimeMs = 0L
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (holdState == HoldState.HOLDING_PAUSED) {
                continueHoldStroke(LIFT_SEGMENT_MS, willContinue = false)
            }
        } else {
            mainHandler.post {
                if (holdState == HoldState.HOLDING_PAUSED) {
                    continueHoldStroke(LIFT_SEGMENT_MS, willContinue = false)
                }
            }
        }
    }

    private fun startNewHoldStroke(side: SteerSide, x: Float, y: Float, durationMs: Long) {
        val path = Path().apply { moveTo(x, y) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val stroke = StrokeDescription(path, 0L, durationMs, true)
            activeStroke = stroke
            currentSide = side
            currentX = x
            currentY = y
            strokeStartUptimeMs = SystemClock.uptimeMillis()
            holdState = HoldState.HOLDING_IN_FLIGHT

            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val accepted = dispatchGesture(gesture, gestureCallback, mainHandler)
            if (!accepted) {
                resetGestureState()
            }
        } else {
            val stroke = StrokeDescription(path, 0L, durationMs)
            activeStroke = null
            currentSide = side
            currentX = x
            currentY = y
            strokeStartUptimeMs = SystemClock.uptimeMillis()
            holdState = HoldState.LIFTING_IN_FLIGHT

            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val accepted = dispatchGesture(gesture, gestureCallback, mainHandler)
            if (!accepted) {
                resetGestureState()
            }
        }
    }

    private fun continueHoldStroke(durationMs: Long, willContinue: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            resetGestureState()
            return
        }
        val prev = activeStroke
        if (prev == null) {
            resetGestureState()
            return
        }

        val path = Path().apply { moveTo(currentX, currentY) }
        val nextStroke = try {
            prev.continueStroke(path, 0L, durationMs, willContinue)
        } catch (_: Throwable) {
            resetGestureState()
            return
        }

        activeStroke = if (willContinue) nextStroke else null
        holdState = if (willContinue) HoldState.HOLDING_IN_FLIGHT else HoldState.LIFTING_IN_FLIGHT

        val gesture = GestureDescription.Builder().addStroke(nextStroke).build()
        val accepted = dispatchGesture(gesture, gestureCallback, mainHandler)
        if (!accepted) {
            resetGestureState()
        }
    }

    private val gestureCallback = object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            val now = SystemClock.uptimeMillis()
            when (holdState) {
                HoldState.HOLDING_IN_FLIGHT -> {
                    holdState = HoldState.HOLDING_PAUSED
                    val shouldKeepHolding =
                        desiredSide == currentSide &&
                            desiredSide != SteerSide.NONE &&
                            now < holdDeadlineUptimeMs &&
                            (now - strokeStartUptimeMs) < MAX_CONTINUOUS_HOLD_MS

                    if (shouldKeepHolding) {
                        val remaining = (holdDeadlineUptimeMs - now).coerceIn(30L, CONTINUATION_SEGMENT_MS)
                        continueHoldStroke(remaining, willContinue = true)
                    } else {
                        continueHoldStroke(LIFT_SEGMENT_MS, willContinue = false)
                    }
                }

                HoldState.LIFTING_IN_FLIGHT -> {
                    resetGestureState()
                    if (desiredSide != SteerSide.NONE && now < holdDeadlineUptimeMs) {
                        val remaining = (holdDeadlineUptimeMs - now).coerceIn(MIN_PULSE_MS, MAX_PULSE_MS)
                        startNewHoldStroke(desiredSide, desiredX, desiredY, remaining)
                    }
                }

                HoldState.IDLE,
                HoldState.HOLDING_PAUSED -> Unit
            }
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            resetGestureState()
        }
    }

    private fun resetGestureState() {
        holdState = HoldState.IDLE
        currentSide = SteerSide.NONE
        activeStroke = null
    }

    companion object {
        val isConnected = MutableStateFlow(false)

        @Volatile
        var instance: HoldAccessibilityService? = null
            private set

        private const val MIN_PULSE_MS = 45L
        private const val MAX_PULSE_MS = 160L
        private const val CONTINUATION_SEGMENT_MS = 70L
        private const val LIFT_SEGMENT_MS = 16L
        private const val MAX_CONTINUOUS_HOLD_MS = 950L
    }
}
