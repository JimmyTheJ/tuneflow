package dev.tuneflow

import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompactSeekingUiIntegrationTest {
    @Test fun compactSeekingRequiresOptInWhileExpandedSeekingRemainsEnabled() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.executeShellCommand("pm grant com.tuneflow.app android.permission.POST_NOTIFICATIONS").use {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(it).readBytes()
        }
        val session = Session(context).apply { server = "http://127.0.0.1:18010"; household = "system"; compactSeeking = false }
        val api = Api(session)
        val signed = api.obj("auth/login", "POST", JSONObject().put("household_slug", "system").put("username", "fixture").put("password", "fixture-password"), false)
        session.token = signed.getString("access_token"); session.userId = "1"
        fun start() { context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) }
        fun node(description: String, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
            fun visit(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (n == null) return null
                if (n.packageName?.toString() == "com.tuneflow.app" && n.isVisibleToUser && predicate(n)) return n
                for (i in 0 until n.childCount) visit(n.getChild(i))?.let { return it }
                return null
            }
            val deadline = System.currentTimeMillis() + 12000
            while (System.currentTimeMillis() < deadline) {
                visit(instrumentation.uiAutomation.rootInActiveWindow)?.let { return it }; Thread.sleep(100)
            }
            error("Could not find $description")
        }
        fun described(value: String) = node(value) { it.contentDescription?.toString() == value }
        try {
            start()
            assertFalse(described("Compact track progress").isEnabled)
            val mini = node("compact player title") { it.isClickable && it.text?.toString() == "Choose something to play" }
            assertTrue(mini.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertTrue(described("Seek in track").isEnabled)
            assertTrue(described("Collapse player").performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertTrue(described("Settings").performAction(AccessibilityNodeInfo.ACTION_CLICK))
            val submenu = node("library and playback settings") { it.text?.toString() == "Library & playback" && it.isClickable }
            assertTrue(submenu.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            val toggle = node("compact seeking preference") { it.text?.toString() == "Allow seeking in compact player" }
            assertTrue(toggle.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            node("enabled compact progress") { it.contentDescription?.toString() == "Compact track progress" && it.isEnabled }
            assertTrue(session.compactSeeking)
            assertTrue(described("Back").performAction(AccessibilityNodeInfo.ACTION_CLICK))
            node("settings menu") { it.text?.toString() == "Library & playback" && it.isClickable }
            start()
            node("persisted compact seeking") { it.contentDescription?.toString() == "Compact track progress" && it.isEnabled }
        } finally { session.compactSeeking = false }
        Unit
    }
}
