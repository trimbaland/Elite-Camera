package com.trimbaland.elitecamera

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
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

val MoonIcon = icon("M12,3c-4.97,0 -9,4.03 -9,9s4.03,9 9,9 9,-4.03 9,-9c0,-0.46 -0.04,-0.92 -0.1,-1.36 -0.98,1.37 -2.58,2.26 -4.4,2.26 -2.98,0 -5.4,-2.42 -5.4,-5.4 0,-1.81 0.89,-3.42 2.26,-4.4 -0.44,-0.06 -0.9,-0.1 -1.36,-0.1z")
val CloseIcon = icon("M19,6.41L17.59,5 12,10.59 6.41,5 5,6.41 10.59,12 5,17.59 6.41,19 12,13.41 17.59,19 19,17.59 13.41,12z")
val DeleteIcon = icon("M6,19c0,1.1 0.9,2 2,2h8c1.1,0 2,-0.9 2,-2V7H6v12zM19,4h-3.5l-1,-1h-5l-1,1H5v2h14V4z")
val ShareIcon = icon("M18,16.08c-0.76,0 -1.44,0.3 -1.96,0.77L8.91,12.7c0.05,-0.23 0.09,-0.46 0.09,-0.7s-0.04,-0.47 -0.09,-0.7l7.05,-4.11c0.54,0.5 1.25,0.81 2.04,0.81 1.66,0 3,-1.34 3,-3s-1.34,-3 -3,-3 -3,1.34 -3,3c0,0.24 0.04,0.47 0.09,0.7L8.04,9.81C7.5,9.31 6.79,9 6,9c-1.66,0 -3,1.34 -3,3s1.34,3 3,3c0.79,0 1.5,-0.31 2.04,-0.81l7.12,4.16c-0.05,0.21 -0.08,0.43 -0.08,0.65 0,1.61 1.31,2.92 2.92,2.92 1.61,0 2.92,-1.31 2.92,-2.92s-1.31,-2.92 -2.92,-2.92z")
val TuneIcon = icon("M3,17v2h6v-2H3zM3,5v2h10V5H3zM13,21v-2h8v-2h-8v-2h-2v6h2zM7,9v2H3v2h4v2h2V9H7zM21,13v-2H11v2h10zM15,9h2V7h4V5h-4V3h-2v6z")
val DepthIcon = icon("M12,2C6.48,2 2,6.48 2,12s4.48,10 10,10 10,-4.48 10,-10S17.52,2 12,2zM12,20c-4.42,0 -8,-3.58 -8,-8s3.58,-8 8,-8 8,3.58 8,8 -3.58,8 -8,8zM12,8c-2.21,0 -4,1.79 -4,4s1.79,4 4,4 4,-1.79 4,-4 -1.79,-4 -4,-4z")

data class CameraUi(
    val live: LiveInfo = LiveInfo(), val zoom: Float = 1f, val zooms: List<Float> = listOf(.6f, 1f, 2f, 3f),
    val depth: Boolean = true, val saving: Int = 0, val thumb: ImageBitmap? = null, val problem: String? = null, val taken: Int = 0,
    /** A night shot is still gathering light. */
    val holding: Boolean = false, val nightOff: Boolean = false,
)

class CameraActions(
    val press: () -> Unit = {}, val holdStart: () -> Unit = {}, val holdEnd: () -> Unit = {}, val zoom: (Float) -> Unit = {},
    val focus: (Float, Float) -> Unit = { _, _ -> }, val toggleDepth: () -> Unit = {}, val flip: () -> Unit = {},
    val review: () -> Unit = {}, val more: () -> Unit = {}, val toggleNight: () -> Unit = {}, val brightness: (Float) -> Unit = {},
)

