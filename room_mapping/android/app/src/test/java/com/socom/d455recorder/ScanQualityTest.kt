package com.socom.d455recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanQualityTest {
    private fun run(seconds: Int, inRange: (Double) -> Float, turn: (Double) -> Float = { 20f }, dropped: Int = 0): ScanQuality.Summary {
        val q = ScanQuality(30)
        for (i in 0 until seconds * 30) {
            val t = i / 30.0
            q.frame(t, inRange(t), turn(t), dropped, 0)
        }
        return q.summary()
    }

    @Test
    fun cleanScanIsGood() = assertEquals("GOOD", run(60, { 0.9f }).verdict)

    @Test
    fun shortWindowPassIsCheck() {
        val s = run(60, { t -> if (t in 20.0..21.5) 0.2f else 0.9f })
        assertEquals("CHECK", s.verdict)
        assertTrue(s.lines.any { "0:20" in it })
    }

    @Test
    fun longLossOfDepthIsBad() = assertEquals("LIKELY BAD", run(60, { t -> if (t in 30.0..33.0) 0.05f else 0.9f }).verdict)

    @Test
    fun fastTurnsAreFlagged() {
        val s = run(60, { 0.9f }, { t -> if ((t % 15.0) < 0.5) 120f else 20f })
        assertEquals("LIKELY BAD", s.verdict)
        assertTrue(s.json.contains("\"fast_turns_s\":[0.0,15.0,30.0,45.0]"))
    }

    @Test
    fun liveBannerWarnsOnLowDepth() {
        val q = ScanQuality(30)
        var live = q.frame(0.0, 0.9f, 10f, 0, 0)
        assertEquals(ScanQuality.Level.OK, live.level)
        for (i in 1..20) live = q.frame(i / 30.0, 0.05f, 10f, 0, 0)
        assertEquals(ScanQuality.Level.BAD, live.level)
    }

    @Test
    fun inRangeShareCountsPixels() {
        val w = 16; val h = 16
        val z = ByteArray(w * h * 2)
        for (p in 0 until w * h) { val mm = if (p % 2 == 0) 1500 else 5000; z[2 * p] = (mm and 0xFF).toByte(); z[2 * p + 1] = (mm shr 8).toByte() }
        // sampled pixels are every 8th in x and y: (0,0) (8,0) (0,8) (8,8) -> indices 0, 8, 128, 136, all even -> in range
        assertEquals(1f, ScanQuality.inRangeShare(z, w, h, 1000.0), 1e-6f)
    }
}
