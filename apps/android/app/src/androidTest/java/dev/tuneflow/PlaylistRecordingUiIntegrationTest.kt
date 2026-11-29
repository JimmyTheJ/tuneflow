package dev.tuneflow

import android.content.Intent
import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaylistRecordingUiIntegrationTest {
    @Test fun flagsAndReplacesCurrentRecordingWithoutChangingTheNextEntry() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val ui = instrumentation.uiAutomation
        ui.executeShellCommand("pm grant com.tuneflow.app android.permission.POST_NOTIFICATIONS")
            .use { ParcelFileDescriptor.AutoCloseInputStream(it).readBytes() }
        val server = "http://127.0.0.1:18010"
        val session = Session(context).apply {
            this.server = server
            household = "system"
        }
        val api = Api(session)
        val signed = api.obj("auth/login", "POST", JSONObject()
            .put("household_slug", "system").put("username", "fixture").put("password", "fixture-password"), false)
        session.userId = signed.getJSONObject("user").getLong("id").toString()
        session.token = signed.getString("access_token")
        val name = "Recording review ${System.currentTimeMillis()}"
        val playlistId = api.obj("playlists", "POST", JSONObject().put("name", name)).getLong("id")
        val path = "playlists/$playlistId"
        val oldRecording = "abc123def45"

        fun node(description: String, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
            fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.isVisibleToUser && node.packageName?.toString() == "com.tuneflow.app" && predicate(node)) return node
                for (index in 0 until node.childCount) visit(node.getChild(index))?.let { return it }
                return null
            }
            val deadline = System.currentTimeMillis() + 12000
            while (System.currentTimeMillis() < deadline) {
                visit(ui.rootInActiveWindow)?.let { return it }
                Thread.sleep(100)
            }
            error("Could not find $description")
        }
        fun click(node: AccessibilityNodeInfo) {
            var target = node
            while (!target.isClickable && target.parent != null) target = target.parent
            assertTrue(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        fun clickText(value: String) = click(node(value) { it.text?.toString()?.equals(value, ignoreCase = true) == true })
        fun clickDescription(value: String) = click(node(value) { it.contentDescription?.toString() == value })

        try {
            val trackId = api.obj("$path/tracks", "POST", JSONObject().put("video_id", oldRecording)
                .put("title", "Second song").put("artist", "Fixture artist").put("duration_sec", 60)).getLong("id")
            api.obj("$path/tracks", "POST", JSONObject().put("video_id", oldRecording)
                .put("title", "Queue stays").put("artist", "Fixture artist"))
            val trackPath = "$path/tracks/$trackId"
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            clickDescription("Library")
            clickText("Playlists and likes")
            click(node(name) { it.isClickable && it.text?.startsWith(name) == true })
            clickText("Play all")
            clickText("Second song · Fixture artist")
            clickDescription("Now playing track options")
            clickText("Flag incorrect recording")
            clickText("Later")
            assertTrue(api.obj(trackPath).getBoolean("incorrect_match"))
            assertEquals(oldRecording, api.obj(trackPath).getString("video_id"))

            clickDescription("Now playing track options")
            clickText("Find alternatives")
            click(node("Second song YouTube alternative") {
                it.isClickable && it.text?.startsWith("Second song —") == true && it.text?.contains("YouTube") == true
            })
            clickText("Use recording")
            node("replacement starts playing") {
                it.isClickable && it.text?.startsWith("Second song —") == true && it.className?.toString() == "android.widget.TextView"
            }
            val saved = api.obj(trackPath)
            assertFalse(saved.getBoolean("incorrect_match"))
            assertEquals("xyz123def45", saved.getString("video_id"))
            assertEquals(0, saved.getInt("position"))
            clickDescription("Next track")
            node("unchanged next entry is playing") { it.isClickable && it.text?.toString() == "Queue stays" }
            assertEquals(oldRecording, api.obj(path).getJSONArray("tracks").getJSONObject(1).getString("video_id"))
            clickDescription("Collapse player")
        } finally {
            api.call(path, "DELETE")
        }
    }
}
