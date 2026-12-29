package com.trimbaland.elitecamera

import android.graphics.Bitmap
import java.nio.ByteBuffer

/** Image work in C++. Long values are image handles that must be released with [free]. */
object Native {
    init { System.loadLibrary("elite") }

    external fun pack(y: ByteBuffer, yStride: Int, u: ByteBuffer, v: ByteBuffer, uvStride: Int, uvPixelStride: Int, w: Int, h: Int): Long
    external fun free(h: Long)
    external fun width(h: Long): Int
    external fun height(h: Long): Int
    external fun sharpness(y: ByteBuffer, stride: Int, w: Int, h: Int, l: Int, t: Int, r: Int, b: Int): Float
    external fun smallLuma(y: ByteBuffer, stride: Int, w: Int, h: Int, out: ByteBuffer, sw: Int, sh: Int)
    external fun motion(prev: ByteBuffer, cur: ByteBuffer, w: Int, h: Int, l: Int, t: Int, r: Int, b: Int): Float
    external fun merge(frames: LongArray, ref: Int): Long
    external fun deflicker(frames: LongArray): Float
    external fun denoise(h: Long, strength: Float)
    external fun finish(h: Long, shadows: Float, contrast: Float, vibrance: Float, sharpen: Float, neutral: Float, brighten: Float)
    external fun rotate(h: Long, degrees: Int): Long
    /** [people] covers the picture, [matte] covers [crop]. [depth] is nearness, or null to guess from the floor. */
    external fun focus(h: Long, people: ByteBuffer, pn: Int, matte: ByteBuffer, mn: Int, crop: FloatArray, depth: ByteBuffer?, dw: Int, dh: Int): ByteArray
    /** [radius] is a share of the long side. Returns 0 if [focus] is damaged. */
    external fun bokeh(h: Long, focus: ByteArray, radius: Float): Long
    external fun toNv21(h: Long, out: ByteArray)
    external fun netInput(h: Long, out: ByteBuffer, nw: Int, nh: Int, crop: FloatArray, mean: FloatArray, std: FloatArray, planar: Boolean)
    external fun fromBitmap(b: Bitmap): Long
    external fun toBitmap(h: Long, b: Bitmap)
}