@Composable
fun CameraScreen(ui: CameraUi, act: CameraActions, viewfinder: @Composable (Modifier) -> Unit) {
    Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Switch, onClick = act.toggleDepth), contentAlignment = Alignment.Center) {
                Icon(DepthIcon, if (ui.depth) "Background blur on" else "Background blur off", Modifier.size(26.dp), tint = if (ui.depth) Amber else Color(0xFF7C858F))
            }
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                if (ui.live.night || ui.nightOff) NightPill(!ui.nightOff, act.toggleNight)
                else Text(hint(ui), color = Color.White, fontSize = 15.sp, maxLines = 1)
            }
            IconBox(MoreIcon, "More", Color.Transparent, act.more)
        }
        val zoomNow by rememberUpdatedState(ui.zoom)
        val flash = remember { androidx.compose.animation.core.Animatable(0f) }
        LaunchedEffect(ui.taken) { if (ui.taken > 0) { flash.snapTo(.55f); flash.animateTo(0f, androidx.compose.animation.core.tween(180)) } }
        var ring by remember { mutableStateOf<Offset?>(null) }
        var stops by remember { mutableFloatStateOf(0f) }
        var touched by remember { mutableIntStateOf(0) }
        val land = remember { androidx.compose.animation.core.Animatable(1f) }
        LaunchedEffect(ring) { if (ring != null) { land.snapTo(1.4f); land.animateTo(1f, androidx.compose.animation.core.tween(200)) } }
        // The square goes away by itself; the brightness stays until the next tap.
        LaunchedEffect(touched) { if (touched > 0) { kotlinx.coroutines.delay(3500); ring = null } }
        Box(Modifier.fillMaxWidth().aspectRatio(3 / 4f)) {
            viewfinder(Modifier.fillMaxSize())
            Canvas(
                Modifier.fillMaxSize()
                    .pointerInput(Unit) { detectTransformGestures { _, _, z, _ -> if (z != 1f) act.zoom(zoomNow * z) } }
                    .pointerInput(Unit) {
                        detectTapGestures {
                            act.focus(it.x / size.width, it.y / size.height)
                            ring = it; stops = 0f; touched++
                            act.brightness(0f)
                        }
                    }
                    .pointerInput(Unit) {
                        // After a tap, sliding up or down makes the picture brighter or darker.
                        detectVerticalDragGestures { _, d ->
                            if (ring != null) { stops = (stops - d / size.height * 6).coerceIn(-2f, 2f); touched++; act.brightness(stops) }
                        }
                    }
            ) {
                if (flash.value > 0) drawRect(Color.Black, alpha = flash.value)
                // Rounded corners are painted on, because the live picture itself cannot be clipped.
                val r = CornerRadius(22.dp.toPx())
                drawPath(androidx.compose.ui.graphics.Path().apply {
                    fillType = androidx.compose.ui.graphics.PathFillType.EvenOdd
                    addRect(androidx.compose.ui.geometry.Rect(Offset.Zero, size))
                    addRoundRect(androidx.compose.ui.geometry.RoundRect(0f, 0f, size.width, size.height, r))
                }, Color.Black)
                ring?.let { c ->
                    val half = 34.dp.toPx() * land.value
                    drawRoundRect(Amber, Offset(c.x - half, c.y - half), Size(2 * half, 2 * half), CornerRadius(12.dp.toPx()), style = Stroke(1.5.dp.toPx()))
                    // A sun that slides on a short line beside the square.
                    val x = c.x + (if (c.x > size.width * .75f) -1 else 1) * 54.dp.toPx()
                    val y = c.y - stops / 2 * 40.dp.toPx()
                    drawLine(Amber.copy(alpha = .5f), Offset(x, c.y - 48.dp.toPx()), Offset(x, c.y + 48.dp.toPx()), 1.dp.toPx())
                    drawCircle(Amber, 6.dp.toPx(), Offset(x, y))
                    for (i in 0 until 8) {
                        val a = i * Math.PI / 4
                        val dir = Offset(kotlin.math.cos(a).toFloat(), kotlin.math.sin(a).toFloat())
                        drawLine(Amber, Offset(x, y) + dir * 9.dp.toPx(), Offset(x, y) + dir * 12.dp.toPx(), 1.5.dp.toPx())
                    }
                }
                if (ring == null) ui.live.face?.let { f ->
                    val b = f.grow(1.25f)
                    drawRoundRect(Color.White.copy(alpha = if (ui.live.focused) .9f else .35f), Offset(b.l * size.width, b.t * size.height),
                        Size(b.w * size.width, b.h * size.height), CornerRadius(18.dp.toPx()), style = Stroke(1.5.dp.toPx()))
                }
            }
            if (ui.holding) Text("Hold still", Modifier.align(Alignment.BottomCenter).padding(24.dp).clip(CircleShape).background(Color(0xB3101316)).padding(horizontal = 22.dp, vertical = 12.dp),
                color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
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
            Shutter(ui.taken, ui.holding, act)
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

/** Night mode comes on by itself. Tapping the moon refuses it, for the rare time that is wanted. */
@Composable
private fun NightPill(on: Boolean, tap: () -> Unit) {
    Row(Modifier.heightIn(min = 48.dp).clip(CircleShape).clickable(role = Role.Switch, onClick = tap).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        val c = if (on) Amber else Color(0xFF7C858F)
        Icon(MoonIcon, if (on) "Night mode on" else "Night mode off", Modifier.size(20.dp), tint = c)
        Spacer(Modifier.width(8.dp))
        Text(if (on) "Night" else "Night off", color = c, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** Fires the moment the finger lands, not when it lifts. Keeping it down becomes a burst. */
@Composable
private fun Shutter(taken: Int, holding: Boolean, act: CameraActions) {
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
        if (holding) androidx.compose.material3.CircularProgressIndicator(Modifier.fillMaxSize().padding(8.dp), color = Ink, strokeWidth = 3.dp)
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
    val count: Int = 1, val index: Int = 0, val finish: Finish = Finish(.5f, .5f), val hasPerson: Boolean = true,
    val adjusting: Boolean = false, val busy: Boolean = false,
    /** Shown first while the newest photo is still being finished. */
    val pending: ImageBitmap? = null, val adjusted: ImageBitmap? = null,
)

class ReviewActions(
    val back: () -> Unit = {}, val change: (Finish) -> Unit = {}, val settle: () -> Unit = {}, val adjust: () -> Unit = {},
    val done: () -> Unit = {}, val share: () -> Unit = {}, val delete: () -> Unit = {}, val show: (Int) -> Unit = {},
)

/** Just the photo. Adjusting is there for the rare time it is wanted, and out of sight otherwise. [photo] draws page n. */
@Composable
fun ReviewScreen(ui: ReviewUi, act: ReviewActions, photo: @Composable (Int) -> ImageBitmap?) {
    // The empty gesture stops taps in the gaps from reaching the shutter underneath.
    Column(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) { detectTapGestures { } }.systemBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!ui.adjusting) IconBox(CloseIcon, "Back to the camera", Color.Transparent, act.back)
            Spacer(Modifier.weight(1f))
            if (ui.adjusting) TextButtonish(if (ui.busy) "Saving" else "Done", { if (!ui.busy) act.done() }, Amber)
        }
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            when {
                ui.pending != null -> {
                    Image(ui.pending, "Photo, still being finished", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    Row(Modifier.align(Alignment.BottomCenter).padding(20.dp).clip(CircleShape).background(Color(0xCC101316)).padding(horizontal = 18.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("Finishing", color = Color.White, fontSize = 15.sp)
                    }
                }
                ui.adjusted != null -> Image(ui.adjusted, "Photo", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                else -> {
                    val pager = androidx.compose.foundation.pager.rememberPagerState(ui.index) { ui.count }
                    LaunchedEffect(pager.settledPage) { act.show(pager.settledPage) }
                    LaunchedEffect(ui.index) { if (ui.index != pager.settledPage && !pager.isScrollInProgress) pager.scrollToPage(ui.index) }
                    androidx.compose.foundation.pager.HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 1, pageSpacing = 16.dp, userScrollEnabled = !ui.adjusting) { n ->
                        photo(n)?.let { Zoomable(it, n == pager.settledPage) }
                    }
                }
            }
        }
        if (ui.adjusting) Column(Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
            if (ui.hasPerson) Labelled("Blur", ui.finish.blur, { act.change(ui.finish.copy(blur = it)) }, act.settle)
            Labelled("Colour", ui.finish.colour, { act.change(ui.finish.copy(colour = it)) }, act.settle)
        } else if (ui.pending == null) Row(Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            IconBox(ShareIcon, "Share", Color.Transparent, act.share, 56)
            IconBox(TuneIcon, "Adjust", Color.Transparent, act.adjust, 56)
            IconBox(DeleteIcon, "Delete", Color.Transparent, act.delete, 56)
        } else Spacer(Modifier.height(80.dp))
    }
}

/** Pinch or double tap to look closer. Swiping between photos still works while not zoomed in. */
@Composable
private fun Zoomable(image: ImageBitmap, current: Boolean) {
    var scale by remember { mutableFloatStateOf(1f) }
    var at by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(current) { if (!current) { scale = 1f; at = Offset.Zero } }
    Image(image, "Photo", Modifier.fillMaxSize().clip(androidx.compose.ui.graphics.RectangleShape)
        .pointerInput(Unit) {
            detectTapGestures(onDoubleTap = { p ->
                if (scale > 1f) { scale = 1f; at = Offset.Zero } else { scale = 2.8f; at = (Offset(size.width / 2f, size.height / 2f) - p) * 1.8f }
            })
        }
        .pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                do {
                    val e = awaitPointerEvent()
                    val fingers = e.changes.count { it.pressed }
                    if (fingers > 1 || scale > 1f) {
                        val zoom = e.calculateZoom()
                        val pan = e.calculatePan()
                        scale = (scale * zoom).coerceIn(1f, 6f)
                        val far = Offset(size.width * (scale - 1) / 2, size.height * (scale - 1) / 2)
                        at = Offset((at.x * zoom + pan.x).coerceIn(-far.x, far.x), (at.y * zoom + pan.y).coerceIn(-far.y, far.y))
                        e.changes.forEach { if (it.positionChanged()) it.consume() }
                    }
                } while (e.changes.any { it.pressed })
            }
        }
        .graphicsLayer { scaleX = scale; scaleY = scale; translationX = at.x; translationY = at.y }, contentScale = ContentScale.Fit)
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
