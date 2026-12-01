package com.ateef.dunkflow

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import kotlin.math.abs

class JetRushAutoBrain {

    enum class SteerAction {
        LEFT,
        RIGHT,
        LEVEL,
        DONE
    }

    data class AutoDecision(
        val action: SteerAction,
        val steer: Float,
        val pulseDurationMs: Long,
        val jetX: Float,
        val targetX: Float,
        val ringDetected: Boolean,
        val roundComplete: Boolean
    )

    private var scaledBitmap: Bitmap? = null
    private var scaledCanvas: Canvas? = null
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var pixelBuffer: IntArray = IntArray(0)

    private val binCount = IntArray(GRID_SIZE)
    private val binXSum = IntArray(GRID_SIZE)
    private val binYSum = IntArray(GRID_SIZE)
    private val binMaxY = IntArray(GRID_SIZE)
    private val visited = BooleanArray(GRID_SIZE)
    private val bfsQueue = IntArray(GRID_SIZE)

    private var smoothedJetX: Float = 0.5f
    private var hasJetHistory: Boolean = false
    private var missingJetFrames: Int = 0
    private var consecutiveRoundCompleteFrames: Int = 0

    fun reset() {
        hasJetLock = false
        rawJetX = 0.5f
        jetVx = 0f
        lastCoinX = 0.5f
        coinHoldFrames = 0
        smoothedJetX = 0.5f
        hasJetHistory = false
        missingJetFrames = 0
        consecutiveRoundCompleteFrames = 0
    }

    fun release() {
        scaledCanvas = null
        scaledBitmap?.let {
            if (!it.isRecycled) {
                it.recycle()
            }
        }
        scaledBitmap = null
        pixelBuffer = IntArray(0)
    }

    fun analyzeBitmap(source: Bitmap, fastMode: Boolean = false): AutoDecision {
        val srcW = source.width.coerceAtLeast(1)
        val srcH = source.height.coerceAtLeast(1)

        val targetW = if (srcW > TARGET_WIDTH) TARGET_WIDTH else srcW
        val targetH = ((srcH.toFloat() / srcW.toFloat()) * targetW).toInt().coerceAtLeast(1)

        var workBitmap = scaledBitmap
        if (workBitmap == null || workBitmap.isRecycled || workBitmap.width != targetW || workBitmap.height != targetH) {
            workBitmap?.let {
                if (!it.isRecycled) it.recycle()
            }
            workBitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            scaledBitmap = workBitmap
            scaledCanvas = Canvas(workBitmap)
        }

        srcRect.set(0, 0, srcW, srcH)
        dstRect.set(0, 0, targetW, targetH)
        scaledCanvas?.drawBitmap(source, srcRect, dstRect, scalePaint)

        val neededSize = targetW * targetH
        if (pixelBuffer.size < neededSize) {
            pixelBuffer = IntArray(neededSize)
        }
        workBitmap.getPixels(pixelBuffer, 0, targetW, 0, 0, targetW, targetH)

        return analyzePixels(pixelBuffer, targetW, targetH, fastMode)
    }

