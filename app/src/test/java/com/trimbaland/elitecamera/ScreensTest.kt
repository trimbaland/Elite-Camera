package com.trimbaland.elitecamera

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@OptIn(ExperimentalRoborazziApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xhdpi", application = android.app.Application::class)
class ScreensTest {
    @get:Rule val rule = createComposeRule()
    private val opts = RoborazziOptions(taskType = RoborazziTaskType.Record)

    /** Set SAMPLE_PHOTO to a picture to see it in the screenshots. */
    private val sample: ImageBitmap? = System.getenv("SAMPLE_PHOTO")?.takeIf { File(it).exists() }?.let { BitmapFactory.decodeFile(it).asImageBitmap() }

    private fun camera(ui: CameraUi, act: CameraActions = CameraActions()) = rule.setContent {
        CameraScreen(ui, act) { m ->
            Box(m.background(Color(0xFF3A5A40))) { sample?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } }
        }
    }
    private fun shot(name: String) = rule.onRoot().captureRoboImage("build/screens/$name.png", roborazziOptions = opts)

    @Test fun cameraScreen() {
        camera(CameraUi(LiveInfo(Exposure(1 / 1000.0, 125), Freeze.FROZEN, 2000.0, Box(.4f, .25f, .56f, .38f), true), thumb = sample))
        shot("camera")
    }

    @Test fun dimLight() {
        camera(CameraUi(LiveInfo(Exposure(1 / 200.0, 3200), Freeze.NEEDS_LIGHT), depth = false, saving = 3, thumb = sample))
        shot("dim")
    }

    @Test fun reviewScreen() {
        rule.setContent { ReviewScreen(ReviewUi(sample), ReviewActions()) }
        shot("review")
    }

    @Test fun adjusting() {
        rule.setContent { ReviewScreen(ReviewUi(sample, adjusting = true), ReviewActions()) }
        shot("adjust")
    }

    @Test fun settings() {
        rule.setContent { MorePanel({}, {}) }
        shot("settings")
    }

    @Test fun shutterFiresOnTouchAndHoldBecomesBurst() {
        val log = mutableListOf<String>()
        camera(CameraUi(), CameraActions(press = { log += "press" }, holdStart = { log += "start" }, holdEnd = { log += "end" }))
        val b = rule.onNodeWithContentDescription("Take photo")
        b.performTouchInput { down(center) }
        rule.runOnIdle { assertEquals(listOf("press"), log) }
        b.performTouchInput { up() }
        rule.mainClock.advanceTimeBy(600)
        rule.runOnIdle { assertEquals(listOf("press"), log) }
        b.performTouchInput { down(center); advanceEventTime(700); move() }
        rule.mainClock.advanceTimeBy(700)
        b.performTouchInput { up() }
        rule.runOnIdle { assertEquals(listOf("press", "press", "start", "end"), log) }
    }

    @Test fun reviewDoesNotLetTapsThroughToTheShutter() {
        var pressed = 0
        rule.setContent {
            CameraScreen(CameraUi(), CameraActions(press = { pressed++ })) { Box(it) }
            ReviewScreen(ReviewUi(sample), ReviewActions())
        }
        rule.onAllNodes(isRoot())[0].performTouchInput { for (y in 0..19) for (x in 1..9) if (y !in 0..1) click(percentOffset(x / 10f, y / 20f + .02f)) }
        rule.runOnIdle { assertEquals(0, pressed) }
    }
}
