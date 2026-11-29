package dev.tuneflow

import android.accounts.AccountManager
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class AccountsIntegrationTest {
    @Test fun restoresRenewedSessionAndSwitchesBetweenParentAndChild(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val ui = instrumentation.uiAutomation
        ui.executeShellCommand("pm grant com.tuneflow.app android.permission.POST_NOTIFICATIONS").use {
            ParcelFileDescriptor.AutoCloseInputStream(it).readBytes()
        }
        val server = "http://127.0.0.1:18010"
        val slug = "accounts-${System.currentTimeMillis()}"
        val parentName = "Test Parent"
        val childName = "Test Child"
        val password = "accounts-password"
        suspend fun signIn(household: String, username: String, secret: String) =
            Api(server).obj("auth/login", "POST", JSONObject().put("household_slug", household)
                .put("username", username).put("password", secret).put("remember_device", true), authenticated = false)
        val root = signIn("system", "fixture", "fixture-password")
        Api(server, legacyAccess = root.getString("access_token")).obj("households", "POST", JSONObject()
            .put("name", slug).put("slug", slug).put("admin_username", "parent")
            .put("admin_password", password).put("admin_display_name", parentName))
        val parentResponse = signIn(slug, "parent", password)
        val parentApi = Api(server, legacyAccess = parentResponse.getString("access_token"))
        parentApi.call("auth/parent-pin", "PUT", JSONObject().put("pin", "4591"))
        val roles = parentApi.array("role-profiles")
        val childRole = (0 until roles.length()).map(roles::getJSONObject).first { it.optString("slug") == "child" }
        parentApi.obj("users", "POST", JSONObject().put("username", "child").put("display_name", childName)
            .put("password", password).put("role_profile_ids", JSONArray().put(childRole.getLong("id"))))

        val session = Session(context)
        val prior = session.active
        val parent = session.save(server, parentResponse.put("access_token", "expired-test-access"))
        session.activate(parent)

        fun node(value: String, predicate: (AccessibilityNodeInfo) -> Boolean = { true }): AccessibilityNodeInfo {
            fun find(candidate: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (candidate == null) return null
                if (candidate.packageName?.toString() == context.packageName && predicate(candidate) &&
                    listOf(candidate.text, candidate.contentDescription, candidate.hintText, candidate.error)
                        .any { it?.toString().equals(value, ignoreCase = true) }) return candidate
                for (i in 0 until candidate.childCount) find(candidate.getChild(i))?.let { return it }
                return null
            }
            val deadline = System.currentTimeMillis() + 15000
            while (System.currentTimeMillis() < deadline) {
                find(ui.rootInActiveWindow)?.let { return it }
                Thread.sleep(100)
            }
            throw AssertionError("Could not find \"$value\"")
        }

        fun tap(value: String) {
            var target: AccessibilityNodeInfo? = node(value)
            while (target?.isClickable == false) target = target.parent
            assertTrue("Could not tap $value", target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
        }

        fun type(field: String, value: String) {
            assertTrue("Could not type into $field", node(field) { it.isEditable }.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }))
        }

        fun launch() {
            context.startActivity(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        }

        try {
            launch()
            node("Welcome back, $parentName")
            assertNotEquals("expired-test-access", session.credentials(parent)?.access)
            tap("Switch account")
            tap("Add account")
            node("Add account")
            type("Username", "child")
            type("Password", password)
            tap("Show password")
            node("Hide password")
            tap("Hide password")
            val signIn = node("Sign in")
            assertTrue(signIn.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            node("Welcome back, $childName")
            assertEquals("child", session.active?.username)
            val systemAccounts = AccountManager.get(context).getAccountsByType(Session.ACCOUNT_TYPE)
            assertTrue(systemAccounts.contains(session.active?.androidAccount))
            assertTrue(systemAccounts.contains(parent.androidAccount))

            tap("Switch account")
            tap(parentName)
            type("Parent PIN", "9999")
            tap("Continue")
            node("Incorrect PIN")
            type("Parent PIN", "4591")
            tap("Continue")
            node("Welcome back, $parentName")
            assertEquals(parent.androidAccount, session.active?.androidAccount)

            launch()
            node("Welcome back, $parentName")
            tap("Switch account")
            tap(childName)
            node("Welcome back, $childName")
            assertEquals("child", session.active?.username)
        } finally {
            session.savedAccounts().filter { it.server == server && it.household == slug }.forEach(session::remove)
            if (prior != null) session.activate(prior)
        }
    }
}
