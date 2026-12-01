package com.ateef.dunkflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JetRushAutoBrainTest {

    private fun rgb(r: Int, g: Int, b: Int): Int {
        return (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
    }

    private fun paintRect(
        pixels: IntArray,
        width: Int,
        height: Int,
        x0Frac: Float,
        y0Frac: Float,
        x1Frac: Float,
        y1Frac: Float,
        color: Int
    ) {
        val x0 = (width * x0Frac).toInt().coerceIn(0, width - 1)
        val x1 = (width * x1Frac).toInt().coerceIn(x0 + 1, width)
        val y0 = (height * y0Frac).toInt().coerceIn(0, height - 1)
        val y1 = (height * y1Frac).toInt().coerceIn(y0 + 1, height)
        for (y in y0 until y1) {
            val row = y * width
            for (x in x0 until x1) {
                pixels[row + x] = color
            }
        }
    }

    @Test
    fun prioritizesClosestRingClusterOverDistantRing() {
        val brain = JetRushAutoBrain()
        val w = 360
        val h = 720
        val pixels = IntArray(w * h) { rgb(25, 35, 65) }

        // Red jet centered at x = 0.50, y = 0.58..0.63
        paintRect(pixels, w, h, 0.46f, 0.58f, 0.54f, 0.63f, rgb(220, 25, 30))

        // Distant ring on the LEFT (y = 0.32..0.37)
        paintRect(pixels, w, h, 0.20f, 0.32f, 0.30f, 0.37f, rgb(245, 200, 35))

        // Closest ring on the RIGHT (y = 0.48..0.54)
        paintRect(pixels, w, h, 0.70f, 0.48f, 0.80f, 0.54f, rgb(250, 210, 40))

        val decision = brain.analyzePixels(pixels, w, h, fastMode = false)
        assertTrue(decision.ringDetected)
        assertEquals(JetRushAutoBrain.SteerAction.RIGHT, decision.action)
        assertTrue(decision.steer > 0.3f)
        assertTrue(decision.pulseDurationMs in 45L..140L)
    }

    @Test
    fun levelsWhenJetWithinDeadzoneOfTargetRing() {
        val brain = JetRushAutoBrain()
        val w = 360
        val h = 720
        val pixels = IntArray(w * h) { rgb(30, 40, 70) }

        // Jet at x = 0.50
        paintRect(pixels, w, h, 0.47f, 0.58f, 0.53f, 0.64f, rgb(210, 20, 25))
        // Ring aligned at x = 0.51 (dx = 0.01 <= 0.035 deadzone)
        paintRect(pixels, w, h, 0.46f, 0.46f, 0.56f, 0.52f, rgb(245, 205, 45))

        val decision = brain.analyzePixels(pixels, w, h, fastMode = false)
        assertTrue(decision.ringDetected)
        assertEquals(JetRushAutoBrain.SteerAction.LEVEL, decision.action)
        assertEquals(0f, decision.steer, 0.0001f)
    }

    @Test
    fun steersTowardOpenCorridorWhenNoRingsVisible() {
        val brain = JetRushAutoBrain()
        val w = 360
        val h = 720
        val pixels = IntArray(w * h) { rgb(140, 160, 190) }

        // Jet centered at x = 0.50
        paintRect(pixels, w, h, 0.47f, 0.58f, 0.53f, 0.64f, rgb(215, 25, 25))
        // Dark wall blocking left corridor (y = 0.40..0.52)
        paintRect(pixels, w, h, 0.10f, 0.40f, 0.44f, 0.52f, rgb(20, 22, 28))

        val decision = brain.analyzePixels(pixels, w, h, fastMode = false)
        assertFalse(decision.ringDetected)
        assertEquals(JetRushAutoBrain.SteerAction.RIGHT, decision.action)
        assertTrue(decision.steer > 0f)
    }

    @Test
    fun detectsRoundCompleteAfterTwoConsecutiveWhiteCardFrames() {
        val brain = JetRushAutoBrain()
        val w = 360
        val h = 720
        val pixels = IntArray(w * h) { rgb(35, 45, 75) }

        // White "Round complete" card in y: 72%..84%, x: 22%..78%
        paintRect(pixels, w, h, 0.22f, 0.72f, 0.78f, 0.84f, rgb(248, 248, 248))

        val frame1 = brain.analyzePixels(pixels, w, h)
        assertFalse(frame1.roundComplete)

        val frame2 = brain.analyzePixels(pixels, w, h)
        assertTrue(frame2.roundComplete)
        assertEquals(JetRushAutoBrain.SteerAction.DONE, frame2.action)
    }
}
