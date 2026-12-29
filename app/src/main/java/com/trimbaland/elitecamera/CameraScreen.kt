package com.trimbaland.elitecamera

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt

val Ink = Color(0xFF101316)
val Panel = Color(0xFF20252B)
val Amber = Color(0xFFFFC24B)
val Mint = Color(0xFF7FE0A8)
val Coral = Color(0xFFFF8E72)

fun icon(path: String) = ImageVector.Builder("i", 24.dp, 24.dp, 24f, 24f).addPath(addPathNodes(path), fill = SolidColor(Color.White)).build()
val FlipIcon = icon("M19,8l-4,4h3c0,3.31 -2.69,6 -6,6 -1.01,0 -1.97,-0.25 -2.8,-0.7l-1.46,1.46C8.97,19.54 10.43,20 12,20c4.42,0 8,-3.58 8,-8h3l-4,-4zM6,12c0,-3.31 2.69,-6 6,-6 1.01,0 1.97,0.25 2.8,0.7l1.46,-1.46C15.03,4.46 13.57,4 12,4c-4.42,0 -8,3.58 -8,8H1l4,4 4,-4H6z")
val MoreIcon = icon("M6,10c-1.1,0 -2,0.9 -2,2s0.9,2 2,2 2,-0.9 2,-2 -0.9,-2 -2,-2zM18,10c-1.1,0 -2,0.9 -2,2s0.9,2 2,2 2,-0.9 2,-2 -0.9,-2 -2,-2zM12,10c-1.1,0 -2,0.9 -2,2s0.9,2 2,2 2,-0.9 2,-2 -0.9,-2 -2,-2z")

data class CameraUi(
    val live: LiveInfo = LiveInfo(), val zoom: Float = 1f, val zooms: List<Float> = listOf(.6f, 1f, 2f, 3f),
    val blur: Boolean = true, val saving: Int = 0, val thumb: ImageBitmap? = null, val problem: String? = null, val taken: Int = 0,
)

class CameraActions(
    val press: () -> Unit = {}, val holdStart: () -> Unit = {}, val holdEnd: () -> Unit = {}, val zoom: (Float) -> Unit = {},
    val focus: (Float, Float) -> Unit = { _, _ -> }, val toggleBlur: () -> Unit = {}, val flip: () -> Unit = {},
    val review: () -> Unit = {}, val more: () -> Unit = {},
)

