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

fun icon(path: String) = ImageVector.Builder("i", 24.dp, 24.dp, 24f, 24f).addPath(addPathNodes(path), fill = SolidColor(Color.White)).build()
val FlipIcon = icon("M19,8l-4,4h3c0,3.31 -2.69,6 -6,6 -1.01,0 -1.97,-0.25 -2.8,-0.7l-1.46,1.46C8.97,19.54 10.43,20 12,20c4.42,0 8,-3.58 8,-8h3l-4,-4zM6,12c0,-3.31 2.69,-6 6,-6 1.01,0 1.97,0.25 2.8,0.7l1.46,-1.46C15.03,4.46 13.57,4 12,4c-4.42,0 -8,3.58 -8,8H1l4,4 4,-4H6z")
val MoreIcon = icon("M6,10c-1.1,0 -2,0.9 -2,2s0.9,2 2,2 2,-0.9 2,-2 -0.9,-2 -2,-2zM18,10c-1.1,0 -2,0.9 -2,2s0.9,2 2,2 2,-0.9 2,-2 -0.9,-2 -2,-2zM12,10c-1.1,0 -2,0.9 -2,2s0.9,2 2,2 2,-0.9 2,-2 -0.9,-2 -2,-2z")

val DepthIcon = icon("M12,2C6.48,2 2,6.48 2,12s4.48,10 10,10 10,-4.48 10,-10S17.52,2 12,2zM12,20c-4.42,0 -8,-3.58 -8,-8s3.58,-8 8,-8 8,3.58 8,8 -3.58,8 -8,8zM12,8c-2.21,0 -4,1.79 -4,4s1.79,4 4,4 4,-1.79 4,-4 -1.79,-4 -4,-4z")

data class CameraUi(
    val live: LiveInfo = LiveInfo(), val zoom: Float = 1f, val zooms: List<Float> = listOf(.6f, 1f, 2f, 3f),
    val depth: Boolean = true, val saving: Int = 0, val thumb: ImageBitmap? = null, val problem: String? = null, val taken: Int = 0,
)

class CameraActions(
    val press: () -> Unit = {}, val holdStart: () -> Unit = {}, val holdEnd: () -> Unit = {}, val zoom: (Float) -> Unit = {},
    val focus: (Float, Float) -> Unit = { _, _ -> }, val toggleDepth: () -> Unit = {}, val flip: () -> Unit = {},
    val review: () -> Unit = {}, val more: () -> Unit = {},
)