    fun analyzePixels(
        pixels: IntArray,
        width: Int,
        height: Int,
        fastMode: Boolean = false
    ): AutoDecision {
        if (width <= 0 || height <= 0 || pixels.size < width * height) {
            return AutoDecision(
                action = SteerAction.LEVEL,
                steer = 0f,
                pulseDurationMs = 0L,
                jetX = smoothedJetX,
                targetX = smoothedJetX,
                ringDetected = false,
                roundComplete = false
            )
        }

        // 1. Round-complete white card check (y: 72%..84%, x: 22%..78%, R/G/B >= 235)
        if (detectRoundComplete(pixels, width, height)) {
            return AutoDecision(
                action = SteerAction.DONE,
                steer = 0f,
                pulseDurationMs = 0L,
                jetX = smoothedJetX,
                targetX = smoothedJetX,
                ringDetected = false,
                roundComplete = true
            )
        }

        // 2. Red jet position scan (y: 55%..66%)
        val jetX = detectJetX(pixels, width, height)

        // 3. Golden ring cluster scan (y: 30%..56%), prioritizing closest ring (highest y)
        val ringTargetX = detectClosestRingTargetX(pixels, width, height)
        val ringDetected = ringTargetX.isFinite() && ringTargetX in 0f..1f

        // 4. Fallback corridor openness comparison (y: 40%..52%) when no rings are visible
        val targetX = if (ringDetected) {
            ringTargetX
        } else {
            detectCorridorFallbackX(pixels, width, height)
        }

        // 5. Proportional hold-steering output with deadzone
        val dx = targetX - jetX
        if (abs(dx) <= STEER_DEADZONE) {
            return AutoDecision(
                action = SteerAction.LEVEL,
                steer = 0f,
                pulseDurationMs = 0L,
                jetX = jetX,
                targetX = targetX,
                ringDetected = ringDetected,
                roundComplete = false
            )
        }

        val effectiveErr = abs(dx) - STEER_DEADZONE
        val baseMag = (effectiveErr / FULL_DEFLECTION_ERROR).coerceIn(0.15f, 1.0f)
        val speedScale = if (fastMode) 1.15f else 1.0f
        val magnitude = (baseMag * speedScale).coerceIn(0.15f, 1.0f)
        val steer = if (dx > 0f) magnitude else -magnitude

        val minPulse = if (fastMode) FAST_MIN_PULSE_MS else NORM_MIN_PULSE_MS
        val maxPulse = if (fastMode) FAST_MAX_PULSE_MS else NORM_MAX_PULSE_MS
        val pulseMs = (minPulse + magnitude * (maxPulse - minPulse)).toLong()
            .coerceIn(minPulse, maxPulse)

        val action = if (dx < 0f) SteerAction.LEFT else SteerAction.RIGHT
        return AutoDecision(
            action = action,
            steer = steer,
            pulseDurationMs = pulseMs,
            jetX = jetX,
            targetX = targetX,
            ringDetected = ringDetected,
            roundComplete = false
        )
    }

    private fun detectRoundComplete(pixels: IntArray, width: Int, height: Int): Boolean {
        val xStart = (width * 0.22f).toInt().coerceIn(0, width - 1)
        val xEnd = (width * 0.78f).toInt().coerceIn(xStart + 1, width)
        val yStart = (height * 0.22f).toInt().coerceIn(0, height - 1)
        val yEnd = (height * 0.56f).toInt().coerceIn(yStart + 1, height)

        var whitePixels = 0
        var totalPixels = 0

        for (y in yStart until yEnd) {
            val rowOffset = y * width
            for (x in xStart until xEnd) {
                val c = pixels[rowOffset + x]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                if (r >= 235 && g >= 235 && b >= 235) {
                    whitePixels++
                }
                totalPixels++
            }
        }

        val isWhiteCardPresent = totalPixels > 0 && (whitePixels.toFloat() / totalPixels.toFloat()) >= 0.45f
        if (isWhiteCardPresent) {
            consecutiveRoundCompleteFrames++
        } else {
            consecutiveRoundCompleteFrames = 0
        }
        return consecutiveRoundCompleteFrames >= 2
    }

    private var rawJetX: Float = 0.5f
    private var jetVx: Float = 0f
    private var hasJetLock: Boolean = false
    private var lastCoinX: Float = 0.5f
    private var coinHoldFrames: Int = 0

