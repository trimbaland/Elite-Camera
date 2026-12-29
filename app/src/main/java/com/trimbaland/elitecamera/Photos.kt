package com.trimbaland.elitecamera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import org.json.JSONObject
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.exp

/** The two choices offered to the person. 0..1 each. */
data class Finish(val blur: Float, val colour: Float)

/** One photo: an untouched original kept in the app, and the finished picture in the gallery. */
data class Photo(
    val dir: File, val uri: Uri, val rotation: Int, val iso: Int, val seconds: Double, val focal: Float,
    val aperture: Float, val time: Long, val hasPerson: Boolean, val finish: Finish,
) {
    val original get() = File(dir, "original.jpg")
    val mask get() = File(dir, "mask.bin")
}

/** Finds people (and in practice pets) with Google's MediaPipe multiclass selfie model, on the phone. */
class PersonFinder(context: Context) {
    private val net = context.assets.openFd("selfie_multiclass_256x256.tflite").use { fd ->
        FileInputStream(fd.fileDescriptor).channel.use { ch ->
            Interpreter(ch.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength), Interpreter.Options().setNumThreads(4))
        }
    }
    private val input = floats(N * N * 3)
    private val output = floats(N * N * CLASSES)

    /** Chance that each upright pixel belongs to a person, N x N. */
    fun find(image: Long, rotation: Int): FloatArray {
        input.rewind(); output.rewind()
        Native.segInput(image, rotation, input, N)
        net.run(input, output)
        output.rewind()
        val o = output.asFloatBuffer()
        val v = FloatArray(CLASSES)
        return FloatArray(N * N) {
            o.get(v)
            val m = v.max()
            1 - exp(v[0] - m) / v.fold(0f) { s, x -> s + exp(x - m) }
        }
    }

    companion object {
        const val N = 256
        private const val CLASSES = 6
        fun floats(n: Int): ByteBuffer = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder())

        /** Turns an upright mask to lie the way the sensor saw it. */
        fun toSensor(mask: ByteArray, rotation: Int): ByteBuffer {
            val out = floats(N * N)
            for (y in 0 until N) for (x in 0 until N) {
                val (ux, uy) = Geometry.toUpright((x + .5f) / N, (y + .5f) / N, rotation)
                out.putFloat((mask[(uy * N).toInt().coerceIn(0, N - 1) * N + (ux * N).toInt().coerceIn(0, N - 1)].toInt() and 255) / 255f)
            }
            out.rewind()
            return out
        }
    }
}

