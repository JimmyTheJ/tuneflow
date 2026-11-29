package dev.tuneflow

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.OnAccountsUpdateListener
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class DeviceAccount(
    val androidAccount: Account,
    val server: String,
    val userId: String,
    val household: String,
    val username: String,
    val displayName: String,
)

internal data class DeviceCredentials(val access: String, val refresh: String)
internal data class LegacySession(val server: String, val access: String)

/** Android manages account identities. Session secrets are encrypted with Android Keystore. */
internal class Session(context: Context) {
    private val accounts = AccountManager.get(context)
    private val prefs = context.applicationContext.getSharedPreferences("tuneflow-native", Context.MODE_PRIVATE)

    var compactSeeking: Boolean
        get() = prefs.getBoolean("compact_seeking", false)
        set(value) { prefs.edit().putBoolean("compact_seeking", value).apply() }

    val active: DeviceAccount?
        get() = prefs.getString("active_account", null)?.let { name ->
            accounts.getAccountsByType(ACCOUNT_TYPE).find { it.name == name }?.let(::readAccount)
        }
    val lastServer: String get() = prefs.getString("server", "").orEmpty()
    val lastHousehold: String get() = prefs.getString("household", "system") ?: "system"

    fun savedAccounts(): List<DeviceAccount> = accounts.getAccountsByType(ACCOUNT_TYPE).mapNotNull(::readAccount)

    private fun readAccount(account: Account): DeviceAccount? {
        return DeviceAccount(
            account,
            accounts.getUserData(account, "server") ?: return null,
            accounts.getUserData(account, "user") ?: return null,
            accounts.getUserData(account, "household") ?: return null,
            accounts.getUserData(account, "username") ?: return null,
            accounts.getUserData(account, "display_name") ?: return null,
        )
    }

    fun save(server: String, response: JSONObject): DeviceAccount = synchronized(storageLock) {
        val user = response.getJSONObject("user")
        val username = user.getString("username")
        val household = user.getString("household_slug")
        val displayName = user.optString("display_name").ifBlank { username }
        val id = user.getLong("id").toString()
        val security = DeviceCredentials(response.getString("access_token"), response.optString("refresh_token"))
        val existing = savedAccounts().find { it.server == server && it.userId == id }
        val account = existing?.androidAccount ?: Account("$username ($household) · $server [$id]", ACCOUNT_TYPE)
        val metadata = Bundle().apply {
            putString("server", server)
            putString("user", id)
            putString("household", household)
            putString("username", username)
            putString("display_name", displayName)
        }
        val encrypted = encrypt(security)
        if (existing == null) {
            check(accounts.addAccountExplicitly(account, null, metadata)) { "Android could not save this account" }
        } else {
            for (key in metadata.keySet()) accounts.setUserData(account, key, metadata.getString(key))
        }
        val result = DeviceAccount(account, server, id, household, username, displayName)
        if (!prefs.edit().putString(credentialKey(result), encrypted).commit()) {
            if (existing == null) accounts.removeAccountExplicitly(account)
            error("Android could not save this session")
        }
        credentialCache[account] = security
        accounts.notifyAccountAuthenticated(account)
        result
    }

    fun activate(account: DeviceAccount) {
        check(prefs.edit().putString("active_account", account.androidAccount.name)
            .putString("server", account.server).putString("household", account.household)
            .remove("user").remove("token").commit()) { "Android could not select this account" }
    }

    fun remove(account: DeviceAccount) = synchronized(storageLock) {
        accounts.removeAccountExplicitly(account.androidAccount)
        val edit = prefs.edit().remove(credentialKey(account))
        if (prefs.getString("active_account", null) == account.androidAccount.name) edit.remove("active_account")
        edit.apply()
        credentialCache.remove(account.androidAccount)
    }

    fun pruneRemovedAccounts() = synchronized(storageLock) {
        val registered = accounts.getAccountsByType(ACCOUNT_TYPE).toSet()
        val names = registered.mapTo(mutableSetOf()) { it.name }
        val edit = prefs.edit()
        for (key in prefs.all.keys) {
            if (key.startsWith(CREDENTIAL_PREFIX) && key.removePrefix(CREDENTIAL_PREFIX) !in names) edit.remove(key)
        }
        if (prefs.getString("active_account", null) !in names) edit.remove("active_account")
        edit.apply()
        credentialCache.keys.retainAll(registered)
    }

    fun legacy(): LegacySession? {
        val encrypted = prefs.getString("token", null) ?: return null
        val value = decrypt(encrypted) ?: return null
        return LegacySession(lastServer, value)
    }

    fun discardLegacy() { prefs.edit().remove("token").remove("user").apply() }

    fun observeSelection(onChange: () -> Unit): () -> Unit {
        val selectionListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "active_account") onChange()
        }
        val accountsListener = OnAccountsUpdateListener {
            pruneRemovedAccounts()
            onChange()
        }
        prefs.registerOnSharedPreferenceChangeListener(selectionListener)
        accounts.addOnAccountsUpdatedListener(accountsListener, null, false, arrayOf(ACCOUNT_TYPE))
        return {
            prefs.unregisterOnSharedPreferenceChangeListener(selectionListener)
            accounts.removeOnAccountsUpdatedListener(accountsListener)
        }
    }

    fun credentials(account: DeviceAccount): DeviceCredentials? = synchronized(storageLock) {
        credentialCache[account.androidAccount]?.let { return it }
        prefs.getString(credentialKey(account), null)?.let(::decrypt)?.let {
            runCatching {
                val json = JSONObject(it)
                DeviceCredentials(json.getString("access"), json.getString("refresh"))
            }.getOrNull()?.also { stored -> credentialCache[account.androidAccount] = stored }
        }
    }

    fun updateAccess(account: DeviceAccount, previous: DeviceCredentials, access: String): String = synchronized(storageLock) {
        val current = credentials(account)
        if (current == null || current.refresh != previous.refresh) throw ApiException(401, "Sign in again to continue")
        if (current.access != previous.access) return current.access
        val updated = current.copy(access = access)
        prefs.edit().putString(credentialKey(account), encrypt(updated)).apply()
        credentialCache[account.androidAccount] = updated
        access
    }

    private fun credentialKey(account: DeviceAccount) = CREDENTIAL_PREFIX + account.androidAccount.name

    private fun encrypt(value: DeviceCredentials): String {
        val data = JSONObject().put("access", value.access).put("refresh", value.refresh)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(cipher.iv + cipher.doFinal(data.toString().toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String? = runCatching {
        val data = Base64.decode(value, Base64.NO_WRAP)
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOfRange(0, 12)))
            String(doFinal(data.copyOfRange(12, data.size)), Charsets.UTF_8)
        }
    }.getOrNull()

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("tuneflow-session", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("tuneflow-session", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    companion object {
        const val ACCOUNT_TYPE = "com.tuneflow.app.account"
        private const val CREDENTIAL_PREFIX = "credentials:"
        private val storageLock = Any()
        private val credentialCache = mutableMapOf<Account, DeviceCredentials>()
    }
}
