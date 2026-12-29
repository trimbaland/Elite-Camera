package com.trimbaland.elitecamera

/** A rectangle in 0..1 picture coordinates. */
data class Box(val l: Float, val t: Float, val r: Float, val b: Float) {
    val w get() = r - l
    val h get() = b - t
    val cx get() = (l + r) / 2
    val cy get() = (t + b) / 2
    fun grow(f: Float) = Box((cx - w * f / 2).coerceIn(0f, 1f), (cy - h * f / 2).coerceIn(0f, 1f), (cx + w * f / 2).coerceIn(0f, 1f), (cy + h * f / 2).coerceIn(0f, 1f))
    fun far(o: Box) = kotlin.math.abs(cx - o.cx) + kotlin.math.abs(cy - o.cy) > 0.04f || w / o.w !in 0.75f..1.33f
}

/** Converts between the sensor's own orientation and what is upright. [rot] is the clockwise turn needed. */
object Geometry {
    fun toSensor(ux: Float, uy: Float, rot: Int): Pair<Float, Float> = when (rot) {
        90 -> uy to 1 - ux
        180 -> 1 - ux to 1 - uy
        270 -> 1 - uy to ux
        else -> ux to uy
    }

    fun toUpright(sx: Float, sy: Float, rot: Int): Pair<Float, Float> = toSensor(sx, sy, (360 - rot) % 360)

    fun toUpright(b: Box, rot: Int, mirror: Boolean): Box {
        val (x0, y0) = toUpright(b.l, b.t, rot)
        val (x1, y1) = toUpright(b.r, b.b, rot)
        val u = Box(minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1))
        return if (mirror) Box(1 - u.r, u.t, 1 - u.l, u.b) else u
    }

    /** Clockwise turn that makes a photo upright, given how the phone is held (0, 90, 180, 270). */
    fun photoRotation(sensor: Int, device: Int, front: Boolean) =
        if (front) (sensor - device + 360) % 360 else (sensor + device) % 360
}