@Composable
fun CameraScreen(ui: CameraUi, act: CameraActions, viewfinder: @Composable (Modifier) -> Unit) {
    Column(Modifier.fillMaxSize().background(Ink).systemBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Status(ui, Modifier.weight(1f))
            IconBox(MoreIcon, "Settings", Color.Transparent, act.more)
        }
        val zoomNow by rememberUpdatedState(ui.zoom)
        Box(Modifier.fillMaxWidth().aspectRatio(3 / 4f)) {
            viewfinder(Modifier.fillMaxSize())
            Canvas(
                Modifier.fillMaxSize()
                    .pointerInput(Unit) { detectTransformGestures { _, _, z, _ -> if (z != 1f) act.zoom(zoomNow * z) } }
                    .pointerInput(Unit) { detectTapGestures { act.focus(it.x / size.width, it.y / size.height) } }
            ) {
                ui.live.face?.let { f ->
                    val b = f.grow(1.25f)
                    drawRoundRect(if (ui.live.focused) Mint else Color.White.copy(alpha = .7f), Offset(b.l * size.width, b.t * size.height),
                        Size(b.w * size.width, b.h * size.height), CornerRadius(18.dp.toPx()), style = Stroke(2.dp.toPx()))
                }
            }
            Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp).clip(CircleShape).background(Color(0x80101316)).padding(4.dp)) {
                val nearest = ui.zooms.minByOrNull { abs(it - ui.zoom) }
                ui.zooms.forEach { z ->
                    val on = z == nearest
                    Box(Modifier.size(44.dp).clip(CircleShape).background(if (on) Color(0xE6101316) else Color.Transparent)
                        .clickable(role = Role.Button, onClickLabel = "Zoom $z") { act.zoom(z) }, contentAlignment = Alignment.Center) {
                        Text(label(if (on) ui.zoom else z) + if (on) "×" else "", color = if (on) Amber else Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            ui.problem?.let {
                Text(it, Modifier.align(Alignment.Center).padding(24.dp).clip(RoundedCornerShape(16.dp)).background(Panel).padding(20.dp), color = Color.White, fontSize = 16.sp)
            }
        }
        Spacer(Modifier.weight(1f))
        BlurToggle(ui.blur, act.toggleBlur)
        Spacer(Modifier.weight(1f))
        Row(Modifier.fillMaxWidth().padding(horizontal = 32.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(60.dp).clip(RoundedCornerShape(16.dp)).background(Panel)
                .clickable(enabled = ui.thumb != null, onClickLabel = "Open last photo", onClick = act.review)) {
                ui.thumb?.let { Image(it, "Last photo", Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                if (ui.saving > 0) Text(ui.saving.toString(), Modifier.align(Alignment.TopEnd).padding(4.dp).clip(CircleShape).background(Amber).padding(horizontal = 6.dp),
                    color = Ink, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            Shutter(ui.taken, act)
            IconBox(FlipIcon, "Switch to the other camera", Panel, act.flip, 60)
        }
        Spacer(Modifier.weight(1f))
        Text("Tap for one. Hold for a burst.", color = Color(0xFF9AA3AD), fontSize = 13.sp)
        Spacer(Modifier.height(12.dp))
    }
}

private fun label(z: Float) = if (z < 1) ".${(z * 10).roundToInt()}" else if (abs(z - z.roundToInt()) < .06f) z.roundToInt().toString() else "%.1f".format(z)

/** One plain sentence about whether movement will come out sharp, with the shutter speed as proof. */
@Composable
private fun Status(ui: CameraUi, m: Modifier) {
    val e = ui.live.exposure
    val (colour, words) = when {
        e == null -> Color.Gray to "Starting"
        ui.live.freeze == Freeze.FROZEN -> Mint to "Freezing movement"
        ui.live.freeze == Freeze.FAIR -> Amber to "Good for gentle movement"
        else -> Coral to "Dim. Find more light"
    }
    Row(m, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(colour))
        Spacer(Modifier.width(10.dp))
        Text(words, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        if (e != null) {
            Spacer(Modifier.width(8.dp))
            Text("1/${(1 / e.seconds).roundToInt()}", color = Color(0xFF9AA3AD), fontSize = 14.sp, maxLines = 1)
        }
    }
}

@Composable
private fun BlurToggle(on: Boolean, toggle: () -> Unit) {
    Row(Modifier.clip(CircleShape).background(if (on) Amber else Panel).clickable(role = Role.Switch, onClick = toggle)
        .heightIn(min = 48.dp).padding(horizontal = 22.dp), verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(22.dp)) {
            val c = if (on) Ink else Color.White
            drawCircle(c, size.minDimension * .2f)
            for (i in 0 until 8) {
                val a = i * Math.PI / 4
                drawCircle(c.copy(alpha = .45f), size.minDimension * .09f, center + Offset((kotlin.math.cos(a) * size.width * .4).toFloat(), (kotlin.math.sin(a) * size.width * .4).toFloat()))
            }
        }
        Spacer(Modifier.width(10.dp))
        Text(if (on) "Soft background on" else "Soft background off", color = if (on) Ink else Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** Fires the moment the finger lands, not when it lifts. Keeping it down becomes a burst. */
@Composable
private fun Shutter(taken: Int, act: CameraActions) {
    var down by remember { mutableStateOf(false) }
    val s by animateFloatAsState(if (down) .86f else 1f, label = "shutter")
    Box(Modifier.size(88.dp).semantics { contentDescription = "Take photo"; role = Role.Button; onClick { act.press(); true } }
        .pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown()
                down = true
                act.press()
                val lifted = withTimeoutOrNull(380) { waitForUpOrCancellation(); true }
                if (lifted == null) {
                    act.holdStart()
                    try { waitForUpOrCancellation() } finally { act.holdEnd() }
                }
                down = false
            }
        }
        .border(4.dp, Color.White, CircleShape).padding(9.dp).scale(s).clip(CircleShape).background(if (down) Amber else Color.White),
        contentAlignment = Alignment.Center) {
        if (down && taken > 1) Text(taken.toString(), color = Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun IconBox(i: ImageVector, what: String, bg: Color, tap: () -> Unit, size: Int = 48) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(bg).clickable(role = Role.Button, onClick = tap), contentAlignment = Alignment.Center) {
        Icon(i, what, tint = Color.White)
    }
}

data class ReviewUi(
    val image: ImageBitmap? = null, val finish: Finish = Finish(.6f, .55f), val hasPerson: Boolean = true,
    val changed: Boolean = false, val busy: Boolean = false, val comparing: Boolean = false, val position: String = "",
)

class ReviewActions(
    val back: () -> Unit = {}, val change: (Finish) -> Unit = {}, val settle: () -> Unit = {}, val save: () -> Unit = {},
    val share: () -> Unit = {}, val delete: () -> Unit = {}, val compare: (Boolean) -> Unit = {}, val step: (Int) -> Unit = {},
)

@Composable
fun ReviewScreen(ui: ReviewUi, act: ReviewActions) {
    // The empty gesture stops taps in the gaps from reaching the shutter underneath.
    Column(Modifier.fillMaxSize().background(Ink).pointerInput(Unit) { detectTapGestures { } }.systemBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButtonish("Camera", act.back)
            Text(ui.position, Modifier.weight(1f), color = Color(0xFF9AA3AD), fontSize = 14.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            TextButtonish("Delete", act.delete, Coral)
        }
        var drag by remember { mutableFloatStateOf(0f) }
        Box(Modifier.fillMaxWidth().weight(1f)
            .pointerInput(Unit) {
                detectHorizontalDragGestures(onDragStart = { drag = 0f },
                    onDragEnd = { if (abs(drag) > size.width / 6) act.step(if (drag < 0) 1 else -1) }) { _, d -> drag += d }
            }
            .pointerInput(Unit) {
                detectTapGestures(onLongPress = { act.compare(true) }, onPress = { tryAwaitRelease(); act.compare(false) })
            }, contentAlignment = Alignment.Center) {
            ui.image?.let { Image(it, "Photo", Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
            if (ui.image == null) Text("Opening", color = Color(0xFF9AA3AD))
            if (ui.comparing) Text("As shot", Modifier.align(Alignment.TopCenter).padding(12.dp).clip(CircleShape).background(Color(0xCC101316)).padding(horizontal = 14.dp, vertical = 6.dp), color = Color.White, fontSize = 14.sp)
        }
        Column(Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
            if (ui.hasPerson) Labelled("Background blur", ui.finish.blur, { act.change(ui.finish.copy(blur = it)) }, act.settle)
            else Text("No person or pet found in this one, so the background is left as it was.", color = Color(0xFF9AA3AD), fontSize = 14.sp)
            Labelled("Colour", ui.finish.colour, { act.change(ui.finish.copy(colour = it)) }, act.settle)
            Text("Press and hold the photo to see it as shot.", color = Color(0xFF9AA3AD), fontSize = 13.sp)
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Big("Share", Panel, Color.White, Modifier.weight(1f), !ui.busy, act.share)
                Big(if (ui.busy) "Saving" else if (ui.changed) "Save changes" else "Saved", if (ui.changed) Amber else Panel, if (ui.changed) Ink else Color(0xFF9AA3AD), Modifier.weight(1f), ui.changed && !ui.busy, act.save)
            }
        }
    }
}

@Composable
fun Labelled(name: String, v: Float, change: (Float) -> Unit, done: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.width(128.dp), color = Color.White, fontSize = 15.sp)
        Slider(v, change, Modifier.weight(1f).semantics { contentDescription = name }, onValueChangeFinished = done,
            colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber, inactiveTrackColor = Panel))
    }
}

@Composable
fun Big(text: String, bg: Color, fg: Color, m: Modifier, enabled: Boolean = true, tap: () -> Unit) {
    Box(m.height(52.dp).clip(RoundedCornerShape(16.dp)).background(bg).clickable(enabled, role = Role.Button, onClick = tap), contentAlignment = Alignment.Center) {
        Text(text, color = fg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun TextButtonish(t: String, tap: () -> Unit, c: Color = Color.White) {
    Box(Modifier.heightIn(min = 48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = tap).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
        Text(t, color = c, fontSize = 16.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun SettingsPanel(default: Finish, change: (Finish) -> Unit, report: () -> Unit, close: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color(0x99000000)).clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, null, onClick = close), contentAlignment = Alignment.BottomCenter) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(Ink)
            .clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, null) {}
            .navigationBarsPadding().padding(24.dp)) {
            Text("New photos", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Labelled("Background blur", default.blur, { change(default.copy(blur = it)) }, {})
            Labelled("Colour", default.colour, { change(default.copy(colour = it)) }, {})
            Text("Volume buttons also take a photo. You can change blur and colour after the shot.", color = Color(0xFF9AA3AD), fontSize = 13.sp)
            Spacer(Modifier.height(16.dp))
            Big("Share camera report", Panel, Color.White, Modifier.fillMaxWidth(), true, report)
            Spacer(Modifier.height(6.dp))
            Text("Text only: what this phone's cameras allow, and how the last shot was taken. No pictures.", color = Color(0xFF9AA3AD), fontSize = 13.sp)
        }
    }
}
