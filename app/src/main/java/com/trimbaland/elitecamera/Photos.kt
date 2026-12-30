package com.trimbaland.elitecamera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Optional adjustments. 0.5 is what the app chose for the photo, 0 is none. */
data class Finish(val blur: Float, val colour: Float)

/** One photo: an untouched original kept in the app, and the finished picture in the gallery. */
data class Photo(
    val dir: File, val uri: Uri,
    /** Clockwise turn that makes [original] upright. Only photos from version 0.1 need one. */
    val rotation: Int, val iso: Int, val seconds: Double, val focal: Float,
    val aperture: Float, val time: Long, val hasPerson: Boolean, val finish: Finish,
    /** Chosen by the app: subject brightening, and blur as a share of the picture's long side. */
    val lift: Float = 1f, val radius: Float = 0f,
    /** Developed from sensor data, which needs a different finish. */
    val raw: Boolean = false,
) {
    val original get() = File(dir, "original.jpg")
    val focus get() = File(dir, "focus.bin")
}

class PhotoLab(private val context: Context) {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "lab") }
    private val vision = Vision(context)
    private val root = File(context.filesDir, "shots").apply { mkdirs() }
    private val heldMegabytes = AtomicInteger()
    val waiting = AtomicInteger()
    @Volatile var onIdle: () -> Unit = {}

    /** Called when a raw picture did not match the phone's own version of the same frame. */
    @Volatile var onRawFault: () -> Unit = {}
    @Volatile var lastNote = "none"; private set

    fun hasRoom() = heldMegabytes.get() < 300

    fun develop(shot: Shot, finish: Finish, done: (Result<Photo>) -> Unit) {
        waiting.incrementAndGet()
        val held = shot.frames.size * 19 + (shot.raw?.frames?.size ?: 0) * 25
        heldMegabytes.addAndGet(held)
        worker.execute {
            done(runCatching { developNow(shot, finish) }.onFailure { Log.e("EliteCamera", "develop", it) })
            heldMegabytes.addAndGet(-held)
            if (waiting.decrementAndGet() == 0) onIdle()
        }
    }

    private fun developNow(shot: Shot, finish: Finish): Photo {
        val developed = shot.raw?.let { developRaw(it, shot) } ?: 0L
        val merged = if (developed != 0L) developed.also { shot.frames.forEach(Native::free) } else try {
            if (shot.frames.size > 2) Native.deflicker(shot.frames)
            if (shot.frames.size > 1) Native.merge(shot.frames, 0) else shot.frames[0]
        } finally {
            if (shot.frames.size > 1) shot.frames.forEach(Native::free)
        }
        val upright = try {
            if (developed == 0L) Native.denoise(merged, 1f)
            Native.rotate(merged, shot.rotation)
        } finally {
            Native.free(merged)
        }
        try {
            val dir = File(root, "%d-%d".format(shot.wallTime, System.nanoTime() % 100000)).apply { mkdirs() }
            // The untouched original is on disk before anything clever happens to it.
            File(dir, "original.jpg").outputStream().use { writeJpeg(upright, 97, it) }
            val rough = Photo(dir, Uri.EMPTY, 0, shot.exposure.iso, shot.exposure.seconds, shot.focalMm, shot.aperture, shot.wallTime, false, finish, raw = developed != 0L)
            save(rough) // enough for rescue() to finish the job if the app is closed before the end
            return complete(upright, rough)
        } finally {
            Native.free(upright)
        }
    }

    /** Returns 0 if the raw data gave nothing usable. Always lets go of the raw frames. */
    private fun developRaw(r: RawShot, shot: Shot): Long {
        val info = FloatArray(3)
        val t = System.nanoTime()
        val image = try {
            runCatching { Native.develop(r.frames, r.k, r.shade, r.sw, r.sh, info) }.onFailure { Log.e("EliteCamera", "raw", it) }.getOrDefault(0L)
        } finally {
            r.frames.forEach(Native::freeRaw)
        }
        if (image == 0L) return 0
        val off = Native.mismatch(image, shot.frames[0])
        lastNote = "raw ${r.frames.size} frames, %.1f merged, gain %.1f, grain %.4f, mismatch %.2f, %d ms".format(info[1], info[0], info[2], off, (System.nanoTime() - t) / 1_000_000)
        if (off < .5f) return image
        Log.w("EliteCamera", "raw picture rejected: $lastNote")
        Native.free(image)
        onRawFault()
        return 0
    }

    /** [upright] is the original, turned the right way up. */
    private fun complete(upright: Long, rough: Photo): Photo {
        val found = runCatching { vision.find(upright) }.onFailure { Log.e("EliteCamera", "people", it) }.getOrNull()
        val mask = found?.mask
        val share = mask?.count { it > .6f }?.div(mask.size.toFloat()) ?: 0f
        val unsure = mask?.count { it in .25f.. .75f }?.div(mask.size * share + 1f) ?: 1f
        // Nobody found, or the whole frame claimed: a blur would be a guess, so leave the photo alone.
        val person = share in .012f..0.9f
        if (person) rough.focus.writeBytes(vision.focus(upright, found!!))
        val draft = rough.copy(hasPerson = person, lift = lift(found?.faceLuma, rough.raw), radius = if (person) radius(share, unsure) else 0f)
        val out = render(upright, draft, rough.finish)
        val photo = try { draft.copy(uri = publish(out, draft, null)) } finally { Native.free(out) }
        save(photo)
        prune()
        return photo
    }

    /** Finishes photos that were cut short, for example by the battery running out. */
    fun rescue(done: (Photo) -> Unit) = worker.execute {
        dirs().mapNotNull(::load).filter { it.uri == Uri.EMPTY }.forEach { p ->
            runCatching {
                val src = open(p)
                try { complete(src, p) } finally { Native.free(src) }
            }.onSuccess(done).onFailure { Log.e("EliteCamera", "rescue", it) }
        }
    }

    /** The stored original, upright. The caller frees it. */
    private fun open(p: Photo, sample: Int = 1): Long {
        val bmp = checkNotNull(BitmapFactory.decodeFile(p.original.path, BitmapFactory.Options().apply { inSampleSize = sample })) { "original missing" }
        val src = Native.fromBitmap(bmp).also { bmp.recycle() }
        return if (p.rotation == 0) src else Native.rotate(src, p.rotation).also { Native.free(src) }
    }

    /** Faces that came out dark are lifted, but only so far: skin is meant to differ between people. */
    private fun lift(face: Float?, raw: Boolean): Float {
        val x = face ?: return if (raw) 1f else 1.12f
        val goal = .6f
        return (goal * (1 - x) / (x * (1 - goal))).coerceIn(1f, 1.45f)
    }

    /** Closer portraits get more blur, as with a real lens. An uncertain outline gets less, where faults would show. */
    private fun radius(share: Float, unsure: Float): Float {
        val near = ((share - .03f) / .3f).coerceIn(0f, 1f)
        return (.007f + .008f * near) * (1 - .6f * ((unsure - .12f) / .3f).coerceIn(0f, 1f))
    }

    /** Applies colour and blur to a copy. The caller frees the result. */
    private fun render(source: Long, p: Photo, f: Finish): Long {
        val copy = Native.merge(longArrayOf(source), 0)
        val c = f.colour * 2
        if (p.raw) Native.finish(copy, 0f, .42f * c, .5f * c, .6f, .35f * minOf(1f, c), 1 + (p.lift - 1) * minOf(1f, c))
        else Native.finish(copy, .25f * c, .22f * c, .45f * c, .6f, .5f * minOf(1f, c), 1 + (p.lift - 1) * minOf(1f, c))
        if (!p.hasPerson || f.blur < .02f) return copy
        // Photos from version 0.1 have no focus data yet.
        if (!p.focus.exists()) p.focus.writeBytes(vision.focus(source, vision.find(source)))
        val out = Native.bokeh(copy, p.focus.readBytes(), p.radius * f.blur * 2)
        return if (out == 0L) copy else out.also { Native.free(copy) }
    }

    /** Upright picture for the screen. A null [finish] shows the untouched original. */
    fun preview(p: Photo, finish: Finish?, sample: Int, done: (Bitmap?) -> Unit) = worker.execute {
        done(runCatching {
            val src = open(p, sample)
            val out = if (finish == null) src else render(src, p, finish).also { Native.free(src) }
            val b = Bitmap.createBitmap(Native.width(out), Native.height(out), Bitmap.Config.ARGB_8888)
            Native.toBitmap(out, b)
            Native.free(out)
            b
        }.onFailure { Log.e("EliteCamera", "preview", it) }.getOrNull())
    }

    /** Re-finishes from the original and replaces the gallery picture. */
    fun update(p: Photo, finish: Finish, done: (Result<Photo>) -> Unit) {
        waiting.incrementAndGet()
        worker.execute {
            done(runCatching {
                val src = open(p)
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
                setAttribute(ExifInterface.TAG_ORIENTATION, "1")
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
                // Without the time zone the gallery guesses it from when the file was last touched, and files edits under the wrong hour.
                val zone = SimpleDateFormat("XXX", Locale.US).format(Date(p.time)).let { if (it == "Z") "+00:00" else it }
                setAttribute(ExifInterface.TAG_OFFSET_TIME, zone)
                setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, zone)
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
        put("lift", p.lift.toDouble()); put("radius", p.radius.toDouble()); put("raw", p.raw)
    }.toString())

    private fun load(dir: File): Photo? = runCatching {
        val j = JSONObject(File(dir, "info.json").readText())
        Photo(dir, Uri.parse(j.getString("uri")), j.getInt("rotation"), j.getInt("iso"), j.getDouble("seconds"), j.getDouble("focal").toFloat(),
            j.getDouble("aperture").toFloat(), j.getLong("time"), j.getBoolean("person"), Finish(j.getDouble("blur").toFloat(), j.getDouble("colour").toFloat()),
            j.optDouble("lift", 1.1).toFloat(), j.optDouble("radius", .01).toFloat(), j.optBoolean("raw"))
    }.getOrNull()

    companion object { const val KEEP = 60 }
}
