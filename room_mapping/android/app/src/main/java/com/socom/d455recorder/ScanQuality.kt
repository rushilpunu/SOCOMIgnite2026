package com.socom.d455recorder

import java.util.Locale
import kotlin.math.max

/**
 * Field check of a scan while it's recorded: flags what is known to hurt reconstruct.py, live (a banner) and as a
 * summary + verdict when recording stops (also saved as quality.json in the recording folder, so verdicts can be
 * compared with the models later and the thresholds tuned).
 *
 * What it can see on the phone: the share of the depth image within tracking range, the gyro's turn rate, dropped
 * frames and the write queue. It can't see walking speed or whether tracking actually held (that needs the
 * reconstruction): 008, moved 2.4x too fast, looks fine on all of these.
 */
class ScanQuality(private val fps: Int = 30) {
    enum class Level { OK, CAUTION, BAD }
    data class Live(val level: Level, val message: String)
    data class Summary(val verdict: String, val level: Level, val lines: List<String>, val json: String)

    private val times = ArrayList<Double>()
    private val inRange = ArrayList<Float>()
    private val turns = ArrayList<Float>()
    private var dropped = 0
    private var droppedAtSecondAgo = 0
    private var lastDropCheck = 0.0

    /** One frame: time since recording start (s), share of depth pixels within tracking range, smoothed gyro turn
     *  rate (deg/s, NaN without IMU), dropped frames so far, frames waiting to be written. */
    fun frame(t: Double, inRangeShare: Float, turnDegS: Float, droppedTotal: Int, queued: Int): Live {
        times.add(t); inRange.add(inRangeShare); turns.add(turnDegS)
        if (t - lastDropCheck >= 1.0) { droppedAtSecondAgo = dropped; lastDropCheck = t }
        dropped = droppedTotal
        val n = (fps / 2).coerceAtLeast(1)  // judge depth over the last 0.5 s, not single frames
        val recent = inRange.subList(max(0, inRange.size - n), inRange.size).average()
        return when {
            recent < IN_RANGE_BAD -> Live(Level.BAD, "Almost no depth within 3 m: turn toward walls or furniture")
            turnDegS > TURN_FAST -> Live(Level.BAD, "Turning too fast: slow down")
            queued > QUEUE_BEHIND -> Live(Level.CAUTION, "Phone falling behind ($queued frames queued): slow down")
            dropped > droppedAtSecondAgo -> Live(Level.CAUTION, "Frames dropped")
            recent < IN_RANGE_WEAK -> Live(Level.CAUTION, "Little depth within 3 m (windows / far space): keep a wall or floor in view")
            turnDegS > TURN_CAUTION -> Live(Level.CAUTION, "Turning fast")
            else -> Live(Level.OK, "OK")
        }
    }

    fun summary(): Summary {
        val n = times.size
        if (n == 0) return Summary("NO DATA", Level.BAD, listOf("No frames recorded"), "{}")
        val duration = times.last() - times.first()
        val weakShare = inRange.count { it < IN_RANGE_WEAK }.toDouble() / n
        val (badLen, badAt) = longestRun { inRange[it] < IN_RANGE_BAD }
        val (weakLen, weakAt) = longestRun { inRange[it] < IN_RANGE_WEAK }
        val fast = episodes { !turns[it].isNaN() && turns[it] > TURN_FAST }
        val hasImu = turns.any { !it.isNaN() }
        val droppedShare = dropped.toDouble() / (n + dropped)

        val bad = ArrayList<String>()
        val check = ArrayList<String>()
        if (badLen >= BAD_STRETCH_S) bad += "almost no depth for ${s(badLen)} at ${clock(badAt)}"
        if (fast.size >= FAST_TURNS_BAD) bad += "${fast.size} fast turns (${fast.take(4).joinToString { clock(it) }})"
        if (droppedShare >= DROPPED_BAD) bad += "${pct(droppedShare)} of frames dropped"
        if (bad.isEmpty()) {
            if (weakShare >= WEAK_SHARE_CHECK) check += "little depth in ${pct(weakShare)} of frames (windows / far space)"
            if (weakLen >= WEAK_STRETCH_S) check += "little depth for ${s(weakLen)} at ${clock(weakAt)}"
            if (fast.isNotEmpty()) check += "fast turn${if (fast.size > 1) "s" else ""} at ${fast.joinToString { clock(it) }}"
            if (droppedShare >= DROPPED_CHECK) check += "${pct(droppedShare)} of frames dropped"
        }
        val (verdict, level) = when {
            bad.isNotEmpty() -> "LIKELY BAD" to Level.BAD
            check.isNotEmpty() -> "CHECK" to Level.CAUTION
            else -> "GOOD" to Level.OK
        }
        val lines = ArrayList<String>()
        lines += "$verdict  ${s(duration)}, $n frames, dropped $dropped" + if (hasImu) "" else ", no IMU"
        (bad + check).forEach { lines += "• $it" }
        if (level != Level.OK) lines += if (level == Level.BAD) "Consider rescanning: move slower, keep walls/floor within 3 m in view"
                                        else "Probably usable; parts near those times may be bent"
        val json = String.format(Locale.US,
            "{\"verdict\":\"%s\",\"duration_s\":%.1f,\"frames\":%d,\"dropped\":%d,\"weak_depth_share\":%.3f," +
                "\"longest_no_depth_s\":%.2f,\"longest_weak_depth_s\":%.2f,\"fast_turns_s\":[%s],\"imu\":%b," +
                "\"reasons\":[%s],\"thresholds\":{\"in_range_weak\":%.2f,\"in_range_bad\":%.2f,\"turn_fast_deg_s\":%.0f}}",
            verdict, duration, n, dropped, weakShare, badLen, weakLen, fast.joinToString(",") { "%.1f".format(Locale.US, it) },
            hasImu, (bad + check).joinToString(",") { "\"" + it.replace("\"", "'") + "\"" },
            IN_RANGE_WEAK, IN_RANGE_BAD, TURN_FAST)
        return Summary(verdict, level, lines, json)
    }

