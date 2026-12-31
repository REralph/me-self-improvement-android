package com.example.a2

import android.Manifest
import androidx.activity.compose.setContent
import com.example.a2.ui.calendar.EventDialog
import com.example.a2.ui.calendar.TaskDialog
import com.example.a2.ui.theme.A2Theme
import java.time.LocalDate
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

    @Test fun eventAndTaskPages() {
        val app = instrumentation.targetContext.applicationContext
        if (Build.VERSION.SDK_INT >= 33) phone.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        phone.serviceInfo = phone.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS }
        shell("settings put global hide_error_dialogs 1")
        for (kind in listOf("Event", "Task")) {
            ActivityScenario.launch(MainActivity::class.java).use { screen ->
                // only this page, without the calendar moving behind it
                screen.onActivity { activity ->
                    activity.setContent {
                        A2Theme {
                            if (kind == "Event") EventDialog(null, LocalDate.now(), onDismiss = {}, onSave = {}, onDelete = null)
                            else TaskDialog(null, onDismiss = {}, onSave = {}, onDelete = null)
                        }
                    }
                }
                SystemClock.sleep(4_000)
                shoot("$kind-1-page")
                note("$kind page")
                shell("input tap 540 ${nameField(kind)}")
                SystemClock.sleep(4_000)
                shoot("$kind-2-keyboard")
                note("$kind page with the keyboard")
                shell("input keyevent BACK")
                SystemClock.sleep(1_500)
                repeat(6) { shell("input swipe 540 1500 540 700 300"); SystemClock.sleep(500) }
                shoot("$kind-3-end")
                note("$kind page at its end")
            }
        }
    }

    private fun nameField(kind: String): Int {
        val found = find(phone.rootInActiveWindow) { it.text?.toString() == "$kind name" }
        val at = Rect().also { found?.getBoundsInScreen(it) }
        Log.i("Pictures", "$kind name at $at")
        return if (found == null) 330 else at.centerY()
    }

    private fun shoot(name: String) {
        Log.i("Pictures", name)
        SystemClock.sleep(2_500)
        val picture = phone.takeScreenshot()
        assertNotNull("no picture of $name", picture)
        folder.mkdirs()
        File(folder, "$name.png").outputStream().use { assertTrue(picture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    private fun note(what: String) {
        for (name in listOf("Cancel", "Save")) {
            val found = find(phone.rootInActiveWindow) { it.text?.toString() == name || it.contentDescription?.toString() == name }
            val at = Rect().also { found?.getBoundsInScreen(it) }
            Log.i("Pictures", "$what: $name ${if (found == null) "is not there" else "at $at, height ${at.height()}, seen ${found.isVisibleToUser}"}")
        }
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
