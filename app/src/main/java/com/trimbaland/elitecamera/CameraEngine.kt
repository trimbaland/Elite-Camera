package com.trimbaland.elitecamera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics as CC
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.telephony.TelephonyManager
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Frames taken around one press, ready to be merged. [frames] are native handles, sharpest first. */
class Shot(
    val frames: LongArray, val rotation: Int, val exposure: Exposure, val focalMm: Float, val aperture: Float,
    val burst: Boolean, val wallTime: Long,
)

data class LiveInfo(
    val exposure: Exposure? = null, val freeze: Freeze = Freeze.FROZEN, val speed: Double = 0.0,
    /** Upright, as displayed. */
    val face: Box? = null, val focused: Boolean = false,
)

/**
 * Runs the camera and keeps the last third of a second of full-size frames in memory. Pressing the
 * shutter picks from frames that already exist, so there is no shutter delay to miss the moment in.
 *
 * All state lives on one background thread.
 */
@SuppressLint("MissingPermission")
class CameraEngine(
    private val context: Context,
    private val onLive: (LiveInfo) -> Unit,
    private val onShot: (Shot) -> Unit,
    private val onProblem: (String) -> Unit,
) {
    private class Frame(val image: Image, val small: ByteBuffer) {
        val time: Long = image.timestamp
        var total = 0.0
        var exposure: Exposure? = null
        var focal = 0f
        var aperture = 0f
        var settled = true
    }
    private class Press(val time: Long, val burst: Boolean, val rotation: Int)

    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var request: CaptureRequest.Builder? = null
    private var preview: Surface? = null
    private var generation = 0

    private lateinit var cc: CC
    private var front = false
    private var active = Rect(0, 0, 1, 1)
    private var yuv = Size(0, 0)
    private var limits = SensorLimits(50, 3200, 1 / 8000.0, 1 / 10.0)
    private var sensorIsoMax = 3200
    private var manual = true
    private var frameNs = 33_333_333L
    private var clockOffset = 0L

    private val ring = ArrayDeque<Frame>()
    private val results = LinkedHashMap<Long, CaptureResult>()
    private val presses = ArrayDeque<Press>()
    private val spareSmall = ArrayDeque<ByteBuffer>()
    private var meter = Meter(0.05)
    private val hold = SpeedHold()
    private var applied: Exposure? = null
    private var appliedAt = 0L
    private var mismatches = 0
    private var zoom = 1f
    private var face: Box? = null
    private var faceAt = 0L
    private var tapped: Box? = null
    private var tappedAt = 0L
    private var afRegion: Box? = null
    private var lastBurst = 0L
    private var lastLive = 0L
    private var previousSmall: ByteBuffer? = null
    private var previousTime = 0L
    private var dropped = 0

    private val mainsHz = ExposureProgram.mainsHz(
        context.getSystemService(TelephonyManager::class.java)?.networkCountryIso?.ifEmpty { null } ?: Locale.getDefault().country)

    @Volatile var deviceRotation = 0
    @Volatile var bursting = false
    /** Stops a burst from outrunning the memory that finished pictures free up. */
    @Volatile var roomForMore: () -> Boolean = { true }
    @Volatile var zoomRange = 1f..1f; private set
    @Volatile var sensorOrientation = 90; private set
    @Volatile private var lastShotNote = "none"

    fun open(surface: Surface, useFront: Boolean, startZoom: Float) = handler.post {
        closeNow()
        val gen = ++generation
        preview = surface
        front = useFront
        zoom = startZoom
        try {
            val want = if (useFront) CC.LENS_FACING_FRONT else CC.LENS_FACING_BACK
            // The first camera on each side is the combined one that switches lenses as you zoom.
            val id = manager.cameraIdList.first { manager.getCameraCharacteristics(it)[CC.LENS_FACING] == want }
            cc = manager.getCameraCharacteristics(id)
            readCapabilities()
            manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (gen != generation) return d.close()
                    device = d
                    startSession(gen)
                }
                override fun onDisconnected(d: CameraDevice) { d.close(); if (gen == generation) closeNow() }
                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    if (gen == generation) { closeNow(); onProblem("The camera stopped (error $error). Close other camera apps and reopen this one.") }
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "open", e)
            onProblem("The camera could not be opened: ${e.message}")
        }
    }

    fun close() = handler.post { generation++; closeNow() }

    fun setZoom(z: Float) = handler.post {
        zoom = z.coerceIn(zoomRange.start, zoomRange.endInclusive)
        face = null
        tapped = null
        submit()
    }

    /** [x], [y] in 0..1 of the preview as displayed. */
    fun tapFocus(x: Float, y: Float) = handler.post {
        val (sx, sy) = Geometry.toSensor(if (front) 1 - x else x, y, sensorOrientation)
        tapped = Box(sx - .06f, sy - .08f, sx + .06f, sy + .08f).grow(1f)
        tappedAt = SystemClock.elapsedRealtime()
        submit()
    }

    fun shoot() {
        val t = System.nanoTime()
        val rot = Geometry.photoRotation(sensorOrientation, deviceRotation, front)
        handler.post { presses += Press(t + clockOffset, false, rot) }
    }

    private fun readCapabilities() {
        active = cc[CC.SENSOR_INFO_ACTIVE_ARRAY_SIZE]!!
        sensorOrientation = cc[CC.SENSOR_ORIENTATION] ?: 90
        val zr: Range<Float>? = cc[CC.CONTROL_ZOOM_RATIO_RANGE]
        zoomRange = if (zr != null) zr.lower..zr.upper else 1f..1f
        zoom = zoom.coerceIn(zoomRange.start, zoomRange.endInclusive)
        val caps = cc[CC.REQUEST_AVAILABLE_CAPABILITIES] ?: intArrayOf()
        val iso = cc[CC.SENSOR_INFO_SENSITIVITY_RANGE]
        val exp = cc[CC.SENSOR_INFO_EXPOSURE_TIME_RANGE]
        manual = CC.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps && iso != null && exp != null
        if (iso != null && exp != null) {
            val boost = cc[CC.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE]?.upper ?: 100
            sensorIsoMax = iso.upper
            limits = SensorLimits(iso.lower, (iso.upper * min(boost, 200) / 100), exp.lower / 1e9, exp.upper / 1e9)
        }
        // Some phones stamp frames with a clock that keeps running during sleep.
        clockOffset = if (cc[CC.SENSOR_INFO_TIMESTAMP_SOURCE] == CC.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME)
            SystemClock.elapsedRealtimeNanos() - System.nanoTime() else 0
    }

    /** Biggest first among sizes the camera can stream smoothly, then slower or smaller ones as a last resort. */
    private fun frameSizes(): List<Size> {
        val map = cc[CC.SCALER_STREAM_CONFIGURATION_MAP]!!
        fun quick(s: Size) = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, s) <= 50_000_000 && s.width >= 1900
        return map.getOutputSizes(ImageFormat.YUV_420_888)
            .filter { abs(it.width / it.height.toFloat() - 4 / 3f) < .02f && it.width.toLong() * it.height <= 13_500_000 && it.width >= 1200 }
            .sortedWith(compareByDescending<Size> { quick(it) }.thenByDescending { it.width * it.height })
    }

    private fun startSession(gen: Int, attempt: Int = 0) {
        val d = device ?: return
        val size = frameSizes().getOrNull(attempt) ?: return onProblem("This camera cannot supply full-size frames quickly enough.")
        yuv = size
        frameNs = max(33_333_333L, cc[CC.SCALER_STREAM_CONFIGURATION_MAP]!!.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size))
        reader?.close()
        val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, RING + 4)
        reader = r
        r.setOnImageAvailableListener({ if (gen == generation && reader === r) onImage(r) }, handler)
        val next = { if (gen == generation) startSession(gen, attempt + 1) }
        try {
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(preview!!), OutputConfiguration(r.surface)), executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (gen != generation) return
                        session = s
                        request = buildRequest(d, r)
                        meter = Meter(0.05)
                        applied = null
                        submit()
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) { next() }
                })
            d.createCaptureSession(config)
        } catch (e: Exception) {
            Log.w(TAG, "session at $size", e)
            next()
        }
    }

    private fun buildRequest(d: CameraDevice, r: ImageReader) = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
        addTarget(preview!!)
        addTarget(r.surface)
        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        if (CC.CONTROL_AF_MODE_CONTINUOUS_PICTURE in (cc[CC.CONTROL_AF_AVAILABLE_MODES] ?: intArrayOf()))
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        if (CC.STATISTICS_FACE_DETECT_MODE_SIMPLE in (cc[CC.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES] ?: intArrayOf()))
            set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE)
        if (1 in (cc[CC.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION] ?: intArrayOf()))
            set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        // The phone's own quick clean-up turns grain into worm shapes that nothing can undo. Ask for as little
        // as possible: merging and denoising afterwards does a better job on honest grain.
        val nr = cc[CC.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES] ?: intArrayOf()
        listOf(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL, CaptureRequest.NOISE_REDUCTION_MODE_OFF, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
            .firstOrNull { it in nr }?.let { set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
        if (CaptureRequest.EDGE_MODE_OFF in (cc[CC.EDGE_AVAILABLE_EDGE_MODES] ?: intArrayOf()))
            set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
    }

    private fun program() = ExposureProgram.choose(meter.total, hold.value, limits, mainsHz)

    private fun submit() {
        val s = session ?: return
        val b = request ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - tappedAt > 4000) tapped = null
        val region = tapped ?: face
        afRegion = region
        try {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
            if ((cc[CC.CONTROL_MAX_REGIONS_AF] ?: 0) > 0)
                b.set(CaptureRequest.CONTROL_AF_REGIONS, region?.let { arrayOf(MeteringRectangle(toActive(it), 1000)) })
            if (manual) {
                val e = program()
                applied = e
                appliedAt = System.nanoTime() + clockOffset
                val sensor = min(e.iso, sensorIsoMax)
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, (e.seconds * 1e9).toLong())
                b.set(CaptureRequest.SENSOR_SENSITIVITY, sensor)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameNs)
                if (CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST in cc.availableCaptureRequestKeys)
                    b.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, max(100, e.iso * 100 / sensor))
            } else {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                // A high frame rate is the only way to cap shutter time when the phone sets exposure.
                cc[CC.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]?.filter { it.upper <= 30 }?.maxByOrNull { it.lower }
                    ?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            }
            s.setRepeatingRequest(b.build(), callback, handler)
        } catch (e: Exception) {
            Log.w(TAG, "request", e)
        }
    }

    private val callback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            if (s !== session) return
            val t = result[CaptureResult.SENSOR_TIMESTAMP] ?: return
            readFaces(result)
            val f = ring.lastOrNull { it.time == t }
            if (f != null) attach(f, result) else {
                results[t] = result
                while (results.size > 12) results.remove(results.keys.first())
            }
        }
    }

    private fun onImage(r: ImageReader) {
        val image = try { r.acquireNextImage() } catch (e: IllegalStateException) { dropped++; null } ?: return
        val small = spareSmall.removeFirstOrNull() ?: ByteBuffer.allocateDirect(SW * SH)
        val p = image.planes[0]
        Native.smallLuma(p.buffer, p.rowStride, image.width, image.height, small, SW, SH)
        val f = Frame(image, small)
        ring += f
        while (ring.size > RING) release(ring.removeFirst())
        results.remove(f.time)?.let { attach(f, it) }
        servePresses()
    }

    private fun release(f: Frame) {
        f.image.close()
        if (f.small !== previousSmall) spareSmall += f.small
    }

    /** Picture and settings for the same frame are both known: meter it and update the exposure. */
    private fun attach(f: Frame, r: CaptureResult) {
        val seconds = (r[CaptureResult.SENSOR_EXPOSURE_TIME] ?: return) / 1e9
        val iso = (r[CaptureResult.SENSOR_SENSITIVITY] ?: 100) * (r[CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST] ?: 100) / 100
        val e = Exposure(seconds, iso)
        f.exposure = e
        f.total = e.total
        f.focal = r[CaptureResult.LENS_FOCAL_LENGTH] ?: 0f
        f.aperture = r[CaptureResult.LENS_APERTURE] ?: 0f
        // A lens hunting for focus gives soft frames, so prefer the others.
        f.settled = r[CaptureResult.CONTROL_AF_STATE].let { it != CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN && it != CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN }

        val prev = previousSmall
        val dt = (f.time - previousTime) / 1e9
        if (prev != null && dt in 0.005..0.2) {
            val roi = subject().grow(1.2f)
            val px = Native.motion(prev, f.small, SW, SH, (roi.l * SW).toInt(), (roi.t * SH).toInt(), (roi.r * SW).toInt(), (roi.b * SH).toInt())
            hold.update(px.toDouble() * yuv.width / SW / dt, dt)
        }
        previousSmall?.let { old -> if (ring.none { it.small === old } && old !in spareSmall) spareSmall += old }
        previousSmall = f.small
        previousTime = f.time

        if (manual) {
            val luma = ByteArray(SW * SH).also { f.small.rewind(); f.small.get(it); f.small.rewind() }
            val s = subject()
            meter.update(luma, { i ->
                val x = (i % SW + .5f) / SW
                val y = (i / SW + .5f) / SH
                if (x in s.l..s.r && y in s.t..s.b) 4f else 1f
            }, e.total)
            checkManual(f, e)
            val want = program()
            val now = applied
            if (now == null || want.seconds / now.seconds !in .93..1.07 || want.iso / now.iso.toDouble() !in .93..1.07 || regionMoved()) submit()
        } else if (regionMoved()) submit()

        val clock = SystemClock.elapsedRealtime()
        if (clock - lastLive > 90) {
            lastLive = clock
            val af = r[CaptureResult.CONTROL_AF_STATE]
            onLive(LiveInfo(e, ExposureProgram.rate(e, hold.value), hold.value,
                face?.let { Geometry.toUpright(it, sensorOrientation, front) },
                af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED || af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED))
        }
        servePresses()
    }

    private fun regionMoved(): Boolean {
        val want = tapped?.takeIf { SystemClock.elapsedRealtime() - tappedAt < 4000 } ?: face
        val have = afRegion
        return if (want == null || have == null) want != have else want.far(have)
    }

    /** If the phone ignores the shutter speed it was given, hand exposure back rather than fight it. */
    private fun checkManual(f: Frame, got: Exposure) {
        val asked = applied ?: return
        if (f.time - appliedAt < 400_000_000) return
        mismatches = if (got.seconds / asked.seconds !in .5..2.0) mismatches + 1 else 0
        if (mismatches > 20) {
            manual = false
            Log.w(TAG, "manual exposure ignored: asked $asked, got $got")
            submit()
        }
    }

    private fun subject(): Box = tapped ?: face?.grow(2.6f) ?: Box(.2f, .2f, .8f, .8f)

    private fun readFaces(r: CaptureResult) {
        val now = SystemClock.elapsedRealtime()
        val faces = r[CaptureResult.STATISTICS_FACES]?.filter { it.score >= 30 } ?: return
        val old = face
        val boxes = faces.map { fromActive(it.bounds) }.filter { it.w > .01f }
        // Largest face, with a bias to the one already followed so focus does not flick between people.
        val best = boxes.maxByOrNull { it.w * it.h * if (old != null && !it.far(old)) 1.8f else 1f }
        if (best != null) { face = best; faceAt = now } else if (now - faceAt > 900) face = null
    }

    /** Part of the sensor area that the 4:3 frames show. */
    private fun shown(): Rect {
        val want = yuv.width / yuv.height.toFloat()
        val have = active.width() / active.height().toFloat()
        val w = if (have > want) (active.height() * want).toInt() else active.width()
        val h = if (have > want) active.height() else (active.width() / want).toInt()
        val l = (active.width() - w) / 2
        val t = (active.height() - h) / 2
        return Rect(l, t, l + w, t + h)
    }
    private fun fromActive(r: Rect): Box = shown().let { s ->
        fun x(v: Int) = ((v - s.left) / s.width().toFloat()).coerceIn(0f, 1f)
        fun y(v: Int) = ((v - s.top) / s.height().toFloat()).coerceIn(0f, 1f)
        Box(x(r.left), y(r.top), x(r.right), y(r.bottom))
    }
    private fun toActive(b: Box): Rect = shown().let { s ->
        Rect(s.left + (b.l * s.width()).toInt(), s.top + (b.t * s.height()).toInt(), s.left + (b.r * s.width()).toInt(), s.top + (b.b * s.height()).toInt())
    }

    private fun servePresses() {
        val newest = ring.lastOrNull { it.exposure != null } ?: return
        if (bursting && newest.time - lastBurst > 280_000_000 && roomForMore()) {
            lastBurst = newest.time
            take(Press(newest.time, true, Geometry.photoRotation(sensorOrientation, deviceRotation, front)))
        }
        while (true) {
            val p = presses.firstOrNull() ?: return
            // Wait briefly for a frame after the tap, so the choice covers both sides of it.
            if (newest.time < p.time + 50_000_000 && System.nanoTime() + clockOffset < p.time + 400_000_000) return
            presses.removeFirst()
            take(p)
        }
    }

    private fun take(p: Press) {
        val frames = ring.filter { it.exposure != null }.let { all ->
            if (p.burst) all.takeLast(8) else all
        }.let { all -> all.filter { it.settled }.ifEmpty { all } }
        if (frames.isEmpty()) return
        val s = subject()
        val sharp = FloatArray(frames.size) { i ->
            val im = frames[i].image
            Native.sharpness(im.planes[0].buffer, im.planes[0].rowStride, im.width, im.height,
                (s.l * im.width).toInt(), (s.t * im.height).toInt(), (s.r * im.width).toInt(), (s.b * im.height).toInt())
        }
        val times = LongArray(frames.size) { frames[it].time }
        val ref = FramePicker.pick(times, sharp, if (p.burst) p.time + FramePicker.LOOK_BACK_NS / 2 else p.time)
        val chosen = frames[ref]
        val e = chosen.exposure!!
        val use = FramePicker.neighbours(times, DoubleArray(frames.size) { frames[it].total }, ref, ExposureProgram.mergeCount(e.iso, p.burst))
        val handles = LongArray(use.size) { i ->
            val im = frames[use[i]].image
            val (y, u, v) = im.planes
            Native.pack(y.buffer, y.rowStride, u.buffer, v.buffer, u.rowStride, u.pixelStride, im.width, im.height)
        }
        lastShotNote = "1/${(1 / e.seconds).toInt()}s ISO ${e.iso}, ${use.size} merged of ${frames.size}, speed ${hold.value.toInt()}px/s, " +
            "chosen ${(chosen.time - p.time) / 1_000_000}ms from tap, sharpness ${sharp.joinToString("/") { it.toInt().toString() }}"
        onShot(Shot(handles, p.rotation, e, chosen.focal, chosen.aperture, p.burst, System.currentTimeMillis()))
    }

    private fun closeNow() {
        session = null
        request = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        ring.forEach { it.image.close() }
        ring.clear()
        results.clear()
        presses.clear()
        spareSmall.clear()
        previousSmall = null
        bursting = false
        face = null
        tapped = null
        reader?.close()
        reader = null
    }

    /** Plain-text report of what this phone offers, for tuning. Contains no pictures or location. */
    fun report(done: (String) -> Unit) = handler.post {
        val s = StringBuilder("Elite Camera report\n${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}, ${android.os.Build.HARDWARE}\n")
        s.append("now: frames $yuv every ${frameNs / 1_000_000}ms, manual $manual, mains $mainsHz, zoom $zoom, dropped $dropped, limits $limits\nlast shot: $lastShotNote\n")
        for (id in manager.cameraIdList) runCatching {
            val c = manager.getCameraCharacteristics(id)
            val m = c[CC.SCALER_STREAM_CONFIGURATION_MAP]
            s.append("\ncamera $id facing ${c[CC.LENS_FACING]} level ${c[CC.INFO_SUPPORTED_HARDWARE_LEVEL]} caps ${c[CC.REQUEST_AVAILABLE_CAPABILITIES]?.toList()}\n")
            s.append(" lenses ${c.physicalCameraIds} focal ${c[CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.toList()} zoom ${c[CC.CONTROL_ZOOM_RATIO_RANGE]}\n")
            s.append(" iso ${c[CC.SENSOR_INFO_SENSITIVITY_RANGE]} boost ${c[CC.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE]} exposure ${c[CC.SENSOR_INFO_EXPOSURE_TIME_RANGE]}\n")
            s.append(" faces ${c[CC.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES]?.toList()} af regions ${c[CC.CONTROL_MAX_REGIONS_AF]} fps ${c[CC.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]?.toList()}\n")
            for (f in listOf(ImageFormat.RAW_SENSOR, ImageFormat.RAW10, ImageFormat.RAW12, ImageFormat.YCBCR_P010))
                m?.getOutputSizes(f)?.take(3)?.forEach { z -> s.append(" format $f $z ${m.getOutputMinFrameDuration(f, z) / 1_000_000}ms\n") }
            s.append(" noise modes ${c[CC.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES]?.toList()} edge ${c[CC.EDGE_AVAILABLE_EDGE_MODES]?.toList()}\n raw streams ${c[CC.REQUEST_MAX_NUM_OUTPUT_RAW]} bayer ${c[CC.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT]} white ${c[CC.SENSOR_INFO_WHITE_LEVEL]} sync ${c[CC.SYNC_MAX_LATENCY]}\n")
            m?.getOutputSizes(ImageFormat.YUV_420_888)?.take(6)?.forEach { z -> s.append(" yuv $z ${m.getOutputMinFrameDuration(ImageFormat.YUV_420_888, z) / 1_000_000}ms\n") }
        }
        done(s.toString())
    }

    fun destroy() {
        close()
        thread.quitSafely()
    }

    companion object {
        private const val TAG = "EliteCamera"
        private const val RING = 10
        private const val SW = 160
        private const val SH = 120
    }
}