    /** Longest run of consecutive frames matching, as (seconds, start time). */
    private fun longestRun(match: (Int) -> Boolean): Pair<Double, Double> {
        var best = 0.0; var bestAt = 0.0; var start = -1
        for (i in 0..times.size) {
            if (i < times.size && match(i)) { if (start < 0) start = i; continue }
            if (start >= 0) {
                val len = times[i - 1] - times[start] + 1.0 / fps
                if (len > best) { best = len; bestAt = times[start] }
                start = -1
            }
        }
        return best to bestAt
    }

    /** Start times of separate stretches (>= 0.3 s) matching. */
    private fun episodes(match: (Int) -> Boolean): List<Double> {
        val out = ArrayList<Double>(); var start = -1
        for (i in 0..times.size) {
            if (i < times.size && match(i)) { if (start < 0) start = i; continue }
            if (start >= 0 && times[i - 1] - times[start] >= 0.3) out += times[start]
            start = -1
        }
        return out
    }

    private fun s(sec: Double) = "%.1f s".format(Locale.US, sec)
    private fun pct(x: Double) = "%.0f%%".format(Locale.US, 100 * x)
    private fun clock(sec: Double) = "%d:%02d".format(Locale.US, sec.toInt() / 60, sec.toInt() % 60)

    companion object {
        // reconstruct.py tracks with depth 0.3-3 m. Under 10% in range it stops tracking against the model and only
        // bridges (up to 3 s); 10-30% tracks but weakly (014's bends were in these stretches)
        const val IN_RANGE_WEAK = 0.30f
        const val IN_RANGE_BAD = 0.10f
        // gyro, smoothed over 0.3 s: good scans (013-015) stayed under 48-87 deg/s, 95% of the time under 30-46
        const val TURN_CAUTION = 60f
        const val TURN_FAST = 90f
        const val QUEUE_BEHIND = 60          // FrameWriter drops frames at 90 queued
        const val BAD_STRETCH_S = 2.0        // bridging lasts up to 3 s and drifts long before that
        const val WEAK_STRETCH_S = 1.0       // 014: 1.2 s under 20%; 015: 1.6 s
        const val WEAK_SHARE_CHECK = 0.05    // 014: 10.7%, 015: 8.0%; clean scans 0-3%
        const val FAST_TURNS_BAD = 3
        const val DROPPED_CHECK = 0.05       // 010 dropped 3% and was fine
        const val DROPPED_BAD = 0.15

        /** Share of a little-endian Z16 depth image within [loM, hiM] metres, sampled every 8th pixel. */
        fun inRangeShare(z16le: ByteArray, w: Int, h: Int, depthScale: Double, loM: Double = 0.3, hiM: Double = 3.0): Float {
            val lo = (loM * depthScale).toInt(); val hi = (hiM * depthScale).toInt()
            var ok = 0; var total = 0
            var y = 0
            while (y < h) {
                var x = 0
                while (x < w) {
                    val i = 2 * (y * w + x)
                    val z = (z16le[i].toInt() and 0xFF) or ((z16le[i + 1].toInt() and 0xFF) shl 8)
                    if (z in lo..hi) ok++
                    total++
                    x += 8
                }
                y += 8
            }
            return if (total == 0) 0f else ok.toFloat() / total
        }
    }
}
