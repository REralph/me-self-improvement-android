package com.example.a2

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opens the real app full of made-up records, goes through its pages as a finger would and photographs each: the pictures in the README. */
@RunWith(AndroidJUnit4::class)
class ScreenshotsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val phone = instrumentation.uiAutomation
    private val folder = File(InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: instrumentation.targetContext.getExternalFilesDir(null)!!.path)

    @Test fun everyPage() {
        val app = instrumentation.targetContext.applicationContext
        if (Build.VERSION.SDK_INT >= 33) phone.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        phone.serviceInfo = phone.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS } // so every piece of text can be found
        tidyStatusBar()
        shell("settings put global hide_error_dialogs 1") // a slow emulator's "isn't responding" box would cover the app
        runBlocking {
            delay(3_000) // the app's own first-start work
            Sample.fill(app)
            SampleGym.fill(app)
        }
        shell("settings put system font_scale 0.9")
        ActivityScenario.launch(MainActivity::class.java).use {
            SystemClock.sleep(6_000)
            shoot("calendar")
            turnTo("Vitality", "950 1700 130 1700") // it is beside the sections under the month
            shoot("vitality-1")
            swipeUp()
            shoot("vitality-2")
            turnTo("To do", "130 1700 950 1700")
            for (section in listOf("To do", "Record", "Skin care", "Supplements")) tap(section) // the first folds away, the others open
            shoot("schedulers-1")
            swipeUp()
            shoot("schedulers-2")
            tap("Gym")
            shoot("gym-1")
            tap("Pull") // the latest one opens
            shoot("gym-2")
            tap("Life")
            shoot("life-1")
            shell("input tap 540 1200") // a tap turns the year over to the whole life
            shoot("life-2")
            tap("Dreams")
            shoot("dreams-1")
            tap("Add Dream")
            shoot("dreams-2")
        }
    }

    private fun shoot(name: String) {
        Log.i("Pictures", name)
        SystemClock.sleep(2_500)
        val picture = phone.takeScreenshot()
        assertNotNull("no picture of $name", picture)
        folder.mkdirs()
        File(folder, "$name.png").outputStream().use { assertTrue(picture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    /** Presses the button called [name]. */
    private fun tap(name: String) {
        val found = generateSequence(0) { it + 1 }.take(60).firstNotNullOfOrNull {
            find(phone.rootInActiveWindow) { node -> node.contentDescription?.toString() == name || node.text?.toString() == name } ?: run { SystemClock.sleep(500); null }
        }
        assertNotNull("no button called $name", found)
        val at = Rect().also { found!!.getBoundsInScreen(it) }
        shell("input tap ${at.centerX()} ${at.centerY()}")
        SystemClock.sleep(1_500)
    }

    /** Swipes sideways until [name] is on the screen: a busy emulator now and then misses a finger. */
    private fun turnTo(name: String, swipe: String) {
        repeat(8) {
            shell("input swipe $swipe 400")
            SystemClock.sleep(1_500)
            if (find(phone.rootInActiveWindow) { it.isVisibleToUser && name in it.text?.toString().orEmpty() } != null) return
        }
        throw AssertionError("no page with $name")
    }

    private fun find(node: AccessibilityNodeInfo?, wanted: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (node == null) return null
        if (wanted(node)) return node
        return (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it), wanted) }
    }

    private fun swipeUp() = shell("input swipe 1000 1900 1000 1200 900")

    private fun tidyStatusBar() {
        shell("settings put global sysui_demo_allowed 1")
        val demo = "am broadcast -a com.android.systemui.demo -e command"
        shell("$demo enter")
        shell("$demo clock -e hhmm 0941")
        shell("$demo battery -e level 100 -e plugged false")
        shell("$demo network -e wifi show -e level 4 -e fully true")
        shell("$demo network -e mobile show -e level 4 -e datatype none -e fully true")
        shell("$demo notifications -e visible false")
    }

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(phone.executeShellCommand(command)).use { it.readBytes() }
    }
}
