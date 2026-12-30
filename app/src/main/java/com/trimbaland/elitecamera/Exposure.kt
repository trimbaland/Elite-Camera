package com.trimbaland.elitecamera

import kotlin.math.ceil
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
    /** One mains pulse would need more ISO than this: time for night mode. The lower figure is for leaving it. */
    private const val NIGHT_IN = 1300
    private const val NIGHT_OUT = 900
    private const val NIGHT_ISO = 640

    fun isNight(total: Double, mainsHz: Int, now: Boolean) = iso(total, 0.5 / mainsHz) > if (now) NIGHT_OUT else NIGHT_IN

    /** Largest smear, in full-size pixels, that still looks crisp when the photo fills a phone screen. */
    private const val SMEAR_DAY = 4.0
    private const val SMEAR_LAMP = 8.0
    private const val CHEAP_ISO = 200

    /**
     * [mainsHz] is the local mains frequency. Lamps pulse at twice that, so indoors any exposure that is not a
     * whole number of pulses flickers. One pulse, 1/100 s in Europe, also gathers four times the light of 1/400.
     */
    fun choose(total: Double, speed: Double, lim: SensorLimits, mainsHz: Int): Exposure {
        val pulse = 0.5 / mainsHz
        val s = if (iso(total, pulse) < LAMP_ISO) daylight(total, speed, lim) else lamplight(total, speed, lim, pulse)
        val t = s.coerceIn(lim.shortest, lim.longest)
        return Exposure(t, iso(total, t).coerceIn(lim.isoMin.toDouble(), lim.isoMax.toDouble()).toInt())
    }

    private fun daylight(total: Double, speed: Double, lim: SensorLimits): Double {
        val want = (SMEAR_DAY / max(speed, 1.0)).coerceIn(1 / 2000.0, 1 / 250.0)
        // Plenty of light: go faster than needed, because children start running without notice.
        val s = min(want, max(total * 100 / CHEAP_ISO, 1 / 2000.0))
        return if (iso(total, s) < lim.isoMin) total * 100 / lim.isoMin else s
    }

    private fun lamplight(total: Double, speed: Double, lim: SensorLimits, pulse: Double): Double {
        // Too dark for one pulse: take as many as the movement allows, up to 1/25 s.
        val wanted = ceil(iso(total, pulse) / NIGHT_ISO).toInt()
        val allowed = if (speed < 120) 4 else if (speed < 220) 3 else if (speed < 400) 2 else 1
        if (iso(total, pulse) > NIGHT_IN && allowed > 1) return pulse * min(wanted, allowed)
        if (speed <= SMEAR_LAMP / pulse * 1.15) return pulse
        val want = (SMEAR_LAMP / speed).coerceIn(1 / 500.0, pulse)
        return max(want, min(pulse, total * 100 / lim.isoMax))
    }

    private fun iso(total: Double, s: Double) = total * 100 / s

    fun rate(e: Exposure, speed: Double): Freeze {
        val smear = e.seconds * max(speed, 300.0)
        return if (smear <= 10) Freeze.FROZEN else if (smear <= 20) Freeze.FAIR else Freeze.NEEDS_LIGHT
    }

    /** Frames to average. Bright scenes are clean already and are best left as shot. */
    fun mergeCount(iso: Int, burst: Boolean) = when {
        iso <= 100 -> 1
        burst -> 3
        iso <= 400 -> 3
        iso <= 1000 -> 5
        else -> 7
    }

    /** Raw frames carry far more to gain from merging, and at night more frames are awaited after the press. */
    fun rawCount(iso: Int, burst: Boolean, night: Boolean) = when {
        burst -> if (iso <= 100) 2 else 4
        night -> NIGHT_FRAMES
        iso <= 100 -> 4
        iso <= 400 -> 6
        else -> 8
    }
    const val NIGHT_FRAMES = 12

    private const val LAMP_ISO = 80

    /** Lands where mains runs at 60 Hz. Everywhere else is 50. */
    private val SIXTY = "US CA MX GT BZ SV HN NI CR PA CU DO HT PR BS BM VI KY TC CO VE EC PE BR SR GY KR PH TW SA GU LR".split(" ").toSet()
    fun mainsHz(country: String) = if (country.uppercase() in SIXTY) 60 else 50
}

/**
 * Light meter. Each reading is judged against the exposure that frame really had, so the several
 * frames of delay in the camera pipeline cannot make brightness swing.
 */
class Meter(start: Double) {
    var total = start; private set
    /** Brighter or darker by choice: 2 is one stop up. */
    var bias = 1.0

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
        val need = frameTotal * (target * bias / max(s / n, 1e-4)).coerceIn(1 / 8.0, 8.0)
        total = exp(ln(total) + 0.3 * (ln(need) - ln(total))).coerceIn(1e-6, 100.0)
    }

    companion object {
        const val TARGET = 0.21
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

/**
 * Phones stamp frames with one of two clocks that drift apart whenever the phone sleeps, and some name the wrong
 * one. Taking their word can put the tap hours away from every frame, so go by which clock the frames really follow.
 */
object FrameClock {
    /** What to add to System.nanoTime() to get the frames' clock. */
    fun offset(frame: Long, nanoTime: Long, sinceBoot: Long): Long =
        if (kotlin.math.abs(frame - sinceBoot) < kotlin.math.abs(frame - nanoTime)) sinceBoot - nanoTime else 0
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