@Composable
fun CameraScreen(ui: CameraUi, act: CameraActions, viewfinder: @Composable (Modifier) -> Unit) {
    Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Switch, onClick = act.toggleDepth), contentAlignment = Alignment.Center) {
                Icon(DepthIcon, if (ui.depth) "Background blur on" else "Background blur off", Modifier.size(26.dp), tint = if (ui.depth) Amber else Color(0xFF7C858F))
            }
            Text(hint(ui), Modifier.weight(1f), color = Color.White, fontSize = 15.sp, maxLines = 1, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            IconBox(MoreIcon, "More", Color.Transparent, act.more)
        }
        val zoomNow by rememberUpdatedState(ui.zoom)
        val flash = remember { androidx.compose.animation.core.Animatable(0f) }
        LaunchedEffect(ui.taken) { if (ui.taken > 0) { flash.snapTo(.55f); flash.animateTo(0f, androidx.compose.animation.core.tween(180)) } }
        Box(Modifier.fillMaxWidth().aspectRatio(3 / 4f)) {
            viewfinder(Modifier.fillMaxSize())
            Canvas(
                Modifier.fillMaxSize()
                    .pointerInput(Unit) { detectTransformGestures { _, _, z, _ -> if (z != 1f) act.zoom(zoomNow * z) } }
                    .pointerInput(Unit) { detectTapGestures { act.focus(it.x / size.width, it.y / size.height) } }
            ) {
                if (flash.value > 0) drawRect(Color.Black, alpha = flash.value)
                // Rounded corners are painted on, because the live picture itself cannot be clipped.
                val r = CornerRadius(22.dp.toPx())
                drawPath(androidx.compose.ui.graphics.Path().apply {
                    fillType = androidx.compose.ui.graphics.PathFillType.EvenOdd
                    addRect(androidx.compose.ui.geometry.Rect(Offset.Zero, size))
                    addRoundRect(androidx.compose.ui.geometry.RoundRect(0f, 0f, size.width, size.height, r))
                }, Color.Black)
                ui.live.face?.let { f ->
                    val b = f.grow(1.25f)
                    drawRoundRect(Color.White.copy(alpha = if (ui.live.focused) .9f else .35f), Offset(b.l * size.width, b.t * size.height),
                        Size(b.w * size.width, b.h * size.height), CornerRadius(18.dp.toPx()), style = Stroke(1.5.dp.toPx()))
                }
            }
            ui.problem?.let {
                Text(it, Modifier.align(Alignment.Center).padding(24.dp).clip(RoundedCornerShape(16.dp)).background(Panel).padding(20.dp), color = Color.White, fontSize = 16.sp)
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val nearest = ui.zooms.minByOrNull { abs(it - ui.zoom) }
            ui.zooms.forEach { z ->
                val on = z == nearest
                Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = "Zoom $z") { act.zoom(z) }, contentAlignment = Alignment.Center) {
                    Box(Modifier.size(if (on) 42.dp else 34.dp).clip(CircleShape).background(Panel), contentAlignment = Alignment.Center) {
                        Text(label(if (on) ui.zoom else z) + if (on) "×" else "", color = if (on) Amber else Color.White, fontSize = if (on) 14.sp else 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
        Spacer(Modifier.weight(1f))
        Row(Modifier.fillMaxWidth().padding(horizontal = 36.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(56.dp).clip(CircleShape).background(Panel).clickable(enabled = ui.thumb != null, onClickLabel = "Open last photo", onClick = act.review), contentAlignment = Alignment.Center) {
                ui.thumb?.let { Image(it, "Last photo", Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                if (ui.saving > 0) androidx.compose.material3.CircularProgressIndicator(Modifier.fillMaxSize(), color = Color.White, strokeWidth = 2.5.dp)
            }
            Shutter(ui.taken, act)
            IconBox(FlipIcon, "Switch to the other camera", Panel, act.flip, 56)
        }
        Spacer(Modifier.weight(1.2f))
    }
}

private fun label(z: Float) = if (z < 1) ".${(z * 10).roundToInt()}" else if (abs(z - z.roundToInt()) < .06f) z.roundToInt().toString() else "%.1f".format(z)

/** Silent unless there is something the person can do about it. */
private fun hint(ui: CameraUi): String {
    val e = ui.live.exposure ?: return ""
    return when {
        e.iso >= 3000 -> "Very dim. More light will help"
        ui.live.freeze == Freeze.NEEDS_LIGHT -> "Moving fast. More light will help"
        else -> ""
    }
}

/** Fires the moment the finger lands, not when it lifts. Keeping it down becomes a burst. */
@Composable
private fun Shutter(taken: Int, act: CameraActions) {
    var down by remember { mutableStateOf(false) }
    val s by animateFloatAsState(if (down) .86f else 1f, label = "shutter")
    Box(Modifier.size(82.dp).semantics { contentDescription = "Take photo"; role = Role.Button; onClick { act.press(); true } }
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
    val image: ImageBitmap? = null, val finish: Finish = Finish(.5f, .5f), val hasPerson: Boolean = true,
    val adjusting: Boolean = false, val busy: Boolean = false,
)

class ReviewActions(
    val back: () -> Unit = {}, val change: (Finish) -> Unit = {}, val settle: () -> Unit = {}, val adjust: () -> Unit = {},
    val done: () -> Unit = {}, val share: () -> Unit = {}, val delete: () -> Unit = {}, val step: (Int) -> Unit = {},
)

/** Just the photo. Adjusting is there for the rare time it is wanted, and out of sight otherwise. */
@Composable
fun ReviewScreen(ui: ReviewUi, act: ReviewActions) {
    // The empty gesture stops taps in the gaps from reaching the shutter underneath.
    Column(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) { detectTapGestures { } }.systemBarsPadding()) {
        var drag by remember { mutableFloatStateOf(0f) }
        Box(Modifier.fillMaxWidth().weight(1f).pointerInput(Unit) {
            detectHorizontalDragGestures(onDragStart = { drag = 0f },
                onDragEnd = { if (abs(drag) > size.width / 6) act.step(if (drag < 0) 1 else -1) }) { _, d -> drag += d }
        }, contentAlignment = Alignment.Center) {
            ui.image?.let { Image(it, "Photo", Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
        }
        if (ui.adjusting) Column(Modifier.padding(horizontal = 24.dp)) {
            if (ui.hasPerson) Labelled("Blur", ui.finish.blur, { act.change(ui.finish.copy(blur = it)) }, act.settle)
            Labelled("Colour", ui.finish.colour, { act.change(ui.finish.copy(colour = it)) }, act.settle)
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            if (ui.adjusting) {
                Spacer(Modifier.width(1.dp))
                TextButtonish(if (ui.busy) "Saving" else "Done", { if (!ui.busy) act.done() }, Amber)
            } else {
                TextButtonish("Camera", act.back)
                TextButtonish("Share", act.share)
                TextButtonish("Adjust", act.adjust)
                TextButtonish("Delete", act.delete)
            }
        }
    }
}

@Composable
fun Labelled(name: String, v: Float, change: (Float) -> Unit, done: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.width(72.dp), color = Color.White, fontSize = 15.sp)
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
fun MorePanel(report: () -> Unit, close: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color(0x99000000)).clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, null, onClick = close), contentAlignment = Alignment.BottomCenter) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(Ink)
            .clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, null) {}
            .navigationBarsPadding().padding(24.dp)) {
            Text("Tap the shutter for one photo, or hold it for a burst. The volume buttons work too.", color = Color.White, fontSize = 15.sp)
            Spacer(Modifier.height(20.dp))
            Big("Share camera report", Panel, Color.White, Modifier.fillMaxWidth(), true, report)
            Spacer(Modifier.height(8.dp))
            Text("Text only: what this phone's cameras allow, and how the last shot was taken. No pictures.", color = Color(0xFF9AA3AD), fontSize = 13.sp)
        }
    }
}
