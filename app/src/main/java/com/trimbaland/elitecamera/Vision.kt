package com.trimbaland.elitecamera

import android.content.Context
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.exp

/** A network from the app's assets with float input and output. */
private class Net(context: Context, name: String, val inputs: Int, val outputs: Int) {
    val input = floats(inputs)
    val output = floats(outputs)
    private val net = context.assets.openFd(name).use { fd ->
        FileInputStream(fd.fileDescriptor).channel.use { ch ->
            Interpreter(ch.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength), Interpreter.Options().setNumThreads(4))
        }
    }

    fun run(fill: (ByteBuffer) -> Unit): ByteBuffer {
        input.rewind(); output.rewind()
        fill(input)
        net.run(input, output)
        input.rewind(); output.rewind()
        return output
    }
}

private fun floats(n: Int): ByteBuffer = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder())

/** Part of the picture, in 0..1. */
data class Crop(val l: Float, val t: Float, val r: Float, val b: Float) {
    val array get() = floatArrayOf(l, t, r, b)
}

/** Reads an upright picture, entirely on the phone: who is in it, their exact outline, and how far away everything is. */
class Vision(private val context: Context) {
    private val people by lazy { Net(context, "selfie_multiclass_256x256.tflite", P * P * 3, P * P * CLASSES) }
    private val matting by lazy { Net(context, "modnet.tflite", M * M * 3, M * M) }
    private val depth by lazy { Net(context, "depth_anything_v2_small.tflite", DW * DH * 3, DW * DH) }

    /** [mask]: chance that each pixel belongs to a person, P x P. [faceLuma]: 0..1, or null without a face. */
    class Found(val mask: FloatArray, val faceLuma: Float?)

    fun find(image: Long): Found {
        val o = people.run { Native.netInput(image, it, P, P, WHOLE.array, FloatArray(3), FloatArray(3) { 1f }, false) }.asFloatBuffer()
        val rgb = people.input.asFloatBuffer()
        val v = FloatArray(CLASSES)
        var luma = 0.0
        var faces = 0
        val mask = FloatArray(P * P) { i ->
            o.get(v)
            val m = v.max()
            val sum = v.fold(0f) { s, x -> s + exp(x - m) }
            if (exp(v[FACE] - m) / sum > .7f) {
                luma += .299 * rgb.get(3 * i) + .587 * rgb.get(3 * i + 1) + .114 * rgb.get(3 * i + 2)
                faces++
            }
            1 - exp(v[0] - m) / sum
        }
        return Found(mask, if (faces > 60) (luma / faces).toFloat() else null)
    }

    /** What to keep sharp and how much to blur the rest. Each step has a simpler stand-in if its network cannot run. */
    fun focus(image: Long, found: Found): ByteArray {
        val coarse = floats(P * P).apply { asFloatBuffer().put(found.mask) }
        val near = attempt("depth") { depth.run { Native.netInput(image, it, DW, DH, WHOLE.array, MEAN, STD, true) } }
        val crop = around(found.mask, P)
        val half = FloatArray(3) { .5f }
        val fine = attempt("matte") { matting.run { Native.netInput(image, it, M, M, crop.array, half, half, true) } }
        return if (fine != null) Native.focus(image, coarse, P, fine, M, crop.array, near, DW, DH)
        else Native.focus(image, coarse, P, coarse, P, WHOLE.array, near, DW, DH)
    }

    private fun <T> attempt(what: String, block: () -> T): T? = runCatching(block).onFailure { Log.e("EliteCamera", what, it) }.getOrNull()

    companion object {
        const val P = 256
        private const val M = 512
        private const val DW = 686
        private const val DH = 518
        private const val CLASSES = 6
        private const val FACE = 3
        private val WHOLE = Crop(0f, 0f, 1f, 1f)
        private val MEAN = floatArrayOf(.485f, .456f, .406f)
        private val STD = floatArrayOf(.229f, .224f, .225f)

        /** The box around everyone in an n x n mask, with some air. */
        fun around(mask: FloatArray, n: Int): Crop {
            var l = n; var t = n; var r = -1; var b = -1
            for (y in 0 until n) for (x in 0 until n) if (mask[y * n + x] > .5f) {
                l = minOf(l, x); r = maxOf(r, x); t = minOf(t, y); b = maxOf(b, y)
            }
            if (r < 0) return WHOLE
            val px = (r + 1 - l) * .12f
            val py = (b + 1 - t) * .08f
            return Crop(((l - px) / n).coerceAtLeast(0f), ((t - py) / n).coerceAtLeast(0f), ((r + 1 + px) / n).coerceAtMost(1f), ((b + 1 + py) / n).coerceAtMost(1f))
        }
    }
}