class PhotoLab(private val context: Context) {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "lab") }
    private val finder by lazy { PersonFinder(context) }
    private val root = File(context.filesDir, "shots").apply { mkdirs() }
    private val heldFrames = AtomicInteger()
    val waiting = AtomicInteger()
    @Volatile var onIdle: () -> Unit = {}

    /** About 19 MB each at full size. */
    fun hasRoom() = heldFrames.get() < 14

    fun develop(shot: Shot, finish: Finish, done: (Result<Photo>) -> Unit) {
        waiting.incrementAndGet()
        heldFrames.addAndGet(shot.frames.size)
        worker.execute {
            done(runCatching { developNow(shot, finish) }.onFailure { Log.e("EliteCamera", "develop", it) })
            heldFrames.addAndGet(-shot.frames.size)
            if (waiting.decrementAndGet() == 0) onIdle()
        }
    }

    private fun developNow(shot: Shot, finish: Finish): Photo {
        val merged = try {
            if (shot.frames.size > 1) Native.merge(shot.frames, 0) else shot.frames[0]
        } finally {
            if (shot.frames.size > 1) shot.frames.forEach(Native::free)
        }
        try {
            val dir = File(root, "%d-%d".format(shot.wallTime, System.nanoTime() % 100000)).apply { mkdirs() }
            // The untouched original is on disk before anything clever happens to it.
            File(dir, "original.jpg").outputStream().use { writeJpeg(merged, 97, it) }
            val rough = Photo(dir, Uri.EMPTY, shot.rotation, shot.exposure.iso, shot.exposure.seconds, shot.focalMm, shot.aperture, shot.wallTime, false, finish)
            save(rough) // enough for rescue() to finish the job if the app is closed before the end
            return complete(merged, rough)
        } finally {
            Native.free(merged)
        }
    }

    private fun complete(merged: Long, rough: Photo): Photo {
        val dir = rough.dir
        val finish = rough.finish
        val mask = runCatching { finder.find(merged, rough.rotation) }.onFailure { Log.e("EliteCamera", "mask", it) }.getOrNull()
        val share = mask?.count { it > .6f }?.div(mask.size.toFloat()) ?: 0f
        // Nobody found, or the whole frame claimed: a blur would be a guess, so leave the photo alone.
        val person = share in .006f..0.93f
        if (person) File(dir, "mask.bin").writeBytes(ByteArray(mask!!.size) { (mask[it] * 255).toInt().toByte() })
        val draft = rough.copy(hasPerson = person)
        val out = render(merged, draft, finish)
        val photo = try { draft.copy(uri = publish(out, draft, null)) } finally { Native.free(out) }
        save(photo)
        prune()
        return photo
    }

    /** Finishes photos that were cut short, for example by the battery running out. */
    fun rescue(done: (Photo) -> Unit) = worker.execute {
        dirs().mapNotNull(::load).filter { it.uri == Uri.EMPTY }.forEach { p ->
            runCatching {
                val bmp = BitmapFactory.decodeFile(p.original.path)
                val src = Native.fromBitmap(bmp).also { bmp.recycle() }
                try { complete(src, p) } finally { Native.free(src) }
            }.onSuccess(done).onFailure { Log.e("EliteCamera", "rescue", it) }
        }
    }

    /** Applies colour and blur to a copy. The caller frees the result. */
    private fun render(source: Long, p: Photo, f: Finish): Long {
        val copy = Native.merge(longArrayOf(source), 0)
        val c = f.colour
        val noisy = ((p.iso - 200) / 2400f).coerceIn(0f, 1f)
        Native.finish(copy, (.18f + .24f * c) * (1 - .3f * noisy), .44f * c, .8f * c, .18f * c, .75f - .35f * noisy, .3f + .6f * noisy)
        if (!p.hasPerson || f.blur < .02f) return copy
        val mask = PersonFinder.toSensor(p.mask.readBytes(), p.rotation)
        return Native.bokeh(copy, mask, PersonFinder.N, PersonFinder.N, f.blur, p.rotation).also { Native.free(copy) }
    }

    /** Upright picture for the screen. A null [finish] shows the untouched original. */
    fun preview(p: Photo, finish: Finish?, sample: Int, done: (Bitmap?) -> Unit) = worker.execute {
        done(runCatching {
            val bmp = BitmapFactory.decodeFile(p.original.path, BitmapFactory.Options().apply { inSampleSize = sample })
            val src = Native.fromBitmap(bmp).also { bmp.recycle() }
            val out = if (finish == null) src else render(src, p, finish).also { Native.free(src) }
            val b = Bitmap.createBitmap(Native.width(out), Native.height(out), Bitmap.Config.ARGB_8888)
            Native.toBitmap(out, b)
            Native.free(out)
            if (p.rotation == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(p.rotation.toFloat()) }, true)
        }.onFailure { Log.e("EliteCamera", "preview", it) }.getOrNull())
    }

    /** Re-finishes from the original and replaces the gallery picture. */
    fun update(p: Photo, finish: Finish, done: (Result<Photo>) -> Unit) {
        waiting.incrementAndGet()
        worker.execute {
            done(runCatching {
                val bmp = BitmapFactory.decodeFile(p.original.path)
                val src = Native.fromBitmap(bmp).also { bmp.recycle() }
                val out = try { render(src, p, finish) } finally { Native.free(src) }
                val uri = try { publish(out, p, p.uri) } finally { Native.free(out) }
                p.copy(uri = uri, finish = finish).also(::save)
            }.onFailure { Log.e("EliteCamera", "update", it) })
            if (waiting.decrementAndGet() == 0) onIdle()
        }
    }

    fun delete(p: Photo, done: () -> Unit) = worker.execute {
        runCatching { context.contentResolver.delete(p.uri, null, null) }
        p.dir.deleteRecursively()
        done()
    }

    fun recent(done: (List<Photo>) -> Unit) = worker.execute { done(dirs().mapNotNull(::load).filter { it.uri != Uri.EMPTY }) }

    private fun dirs() = root.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name } ?: emptyList()

    /** Only the app's own originals are dropped. Gallery pictures are never touched. */
    private fun prune() = dirs().drop(KEEP).forEach { it.deleteRecursively() }

    private fun writeJpeg(h: Long, quality: Int, to: java.io.OutputStream) {
        val w = Native.width(h)
        val ht = Native.height(h)
        val nv21 = ByteArray(w * ht * 3 / 2).also { Native.toNv21(h, it) }
        check(YuvImage(nv21, ImageFormat.NV21, w, ht, null).compressToJpeg(Rect(0, 0, w, ht), quality, to)) { "JPEG failed" }
    }

    private fun publish(image: Long, p: Photo, existing: Uri?): Uri {
        val tmp = File.createTempFile("out", ".jpg", context.cacheDir)
        try {
            tmp.outputStream().use { writeJpeg(image, 95, it) }
            ExifInterface(tmp).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, when (p.rotation) { 90 -> "6"; 180 -> "3"; 270 -> "8"; else -> "1" })
                setAttribute(ExifInterface.TAG_MAKE, android.os.Build.MANUFACTURER)
                setAttribute(ExifInterface.TAG_MODEL, android.os.Build.MODEL)
                setAttribute(ExifInterface.TAG_SOFTWARE, "Elite Camera")
                setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, p.iso.toString())
                setAttribute(ExifInterface.TAG_EXPOSURE_TIME, p.seconds.toString())
                setAttribute(ExifInterface.TAG_F_NUMBER, p.aperture.toString())
                setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(p.focal * 1000).toInt()}/1000")
                val at = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(p.time))
                setAttribute(ExifInterface.TAG_DATETIME, at)
                setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, at)
                saveAttributes()
            }
            val r = context.contentResolver
            if (existing != null) runCatching {
                r.openOutputStream(existing, "wt")!!.use { o -> tmp.inputStream().use { it.copyTo(o) } }
                return existing
            } // deleted from the gallery meanwhile: fall through and add it again
            val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "Elite_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(p.time)) + ".jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Elite Camera")
                put(MediaStore.Images.Media.DATE_TAKEN, p.time)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }) ?: error("The gallery refused the photo")
            r.openOutputStream(uri)!!.use { o -> tmp.inputStream().use { it.copyTo(o) } }
            r.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            return uri
        } finally {
            tmp.delete()
        }
    }

    private fun save(p: Photo) = File(p.dir, "info.json").writeText(JSONObject().apply {
        put("uri", p.uri.toString()); put("rotation", p.rotation); put("iso", p.iso); put("seconds", p.seconds)
        put("focal", p.focal.toDouble()); put("aperture", p.aperture.toDouble()); put("time", p.time); put("person", p.hasPerson)
        put("blur", p.finish.blur.toDouble()); put("colour", p.finish.colour.toDouble())
    }.toString())

    private fun load(dir: File): Photo? = runCatching {
        val j = JSONObject(File(dir, "info.json").readText())
        Photo(dir, Uri.parse(j.getString("uri")), j.getInt("rotation"), j.getInt("iso"), j.getDouble("seconds"), j.getDouble("focal").toFloat(),
            j.getDouble("aperture").toFloat(), j.getLong("time"), j.getBoolean("person"), Finish(j.getDouble("blur").toFloat(), j.getDouble("colour").toFloat()))
    }.getOrNull()

    companion object { const val KEEP = 60 }
}
