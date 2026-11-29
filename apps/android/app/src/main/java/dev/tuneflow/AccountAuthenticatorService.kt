package dev.tuneflow

import android.accounts.AbstractAccountAuthenticator
import android.accounts.Account
import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager
import android.app.Service
import android.content.Intent
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi

@OptIn(markerClass = [UnstableApi::class])
class AccountAuthenticatorService : Service() {
    private val authenticator by lazy {
        object : AbstractAccountAuthenticator(this) {
            override fun addAccount(
                response: AccountAuthenticatorResponse, accountType: String, authTokenType: String?,
                requiredFeatures: Array<out String>?, options: Bundle?,
            ) = Bundle().apply {
                putParcelable(AccountManager.KEY_INTENT, Intent(this@AccountAuthenticatorService, MainActivity::class.java).apply {
                    action = ADD_ACCOUNT
                    putExtra(AccountManager.KEY_ACCOUNT_AUTHENTICATOR_RESPONSE, response)
                })
            }

            override fun editProperties(response: AccountAuthenticatorResponse, accountType: String) = unsupported()
            override fun confirmCredentials(response: AccountAuthenticatorResponse, account: Account, options: Bundle?) = unsupported()
            override fun getAuthToken(response: AccountAuthenticatorResponse, account: Account, authTokenType: String, options: Bundle?) = unsupported()
            override fun updateCredentials(
                response: AccountAuthenticatorResponse, account: Account, authTokenType: String?, options: Bundle?,
            ) = unsupported()

            override fun getAuthTokenLabel(authTokenType: String) = "Tuneflow"
            override fun hasFeatures(response: AccountAuthenticatorResponse, account: Account, features: Array<out String>) =
                Bundle().apply { putBoolean(AccountManager.KEY_BOOLEAN_RESULT, features.isEmpty()) }

            private fun unsupported() = Bundle().apply {
                putInt(AccountManager.KEY_ERROR_CODE, AccountManager.ERROR_CODE_UNSUPPORTED_OPERATION)
                putString(AccountManager.KEY_ERROR_MESSAGE, "Manage this account in Tuneflow")
            }
        }
    }

    override fun onBind(intent: Intent) =
        if (intent.action == AccountManager.ACTION_AUTHENTICATOR_INTENT) authenticator.iBinder else null

    companion object { const val ADD_ACCOUNT = "com.tuneflow.app.ADD_ACCOUNT" }
}
