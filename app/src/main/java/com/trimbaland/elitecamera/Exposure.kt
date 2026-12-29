package com.trimbaland.elitecamera

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** What the sensor can do. ISO includes any digital gain the phone offers on top. */
data class SensorLimits(val isoMin: Int, val isoMax: Int, val shortest: Double, val longest: Double)

data class Exposure(val seconds: Double, val iso: Int) {
    /** Light gathered times gain: proportional to picture brightness. */
    val total get() = seconds * iso / 100.0
}

enum class Freeze { FROZEN, FAIR, NEEDS_LIGHT }

/**
 * Chooses shutter speed first and ISO second, the opposite of what phones usually do indoors.
 * Noise can be cleaned up by merging frames afterwards. Motion blur cannot.
 */
object ExposureProgram {
    /** Largest smear, in full-size pixels, that still looks crisp when the photo fills a screen. */
    const val SMEAR_PX = 4.0
    private const val CHEAP_ISO = 200
    private const val CLEAN_ISO = 1600

    /** Slowest shutter that freezes a subject crossing the picture at [speed] pixels a second. */
    fun wanted(speed: Double): Double = (SMEAR_PX / max(speed, 1.0)).coerceIn(1 / 2000.0, 1 / 250.0)

    fun choose(total: Double, speed: Double, lim: SensorLimits): Exposure {
        val want = wanted(speed)
        val moving = speed > MOVING
        // Plenty of light: go faster than needed, because children start running without notice.
        var s = min(want, max(total * 100 / CHEAP_ISO, 1 / 2000.0))
        // Getting grainy: give back some speed, but never below what a moving child can stand.
        if (iso(total, s) > CLEAN_ISO) s = max(s, min(total * 100 / CLEAN_ISO, if (moving) max(want, 1 / 400.0) else 1 / 125.0))
        // At the sensor's limit: slow down only as far as the picture stays usable.
        if (iso(total, s) > lim.isoMax) s = max(s, min(total * 100 / lim.isoMax, if (moving) 1 / 200.0 else 1 / 60.0))
        // Very bright: ISO is already at its floor, so shorten further.
        if (iso(total, s) < lim.isoMin) s = total * 100 / lim.isoMin
        s = s.coerceIn(lim.shortest, lim.longest)
        return Exposure(s, iso(total, s).coerceIn(lim.isoMin.toDouble(), lim.isoMax.toDouble()).toInt())
    }

    private fun iso(total: Double, s: Double) = total * 100 / s

    fun rate(e: Exposure, speed: Double): Freeze {
        val smear = e.seconds * max(speed, 1000.0) // assume at least a gentle toddle
        return if (smear <= 4.5) Freeze.FROZEN else if (smear <= 9) Freeze.FAIR else Freeze.NEEDS_LIGHT
    }

    /** Frames to average. Bright scenes are clean already and are best left as shot. */
    fun mergeCount(iso: Int, burst: Boolean) = when {
        iso <= 160 -> 1
        burst -> if (iso <= 500) 1 else 2
        iso <= 500 -> 3
        iso <= 1200 -> 4
        else -> 6
    }

    const val MOVING = 500.0
}

/**
 * Light meter. Each reading is judged against the exposure that frame really had, so the several
 * frames of delay in the camera pipeline cannot make brightness swing.
 */
class Meter(start: Double) {
    var total = start; private set

    /** [luma] is the small preview image; [weight] gives each of its pixels a say. */
    fun update(luma: ByteArray, weight: (Int) -> Float, frameTotal: Double) {
        var s = 0.0
        var n = 0.0
        var clipped = 0
        for (i in luma.indices) {
            val y = luma[i].toInt() and 255
            val w = weight(i)
            s += w * LINEAR[y]
            n += w
            if (y >= 250) clipped++
        }
        val clip = clipped / luma.size.toDouble()
        // Hold back a little when much of the frame is burning out, such as a bright window or snow.
        val target = TARGET * (1 - 0.45 * ((clip - 0.04) / 0.2).coerceIn(0.0, 1.0))
        val need = frameTotal * (target / max(s / n, 1e-4)).coerceIn(1 / 8.0, 8.0)
        total = exp(ln(total) + 0.3 * (ln(need) - ln(total))).coerceIn(1e-6, 100.0)
    }

    companion object {
        const val TARGET = 0.19
        private val LINEAR = DoubleArray(256) { (it / 255.0).pow(2.2) }
    }
}

/** Jumps up at the first sign of running and relaxes slowly, so the shutter is ready for the next dash. */
class SpeedHold(private val halfLife: Double = 0.8) {
    var value = 0.0; private set
    fun update(speed: Double, dt: Double): Double {
        value = max(speed, value * 0.5.pow(dt / halfLife))
        return value
    }
}

object FramePicker {
    /** How long before the tap registers the person saw the moment: reaction plus screen delay. */
    const val LOOK_BACK_NS = 120_000_000L
    private const val REACH_NS = 260_000_000.0

    /** Sharpest frame near the moment, preferring closer ones when sharpness is similar. */
    fun pick(times: LongArray, sharp: FloatArray, tap: Long): Int {
        val best = sharp.maxOrNull() ?: return -1
        return times.indices.maxByOrNull { i ->
            val away = kotlin.math.abs(times[i] - (tap - LOOK_BACK_NS)) / REACH_NS
            sharp[i] / max(best, 1e-3f) - 0.3 * away * away
        } ?: -1
    }

    /** The [count] frames nearest to [ref] in time with matching exposure, [ref] first. */
    fun neighbours(times: LongArray, totals: DoubleArray, ref: Int, count: Int): List<Int> =
        times.indices.filter { it == ref || totals[it] / totals[ref] in 0.9..1.1 }
            .sortedBy { kotlin.math.abs(times[it] - times[ref]) }.take(count)
}
