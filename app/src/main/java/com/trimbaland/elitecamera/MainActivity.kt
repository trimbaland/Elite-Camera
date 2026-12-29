package com.trimbaland.elitecamera

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

class MainActivity : ComponentActivity() {
    private val lab get() = (application as App).lab
    private lateinit var engine: CameraEngine
    private lateinit var tilt: OrientationEventListener
    private val prefs by lazy { getSharedPreferences("camera", MODE_PRIVATE) }

    private var ui by mutableStateOf(CameraUi())
    private var allowed by mutableStateOf(false)
    private var reviewing by mutableStateOf(false)
    private var settings by mutableStateOf(false)
    private var finish by mutableStateOf(Finish(.6f, .55f))
    private var photos by mutableStateOf(listOf<Photo>())
    private var index by mutableIntStateOf(0)
    private var review by mutableStateOf(ReviewUi())
    private var original: Bitmap? = null
    private var edited: Bitmap? = null
    private var previewTicket = 0

    private var holder: SurfaceHolder? = null
    private var front = false
    private var started = false

    private val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> allowed = ok; openCamera() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val dark = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(dark, dark)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        finish = Finish(prefs.getFloat("blur", .6f), prefs.getFloat("colour", .55f))
        ui = ui.copy(blur = prefs.getBoolean("blurOn", true))
        engine = CameraEngine(this, { l -> runOnUiThread { showLive(l) } }, ::develop, { p -> runOnUiThread { ui = ui.copy(problem = p) } })
        engine.roomForMore = lab::hasRoom
        tilt = object : OrientationEventListener(this) {
            override fun onOrientationChanged(d: Int) {
                if (d == ORIENTATION_UNKNOWN) return
                val now = engine.deviceRotation
                val off = kotlin.math.abs(((d - now + 540) % 360) - 180)
                if (off > 55) engine.deviceRotation = (d + 45) / 90 * 90 % 360 // sticky, so a slight tilt does not flip it
            }
        }
        lab.recent { p -> runOnUiThread { if (photos.isEmpty()) photos = p; p.firstOrNull()?.let(::showThumb) } }
        if (state == null) lab.rescue { p -> runOnUiThread { photos = (photos + p).sortedByDescending { it.time }; showThumb(photos[0]) } }
        setContent {
            MaterialTheme(darkColorScheme(primary = Amber, background = Ink, surface = Panel)) { Content() }
        }
        allowed = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!allowed) ask.launch(Manifest.permission.CAMERA)
    }

    @Composable
    private fun Content() {
        if (!allowed) return NeedsCamera()
        val act = remember {
            CameraActions(press = ::press, holdStart = { engine.bursting = true }, holdEnd = { engine.bursting = false }, zoom = ::zoomTo,
                focus = { x, y -> engine.tapFocus(x, y) }, toggleBlur = {
                    ui = ui.copy(blur = !ui.blur)
                    prefs.edit().putBoolean("blurOn", ui.blur).apply()
                }, flip = {
                    front = !front
                    ui = ui.copy(zoom = 1f, live = LiveInfo())
                    openCamera()
                }, review = { if (photos.isNotEmpty()) { index = 0; reviewing = true; load() } }, more = { settings = true })
        }
        CameraScreen(ui, act) { m -> Viewfinder(m) }
        if (settings) {
            BackHandler { settings = false }
            SettingsPanel(finish, { f -> finish = f; prefs.edit().putFloat("blur", f.blur).putFloat("colour", f.colour).apply() }, ::shareReport) { settings = false }
        }
        if (reviewing) {
            BackHandler { reviewing = false }
            ReviewScreen(review, remember { ReviewActions({ reviewing = false }, { f -> review = review.copy(finish = f, changed = f != photos[index].finish) }, ::rerender, ::saveEdit, ::share, ::delete, ::compare, ::step) })
        }
    }

    @Composable
    private fun Viewfinder(m: Modifier) = AndroidView({ c ->
        SurfaceView(c).apply {
            holder.setFixedSize(1440, 1080)
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) {}
                override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {
                    if (w == 1440 && ht == 1080) { this@MainActivity.holder = h; openCamera() }
                }
                override fun surfaceDestroyed(h: SurfaceHolder) { this@MainActivity.holder = null; engine.close() }
            })
        }
    }, m)

    @Composable
    private fun NeedsCamera() = Column(Modifier.fillMaxSize().background(Ink).systemBarsPadding().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Text("Allow the camera to start taking photos", color = Color.White, fontSize = 22.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(12.dp))
        Text("Photos stay on your phone. This app has no internet access.", color = Color(0xFF9AA3AD), fontSize = 15.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(24.dp))
        Big("Allow camera", Amber, Ink, Modifier.fillMaxWidth()) {
            if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) || !prefs.getBoolean("asked", false)) ask.launch(Manifest.permission.CAMERA)
            else startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            prefs.edit().putBoolean("asked", true).apply()
        }
    }

    private fun openCamera() {
        val s = holder?.surface ?: return
        if (!allowed || !started || !s.isValid) return
        ui = ui.copy(problem = null)
        engine.open(s, front, ui.zoom)
    }

    private fun showLive(l: LiveInfo) {
        val r = engine.zoomRange
        ui = ui.copy(live = l, saving = lab.waiting.get(), zooms = listOf(.6f, 1f, 2f, 3f).filter { it in (r.start - .05f)..r.endInclusive }.ifEmpty { listOf(1f) })
    }

    private fun zoomTo(z: Float) {
        val r = engine.zoomRange
        ui = ui.copy(zoom = z.coerceIn(r.start, minOf(10f, r.endInclusive)))
        engine.setZoom(ui.zoom)
    }

    private fun press() {
        window.decorView.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        ui = ui.copy(taken = 0)
        engine.shoot()
    }

    /** Called on the camera thread. */
    private fun develop(shot: Shot) {
        val f = Finish(if (ui.blur) finish.blur else 0f, finish.colour)
        lab.develop(shot, f) { result ->
            runOnUiThread {
                result.onSuccess { p -> photos = listOf(p) + photos.take(PhotoLab.KEEP - 1); if (reviewing) index++; showThumb(p) }
                    .onFailure { ui = ui.copy(problem = "That photo could not be saved: ${it.message}") }
                ui = ui.copy(saving = lab.waiting.get())
            }
        }
        runOnUiThread {
            if (shot.burst) window.decorView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            ui = ui.copy(taken = ui.taken + 1, saving = lab.waiting.get())
        }
    }

    private fun showThumb(p: Photo) = lab.preview(p, p.finish, 16) { b -> if (b != null) runOnUiThread { ui = ui.copy(thumb = b.asImageBitmap()) } }

    // Review

    private fun load() {
        val p = photos.getOrNull(index) ?: run { reviewing = false; return }
        original = null
        edited = null
        review = ReviewUi(null, p.finish, p.hasPerson, position = "${index + 1} of ${photos.size}")
        rerender()
        lab.preview(p, null, 2) { b -> runOnUiThread { if (photos.getOrNull(index) == p) original = b } }
    }

    private fun rerender() {
        val p = photos.getOrNull(index) ?: return
        val ticket = ++previewTicket
        lab.preview(p, review.finish, 2) { b ->
            runOnUiThread { if (b != null && ticket == previewTicket) { edited = b; if (!review.comparing) review = review.copy(image = b.asImageBitmap()) } }
        }
    }

    private fun compare(on: Boolean) {
        val b = (if (on) original else edited) ?: return
        if (on != review.comparing) review = review.copy(comparing = on, image = b.asImageBitmap())
    }

    private fun step(by: Int) {
        val n = index + by
        if (n in photos.indices && !review.busy) { index = n; load() }
    }

    private fun saveEdit() {
        val p = photos.getOrNull(index) ?: return
        review = review.copy(busy = true)
        lab.update(p, review.finish) { r ->
            runOnUiThread {
                r.onSuccess { q -> photos = photos.map { if (it.dir == p.dir) q else it }; review = review.copy(busy = false, changed = false); if (photos.firstOrNull() == q) showThumb(q) }
                    .onFailure { review = review.copy(busy = false) }
            }
        }
    }

    private fun share() {
        val p = photos.getOrNull(index) ?: return
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, p.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share photo"))
    }

    private fun delete() {
        val p = photos.getOrNull(index) ?: return
        android.app.AlertDialog.Builder(this).setTitle("Delete this photo?").setMessage("It is removed from the gallery too.")
            .setNegativeButton("Keep", null).setPositiveButton("Delete") { _, _ ->
                lab.delete(p) {
                    runOnUiThread {
                        photos = photos.filter { it.dir != p.dir }
                        index = index.coerceAtMost(maxOf(0, photos.size - 1))
                        if (photos.isEmpty()) { reviewing = false; ui = ui.copy(thumb = null) } else { load(); showThumb(photos[0]) }
                    }
                }
            }.show()
    }

    private fun shareReport() = engine.report { t ->
        runOnUiThread { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, t), "Share camera report")) }
    }.let { }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if (code != KeyEvent.KEYCODE_VOLUME_DOWN && code != KeyEvent.KEYCODE_VOLUME_UP || reviewing) return super.onKeyDown(code, e)
        if (e.repeatCount == 0) press() else engine.bursting = true
        return true
    }

    override fun onKeyUp(code: Int, e: KeyEvent): Boolean {
        if (code != KeyEvent.KEYCODE_VOLUME_DOWN && code != KeyEvent.KEYCODE_VOLUME_UP) return super.onKeyUp(code, e)
        engine.bursting = false
        return !reviewing || super.onKeyUp(code, e)
    }

    override fun onStart() { super.onStart(); started = true; tilt.enable(); openCamera() }

    override fun onPause() {
        engine.bursting = false
        if (lab.waiting.get() > 0) runCatching { startForegroundService(Intent(this, SaveService::class.java)) }
        super.onPause()
    }

    override fun onStop() { started = false; tilt.disable(); engine.close(); super.onStop() }

    override fun onDestroy() { engine.destroy(); super.onDestroy() }
}
