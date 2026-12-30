package com.trimbaland.elitecamera

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.pow

class LogicTest {
    private val s24 = SensorLimits(25, 3200, 1 / 20000.0, 1 / 7.0)

    /** Exposure total that EV100 [ev] calls for at f/1.8. */
    private fun light(ev: Double) = 1.8.pow(2) / 2.0.pow(ev)

    private fun pick(ev: Double, speed: Double) = ExposureProgram.choose(light(ev), speed, s24, 50)

    @Test fun daylightRunningIsFrozen() {
        val e = pick(12.0, 2700.0)
        assertTrue("$e", e.seconds <= 1 / 650.0 && e.iso <= 200)
    }

    /** The scene from the first real test: ISO 2650 at 1/400, a child standing, lamps pulsing at 100 Hz. */
    @Test fun eveningRoomUsesOneLampPulse() {
        val e = ExposureProgram.choose(26.5 / 400, 600.0, s24, 50)
        assertEquals(1 / 100.0, e.seconds, 1e-9)
        assertTrue("$e", e.iso in 600..720)
        assertEquals(1 / 120.0, ExposureProgram.choose(26.5 / 400, 600.0, s24, 60).seconds, 1e-9)
    }

    @Test fun eveningRoomSpeedsUpForRunning() {
        val e = ExposureProgram.choose(26.5 / 400, 2700.0, s24, 50)
        assertTrue("$e", e.seconds < 1 / 300.0 && e.iso <= 3200)
    }

    @Test fun veryDimStaysWithinLampPulses() {
        for (v in listOf(0.0, 600.0, 3000.0)) {
            val s = pick(3.0, v).seconds
            assertTrue("$s", (1..4).any { kotlin.math.abs(it / 100.0 - s) < 1e-9 })
        }
    }

    @Test fun brightnessIsKeptWheneverTheSensorAllowsIt() {
        for (ev in 5..16) for (v in listOf(0.0, 800.0, 2700.0, 6000.0)) {
            val t = light(ev.toDouble())
            val e = pick(ev.toDouble(), v)
            if (e.iso < 3200) assertEquals("ev $ev speed $v", 1.0, e.total / t, 0.05)
        }
    }

    @Test fun fasterMovementNeverGetsSlowerShutter() {
        for (ev in 2..16) {
            var last = 1.0
            for (v in 0..8000 step 100) {
                val s = pick(ev.toDouble(), v.toDouble()).seconds
                assertTrue("ev $ev speed $v", s <= last * 1.0001)
                last = s
            }
        }
    }

    /** Whole loop with five frames of camera delay and a lamp switched on and off. */
    @Test fun meterSettlesWithoutSwinging() {
        val m = Meter(0.05)
        val pipe = ArrayDeque(List(5) { m.total })
        val seen = mutableListOf<Double>()
        for (frame in 0 until 120) {
            val scene = if (frame < 60) 2.0 else 12.0
            val used = pipe.removeFirst()
            val y = (255 * (scene * used).coerceAtMost(1.0).pow(1 / 2.2)).toInt()
            seen += y.toDouble()
            m.update(ByteArray(100) { y.toByte() }, { 1f }, used)
            pipe += m.total
        }
        val goal = 255 * Meter.TARGET.pow(1 / 2.2)
        assertEquals(goal, seen[30], 6.0)
        assertEquals(goal, seen[90], 6.0)
        assertTrue("swings: ${seen.subList(75, 120)}", seen.subList(75, 120).all { kotlin.math.abs(it - goal) < 8 })
    }

    @Test fun picksSharpFrameNearTheMoment() {
        val t = LongArray(10) { it * 33_000_000L }
        val tap = 300_000_000L
        assertEquals(5, FramePicker.pick(t, FloatArray(10) { 100f }, tap)) // equal sharpness: what the person saw
        assertEquals(7, FramePicker.pick(t, FloatArray(10) { if (it == 7) 200f else 100f }, tap))
        assertEquals(-1, FramePicker.pick(LongArray(0), FloatArray(0), tap))
    }

    @Test fun neighboursSkipDifferentExposure() {
        val t = LongArray(5) { it * 33L }
        val r = FramePicker.neighbours(t, doubleArrayOf(1.0, 1.0, 1.0, 2.0, 1.0), 2, 3)
        assertEquals(2, r[0]); assertFalse(3 in r); assertEquals(3, r.size)
    }

    @Test fun geometryRoundTripsAndMatchesPhoneHeldUpright() {
        for (rot in listOf(0, 90, 180, 270)) {
            val (sx, sy) = Geometry.toSensor(.2f, .7f, rot)
            val (ux, uy) = Geometry.toUpright(sx, sy, rot)
            assertEquals(.2f, ux, 1e-5f); assertEquals(.7f, uy, 1e-5f)
        }
        // Back sensors sit sideways: the top of an upright picture is the sensor's left edge.
        assertEquals(0f, Geometry.toSensor(.5f, 0f, 90).first, 1e-5f)
        assertEquals(90, Geometry.photoRotation(90, 0, false))
        assertEquals(180, Geometry.photoRotation(90, 90, false))
        assertEquals(270, Geometry.photoRotation(270, 0, true))
    }

    @Test fun statusWordsFollowTheLight() {
        assertEquals(Freeze.FROZEN, ExposureProgram.rate(Exposure(1 / 1000.0, 200), 2700.0))
        assertEquals(Freeze.NEEDS_LIGHT, ExposureProgram.rate(Exposure(1 / 100.0, 3200), 2700.0))
    }

    @Test fun `outline crop surrounds everyone and stays in the picture`() {
        val m = FloatArray(100)
        assertEquals(Crop(0f, 0f, 1f, 1f), Vision.around(m, 10))
        m[3 * 10 + 4] = 1f; m[9 * 10 + 6] = 1f
        val c = Vision.around(m, 10)
        assertEquals(.364f, c.l, .001f); assertEquals(.736f, c.r, .001f)
        assertEquals(.244f, c.t, .001f); assertEquals(1f, c.b, 0f)
    }

    @Test fun nightModeComesOnInADimRoomAndGathersMoreLight() {
        val dim = 26.5 / 400 * 2.5 // two and a half times darker than the evening room
        assertFalse(ExposureProgram.isNight(26.5 / 400, 50, false))
        assertTrue(ExposureProgram.isNight(dim, 50, false))
        assertTrue("does not flicker on and off", ExposureProgram.isNight(dim * .7, 50, true))
        assertFalse(ExposureProgram.isNight(dim * .7, 50, false))
        assertEquals(3 / 100.0, ExposureProgram.choose(dim, 50.0, s24, 50).seconds, 1e-9)
        assertEquals("a child on the move", 1 / 100.0, ExposureProgram.choose(dim, 700.0, s24, 50).seconds, 1e-9)
        assertEquals(12, ExposureProgram.rawCount(2000, false, true))
    }

    @Test fun frameClockIsRecognisedWhateverThePhoneClaims() {
        val nano = 5_000_000_000_000L; val boot = nano + 7_200_000_000_000L // two hours asleep since start
        assertEquals(7_200_000_000_000L, FrameClock.offset(boot - 60_000_000, nano, boot))
        assertEquals(0L, FrameClock.offset(nano - 60_000_000, nano, boot))
    }
}