    private fun detectJetX(pixels: IntArray, width: Int, height: Int): Float {
        val yStart = (height * 0.22f).toInt().coerceIn(0, height - 1)
        val yEnd = (height * 0.56f).toInt().coerceIn(yStart + 1, height)
        val xStart = (width * 0.04f).toInt()
        val xEnd = (width * 0.96f).toInt()

        var sumX = 0L
        var count = 0

        for (y in yStart until yEnd step 2) {
            val rowOffset = y * width
            for (x in xStart until xEnd step 2) {
                val p = pixels[rowOffset + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF

                if (r > 150 && g < 55 && b < 60 && (r - g) > 105) {
                    sumX += x
                    count++
                }
            }
        }

        if (count >= MIN_JET_PIXELS) {
            val measuredX = (sumX.toFloat() / (count * width)).coerceIn(0.08f, 0.92f)
            if (hasJetLock) {
                val smoothedX = rawJetX * 0.30f + measuredX * 0.70f
                val instantVx = (smoothedX - rawJetX).coerceIn(-0.12f, 0.12f)
                jetVx = jetVx * 0.40f + instantVx * 0.60f
                rawJetX = smoothedX
            } else {
                rawJetX = measuredX
                jetVx = 0f
                hasJetLock = true
            }
        } else {
            jetVx *= 0.5f
        }

        // Predict future X using sideways velocity so steering releases early without overshooting
        return (rawJetX + jetVx * 1.45f).coerceIn(0.08f, 0.92f)
    }

    private fun detectClosestRingTargetX(pixels: IntArray, width: Int, height: Int): Float {
        val yStart = (height * 0.22f).toInt().coerceIn(0, height - 1)
        val yEnd = (height * 0.56f).toInt().coerceIn(yStart + 1, height)
        val xStart = (width * 0.06f).toInt()
        val xEnd = (width * 0.94f).toInt()

        var maxRingY = -1
        val xs = IntArray(512)
        val ys = IntArray(512)
        var count = 0

        for (y in yStart until yEnd step 2) {
            val rowOffset = y * width
            for (x in xStart until xEnd step 2) {
                val p = pixels[rowOffset + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF

                if (r >= 220 && g >= 180 && b <= 165 && (r - b) >= 75 && (g - b) >= 52) > 105 && (g - b) > 65) {
                    if (y > maxRingY) maxRingY = y
                    if (count < xs.size) {
                        xs[count] = x
                        ys[count] = y
                        count++
                    }
                }
            }
        }

        if (count < MIN_RING_PIXELS || maxRingY < 0) return Float.NaN

        val bandTol = (height * 0.12f).toInt().coerceAtLeast(10)
        var sumX = 0L
        var nearCount = 0
        var minX = width
        var maxX = 0

        for (i in 0 until count) {
            if (maxRingY - ys[i] <= bandTol) {
                val rx = xs[i]
                sumX += rx
                nearCount++
                if (rx < minX) minX = rx
                if (rx > maxX) maxX = rx
            }
        }

        if (nearCount < MIN_RING_PIXELS) return Float.NaN
        if ((maxX - minX) > width * 0.42f) return Float.NaN

        val targetX = (sumX.toFloat() / (nearCount * width)).coerceIn(0.22f, 0.78f)
        lastCoinX = targetX
        coinHoldFrames = 12
        return targetX
    }

    private fun detectCorridorFallbackX(pixels: IntArray, width: Int, height: Int): Float {
        if (coinHoldFrames > 0) {
            coinHoldFrames--
            return lastCoinX
        }
        // Hold current horizontal line (LEVEL) when no coins are visible instead of pulling to 0.50f
        return rawJetX
    }

    companion object {
        private const val TARGET_WIDTH = 360
        private const val GRID_ROWS = 16
        private const val GRID_COLS = 18
        private const val GRID_SIZE = GRID_ROWS * GRID_COLS

        private const val MIN_JET_PIXELS = 4
        private const val MIN_RING_PIXELS = 2
        private const val DARK_WALL_LUMA_THRESHOLD = 65

        private const val STEER_DEADZONE = 0.032f
        private const val FULL_DEFLECTION_ERROR = 0.42f

        private const val NORM_MIN_PULSE_MS = 12L
        private const val NORM_MAX_PULSE_MS = 38L
        private const val FAST_MIN_PULSE_MS = 14L
        private const val FAST_MAX_PULSE_MS = 45L
    }
}
