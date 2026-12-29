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
    external fun finish(h: Long, shadows: Float, contrast: Float, vibrance: Float, warmth: Float, sharpen: Float, chromaNr: Float)
    external fun bokeh(h: Long, mask: ByteBuffer, mw: Int, mh: Int, strength: Float, down: Int): Long
    external fun toNv21(h: Long, out: ByteArray)
    external fun segInput(h: Long, rot: Int, out: ByteBuffer, n: Int)
    external fun fromBitmap(b: Bitmap): Long
    external fun toBitmap(h: Long, b: Bitmap)
}
