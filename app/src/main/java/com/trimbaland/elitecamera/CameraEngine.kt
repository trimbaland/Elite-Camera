package com.trimbaland.elitecamera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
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

/** The sensor's own data for a shot, and everything needed to turn it into a picture. [frames] are native handles, sharpest first. */
class RawShot(val frames: LongArray, val k: FloatArray, val shade: FloatArray?, val sw: Int, val sh: Int)

/** Frames taken around one press, ready to be merged. [frames] are native handles, sharpest first. */
class Shot(
    val frames: LongArray, val rotation: Int, val exposure: Exposure, val focalMm: Float, val aperture: Float,
    val burst: Boolean, val wallTime: Long, val raw: RawShot? = null, val night: Boolean = false,
)

data class LiveInfo(
    val exposure: Exposure? = null, val freeze: Freeze = Freeze.FROZEN, val speed: Double = 0.0,
    /** Upright, as displayed. */
    val face: Box? = null, val focused: Boolean = false, val night: Boolean = false,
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
    /** The frame that was chosen, at once and unfinished. */
    private val onQuick: (Bitmap) -> Unit = {},
    /** True while a night shot is still gathering light. */
    private val onHold: (Boolean) -> Unit = {},
) {
    private class Frame(val image: Image, val small: ByteBuffer) {
        val time: Long = image.timestamp
        var total = 0.0
        var exposure: Exposure? = null
        var focal = 0f
        var aperture = 0f
        var settled = true
        var raw: Image? = null
        var result: CaptureResult? = null
    }
    private class Press(val time: Long, val burst: Boolean, val rotation: Int)
    /** A night shot that is still collecting frames. */
    private class Gathering(val shot: Shot, val raw: ArrayList<Long>, val total: Double, val until: Long)

    /** A set of streams to try. [raw] is null for the phone's finished frames only. */
    private class Streams(val yuv: Size, val raw: Size?)

    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var rawReader: ImageReader? = null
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
    private val rawWaiting = LinkedHashMap<Long, Image>()
    private var ringSize = RING
    private var gathering: Gathering? = null
    private var night = false
    private var attempt = 0
    private var rateFrames = 0
    private var rateFrom = 0L
    private var clockKnown = false
    private var smallRaw = -1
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
    private var faults = 0
    private var faultAt = 0L
    private var slowSpells = 0

    private val mainsHz = ExposureProgram.mainsHz(
        context.getSystemService(TelephonyManager::class.java)?.networkCountryIso?.ifEmpty { null } ?: Locale.getDefault().country)

    @Volatile var deviceRotation = 0
    /** Turned off for good once a raw picture has come out wrong. */
    @Volatile var rawAllowed = true
    @Volatile var nightAllowed = true
    /** The camera itself broke down and is worth opening again. */
    @Volatile var onFault: () -> Unit = {}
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
            smallRaw = -1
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
                    if (gen != generation) return
                    closeNow()
                    val now = SystemClock.elapsedRealtime()
                    if (now - faultAt > 60_000) faults = 0
                    faultAt = now
                    Log.w(TAG, "camera fault $error")
                    if (error >= ERROR_CAMERA_DEVICE && faults++ < 2) onFault()
                    else onProblem("The camera stopped (error $error). Close other camera apps and reopen this one.")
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
        // Where raw only fits beside small finished frames, zoomed shots need the full-size ones instead.
        val plain = zoom in .98f..1.02f
        if (rawReader != null && yuv.width < 2800 && !plain) { smallRaw = attempt; startSession(generation, candidates().indexOfFirst { it.raw == null }) }
        else if (smallRaw >= 0 && rawReader == null && plain && rawAllowed && session != null) startSession(generation, smallRaw)
        else submit()
    }

    /** Stops brighter (+) or darker (-) than the camera would choose. */
    fun setBias(stops: Float) = handler.post { meter.bias = Math.pow(2.0, stops.toDouble()) }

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
        // This is only the first guess: the first frame settles it.
        clockKnown = false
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

    /** The sensor's own data at a speed that keeps the last moments in memory, or null. */
    private fun rawSize(): Size? {
        val caps = cc[CC.REQUEST_AVAILABLE_CAPABILITIES] ?: return null
        if (!rawAllowed || !manual || CC.REQUEST_AVAILABLE_CAPABILITIES_RAW !in caps) return null
        if ((cc[CC.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT] ?: 9) > 3 || cc[CC.SENSOR_INFO_WHITE_LEVEL] == null || cc[CC.SENSOR_BLACK_LEVEL_PATTERN] == null) return null
        val map = cc[CC.SCALER_STREAM_CONFIGURATION_MAP]!!
        return map.getOutputSizes(ImageFormat.RAW_SENSOR)
            ?.filter { abs(it.width / it.height.toFloat() - 4 / 3f) < .03f && it.width >= 2800 && it.width.toLong() * it.height <= 13_500_000 }
            ?.filter { map.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, it) in 1..50_000_000 }
            ?.maxByOrNull { it.width * it.height }
    }

    private fun candidates(): List<Streams> {
        val sizes = frameSizes()
        val raw = rawSize() ?: return sizes.map { Streams(it, null) }
        return sizes.take(1).map { Streams(it, raw) } + sizes.filter { it.width in 1200..2100 }.take(1).map { Streams(it, raw) } + sizes.map { Streams(it, null) }
    }

    private fun startSession(gen: Int, from: Int = 0) {
        val d = device ?: return
        attempt = from
        val want = candidates().getOrNull(from) ?: return onProblem("This camera cannot supply full-size frames quickly enough.")
        dropFrames()
        session = null
        val size = want.yuv
        yuv = size
        val map = cc[CC.SCALER_STREAM_CONFIGURATION_MAP]!!
        frameNs = max(33_333_333L, max(map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size), want.raw?.let { map.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, it) } ?: 0))
        ringSize = if (want.raw != null) RAW_RING else RING
        reader?.close()
        rawReader?.close()
        rawReader = null
        val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, ringSize + 4)
        reader = r
        r.setOnImageAvailableListener({ if (gen == generation && reader === r) onImage(r) }, handler)
        val rr = want.raw?.let { ImageReader.newInstance(it.width, it.height, ImageFormat.RAW_SENSOR, ringSize + 4) }
        rawReader = rr
        rr?.setOnImageAvailableListener({ if (gen == generation && rawReader === rr) onRaw(rr) }, handler)
        val next = { if (gen == generation && attempt == from) startSession(gen, from + 1) }
        try {
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                listOfNotNull(preview!!, r.surface, rr?.surface).map(::OutputConfiguration), executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (gen != generation || attempt != from) return
                        session = s
                        request = buildRequest(d, r)
                        rr?.let { request!!.addTarget(it.surface) }
                        meter = Meter(meter.total).also { it.bias = meter.bias }
                        applied = null
                        rateFrames = 0
                        slowSpells = 0
                        submit()
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) { next() }
                })
            if (rr != null && runCatching { d.isSessionConfigurationSupported(config) }.getOrDefault(true) == false) return next()
            d.createCaptureSession(config)
        } catch (e: Exception) {
            Log.w(TAG, "session at $size raw ${want.raw}", e)
            next()
        }
    }

    /** Raw frames that arrive late or not at all would cost more than they bring, so fall back to the next set. */
    private fun watchRate(time: Long) {
        if (rawReader == null) return
        if (rateFrames++ == 20) rateFrom = time
        if (rateFrames < 60) return
        val each = (time - rateFrom) / (rateFrames - 21)
        val missing = ring.count { it.raw == null }
        rateFrames = 0
        if (each > 1.7 * max(frameNs, ((applied?.seconds ?: 0.0) * 1e9).toLong()) || missing > ring.size / 2) {
            // Finishing a photo can hold things up for a moment, which is no reason to give up on raw.
            if (++slowSpells < 3) return
            Log.w(TAG, "raw too slow: ${each / 1_000_000}ms a frame, $missing of ${ring.size} missing")
            startSession(generation, attempt + 1)
        } else slowSpells = 0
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
        if (CC.STATISTICS_LENS_SHADING_MAP_MODE_ON in (cc[CC.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES] ?: intArrayOf()))
            set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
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
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(frameNs, (e.seconds * 1e9).toLong()))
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
            if (f != null) { attach(f, result); gather(f) } else {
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
        if (!clockKnown) {
            clockKnown = true
            clockOffset = FrameClock.offset(f.time, System.nanoTime(), SystemClock.elapsedRealtimeNanos())
        }
        f.raw = rawWaiting.remove(f.time)
        ring += f
        while (ring.size > ringSize) release(ring.removeFirst())
        results.remove(f.time)?.let { attach(f, it) }
        gather(f)
        watchRate(f.time)
        servePresses()
    }

    private fun onRaw(r: ImageReader) {
        val image = try { r.acquireNextImage() } catch (e: IllegalStateException) { dropped++; null } ?: return
        val f = ring.lastOrNull { it.time == image.timestamp }
        if (f != null) { f.raw = image; gather(f); return }
        rawWaiting[image.timestamp] = image
        while (rawWaiting.size > 3) rawWaiting.remove(rawWaiting.keys.first())?.close()
    }

    private fun release(f: Frame) {
        f.image.close()
        f.raw?.close()
        if (f.small !== previousSmall) spareSmall += f.small
    }

    /** Picture and settings for the same frame are both known: meter it and update the exposure. */
    private fun attach(f: Frame, r: CaptureResult) {
        val seconds = (r[CaptureResult.SENSOR_EXPOSURE_TIME] ?: return) / 1e9
        val iso = (r[CaptureResult.SENSOR_SENSITIVITY] ?: 100) * (r[CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST] ?: 100) / 100
        val e = Exposure(seconds, iso)
        f.exposure = e
        f.result = r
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
            night = nightAllowed && ExposureProgram.isNight(meter.total, mainsHz, night)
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
                af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED || af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED, night))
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
            .let { all -> if (rawReader != null && zoom in .98f..1.02f) all.filter { it.raw != null }.ifEmpty { all } else all }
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
        showQuick(chosen, p.rotation)
        val recipe = if (zoom in .98f..1.02f && chosen.raw != null) recipe(chosen) else null
        val dark = night && !p.burst
        val usable = if (recipe != null) frames.indices.filter { frames[it].raw != null } else frames.indices.toList()
        val near = FramePicker.neighbours(LongArray(usable.size) { times[usable[it]] }, DoubleArray(usable.size) { frames[usable[it]].total }, usable.indexOf(ref),
            if (recipe != null) ExposureProgram.rawCount(e.iso, p.burst, dark) else if (dark) RING else ExposureProgram.mergeCount(e.iso, p.burst)).map { usable[it] }
        // With raw, the phone's own version of the chosen frame comes along to check the result against.
        val handles = (if (recipe != null) listOf(ref) else near).map { i ->
            val im = frames[i].image
            val (y, u, v) = im.planes
            Native.pack(y.buffer, y.rowStride, u.buffer, v.buffer, u.rowStride, u.pixelStride, im.width, im.height)
        }.toLongArray()
        lastShotNote = "1/${(1 / e.seconds).toInt()}s ISO ${e.iso}, raw ${recipe != null}, night $dark, ${near.size} merged of ${frames.size}, speed ${hold.value.toInt()}px/s, " +
            "chosen ${(chosen.time - p.time) / 1_000_000}ms from tap, sharpness ${sharp.joinToString("/") { it.toInt().toString() }}"
        val shot = Shot(handles, p.rotation, e, chosen.focal, chosen.aperture, p.burst, System.currentTimeMillis(), recipe, dark)
        if (recipe == null) return onShot(shot)
        val raws = ArrayList(near.map { packRaw(frames[it].raw!!) })
        val g = Gathering(shot, raws, chosen.total, System.nanoTime() + GATHER_NS)
        if (!dark || raws.size >= ExposureProgram.NIGHT_FRAMES || gathering != null) return finishGathering(g)
        gathering = g
        onHold(true)
        handler.postDelayed({ if (gathering === g) { gathering = null; onHold(false); finishGathering(g) } }, GATHER_NS / 1_000_000 + 100)
    }

    private fun packRaw(im: Image) = im.planes[0].let { Native.packRaw(it.buffer, it.rowStride, im.width, im.height) }

    /** Adds a frame that arrived after the press to a night shot. */
    private fun gather(f: Frame) {
        val g = gathering ?: return
        val raw = f.raw ?: return
        if (f.exposure == null || f.total / g.total !in 0.9..1.1) return
        g.raw += packRaw(raw)
        if (g.raw.size < ExposureProgram.NIGHT_FRAMES && System.nanoTime() < g.until) return
        gathering = null
        onHold(false)
        finishGathering(g)
    }

    private fun finishGathering(g: Gathering) {
        val r = g.shot.raw!!
        val good = g.raw.filter { it != 0L }.toLongArray()
        val s = g.shot
        onShot(Shot(s.frames, s.rotation, s.exposure, s.focalMm, s.aperture, s.burst, s.wallTime,
            if (good.isEmpty()) null else RawShot(good, r.k, r.shade, r.sw, r.sh), s.night))
    }

    /** How to turn this frame's raw data into colour, or null if the phone left something out. */
    private fun recipe(f: Frame): RawShot? {
        val r = f.result ?: return null
        val gains = r[CaptureResult.COLOR_CORRECTION_GAINS] ?: return null
        val m = r[CaptureResult.COLOR_CORRECTION_TRANSFORM] ?: return null
        val pattern = cc[CC.SENSOR_BLACK_LEVEL_PATTERN] ?: return null
        val k = FloatArray(20)
        k[0] = (cc[CC.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT] ?: return null).toFloat()
        val live = r[CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL]
        for (i in 0..3) k[1 + i] = live?.getOrNull(i) ?: pattern.getOffsetForIndex(i and 1, i shr 1).toFloat()
        k[5] = (r[CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL] ?: cc[CC.SENSOR_INFO_WHITE_LEVEL] ?: return null).toFloat()
        val g = floatArrayOf(gains.red, gains.greenEven, gains.greenOdd, gains.blue)
        val least = g.min()
        if (least <= 0 || g.max() / least > 8) return null
        for (i in 0..3) k[6 + i] = g[i] / least
        for (row in 0..2) {
            var sum = 0f
            for (col in 0..2) k[10 + 3 * row + col] = m.getElement(col, row).toFloat().also { sum += it }
            // White must stay white, or the numbers mean something else on this phone.
            if (sum !in .8f..1.25f) return null
            for (col in 0..2) k[10 + 3 * row + col] /= sum
        }
        k[19] = if (night) 1f else 0f
        val map = if (cc[CC.SENSOR_INFO_LENS_SHADING_APPLIED] == true) null else r[CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP]
        val shade = map?.let { FloatArray(it.gainFactorCount).also { a -> it.copyGainFactors(a, 0) } }
        return RawShot(LongArray(0), k, shade, map?.columnCount ?: 0, map?.rowCount ?: 0)
    }

    private fun showQuick(f: Frame, rotation: Int) {
        val im = f.image
        val b = Bitmap.createBitmap(960, 720, Bitmap.Config.ARGB_8888)
        val (y, u, v) = im.planes
        Native.quick(y.buffer, y.rowStride, u.buffer, v.buffer, u.rowStride, u.pixelStride, im.width, im.height, b)
        onQuick(if (rotation == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(rotation.toFloat()) }, false))
    }

    /** Lets go of every camera buffer. A night shot under way is finished with what it has. */
    private fun dropFrames() {
        gathering?.let { gathering = null; onHold(false); finishGathering(it) }
        ring.forEach { it.image.close(); it.raw?.close() }
        ring.clear()
        rawWaiting.values.forEach { it.close() }
        rawWaiting.clear()
        results.clear()
        spareSmall.clear()
        previousSmall = null
    }

    private fun closeNow() {
        session = null
        request = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        dropFrames()
        presses.clear()
        bursting = false
        face = null
        tapped = null
        reader?.close()
        reader = null
        rawReader?.close()
        rawReader = null
    }

    /** Plain-text report of what this phone offers, for tuning. Contains no pictures or location. */
    fun report(done: (String) -> Unit) = handler.post {
        val s = StringBuilder("Elite Camera report\n${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}, ${android.os.Build.HARDWARE}\n")
        s.append("now: frames $yuv raw ${rawReader?.let { "${it.width}x${it.height}" }} (streams $attempt, allowed $rawAllowed), night $night, every ${frameNs / 1_000_000}ms, manual $manual, mains $mainsHz, zoom $zoom, dropped $dropped, limits $limits\nlast shot: $lastShotNote\n")
        for (id in manager.cameraIdList) runCatching {
            val x = manager.getCameraExtensionCharacteristics(id)
            s.append("\ncamera $id phone modes ${x.supportedExtensions}")
        }
        ring.lastOrNull { it.result != null }?.let { f ->
            s.append("\nraw recipe ${recipe(f)?.let { r -> "${r.k.toList()} shading ${r.sw}x${r.sh} ${r.shade?.take(4)}" }}\n")
        }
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
        /** Raw frames are larger, and merging many matters more than reaching far back. */
        private const val RAW_RING = 8
        /** How long a night shot keeps gathering after the press. */
        private const val GATHER_NS = 450_000_000L
        private const val SW = 160
        private const val SH = 120
    }
}
