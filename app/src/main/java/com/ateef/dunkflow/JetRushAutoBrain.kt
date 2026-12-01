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
        val ringDetected = !ringTargetX.isNaN()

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
        val yStart = (height * 0.72f).toInt().coerceIn(0, height - 1)
        val yEnd = (height * 0.84f).toInt().coerceIn(yStart + 1, height)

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

    private fun detectJetX(pixels: IntArray, width: Int, height: Int): Float {
        val xStart = (width * 0.04f).toInt().coerceIn(0, width - 1)
        val xEnd = (width * 0.96f).toInt().coerceIn(xStart + 1, width)
        val yStart = (height * 0.55f).toInt().coerceIn(0, height - 1)
        val yEnd = (height * 0.66f).toInt().coerceIn(yStart + 1, height)

        var redXSum = 0L
        var redCount = 0

        for (y in yStart until yEnd) {
            val rowOffset = y * width
            for (x in xStart until xEnd) {
                val c = pixels[rowOffset + x]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                if (r > 160 && g < 50 && b < 55 && (r - g) > 115) {
                    redXSum += x
                    redCount++
                }
            }
        }

        if (redCount >= MIN_JET_PIXELS) {
            val rawJetX = (redXSum.toFloat() / redCount.toFloat()) / width.toFloat()
            smoothedJetX = if (hasJetHistory) {
                smoothedJetX * 0.35f + rawJetX * 0.65f
            } else {
                rawJetX
            }
            hasJetHistory = true
            missingJetFrames = 0
        } else {
            missingJetFrames++
            if (missingJetFrames > 6) {
                smoothedJetX = smoothedJetX * 0.85f + 0.5f * 0.15f
            }
        }

        return smoothedJetX.coerceIn(0.05f, 0.95f)
    }

    private fun detectClosestRingTargetX(pixels: IntArray, width: Int, height: Int): Float {
        val xStart = (width * 0.04f).toInt().coerceIn(0, width - 1)
        val xEnd = (width * 0.96f).toInt().coerceIn(xStart + 1, width)
        val yStart = (height * 0.25f).toInt().coerceIn(0, height - 1)
        val yEnd = (height * 0.56f).toInt().coerceIn(yStart + 1, height)

        val bandWidth = (xEnd - xStart).coerceAtLeast(1)
        val bandHeight = (yEnd - yStart).coerceAtLeast(1)

        binCount.fill(0)
        binXSum.fill(0)
        binYSum.fill(0)
        binMaxY.fill(0)
        visited.fill(false)

        for (y in yStart until yEnd) {
            val rowOffset = y * width
            val rowBin = (((y - yStart) * GRID_ROWS) / bandHeight).coerceIn(0, GRID_ROWS - 1)
            val rowBase = rowBin * GRID_COLS
            for (x in xStart until xEnd) {
                val c = pixels[rowOffset + x]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                if (r > 195 && g > 155 && b < 160 && (r - b) > 65 && (g - b) > 40) {
                    val colBin = (((x - xStart) * GRID_COLS) / bandWidth).coerceIn(0, GRID_COLS - 1)
                    val idx = rowBase + colBin
                    binCount[idx]++
                    binXSum[idx] += x
                    binYSum[idx] += y
                    if (y > binMaxY[idx]) {
                        binMaxY[idx] = y
                    }
                }
            }
        }

        var bestClusterMaxY = -1
        var bestClusterPixels = 0
        var bestClusterXSum = 0L

        for (startIdx in 0 until GRID_SIZE) {
            if (visited[startIdx] || binCount[startIdx] == 0) continue

            var head = 0
            var tail = 0
            bfsQueue[tail++] = startIdx
            visited[startIdx] = true

            var compPixels = 0
            var compXSum = 0L
            var compMaxY = 0

            while (head < tail) {
                val cur = bfsQueue[head++]
                compPixels += binCount[cur]
                compXSum += binXSum[cur]
                if (binMaxY[cur] > compMaxY) {
                    compMaxY = binMaxY[cur]
                }

                val curR = cur / GRID_COLS
                val curC = cur % GRID_COLS

                for (dr in -1..1) {
                    val nr = curR + dr
                    if (nr < 0 || nr >= GRID_ROWS) continue
                    for (dc in -1..1) {
                        if (dr == 0 && dc == 0) continue
                        val nc = curC + dc
                        if (nc < 0 || nc >= GRID_COLS) continue
                        val nIdx = nr * GRID_COLS + nc
                        if (!visited[nIdx] && binCount[nIdx] > 0) {
                            visited[nIdx] = true
                            bfsQueue[tail++] = nIdx
                        }
                    }
                }
            }

            if (compPixels < MIN_RING_PIXELS) continue

            val yDelta = compMaxY - bestClusterMaxY
            val isCloser = yDelta > 4
            val isSameDepthLarger = abs(yDelta) <= 4 && compPixels > bestClusterPixels

            if (bestClusterMaxY < 0 || isCloser || isSameDepthLarger) {
                bestClusterMaxY = compMaxY
                bestClusterPixels = compPixels
                bestClusterXSum = compXSum
            }
        }

        if (bestClusterPixels == 0) {
            return Float.NaN
        }

        return ((bestClusterXSum.toFloat() / bestClusterPixels.toFloat()) / width.toFloat())
            .coerceIn(0.08f, 0.92f)
    }

    private fun detectCorridorFallbackX(pixels: IntArray, width: Int, height: Int): Float {
        val yStart = (height * 0.40f).toInt().coerceIn(0, height - 1)
        val yEnd = (height * 0.52f).toInt().coerceIn(yStart + 1, height)

        val leftXStart = (width * 0.10f).toInt().coerceIn(0, width - 1)
        val leftXEnd = (width * 0.46f).toInt().coerceIn(leftXStart + 1, width)

        val rightXStart = (width * 0.54f).toInt().coerceIn(0, width - 1)
        val rightXEnd = (width * 0.90f).toInt().coerceIn(rightXStart + 1, width)

        var leftLumSum = 0L
        var leftDarkCount = 0
        var leftTotal = 0

        var rightLumSum = 0L
        var rightDarkCount = 0
        var rightTotal = 0

        for (y in yStart until yEnd) {
            val rowOffset = y * width
            for (x in leftXStart until leftXEnd) {
                val c = pixels[rowOffset + x]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                val lum = (r * 299 + g * 587 + b * 114) / 1000
                leftLumSum += lum
                if (lum < DARK_WALL_LUMA_THRESHOLD) leftDarkCount++
                leftTotal++
            }
            for (x in rightXStart until rightXEnd) {
                val c = pixels[rowOffset + x]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                val lum = (r * 299 + g * 587 + b * 114) / 1000
                rightLumSum += lum
                if (lum < DARK_WALL_LUMA_THRESHOLD) rightDarkCount++
                rightTotal++
            }
        }

        if (leftTotal == 0 || rightTotal == 0) return 0.5f

        val leftAvgLum = leftLumSum.toFloat() / leftTotal.toFloat()
        val leftDarkRatio = leftDarkCount.toFloat() / leftTotal.toFloat()
        val leftOpenness = leftAvgLum - leftDarkRatio * 120f

        val rightAvgLum = rightLumSum.toFloat() / rightTotal.toFloat()
        val rightDarkRatio = rightDarkCount.toFloat() / rightTotal.toFloat()
        val rightOpenness = rightAvgLum - rightDarkRatio * 120f

        val opennessDiff = rightOpenness - leftOpenness
        if (abs(opennessDiff) < 8f) {
            return 0.5f
        }

        val gentleOffset = (opennessDiff / 140f).coerceIn(-0.18f, 0.18f)
        return (0.5f + gentleOffset).coerceIn(0.25f, 0.75f)
    }

    companion object {
        private const val TARGET_WIDTH = 360
        private const val GRID_ROWS = 16
        private const val GRID_COLS = 18
        private const val GRID_SIZE = GRID_ROWS * GRID_COLS

        private const val MIN_JET_PIXELS = 4
        private const val MIN_RING_PIXELS = 2
        private const val DARK_WALL_LUMA_THRESHOLD = 65

        private const val STEER_DEADZONE = 0.018f
        private const val FULL_DEFLECTION_ERROR = 0.28f

        private const val NORM_MIN_PULSE_MS = 45L
        private const val NORM_MAX_PULSE_MS = 165L
        private const val FAST_MIN_PULSE_MS = 55L
        private const val FAST_MAX_PULSE_MS = 185L
    }
}
