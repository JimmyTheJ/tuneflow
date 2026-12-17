package dev.tuneflow

import android.Manifest
import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.res.ColorStateList
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.view.*
import android.view.autofill.AutofillManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.*
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executor

/** Native Android Views; the service owns playback independently of this screen. */
@UnstableApi
class MainActivity : Activity() {
    private val TRIM_SECONDS = Regex("""(?:[0-9]+(?:\.[0-9]{0,2})?|\.[0-9]{1,2})""")
    private lateinit var session: Session
    private lateinit var api: Api
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var accountScope = newAccountScope()
    private var screenJob: Job? = null
    private var accountJob: Job? = null
    private var activeAccount: DeviceAccount? = null
    private var pendingAccountAdd: AccountAuthenticatorResponse? = null
    private var authDialog: AlertDialog? = null
    private var trimPreview: ExoPlayer? = null
    private var requestedNotifications = false
    private var controller: MediaController? = null
    private var controllerFuture: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
    private var user = JSONObject()
    private lateinit var root: LinearLayout
    private lateinit var content: LinearLayout
    private lateinit var footer: LinearLayout
    private lateinit var titleView: TextView
    private var progress: SeekBar? = null
    private var transport: TextView? = null
    private var playingTitle: TextView? = null
    private var miniArtwork: ImageView? = null
    private var shownArtwork = ""
    private var playerSheet: android.app.Dialog? = null
    private var sheetProgress: SeekBar? = null
    private var sheetTransport: ImageView? = null
    private var sheetRepeat: TextView? = null
    private var sheetAddToPlaylist: ImageView? = null
    private var lastRenderedTab = ""
    private val accountServer: String get() = activeAccount?.server.orEmpty()
    private val accountStorageKey: String get() = "$accountServer|${activeAccount?.userId.orEmpty()}"
    private fun searchHistory() = SearchHistory(this, accountStorageKey)
    private var sheetTitle: TextView? = null
    private var sheetArtist: TextView? = null
    private var sheetArtwork: ImageView? = null
    private var sheetElapsed: TextView? = null
    private var sheetDuration: TextView? = null
    private var navigationEnabled = false
    private var playGeneration = 0L
    private var sharedSpotifyLink: String? = null
    private var tab = "Home"
    private var pageOffset = 0
    private var backAction: (() -> Unit)? = null
    private var playlistRefresh: Pair<Long, () -> Unit>? = null
    private val librarySections = setOf("Artists", "Albums", "Songs", "Playlists")
    private val browseQueries = mutableMapOf<String, String>()
    private val letterLibraryStates = mutableMapOf<String, LetterLibraryState>()
    private val artistAlbumFilters = mutableMapOf<String, String>()
    private val artistAlbumOffsets = mutableMapOf<String, Int>()
    private val artistSongOffsets = mutableMapOf<String, Int>()
    private val artistSummaries = mutableMapOf<String, Pair<Int, Int>>()
    private val tick = Handler(Looper.getMainLooper())
    private var resumed = false
    private val background = Color.rgb(12, 14, 18)
    private val surface = Color.rgb(29, 32, 38)
    private val mint = Color.rgb(80, 216, 143)
    private val secondary = Color.rgb(166, 171, 180)
    private val pulse = object : Runnable {
        override fun run() { updatePlayer(); tick.postDelayed(this, 500) }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = Session(this)
        session.pruneRemovedAccounts()
        activeAccount = session.active
        readAccountRequest(intent)
        readSharedPlaylist(intent)
        window.decorView.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                if (::footer.isInitialized) footer.visibility = if (insets.isVisible(WindowInsets.Type.ime())) View.GONE else View.VISIBLE
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT, OnBackInvokedCallback { navigateBack() })
        restore()
        tick.post(pulse)
    }
    override fun onResume() {
        super.onResume()
        resumed = true
        session.pruneRemovedAccounts()
        val before = activeAccount
        if (before != null && session.active?.androidAccount != before.androidAccount) {
            accountJob?.cancel()
            authDialog?.dismiss()
            resetAccountState()
            activeAccount = null
            loginScreen(adding = pendingAccountAdd != null)
        }
    }

    override fun onPause() {
        resumed = false
        trimPreview?.pause()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readSharedPlaylist(intent)
        if (readAccountRequest(intent)) {
            if (navigationEnabled) openAddAccount()
            else if (activeAccount == null && accountJob?.isActive != true) loginScreen(adding = true)
        } else if (navigationEnabled) {
            offerSharedPlaylist()
        }
    }

    @Suppress("DEPRECATION")
    private fun readAccountRequest(intent: Intent): Boolean {
        if (intent.action != AccountAuthenticatorService.ADD_ACCOUNT) return false
        val response = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(AccountManager.KEY_ACCOUNT_AUTHENTICATOR_RESPONSE, AccountAuthenticatorResponse::class.java)
        } else {
            intent.getParcelableExtra<Parcelable>(AccountManager.KEY_ACCOUNT_AUTHENTICATOR_RESPONSE) as? AccountAuthenticatorResponse
        } ?: return false
        pendingAccountAdd = response
        response.onRequestContinued()
        return true
    }

    private fun completeAccountRequest(account: DeviceAccount? = null) {
        val response = pendingAccountAdd ?: return
        pendingAccountAdd = null
        intent.removeExtra(AccountManager.KEY_ACCOUNT_AUTHENTICATOR_RESPONSE)
        if (account == null) response.onError(AccountManager.ERROR_CODE_CANCELED, "Canceled")
        else response.onResult(Bundle().apply {
            putString(AccountManager.KEY_ACCOUNT_NAME, account.androidAccount.name)
            putString(AccountManager.KEY_ACCOUNT_TYPE, account.androidAccount.type)
        })
    }
    private fun readSharedPlaylist(intent: android.content.Intent) {
        if (intent.action == android.content.Intent.ACTION_SEND) {
            val text = intent.getStringExtra(android.content.Intent.EXTRA_TEXT).orEmpty()
            sharedSpotifyLink = SpotifyLinks.fromSharedText(text)
            if (sharedSpotifyLink == null) Toast.makeText(this, "Share a Spotify playlist link to import it", Toast.LENGTH_LONG).show()
        }
    }
    private fun offerSharedPlaylist() {
        val link = sharedSpotifyLink ?: return
        sharedSpotifyLink = null
        importSpotify(link)
    }
    private fun newAccountScope() = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    private fun restore() {
        val saved = activeAccount
        val old = if (saved == null) session.legacy() else null
        if (saved == null && old == null) {
            loginScreen(adding = pendingAccountAdd != null)
            return
        }
        navigationEnabled = false
        backAction = null
        frame("Connecting")
        runAccountAction(onError = { error ->
            content.removeAllViews()
            label(error.message ?: "Server unavailable")
            action("Retry") { restore() }
            if (saved == null) addAuthLink("Sign in") { loginScreen() }
        }) {
            try {
                if (saved != null) {
                    val current = Api(session, saved).obj("auth/me")
                    enterAccount(saved, current)
                } else if (old != null) {
                    val current = Api(old.server, legacyAccess = old.access).obj("auth/me")
                    val migrated = session.save(Api.serverAddress(old.server),
                        JSONObject().put("access_token", old.access).put("user", current))
                    enterAccount(migrated, current)
                }
            } catch (e: ApiException) {
                if (e.status != 401) throw e
                if (old != null) session.discardLegacy()
                loginScreen(profile = saved)
            }
        }
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun box(padding: Int = 16) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
    }
    private fun frame(title: String, detail: Boolean = false) {
        playlistRefresh = null
        root = box(0); root.setBackgroundColor(background)
        val heading = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(8), dp(12), dp(4)) }
        if (detail) heading.addView(imageButton(R.drawable.ic_back, "Back") { navigateBack() }, LinearLayout.LayoutParams(dp(48), dp(48)))
        titleView = TextView(this).apply { text = title; textSize = 26f; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        heading.addView(titleView, LinearLayout.LayoutParams(0, dp(52), 1f))
        if (navigationEnabled && (detail || tab != "Home")) heading.addView(iconButton("⌂", "Go home") { tab = "Home"; home() }, LinearLayout.LayoutParams(dp(48), dp(48)))
        if (navigationEnabled || (!detail && session.savedAccounts().isNotEmpty())) {
            val description = if (navigationEnabled) "Switch account" else "Saved accounts"
            heading.addView(imageButton(R.drawable.ic_account, description, mint) { showAccounts() },
                LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        root.addView(heading)
        val scroll = ScrollView(this).apply { isFillViewport = true }
        content = box(16); scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        footer = box(0); root.addView(footer)
        if (navigationEnabled) { playerFooter(); navigationBar() }
        setContentView(root)
        updatePlayer()
    }
    private fun rounded(color: Int = surface, radius: Int = 14) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun iconButton(symbol: String, description: String, run: () -> Unit) = TextView(this).apply {
        text = symbol; contentDescription = description; textSize = 27f; isFocusable = true; gravity = Gravity.CENTER; setTextColor(Color.WHITE); setOnClickListener { run() }
    }
    private fun text(value: String, size: Float = 16f, color: Int = Color.WHITE) = TextView(this).apply {
        text = value; textSize = size; setTextColor(color); setPadding(0, dp(5), 0, dp(5))
    }
    private fun label(value: String, target: LinearLayout = content) { target.addView(text(value, 15f, secondary)) }
    private fun action(value: String, target: LinearLayout = content, run: () -> Unit): Button = Button(this).apply {
        text = value; isAllCaps = false; setTextColor(Color.WHITE); textSize = 15f; gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setPadding(dp(16), 0, dp(12), 0); background = rounded(); setOnClickListener { run() }
        target.addView(this, LinearLayout.LayoutParams(-1, dp(52)).apply { bottomMargin = dp(8) })
    }
    private fun input(hint: String, initial: String = "", secret: Boolean = false, target: LinearLayout = content) = EditText(this).apply {
        this.hint = hint; setText(initial); setTextColor(Color.WHITE); setHintTextColor(secondary); isSingleLine = true
        if (secret) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        background = rounded(); setPadding(dp(16), 0, dp(16), 0)
        target.addView(this, LinearLayout.LayoutParams(-1, dp(52)).apply { bottomMargin = dp(10) })
    }
    private fun debounce(field: EditText, run: () -> Unit) {
        val handler = Handler(Looper.getMainLooper())
        var pending: Runnable? = null
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                pending?.let(handler::removeCallbacks)
                pending = Runnable { if (field.isAttachedToWindow) run() }
                handler.postDelayed(pending!!, 300)
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        field.setOnEditorActionListener { _, _, _ -> pending?.let(handler::removeCallbacks); run(); field.clearFocus(); true }
    }
    private fun launchWork(block: suspend () -> Unit) { accountScope.launch { try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { showError(e) } } }
    private fun showError(e: Exception) { AlertDialog.Builder(this).setTitle("Tuneflow").setMessage(e.message ?: "Request failed").setPositiveButton("OK", null).show() }
    private fun runAccountAction(onError: (Exception) -> Unit = ::showError, work: suspend () -> Unit) {
        if (accountJob?.isActive == true) return
        scope.launch(start = CoroutineStart.LAZY) {
            try {
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(e)
            }
        }.also { accountJob = it; it.start() }
    }

    private fun loginScreen(
        profile: DeviceAccount? = null,
        adding: Boolean = false,
        unlock: Boolean = false,
        setup: Boolean = false,
        initialServer: String = profile?.server ?: session.lastServer,
    ) {
        screenJob?.cancel()
        navigationEnabled = false
        backAction = if (setup || adding || (profile != null && activeAccount?.androidAccount != profile.androidAccount)) {
            {
                getSystemService(AutofillManager::class.java)?.cancel()
                if (setup) loginScreen(adding = adding, initialServer = initialServer)
                else {
                    completeAccountRequest()
                    if (activeAccount != null && ::api.isInitialized) home()
                    else loginScreen(profile = activeAccount)
                }
            }
        } else null
        frame("Tuneflow", detail = backAction != null)
        content.isFocusableInTouchMode = true
        val heading = when {
            setup -> "Create administrator"
            unlock -> "Unlock account"
            profile != null -> "Sign in again"
            adding -> "Add account"
            else -> "Sign in"
        }
        content.addView(text(heading, 32f).apply {
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(18))
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        })
        if (profile != null) {
            content.addView(text(profile.displayName, 20f))
            label("${profile.username} · ${profile.household}\n${profile.server}")
        }
        val server = if (profile == null) input("Server address", initialServer).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        } else null
        val household = if (profile == null && !setup) input("Household", session.lastHousehold).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        } else null
        val displayName = if (setup) input("Display name") else null
        val username = if (profile == null) input("Username").apply {
            id = R.id.auth_username
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setAutofillHints(if (setup) "newUsername" else View.AUTOFILL_HINT_USERNAME)
        } else null
        val password = loginPassword(autofill = !unlock, setup = setup)
        val error = text("", 14f, Color.rgb(255, 155, 155)).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.addView(error)
        val submit = Button(this).apply {
            text = if (setup) "Create administrator" else if (unlock) "Unlock" else "Sign in"
            isAllCaps = false
            setTextColor(Color.rgb(12, 30, 19))
            setTypeface(null, Typeface.BOLD)
            textSize = 16f
            background = rounded(mint)
        }
        content.addView(submit, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(6) })
        val signIn = {
            if (accountJob?.isActive != true) {
                submit.isEnabled = false
                error.visibility = View.GONE
                runAccountAction(onError = {
                    error.text = it.message ?: "Could not sign in"
                    error.visibility = View.VISIBLE
                }) {
                    try {
                        val address = Api.serverAddress(server?.text?.toString() ?: initialServer)
                        val login = profile?.username ?: username?.text?.toString().orEmpty().trim()
                        val slug = profile?.household ?: household?.text?.toString().orEmpty().trim()
                        require(login.isNotBlank()) { "Enter your username" }
                        if (!setup) require(slug.isNotBlank()) { "Enter your household" }
                        require(password.text.isNotEmpty()) { "Enter your password" }
                        val body = JSONObject().put("username", login)
                            .put("password", password.text.toString()).put("remember_device", true)
                        if (setup) {
                            val name = displayName?.text?.toString().orEmpty().trim()
                            require(name.isNotBlank()) { "Enter a display name" }
                            body.put("display_name", name)
                            val status = Api(address).obj("auth/setup-status", authenticated = false)
                            check(status.optBoolean("needs_setup")) { "This server is already set up. Sign in with your household." }
                        } else {
                            body.put("household_slug", slug)
                        }
                        val path = if (setup) "auth/setup" else "auth/login"
                        val response = Api(address).obj(path, "POST", body, authenticated = false)
                        val signedIn = response.getJSONObject("user")
                        if (profile != null) check(signedIn.getLong("id").toString() == profile.userId) {
                            "This account has changed. Add it again from the account picker."
                        }
                        val previous = session.savedAccounts().firstOrNull {
                            it.server == address && it.userId == signedIn.getLong("id").toString()
                        }?.let(session::credentials)?.refresh.orEmpty()
                        val account = session.save(address, response)
                        getSystemService(AutofillManager::class.java)?.commit()
                        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                            .hideSoftInputFromWindow(password.windowToken, 0)
                        password.text.clear()
                        completeAccountRequest(account)
                        enterAccount(account, signedIn)
                        if (previous.isNotEmpty() && previous != response.optString("refresh_token")) {
                            scope.launch { revokeSession(address, previous) }
                        }
                    } finally {
                        submit.isEnabled = true
                    }
                }
            }
            Unit
        }
        submit.setOnClickListener { signIn() }
        password.setOnEditorActionListener { _, action, _ ->
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_DONE) false
            else { signIn(); true }
        }
        if (profile == null && !setup) {
            addAuthLink("Set up a new server") {
                loginScreen(adding = adding, setup = true, initialServer = server?.text?.toString().orEmpty())
            }
        }
        if (adding && backAction == null) addAuthLink("Cancel") { completeAccountRequest(); loginScreen() }
        content.requestFocus()
    }

    private fun loginPassword(autofill: Boolean, setup: Boolean): EditText {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded()
        }
        content.addView(row, LinearLayout.LayoutParams(-1, dp(54)).apply { bottomMargin = dp(10) })
        val password = EditText(this).apply {
            id = R.id.auth_password
            isSaveEnabled = false
            hint = "Password"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            typeface = Typeface.DEFAULT
            setTextColor(Color.WHITE)
            setHintTextColor(secondary)
            background = null
            setPadding(dp(16), 0, 0, 0)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            if (autofill) setAutofillHints(if (setup) "newPassword" else View.AUTOFILL_HINT_PASSWORD)
            else importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        row.addView(password, LinearLayout.LayoutParams(0, -1, 1f))
        val visibility = ImageButton(this).apply {
            setImageResource(R.drawable.ic_visibility)
            imageTintList = ColorStateList.valueOf(secondary)
            background = null
            contentDescription = "Show password"
            setOnClickListener {
                val reveal = password.transformationMethod is PasswordTransformationMethod
                password.transformationMethod = if (reveal) null else PasswordTransformationMethod.getInstance()
                password.setSelection(password.text.length)
                setImageResource(if (reveal) R.drawable.ic_visibility_off else R.drawable.ic_visibility)
                contentDescription = if (reveal) "Hide password" else "Show password"
            }
        }
        row.addView(visibility, LinearLayout.LayoutParams(dp(52), dp(52)))
        return password
    }

    private fun addAuthLink(title: String, run: () -> Unit) {
        content.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = title
            isAllCaps = false
            setTextColor(mint)
            setOnClickListener { if (accountJob?.isActive != true) run() }
        }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(8) })
    }

    private fun showAccounts() {
        if (accountJob?.isActive == true) return
        val saved = session.savedAccounts().sortedWith(compareBy({ it.displayName.lowercase() }, { it.server }, { it.household }))
        val current = activeAccount
        val rows = object : ArrayAdapter<DeviceAccount>(this, android.R.layout.simple_list_item_2, android.R.id.text1, saved) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = super.getView(position, convertView, parent)
                val account = getItem(position) ?: return row
                val active = current?.androidAccount == account.androidAccount
                row.findViewById<TextView>(android.R.id.text1).text =
                    if (active) "${account.displayName} · Current" else account.displayName
                row.findViewById<TextView>(android.R.id.text2).text =
                    "${account.username} · ${account.household} · ${account.server}"
                return row
            }
        }
        showAuthDialog(AlertDialog.Builder(this).setTitle("Switch account")
            .setAdapter(rows) { _, index -> selectAccount(saved[index]) }
            .setPositiveButton("Add account") { _, _ -> openAddAccount() }
            .setNegativeButton("Cancel", null))
    }

    private fun selectAccount(target: DeviceAccount) {
        val current = activeAccount
        if (target.androidAccount == current?.androidAccount) {
            if (!navigationEnabled && ::api.isInitialized) home()
            return
        }
        afterParentApproval(onSourceUnavailable = { loginScreen(profile = target, unlock = true) }) { sourceUser, pinVerified ->
            val targetUser = try {
                Api(session, target).obj("auth/me")
            } catch (e: ApiException) {
                if (e.status != 401) throw e
                loginScreen(profile = target, unlock = true)
                return@afterParentApproval
            }
            val canUsePin = pinVerified && target.server == current?.server &&
                targetUser.optString("household_slug") == sourceUser?.optString("household_slug") &&
                !targetUser.optBoolean("is_root_admin")
            val enteringChild = sourceUser != null && hasPermission(targetUser, "subject_to_parental_controls") &&
                (pinVerified || !hasPermission(sourceUser, "subject_to_parental_controls"))
            if (canUsePin || enteringChild) {
                enterAccount(target, targetUser)
            } else {
                loginScreen(profile = target, unlock = true)
            }
        }
    }

    private fun openAddAccount() = afterParentApproval { _, _ -> loginScreen(adding = true) }

    private fun afterParentApproval(
        signingOut: Boolean = false,
        onSourceUnavailable: (() -> Unit)? = null,
        proceed: suspend (JSONObject?, Boolean) -> Unit,
    ) {
        runAccountAction {
            val current = activeAccount
            if (current == null) {
                proceed(null, false)
                return@runAccountAction
            }
            val currentApi = Api(session, current)
            val sourceUser = try {
                currentApi.obj("auth/me")
            } catch (e: java.io.IOException) {
                if (onSourceUnavailable == null) throw e
                onSourceUnavailable()
                return@runAccountAction
            }
            val supervised = hasPermission(sourceUser, "subject_to_parental_controls")
            val enforced = (signingOut || supervised) &&
                currentApi.obj("auth/parent-pin/enforced").optBoolean("enforced")
            if (!enforced) {
                proceed(sourceUser, false)
                return@runAccountAction
            }
            val form = box()
            val pin = parentPinField("Parent PIN", form)
            val dialog = showAuthDialog(AlertDialog.Builder(this).setTitle("Parent PIN").setView(form)
                .setPositiveButton("Continue", null).setNegativeButton("Cancel") { _, _ -> completeAccountRequest() })
            val submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            submit.setOnClickListener {
                runAccountAction(onError = {
                    pin.error = it.message ?: "Could not verify the PIN"
                }) {
                    submit.isEnabled = false
                    try {
                        val result = currentApi.obj("auth/verify-parent-pin", "POST", JSONObject().put("pin", pin.text.toString()))
                        if (!result.optBoolean("valid")) {
                            pin.error = "Incorrect PIN"
                        } else {
                            pin.text.clear()
                            dialog.dismiss()
                            proceed(sourceUser, true)
                        }
                    } finally {
                        submit.isEnabled = true
                    }
                }
            }
            dialog.setOnCancelListener {
                accountJob?.cancel()
                completeAccountRequest()
            }
        }
    }

    private fun showAuthDialog(builder: AlertDialog.Builder): AlertDialog = builder.create().also { dialog ->
        authDialog?.dismiss()
        authDialog = dialog
        dialog.setOnDismissListener { if (authDialog === dialog) authDialog = null }
        dialog.show()
    }

    private fun enterAccount(account: DeviceAccount, signedIn: JSONObject) {
        if (activeAccount?.androidAccount != account.androidAccount) resetAccountState()
        session.activate(account)
        activeAccount = account
        api = Api(session, account)
        user = signedIn
        connectPlayer()
        home()
        if (pendingAccountAdd != null) {
            root.post { if (pendingAccountAdd != null && navigationEnabled) openAddAccount() }
        } else if (!requestedNotifications && Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestedNotifications = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }
    }

    private fun resetAccountState() {
        accountScope.cancel()
        accountScope = newAccountScope()
        screenJob = null
        playGeneration++
        playerSheet?.dismiss()
        controller?.stop()
        controller?.clearMediaItems()
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        controller = null
        stopService(Intent(this, PlaybackService::class.java))
        browseQueries.clear()
        letterLibraryStates.clear()
        artistAlbumFilters.clear()
        artistAlbumOffsets.clear()
        artistSongOffsets.clear()
        artistSummaries.clear()
        lastRenderedTab = ""
        tab = "Home"
    }

    private suspend fun revokeSession(server: String, refresh: String) {
        try {
            Api(server).call("auth/device/revoke", "POST", JSONObject().put("refresh_token", refresh), authenticated = false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: java.io.IOException) {
            // The account is also removed locally when the server cannot be reached.
        }
    }
    private fun connectPlayer() {
        if (controllerFuture != null) return
        val future = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java)))
            .setListener(object : MediaController.Listener {
                override fun onCustomCommand(player: MediaController, command: SessionCommand, args: Bundle) =
                    when (command.customAction) {
                        PlaybackService.RECORDING_SKIPPED -> {
                            if (player === controller && resumed) {
                                val title = args.getString("title").orEmpty().ifBlank { "a recording" }
                                Toast.makeText(this@MainActivity, "Skipped $title", Toast.LENGTH_SHORT).show()
                            }
                            Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                        }
                        PlaybackService.PLAYLIST_RECORDING_FLAGGED -> {
                            if (player === controller) refreshPlaylist(args.getLong("playlist_id"))
                            Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                        }
                        else -> super.onCustomCommand(player, command, args)
                    }
            }).buildAsync()
        controllerFuture = future
        future.addListener({
            if (controllerFuture !== future) return@addListener
            runCatching { controller = future.get(); updatePlayer() }.onFailure { showError(Exception("Could not connect to playback service", it)) }
        }, Executor { runOnUiThread(it) })
    }
    private fun home() {
        if (lastRenderedTab == "YouTube" && tab != "YouTube" && !searchHistory().rememberResults) searchHistory().clearResults()
        lastRenderedTab = tab
        screenJob?.cancel(); pageOffset = 0; navigationEnabled = true
        backAction = if (tab in librarySections) ({ tab = "Library"; home() }) else null
        frame(tab, detail = backAction != null)
        when (tab) {
            "Home" -> dashboard()
            "Library" -> libraryHub()
            "Search" -> libraryOrDiscovery()
            "Settings" -> settings()
            "Sessions" -> listeningSessionsContent()
            "Playlists" -> playlists()
            "Albums" -> albums()
            "Artists" -> artists()
            "Songs" -> browseGroups("songs")
            else -> libraryOrDiscovery()
        }
        offerSharedPlaylist()
    }
    private fun navigationBar() {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(dp(4), dp(6), dp(4), dp(4)) }
        for ((name, symbol) in listOf("Home" to "⌂", "Search" to "⌕", "Library" to "▥", "YouTube" to "▶", "Settings" to "⚙")) {
            val selected = tab == name || (name == "Library" && tab in librarySections)
            val button = box(0).apply { gravity = Gravity.CENTER; background = if (selected) rounded(Color.rgb(31, 50, 39), 12) else null }
            button.addView(text(symbol, 21f, if (selected) mint else secondary).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, 0) })
            button.addView(text(name, 10f, if (selected) mint else secondary).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, 0) })
            button.contentDescription = name; button.setOnClickListener { tab = name; home() }
            row.addView(button, LinearLayout.LayoutParams(0, dp(54), 1f))
        }
        footer.addView(row)
    }
    private fun dashboard() {
        label("Welcome back, ${user.optString("display_name", "music lover")}")
        action("Listening sessions") { openListeningSessions() }
        val recent = box(0); content.addView(recent)
        val lists = box(0); content.addView(lists)
        screenJob = accountScope.launch {
            try {
                recent.addView(text("Recently played", 21f).apply { setTypeface(null, Typeface.BOLD) })
                val tracks = api.array("history?limit=12").objects().map(Track::from).distinctBy { it.id }
                if (tracks.isEmpty()) label("Your listening history will appear here. Pick something from Library or YouTube to begin.", recent)
                else tracks.forEach { track -> trackRow(recent, track) { play(listOf(track), 0) } }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { label("Recently played is unavailable right now.", recent) }
            try {
                val playlists = api.array("playlists").objects().take(6)
                if (playlists.isNotEmpty()) lists.addView(text("Your playlists", 21f).apply { setTypeface(null, Typeface.BOLD) })
                playlists.forEach { p -> action("${p.optString("name")} · ${p.optInt("track_count")} tracks", lists) { showTracks(p.getString("name"), "playlists/${p.getLong("id")}", p.getLong("id")) } }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { label("Playlists are unavailable right now.", lists) }
        }
    }
    private fun libraryHub() {
        label("Browse your Jellyfin collection")
        action("Artists") { tab = "Artists"; home() }
        action("Albums") { tab = "Albums"; home() }
        action("Songs") { tab = "Songs"; home() }
        action("Playlists and likes") { tab = "Playlists"; home() }
    }
    // Android 13+ uses the platform gesture callback registered in onCreate.
    @SuppressLint("GestureBackNavigation")
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        navigateBack()
    }
    private fun navigateBack() {
        if (!navigationEnabled) accountJob?.cancel()
        when {
            backAction != null -> backAction?.invoke()
            navigationEnabled && tab != "Home" -> { tab = "Home"; home() }
            else -> finish()
        }
    }
    private fun playerFooter() {
        shownArtwork = ""
        val card = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(6), dp(4), dp(6)); background = rounded(Color.rgb(40, 48, 43), 12) }
        card.setOnClickListener { nowPlaying() }
        miniArtwork = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = rounded(Color.rgb(56, 65, 59), 8) }
        card.addView(miniArtwork, LinearLayout.LayoutParams(dp(44), dp(44)))
        playingTitle = text("Choose something to play", 13f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(10), 0, dp(4), 0) }
        card.addView(playingTitle, LinearLayout.LayoutParams(0, -2, 1f))
        transport = iconButton("▶", "Play or pause") { togglePlayback() }.also { card.addView(it, LinearLayout.LayoutParams(dp(44), dp(48))) }
        // The compact player opens from its artwork or text; transport remains a direct control.
        miniArtwork?.setOnClickListener { nowPlaying() }
        playingTitle?.setOnClickListener { nowPlaying() }
        footer.addView(card, LinearLayout.LayoutParams(-1, dp(58)).apply { leftMargin = dp(8); rightMargin = dp(8) })
        progress = SeekBar(this).also { slider ->
            slider.contentDescription = "Compact track progress"
            slider.max = 1000; slider.setPadding(dp(8), 0, dp(8), 0)
            slider.isEnabled = session.compactSeeking
            slider.setOnSeekBarChangeListener(seekListener())
            footer.addView(slider, LinearLayout.LayoutParams(-1, dp(14)))
        }
    }
    private fun seekListener() = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar, value: Int, fromUser: Boolean) {
            if (fromUser && !FamilyListeningSession.state.value.guest) controller?.let { if (it.duration > 0) it.seekTo(it.duration * value / 1000) }
        }
        override fun onStartTrackingTouch(seekBar: SeekBar) {}
        override fun onStopTrackingTouch(seekBar: SeekBar) {
            val shared = FamilyListeningSession.state.value
            if (shared.guest) {
                sessionControl("seek", JSONObject().put("seconds", shared.playback.optDouble("duration_sec", 0.0) * seekBar.progress / 1000))
            }
        }
    }
    private fun togglePlayback() {
        if (FamilyListeningSession.state.value.guest) {
            sessionControl("toggle")
            return
        }
        controller?.let { if (it.playerError != null) it.prepare(); if (it.isPlaying) it.pause() else it.play() } }
    private fun formatTime(ms: Long) = if (ms <= 0) "0:00" else "${ms / 60000}:${((ms / 1000) % 60).toString().padStart(2, '0')}"
    private fun loadArtwork(view: ImageView?, url: String?) {
        if (view == null) return
        val address = url.orEmpty()
        view.tag = address
        view.setImageDrawable(null)
        if (address.isBlank()) { view.setImageResource(R.drawable.ic_music); return }
        accountScope.launch {
            val bitmap = withContext(Dispatchers.IO) { runCatching {
                val conn = java.net.URL(address).openConnection().apply { connectTimeout = 5000; readTimeout = 5000 }
                conn.getInputStream().use { BitmapFactory.decodeStream(it) }
            }.getOrNull() }
            if (view.tag == address) {
                if (bitmap == null) view.setImageResource(R.drawable.ic_music) else view.setImageBitmap(bitmap)
            }
        }
    }
    private fun updatePlayer() {
        val p = controller ?: return
        val shared = FamilyListeningSession.state.value
        if (shared.guest) {
            val track = shared.playback.optJSONObject("current")
            playingTitle?.text = if (track == null) "Listening session · Choose a track" else "Session · ${track.optString("title")}"
            transport?.text = if (shared.playback.optBoolean("playing")) "Ⅱ" else "▶"
            val duration = shared.playback.optDouble("duration_sec", 0.0)
            val position = shared.playback.optDouble("position_sec", 0.0)
            if (progress?.isPressed != true) progress?.progress = if (duration > 0) (position * 1000 / duration).toInt().coerceIn(0, 1000) else 0
            if (shownArtwork != "session") {
                shownArtwork = "session"
                loadArtwork(miniArtwork, "")
            }
            return
        }
        val item = p.currentMediaItem
        playingTitle?.text = when {
            p.playerError != null -> playbackErrorMessage(p.playerError!!)
            item == null -> if (shared.hosting) "Session · Choose something to play" else "Choose something to play"
            p.playbackState == Player.STATE_BUFFERING -> "Loading · ${item.mediaMetadata.title}"
            else -> (if (shared.hosting) "Session · " else "") + "${item.mediaMetadata.title} · ${item.mediaMetadata.artist ?: ""}"
        }
        transport?.text = if (p.isPlaying) "Ⅱ" else "▶"
        sheetTransport?.setImageResource(if (p.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        sheetTransport?.contentDescription = if (p.isPlaying) "Pause" else "Play"
        sheetRepeat?.apply {
            text = when (p.repeatMode) { Player.REPEAT_MODE_ONE -> "Repeat track"; Player.REPEAT_MODE_ALL -> "Repeat playlist"; else -> "Repeat off" }
            setTextColor(if (p.repeatMode == Player.REPEAT_MODE_OFF) secondary else mint)
        }
        sheetTitle?.text = item?.mediaMetadata?.title ?: "Nothing playing"
        sheetArtist?.text = item?.mediaMetadata?.artist ?: ""
        sheetAddToPlaylist?.isEnabled = item != null
        sheetAddToPlaylist?.alpha = if (item == null) 0.4f else 1f
        sheetElapsed?.text = formatTime(p.currentPosition)
        sheetDuration?.text = formatTime(p.duration)
        val artwork = item?.mediaMetadata?.artworkUri?.toString().orEmpty()
        if (shownArtwork != artwork) { shownArtwork = artwork; loadArtwork(miniArtwork, artwork); loadArtwork(sheetArtwork, artwork) }
        if (p.duration > 0 && progress?.isPressed != true) progress?.progress = (p.currentPosition * 1000 / p.duration).toInt()
        if (p.duration > 0 && sheetProgress?.isPressed != true) sheetProgress?.progress = (p.currentPosition * 1000 / p.duration).toInt()
    }
    private fun imageButton(icon: Int, description: String, color: Int = Color.WHITE, run: () -> Unit) = ImageView(this).apply {
        setImageResource(icon); imageTintList = android.content.res.ColorStateList.valueOf(color)
        setPadding(dp(12), dp(12), dp(12), dp(12)); contentDescription = description
        isFocusable = true; setOnClickListener { run() }
    }
    private fun pill(value: String, icon: Int, run: () -> Unit) = text(value, 12f, secondary).apply {
        gravity = Gravity.CENTER; background = rounded(surface, 24); setPadding(dp(14), dp(10), dp(14), dp(10))
        setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
        compoundDrawableTintList = android.content.res.ColorStateList.valueOf(mint); compoundDrawablePadding = dp(8)
        setOnClickListener { run() }; isFocusable = true
    }
    private fun nextTrack() { controller?.let { p ->
        if (p.hasNextMediaItem()) p.seekToNextMediaItem() else { p.stop(); p.clearMediaItems() }
    } }
    private fun nowPlaying() {
        if (FamilyListeningSession.state.value.guest) { openListeningSessions(); return }
        val p = controller ?: return
        if (playerSheet?.isShowing == true) return
        val dialog = android.app.Dialog(this)
        val panel = box(0).apply { background = rounded(Color.rgb(21, 25, 29), 24) }
        val handle = text("━━", 19f, secondary).apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0); contentDescription = "Drag down to collapse player" }
        panel.addView(handle)
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20), 0, dp(8), 0) }
        top.addView(text("NOW PLAYING", 12f, secondary).apply { letterSpacing = 0.12f }, LinearLayout.LayoutParams(0, -2, 1f))
        sheetAddToPlaylist = imageButton(R.drawable.ic_playlist_add, "Add to playlist") {
            p.currentMediaItem?.let { choosePlaylist(trackFromItem(it)) }
        }
        top.addView(sheetAddToPlaylist, LinearLayout.LayoutParams(dp(48), dp(48)))
        top.addView(imageButton(R.drawable.ic_more, "Now playing track options") {
            p.currentMediaItem?.let { media ->
                val track = trackFromItem(media)
                if (track.canFixMatch) launchWork {
                    val saved = Track.from(api.obj(track.matchPath)).copy(canManagePlaylist = true)
                    if (dialog.isShowing) trackMenu(if (saved.id == track.id) track.copy(incorrectMatch = saved.incorrectMatch) else track)
                } else trackMenu(track)
            }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        top.addView(imageButton(R.drawable.ic_collapse, "Collapse player") { dialog.dismiss() }, LinearLayout.LayoutParams(dp(48), dp(48)))
        panel.addView(top)
        val player = box(0)
        sheetArtwork = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = rounded(Color.rgb(44, 49, 53), 16); clipToOutline = true }
        val artSize = (resources.displayMetrics.widthPixels - dp(72)).coerceAtMost(dp(310))
        player.addView(sheetArtwork, LinearLayout.LayoutParams(artSize, artSize).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(16); bottomMargin = dp(22) })
        sheetTitle = text("", 24f).apply { setTypeface(null, Typeface.BOLD); setOnClickListener { p.currentMediaItem?.let { trackInfo(trackFromItem(it)) } } }
        sheetArtist = text("", 15f, secondary)
        player.addView(sheetTitle); player.addView(sheetArtist)
        sheetProgress = SeekBar(this).apply { contentDescription = "Seek in track"; max = 1000; setOnSeekBarChangeListener(seekListener()) }
        player.addView(sheetProgress)
        val times = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sheetElapsed = text("0:00", 12f, secondary); sheetDuration = text("0:00", 12f, secondary)
        times.addView(sheetElapsed, LinearLayout.LayoutParams(0, -2, 1f)); times.addView(sheetDuration)
        player.addView(times)
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(20)) }
        controls.addView(imageButton(R.drawable.ic_previous, "Restart track") { p.seekTo(0) }, LinearLayout.LayoutParams(dp(64), dp(64)))
        sheetTransport = imageButton(R.drawable.ic_play, "Play", Color.BLACK) { togglePlayback() }.apply {
            background = rounded(mint, 40); setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        controls.addView(sheetTransport, LinearLayout.LayoutParams(dp(76), dp(76)).apply { leftMargin = dp(26); rightMargin = dp(26) })
        controls.addView(imageButton(R.drawable.ic_next, "Next track") { nextTrack() }, LinearLayout.LayoutParams(dp(64), dp(64)))
        player.addView(controls)
        val options = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        sheetRepeat = pill("Repeat off", R.drawable.ic_repeat) {
            p.repeatMode = when (p.repeatMode) { Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL; Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE; else -> Player.REPEAT_MODE_OFF }
            updatePlayer()
        }
        options.addView(sheetRepeat, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(8) })
        options.addView(pill("Shuffle playlist", R.drawable.ic_shuffle) {
            p.sendCustomCommand(SessionCommand(PlaybackService.SHUFFLE_UPCOMING, Bundle.EMPTY), Bundle.EMPTY)
        }, LinearLayout.LayoutParams(0, dp(46), 1f))
        player.addView(options)
        player.addView(text("Clear upcoming songs", 13f, secondary).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(14), 0, dp(6))
            setOnClickListener { if (p.mediaItemCount > 0) p.removeMediaItems(p.currentMediaItemIndex + 1, p.mediaItemCount) }
        })
        panel.addView(PlayerQueuePanel(this, p, player, { view, url -> loadArtwork(view, url) }, { media -> trackMenu(trackFromItem(media)) }), LinearLayout.LayoutParams(-1, 0, 1f))
        var downY = 0f
        handle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> downY = event.rawY
                MotionEvent.ACTION_UP -> { if (event.rawY - downY > dp(70)) dialog.dismiss() else view.performClick() }
            }; true
        }
        dialog.setContentView(panel)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setGravity(Gravity.BOTTOM)
        dialog.window?.attributes?.windowAnimations = R.style.PlayerSheetAnimation
        dialog.setOnDismissListener { playerSheet = null; sheetProgress = null; sheetTransport = null; sheetRepeat = null; sheetAddToPlaylist = null; sheetTitle = null; sheetArtist = null; sheetArtwork = null; sheetElapsed = null; sheetDuration = null }
        playerSheet = dialog; dialog.show()
        dialog.window?.setLayout(-1, (resources.displayMetrics.heightPixels * 0.94f).toInt())
        loadArtwork(sheetArtwork, p.currentMediaItem?.mediaMetadata?.artworkUri?.toString())
        updatePlayer()
    }
    private fun playbackErrorMessage(error: PlaybackException): String {
        val response = error.httpResponseError()
        if (response != null) {
            val detail = runCatching { JSONObject(String(response.responseBody)).optString("detail") }.getOrDefault("")
            return "Playback failed (HTTP ${response.responseCode})${if (detail.isNotBlank()) " · $detail" else ""}"
        }
        return "Playback failed (${error.errorCodeName}) · tap Play to retry"
    }
    private fun libraryOrDiscovery() {
        if (tab == "YouTube") { youtubeDiscovery(); return }
        browseGroups("songs")
    }
    private fun youtubeDiscovery() {
        val history = searchHistory()
        val searchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val inputBox = box(0)
        val query = input("Search YouTube", history.draft, target = inputBox).apply { imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH }
        searchRow.addView(inputBox, LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(searchRow)
        val suggestions = box(0); content.addView(suggestions)
        val results = box(0); content.addView(results)
        var displayed = history.results
        var resultQuery = history.resultQuery
        lateinit var submit: (String) -> Unit
        fun drawResults() {
            results.removeAllViews()
            if (resultQuery.isEmpty()) return
            results.addView(text("Results for “$resultQuery”", 18f).apply { setTypeface(null, Typeface.BOLD) })
            if (displayed.isEmpty()) label("No matches found", results)
            else {
                results.addView(pill("Play all · ${displayed.size} tracks", R.drawable.ic_play) { play(displayed, 0, ordered = true, contextName = "YouTube · $resultQuery") })
                val list = box(0)
                viewPicker("youtube", results) { renderTracks(list, displayed, "youtube") }
                results.addView(list); renderTracks(list, displayed, "youtube")
            }
        }
        fun drawSuggestions() {
            suggestions.removeAllViews()
            val value = query.text.toString()
            val matches = SearchSuggestions.matches(value, history.recent())
            if (matches.isEmpty()) {
                if (resultQuery.isEmpty()) label(if (value.isBlank()) "Search for a song, artist or video. Recent searches will appear here." else "Press Search to discover music on YouTube.", suggestions)
                return
            }
            val heading = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            heading.addView(text(if (value.isBlank()) "Recent searches" else "From your searches", 13f, secondary), LinearLayout.LayoutParams(0, -2, 1f))
            heading.addView(text("Clear history", 12f, mint).apply { setPadding(dp(12), dp(14), 0, dp(14)); setOnClickListener { history.clearHistory(); drawSuggestions() } })
            suggestions.addView(heading)
            matches.take(if (resultQuery.isNotEmpty() && !query.hasFocus()) 3 else 12).forEach { term ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                row.addView(text("↖   $term", 15f).apply {
                    maxLines = 2; setPadding(dp(10), dp(12), dp(6), dp(12))
                    setOnClickListener { query.setText(term); query.setSelection(term.length); submit(term) }
                }, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(iconButton("×", "Remove search $term") { history.remove(term); drawSuggestions() }.apply { setTextColor(secondary); textSize = 22f }, LinearLayout.LayoutParams(dp(44), dp(48)))
                suggestions.addView(row)
            }
        }
        submit = { raw ->
            val value = raw.trim().take(300)
            if (value.isNotEmpty()) {
                history.draft = value; history.record(value); query.clearFocus()
                (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(query.windowToken, 0)
                screenJob?.cancel(); results.removeAllViews(); label("Searching YouTube…", results); drawSuggestions()
                screenJob = accountScope.launch {
                    try {
                        val response = api.obj("music/search?source=youtube&q=${Api.encode(value)}&limit=25")
                        displayed = response.getJSONArray("groups").objects().map { Track.from(it.getJSONObject("primary")) }
                        resultQuery = value; history.resultQuery = value; history.results = displayed
                        drawResults(); drawSuggestions()
                    } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        results.removeAllViews(); label(e.message ?: "Could not search YouTube", results)
                        action("Retry", results) { submit(value) }
                    }
                }
            }
        }
        searchRow.addView(imageButton(R.drawable.ic_search, "Search YouTube", mint) { submit(query.text.toString()) }, LinearLayout.LayoutParams(dp(48), dp(52)))
        searchRow.addView(iconButton("×", "Clear YouTube search and results") {
            screenJob?.cancel(); displayed = emptyList(); resultQuery = ""; history.clearResults(); query.setText(""); drawResults(); drawSuggestions()
        }.apply { setTextColor(secondary) }, LinearLayout.LayoutParams(dp(44), dp(52)))
        query.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { history.draft = s.toString(); drawSuggestions() }
            override fun afterTextChanged(s: Editable?) {}
        })
        query.setOnFocusChangeListener { _, _ -> drawSuggestions() }
        query.setOnEditorActionListener { _, _, _ -> submit(query.text.toString()); true }
        drawResults(); drawSuggestions()
    }
    private fun trackRow(target: LinearLayout, track: Track, title: String = track.title,
                         subtitle: String = track.artist, details: Boolean = false, onPlay: () -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(if (details) 9 else 5), dp(4), dp(if (details) 9 else 5))
            background = rounded()
        }
        val artwork = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = rounded(Color.rgb(55, 59, 63), 8) }
        row.addView(artwork, LinearLayout.LayoutParams(dp(if (details) 54 else 42), dp(if (details) 54 else 42)))
        loadArtwork(artwork, track.artwork.takeIf { it.isNotBlank() }?.let { if (it.startsWith('/')) accountServer + it else it })
        val labels = box(0).apply { setPadding(dp(10), 0, 0, 0) }
        labels.addView(text(title, if (details) 16f else 15f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, 0, 0, 0) })
        labels.addView(text(track.blocked.ifEmpty { subtitle }, 12f, secondary).apply { maxLines = if (details) 2 else 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, 0, 0, 0) })
        if (track.incorrectMatch) labels.addView(text("Incorrect recording flagged", 12f, mint))
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f)); labels.setOnClickListener { if (track.blocked.isEmpty()) onPlay() }
        row.addView(iconButton("⋮", "Options for ${track.title}") { trackMenu(track) }.apply { setTextColor(secondary); textSize = 22f }, LinearLayout.LayoutParams(dp(38), dp(44)))
        target.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(5) })
    }
    private fun item(track: Track, stream: JSONObject? = null): MediaItem {
        val artworkPath = track.artwork
        val artwork = artworkPath.takeIf { it.isNotEmpty() }?.let { Uri.parse(if (it.startsWith('/')) accountServer + it else it) }
        val path = stream?.optString("audio_url").orEmpty()
        val url = when {
            path.startsWith('/') -> accountServer + path
            path.startsWith("https://") || path.startsWith("http://") -> path
            else -> "$accountServer/api/music/audio/${Api.encode(track.id)}"
        }
        val builder = MediaItem.Builder().setMediaId(track.id).setUri(url)
            .setCustomCacheKey("$accountStorageKey|${track.id}")
            .setMediaMetadata(MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist).setArtworkUri(artwork)
                .setExtras(Bundle().apply { putString("track_json", track.json().toString()) }).build())
        stream?.optString("mime_type")?.takeIf { it.isNotBlank() && it != "null" }?.let(builder::setMimeType)
        return builder.build()
    }
    private fun play(tracks: List<Track>, start: Int, ordered: Boolean = false, contextName: String = titleView.text.toString()) {
        val player = controller ?: run { showError(Exception("Player is connecting; try again")); return }
        val selected = tracks.getOrNull(start) ?: return
        if (selected.blocked.isNotEmpty()) { showError(Exception(selected.blocked)); return }
        val playable = tracks.drop(start).filter { it.blocked.isEmpty() }
        if (FamilyListeningSession.state.value.guest) {
            sessionControl("play", JSONObject().put("track", selected.sessionJson())
                .put("queue", JSONArray(playable.map { it.sessionJson() })))
            Toast.makeText(this, "Sent to listening session", Toast.LENGTH_SHORT).show()
            return
        }
        val generation = ++playGeneration
        player.sendCustomCommand(SessionCommand(PlaybackService.CANCEL_SELECTION, Bundle.EMPTY), Bundle.EMPTY)
        val singles = tracks.size == 1 && !ordered
        fun startPlayback(stream: JSONObject?) {
            if (generation != playGeneration) return
            val selection = PlaybackQueue.tagged(item(selected, stream),
                if (singles) PlaybackQueue.MANUAL else PlaybackQueue.CONTEXT, contextName)
            val args = Bundle().apply {
                putBundle("selected", selection.toBundleIncludeLocalConfiguration())
                if (!singles) putBinder("background", BundleListRetriever(playable.drop(1).map {
                    PlaybackQueue.tagged(item(it), PlaybackQueue.CONTEXT, contextName).toBundleIncludeLocalConfiguration()
                }))
            }
            val pending = player.sendCustomCommand(SessionCommand(PlaybackService.SELECT, Bundle.EMPTY), args)
            pending.addListener({
                if (generation == playGeneration) runCatching { pending.get() }.onSuccess { result ->
                    if (result.resultCode < 0) showError(Exception("Audio could not be buffered. Please try again."))
                }.onFailure { showError(Exception("Playback could not start", it)) }
            }, Executor { tick.post(it) })
        }
        // Install a complete context immediately; Media3 buffers its first recording in place.
        if (!singles || selected.id.startsWith("jf_")) startPlayback(null)
        else {
            playingTitle?.text = "Preparing YouTube audio · ${selected.title}"
            accountScope.launch { try {
                val stream = api.obj("music/stream/${Api.encode(selected.id)}")
                startPlayback(stream)
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (generation == playGeneration) {
                    playingTitle?.text = "YouTube audio unavailable · ${selected.title}"
                    showError(Exception("YouTube playback could not start: ${e.message ?: "Server error"}", e))
                }
            } }
        }
    }
    private fun trackFromItem(media: MediaItem): Track = runCatching {
        Track.from(JSONObject(media.mediaMetadata.extras?.getString("track_json").orEmpty()))
    }.getOrElse { Track(media.mediaId, media.mediaMetadata.title?.toString().orEmpty(), media.mediaMetadata.artist?.toString().orEmpty(), artwork = media.mediaMetadata.artworkUri?.toString().orEmpty()) }
    private fun trackInfo(track: Track) {
        val dialog = android.app.Dialog(this)
        val panel = box(20).apply { background = rounded(surface, 24) }
        val heading = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        heading.addView(text("Track information", 20f).apply { setTypeface(null, Typeface.BOLD) }, LinearLayout.LayoutParams(0, -2, 1f))
        heading.addView(iconButton("×", "Close track information") { dialog.dismiss() }, LinearLayout.LayoutParams(dp(48), dp(48)))
        panel.addView(heading)
        val details = box(0)
        fun field(name: String, value: String) {
            if (value.isBlank()) return
            details.addView(text(name.uppercase(), 11f, secondary).apply { letterSpacing = 0.08f; setPadding(0, dp(16), 0, dp(4)) })
            details.addView(text(value, 16f).apply { setTextIsSelectable(true) })
        }
        field("Title", track.title)
        if (track.sourceTitle != track.title) field(if (track.spotifyId.isNotBlank()) "Spotify title" else "Video title", track.sourceTitle)
        field("Artist", track.artist); field("Uploaded by", track.uploader)
        if (track.playlistId > 0) {
            field("Added by", track.addedBy.ifBlank { "Unknown (not recorded)" })
            field("Added to playlist", track.addedAt)
        }
        field("Album", track.album)
        if (track.duration > 0) field("Duration", formatTime(track.duration * 1000))
        if (track.spotifyId.isNotBlank()) field("Spotify link", "https://open.spotify.com/track/${track.spotifyId}")
        if (track.id.matches(Regex("[A-Za-z0-9_-]{11}"))) {
            val url = "https://www.youtube.com/watch?v=${track.id}"
            field("YouTube link", url); field("Channel", track.channelId); field("Video ID", track.id)
            action("Open in YouTube", details) { startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(url))) }
            action("Copy link", details) {
                (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText(track.title, url))
                Toast.makeText(this, "Link copied", Toast.LENGTH_SHORT).show()
            }
        } else field("Source", if (track.id.startsWith("jf_")) "Jellyfin" else "Spotify · no playable match selected")
        panel.addView(ScrollView(this).apply { addView(details) }, LinearLayout.LayoutParams(-1, 0, 1f))
        dialog.setContentView(panel); dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setGravity(Gravity.BOTTOM); dialog.window?.attributes?.windowAnimations = R.style.PlayerSheetAnimation
        dialog.show(); dialog.window?.setLayout(-1, (resources.displayMetrics.heightPixels * 0.8f).toInt())
    }
    private fun trackMenu(track: Track) {
        val dialog = android.app.Dialog(this)
        val panel = box(20).apply { background = rounded(surface, 24) }
        panel.addView(text(track.title, 19f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setTypeface(null, Typeface.BOLD) })
        panel.addView(text(track.artist, 13f, secondary))
        fun option(label: String, run: () -> Unit) {
            panel.addView(text(label, 16f).apply {
                setPadding(dp(8), dp(16), dp(8), dp(16)); isFocusable = true
                setOnClickListener { dialog.dismiss(); run() }
            })
        }
        if (track.blocked.isEmpty()) {
            option("Play next") { addToPlaybackQueue(track, true) }
            option(if (FamilyListeningSession.state.value.guest) "Add to session queue" else "Add to your queue") { addToPlaybackQueue(track, false) }
        }
        option("Info") { trackInfo(track) }
        if (track.canFixMatch) {
            if (track.hasRecording && !track.incorrectMatch) option("Flag incorrect recording") { flagPlaylistMatch(track) }
            when {
                track.incorrectMatch -> option("Find alternatives") { findPlaylistMatch(track) }
                track.hasRecording -> option("Find another recording") { findPlaylistMatch(track) }
                else -> option("Choose playable match") { findPlaylistMatch(track) }
            }
            if (track.id.matches(YOUTUBE_RECORDING_ID) && track.blocked.isEmpty()) {
                option("Trim recording") { trimPlaylistTrack(track) }
            }
        }
        if (track.canFixMatch) option("Remove from playlist") {
            AlertDialog.Builder(this).setTitle("Remove track?").setMessage(track.title)
                .setPositiveButton("Remove") { _, _ -> launchWork {
                    api.call(track.matchPath, "DELETE")
                    refreshPlaylist(track.playlistId)
                } }.setNegativeButton("Cancel", null).show()
        }
        if (track.hasRecording) option("Like") { launchWork { api.call("likes", "POST", track.json()); Toast.makeText(this@MainActivity, "Liked", Toast.LENGTH_SHORT).show() } }
        if (track.hasRecording) option("Add to playlist") { choosePlaylist(track) }
        option("Cancel") { }
        dialog.setContentView(panel); dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setGravity(Gravity.BOTTOM); dialog.window?.attributes?.windowAnimations = R.style.PlayerSheetAnimation
        dialog.show(); dialog.window?.setLayout(-1, -2)
    }
    private fun choosePlaylist(track: Track) = launchWork {
        val playlists = (api.array("playlists").objects() + api.array("playlists?scope=household").objects())
            .distinctBy { it.getLong("id") }
            .filter { it.optBoolean("can_manage", it.optBoolean("is_owner")) }
        val picker = AlertDialog.Builder(this).setTitle("Add to playlist")
        if (playlists.isEmpty()) {
            picker.setMessage("Create a playlist in Library to add this track.").setPositiveButton("OK", null)
        } else {
            val choices = playlists.map {
                val scope = if (it.optString("visibility") == "household") "Family" else "Personal"
                "${it.getString("name")} · $scope"
            }
            picker.setItems(choices.toTypedArray()) { _, index ->
                val playlist = playlists[index]
                val id = playlist.getLong("id")
                launchWork {
                    api.call("playlists/$id/tracks", "POST", track.json())
                    refreshPlaylist(id)
                    Toast.makeText(this, "Added to ${playlist.getString("name")}", Toast.LENGTH_SHORT).show()
                }
            }.setNegativeButton("Cancel", null)
        }
        picker.show()
    }
    private fun refreshPlaylist(id: Long) {
        playlistRefresh?.takeIf { it.first == id }?.second?.invoke()
    }
    private fun viewMode(section: String) = getSharedPreferences("library_views", MODE_PRIVATE).getString(section, "List") ?: "List"
    private fun viewPicker(section: String, target: LinearLayout, onChange: () -> Unit) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, dp(8)) }
        for (mode in listOf("Tiles", "List", "Details")) {
            row.addView(Button(this).apply {
                text = mode; isAllCaps = false; textSize = 12f
                setTextColor(if (viewMode(section) == mode) Color.BLACK else secondary)
                background = rounded(if (viewMode(section) == mode) mint else surface, 18)
                setOnClickListener { getSharedPreferences("library_views", MODE_PRIVATE).edit().putString(section, mode).apply(); viewPickerRefresh(row, section); onChange() }
            }, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })
        }
        target.addView(row)
    }
    private fun viewPickerRefresh(row: LinearLayout, section: String) {
        for (i in 0 until row.childCount) {
            val button = row.getChildAt(i) as Button
            val selected = button.text.toString() == viewMode(section)
            button.setTextColor(if (selected) Color.BLACK else secondary)
            button.background = rounded(if (selected) mint else surface, 18)
        }
    }
    private suspend fun allTracks(path: String): List<Track> {
        val found = mutableListOf<Track>()
        for (offset in 0..1_000_000 step 500) {
            val separator = if ('?' in path) '&' else '?'
            val page = api.array("$path${separator}limit=500&offset=$offset").objects().map(Track::from)
            found.addAll(page)
            if (page.size < 500) return found
        }
        throw IllegalStateException("Library is too large to load")
    }
    private fun playGroup(path: String) {
        val request = ++playGeneration
        playingTitle?.text = "Loading queue…"
        launchWork {
            val tracks = allTracks(path)
            if (request != playGeneration) return@launchWork
            if (tracks.isEmpty()) Toast.makeText(this@MainActivity, "No songs to play", Toast.LENGTH_SHORT).show()
            else play(tracks, tracks.indexOfFirst { it.blocked.isEmpty() }.coerceAtLeast(0), ordered = true)
        }
    }
    private fun groupRows(target: LinearLayout, groups: List<BrowseGroup>, section: String, open: (BrowseGroup) -> Unit, playGroup: (BrowseGroup) -> Unit) {
        target.removeAllViews()
        if (viewMode(section) == "Tiles") {
            groups.chunked(2).forEach { pair ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                pair.forEach { group ->
                    val tile = box(10).apply { background = rounded() }
                    val art = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = rounded(Color.rgb(55, 59, 63), 10) }
                    tile.addView(art, LinearLayout.LayoutParams(-1, dp(112)))
                    loadArtwork(art, group.artwork.takeIf { it.isNotBlank() }?.let { if (it.startsWith('/')) accountServer + it else it })
                    tile.addView(text(group.title, 16f))
                    tile.addView(text(group.subtitle, 13f, secondary))
                    tile.setOnClickListener { open(group) }
                    action("▶ Play", tile) { playGroup(group) }
                    row.addView(tile, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6); bottomMargin = dp(8) })
                }
                target.addView(row)
            }
        } else {
            groups.forEach { group ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                row.background = rounded(); row.setPadding(dp(8), dp(4), dp(4), dp(4))
                val art = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = rounded(Color.rgb(55, 59, 63), 8) }
                row.addView(art, LinearLayout.LayoutParams(dp(48), dp(48)))
                loadArtwork(art, group.artwork.takeIf { it.isNotBlank() }?.let { if (it.startsWith('/')) accountServer + it else it })
                val descriptions = box(0).apply { setPadding(dp(10), 0, 0, 0) }
                descriptions.addView(text(group.title, 15f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, 0, 0, 0) })
                if (viewMode(section) == "Details") descriptions.addView(text(group.detail, 12f, secondary).apply { maxLines = 2; setPadding(0, 0, 0, 0) })
                row.addView(descriptions, LinearLayout.LayoutParams(0, -2, 1f)); descriptions.setOnClickListener { open(group) }; art.setOnClickListener { open(group) }
                row.addView(iconButton("▶", "Play ${group.title}") { playGroup(group) }.apply { textSize = 20f; setTextColor(mint) }, LinearLayout.LayoutParams(dp(44), dp(50)))
                target.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(5) })
            }
        }
    }
    private fun browseGroups(section: String) {
        val artists = section == "artists"
        val pageJob = SupervisorJob(scope.coroutineContext[Job])
        screenJob = pageJob
        val pageScope = CoroutineScope(Dispatchers.Main.immediate + pageJob)
        val state = letterLibraryStates.getOrPut(section) { LetterLibraryState() }
        label(when (section) { "artists" -> "Browse artists by name."; "songs" -> "Browse songs by title."; else -> "Browse albums by title." })
        val query = input(when (section) { "artists" -> "Find an artist"; "songs" -> "Search your library"; else -> "Find an album" }, state.query)
        val open: (BrowseGroup) -> Unit = { if (artists) showArtist(it.id) else showAlbum(it.id, it.title, it.subtitle) }
        val playSelected: (BrowseGroup) -> Unit = {
            if (artists) playGroup("library/tracks?artist=${Api.encode(it.id)}") else playGroup("library/tracks?album_id=${Api.encode(it.id)}")
        }
        if (section == "songs") action("▶ Play all songs", content) { playGroup("library/tracks?q=${Api.encode(query.text.toString().trim())}") }
        lateinit var browser: LetterLibraryView
        action("A–Z · Jump to letter", content) { browser.search(query.text.toString().trim()); browser.chooseLetter() }
        viewPicker(section, content) { browser.changeView() }
        val header = content
        header.setPadding(0, dp(8), 0, dp(12))
        (header.parent as? ViewGroup)?.removeView(header)
        browser = LetterLibraryView(this, header, state, pageScope, api, section, { viewMode(section) }, { value ->
            if (section == "songs") {
                val track = Track.from(value)
                BrowseGroup(track.id, track.title, track.artist, track.album, track.artwork, track)
            } else if (artists) {
                check(value.has("album_count")) { "Update the Rust API to enable artist albums" }
                artistSummaries[value.optString("id")] = value.optInt("album_count") to value.optInt("track_count")
                BrowseGroup(value.optString("id"), value.optString("name"), "${value.optInt("album_count")} albums · ${value.optInt("track_count")} songs", "${value.optInt("album_count")} albums · ${value.optInt("track_count")} songs", value.optString("thumbnail_url"))
            } else BrowseGroup(value.optString("id"), value.optString("title"), value.optString("artist"), "${value.optString("artist")} · ${value.optInt("track_count")} songs", value.optString("thumbnail_url"))
        }, { target, entries ->
            if (section == "songs") renderTracks(target, entries.mapNotNull { it.track }, section)
            else groupRows(target, entries, section, open, playSelected)
        })
        root.removeViewAt(1)
        root.addView(browser, 1, LinearLayout.LayoutParams(-1, 0, 1f))
        debounce(query) { browser.search(query.text.toString().trim()) }
    }
    private fun albums() = browseGroups("albums")
    private fun artists() = browseGroups("artists")
    private fun renderTracks(target: LinearLayout, tracks: List<Track>, section: String, numbered: Boolean = false) {
        target.removeAllViews()
        if (tracks.isEmpty()) { label("No songs found", target); return }
        val mode = viewMode(section)
        if (mode == "Tiles") {
            tracks.chunked(2).forEach { pair ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                pair.forEach { track ->
                    val tile = box(10).apply { background = rounded() }
                    val art = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = rounded(Color.rgb(55, 59, 63), 10) }
                    tile.addView(art, LinearLayout.LayoutParams(-1, dp(112)))
                    loadArtwork(art, track.artwork.takeIf { it.isNotBlank() }?.let { if (it.startsWith('/')) accountServer + it else it })
                    tile.addView(text(track.title, 16f))
                    tile.addView(text(listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · "), 12f, secondary))
                    if (track.incorrectMatch) tile.addView(text("Incorrect recording flagged", 12f, mint))
                    tile.setOnClickListener { play(listOf(track), 0) }
                    action("▶ Play", tile) { play(listOf(track), 0) }
                    action("Track options", tile) { trackMenu(track) }
                    row.addView(tile, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6); bottomMargin = dp(8) })
                }
                target.addView(row)
            }
        } else {
            tracks.forEachIndexed { index, track ->
                if (mode == "Details") {
                    val number = if (numbered) "${track.trackNumber ?: index + 1}. " else ""
                    val duration = if (track.duration > 0) " · ${track.duration / 60}:${(track.duration % 60).toString().padStart(2, '0')}" else ""
                    val subtitle = listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · ") + duration
                    trackRow(target, track, "$number${track.title}", subtitle, details = true) { play(listOf(track), 0) }
                } else {
                    val number = if (numbered) "${track.trackNumber ?: index + 1}. " else ""
                    trackRow(target, track, "$number${track.title}", track.artist) { play(listOf(track), 0) }
                }
            }
        }
    }
    private fun showArtist(name: String) {
        screenJob?.cancel()
        val pageJob = SupervisorJob(scope.coroutineContext[Job])
        screenJob = pageJob
        val pageScope = CoroutineScope(Dispatchers.Main.immediate + pageJob)
        backAction = { home() }; frame(name, detail = true)
        val summary = artistSummaries[name]
        label(if (summary == null) "Library artist" else "${summary.first} albums · ${summary.second} songs")
        action("▶ Play all songs") { playGroup("library/tracks?artist=${Api.encode(name)}") }

        label("Albums")
        val filter = input("Find an album by this artist", artistAlbumFilters[name].orEmpty())
        val albumRows = box(0)
        val albumPaging = box(0)
        var albumOffset = artistAlbumOffsets[name] ?: 0
        var currentAlbums = listOf<BrowseGroup>()
        var albumJob: Job? = null
        fun drawAlbums() {
            groupRows(albumRows, currentAlbums, "albums", { showAlbum(it.id, it.title, name, name) },
                { playGroup("library/tracks?album_id=${Api.encode(it.id)}") })
            if (currentAlbums.isEmpty()) label("No albums found on this page", albumRows)
        }
        fun loadAlbums() {
            albumJob?.cancel()
            val term = filter.text.toString().trim()
            artistAlbumFilters[name] = term
            artistAlbumOffsets[name] = albumOffset
            albumRows.removeAllViews(); label("Loading albums…", albumRows)
            albumPaging.removeAllViews()
            albumJob = pageScope.launch { try {
                val values = api.array("library/albums?artist=${Api.encode(name)}&q=${Api.encode(term)}&limit=40&offset=$albumOffset").objects()
                currentAlbums = values.map { BrowseGroup(it.optString("id"), it.optString("title"), "${it.optInt("track_count")} songs", "${it.optString("artist")} · ${it.optInt("track_count")} songs", it.optString("thumbnail_url")) }
                drawAlbums()
                if (albumOffset > 0) action("Previous albums", albumPaging) { albumOffset = (albumOffset - 40).coerceAtLeast(0); loadAlbums() }
                if (values.size == 40) action("Next albums", albumPaging) { albumOffset += 40; loadAlbums() }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { albumRows.removeAllViews(); label(e.message ?: "Could not load albums", albumRows) } }
        }
        debounce(filter) { albumOffset = 0; loadAlbums() }
        viewPicker("albums", content) { drawAlbums() }
        content.addView(albumRows); content.addView(albumPaging)

        label("Songs")
        val songRows = box(0)
        val songPaging = box(0)
        var songOffset = artistSongOffsets[name] ?: 0
        var currentSongs = listOf<Track>()
        var songJob: Job? = null
        fun loadSongs() {
            songJob?.cancel()
            artistSongOffsets[name] = songOffset
            songRows.removeAllViews(); label("Loading songs…", songRows)
            songPaging.removeAllViews()
            songJob = pageScope.launch { try {
                val songs = api.array("library/tracks?artist=${Api.encode(name)}&limit=50&offset=$songOffset").objects().map(Track::from)
                currentSongs = songs
                renderTracks(songRows, songs, "songs")
                if (songOffset > 0) action("Previous songs", songPaging) { songOffset = (songOffset - 50).coerceAtLeast(0); loadSongs() }
                if (songs.size == 50) action("Next songs", songPaging) { songOffset += 50; loadSongs() }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { songRows.removeAllViews(); label(e.message ?: "Could not load songs", songRows) } }
        }
        viewPicker("songs", content) { renderTracks(songRows, currentSongs, "songs") }
        content.addView(songRows); content.addView(songPaging)
        loadAlbums(); loadSongs()
    }
    private fun showAlbum(id: String, title: String, artist: String, fromArtist: String? = null) {
        screenJob?.cancel()
        val pageJob = SupervisorJob(scope.coroutineContext[Job])
        screenJob = pageJob
        val pageScope = CoroutineScope(Dispatchers.Main.immediate + pageJob)
        backAction = { if (fromArtist != null) showArtist(fromArtist) else home() }; frame(title, detail = true)
        label(artist)
        action("▶ Play album") { playGroup("library/tracks?album_id=${Api.encode(id)}") }
        val warning = box(0); content.addView(warning)
        label("Tracklist")
        val list = box(0)
        val paging = box(0)
        var offset = 0
        var tracks = listOf<Track>()
        var trackJob: Job? = null
        fun draw() {
            list.removeAllViews()
            val discs = tracks.map { it.discNumber ?: 1 }.distinct().sorted()
            for (disc in discs) {
                if (discs.size > 1) label("Disc $disc", list)
                val songs = box(0)
                renderTracks(songs, tracks.filter { (it.discNumber ?: 1) == disc }, "songs", numbered = true)
                list.addView(songs)
            }
            if (tracks.isEmpty()) label("No songs found on this page", list)
        }
        fun load() {
            trackJob?.cancel()
            list.removeAllViews(); label("Loading tracklist…", list)
            paging.removeAllViews()
            trackJob = pageScope.launch { try {
                tracks = api.array("library/tracks?album_id=${Api.encode(id)}&limit=50&offset=$offset").objects().map(Track::from)
                warning.removeAllViews()
                if (tracks.any { it.trackNumber == null }) label("Sync Jellyfin again in Settings to load album track order.", warning)
                draw()
                if (offset > 0) action("Previous tracks", paging) { offset = (offset - 50).coerceAtLeast(0); load() }
                if (tracks.size == 50) action("Next tracks", paging) { offset += 50; load() }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { list.removeAllViews(); label(e.message ?: "Could not load tracklist", list) } }
        }
        viewPicker("songs", content) { draw() }
        content.addView(list); content.addView(paging)
        load()
    }
    private fun showTracks(title: String, path: String, playlistId: Long? = null, onBack: () -> Unit = { home() }) {
        screenJob?.cancel(); backAction = onBack; frame(title)
        if (playlistId != null) playlistRefresh = playlistId to { showTracks(title, path, playlistId, onBack) }
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isBaselineAligned = false
        }
        val back = imageButton(R.drawable.ic_back, "Back") { navigateBack() }.apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        toolbar.addView(back, LinearLayout.LayoutParams(dp(56), dp(56)))
        val playbackActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; isBaselineAligned = false
        }
        toolbar.addView(playbackActions, LinearLayout.LayoutParams(0, dp(56), 1f))
        // Equal side slots keep playback centered, including for empty or read-only playlists.
        val overflowSlot = FrameLayout(this)
        toolbar.addView(overflowSlot, LinearLayout.LayoutParams(dp(56), dp(56)))
        content.addView(toolbar, LinearLayout.LayoutParams(-1, dp(56)).apply { bottomMargin = dp(12) })
        screenJob = accountScope.launch { try {
            val playlist = if (playlistId != null) api.obj(path) else null
            if (playlist != null) titleView.text = playlist.optString("name", title)
            if (playlist?.optString("source_type") == "spotify") {
                val summary = playlist.optJSONObject("match_summary")
                label("Spotify import · ${playlist.optInt("track_count")} tracks · ${summary?.optInt("matched") ?: 0} matched · ${summary?.optInt("unmatched") ?: 0} unmatched")
                label("Compare this count with the original Spotify playlist; its public view may omit songs. Use a track's options to choose or correct its recording.")
            }
            val tracks = if (playlist == null) api.array(path).objects().map(Track::from)
                else playlist.getJSONArray("tracks").objects().map { row ->
                    val track = Track.from(row)
                    track.copy(playlistId = playlistId ?: 0,
                        canManagePlaylist = playlist.optBoolean("can_manage", playlist.optBoolean("is_owner")),
                        blocked = if (row.isNull("video_id")) "No playable match" else track.blocked)
                }
            val playable = tracks.filter { it.blocked.isEmpty() }
            if (playable.isNotEmpty()) {
                val playAll = pill("Play all", R.drawable.ic_play) { play(playable, 0, ordered = true, contextName = title) }.apply {
                    includeFontPadding = false
                    setPadding(dp(12), 0, dp(12), 0)
                }
                playbackActions.addView(playAll, LinearLayout.LayoutParams(-2, dp(48)))
                playbackActions.addView(imageButton(R.drawable.ic_shuffle, "Shuffle playlist") {
                    play(playable.shuffled(), 0, ordered = true, contextName = title)
                }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) })
            }
            if (playlist != null && playlist.optBoolean("can_manage", playlist.optBoolean("is_owner"))) {
                val family = playlist.optString("visibility") == "household"
                val more = imageButton(R.drawable.ic_more, "Playlist options") {}.apply {
                    setPadding(dp(16), dp(16), dp(16), dp(16))
                }
                overflowSlot.addView(more, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.END or Gravity.CENTER_VERTICAL))
                more.setOnClickListener {
                    PopupMenu(this@MainActivity, more).apply {
                        if (tracks.size > 1) menu.add("Reorder tracks").setOnMenuItemClickListener {
                            showPlaylistOrder(this@MainActivity, scope, tracks) { order ->
                                api.call("$path/tracks/reorder", "POST", JSONObject().put("track_ids", JSONArray(order)))
                                refreshPlaylist(playlist.getLong("id"))
                            }
                            true
                        }
                        menu.add(if (family) "Move to personal playlists" else "Move to family playlists").setOnMenuItemClickListener {
                            AlertDialog.Builder(this@MainActivity).setTitle("Move playlist?")
                                .setMessage(if (family) "This will become your personal playlist." else "Everyone in your family will be able to see this playlist.")
                                .setPositiveButton("Move") { _, _ -> launchWork {
                                    api.call(path, "PATCH", JSONObject().put("visibility", if (family) "private" else "household"))
                                    refreshPlaylist(playlist.getLong("id"))
                                } }.setNegativeButton("Cancel", null).show()
                            true
                        }
                        menu.add("Delete playlist").setOnMenuItemClickListener {
                            AlertDialog.Builder(this@MainActivity).setTitle("Delete playlist?").setMessage(title)
                                .setPositiveButton("Delete") { _, _ -> launchWork { api.call(path, "DELETE"); if (playlistRefresh?.first == playlistId) onBack() } }
                                .setNegativeButton("Cancel", null).show()
                            true
                        }
                        show()
                    }
                }
            }
            val list = box(0)
            viewPicker("songs", content) { renderTracks(list, tracks, "songs") }
            content.addView(list); renderTracks(list, tracks, "songs")
        } catch (e: CancellationException) { throw e } catch (e: Exception) { showError(e) } }
    }
    private fun importSpotify(initialLink: String = "") {
        val form = box()
        label("Import a snapshot of a public Spotify playlist. Songs match your Jellyfin library first; uncertain matches stay visible for review.", form)
        val link = input("Spotify playlist link", initialLink, target = form)
        val name = input("Playlist name (optional)", target = form)
        val family = Switch(this).apply { text = "Family playlist"; setTextColor(Color.WHITE) }
        val youtube = Switch(this).apply { text = "Match missing songs on YouTube"; isChecked = true; setTextColor(Color.WHITE) }
        form.addView(family); form.addView(youtube)
        label("Spotify's public view may omit tracks in long playlists. Compare the imported count with the original.", form)
        val dialog = AlertDialog.Builder(this).setTitle("Import Spotify playlist")
            .setView(ScrollView(this).apply { addView(form) }).setPositiveButton("Import", null).setNegativeButton("Cancel", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val url = SpotifyLinks.fromSharedText(link.text.toString())
                if (url == null) { link.error = "Enter a Spotify playlist link"; return@setOnClickListener }
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                accountScope.launch { try {
                    val body = JSONObject().put("provider", "spotify").put("url", url).put("name", name.text.toString().trim())
                        .put("visibility", if (family.isChecked) "household" else "private").put("youtube_fallback", youtube.isChecked)
                    val job = api.obj("imports", "POST", body)
                    dialog.dismiss(); tab = "Playlists"; showImport(job.getLong("id"))
                } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true; showError(e)
                } }
            }
        }
        dialog.show()
    }
    private fun showImport(jobId: Long, onBack: () -> Unit = { tab = "Playlists"; home() }) {
        screenJob?.cancel(); backAction = onBack; frame("Playlist import", detail = true)
        val status = text("Checking import…"); content.addView(status)
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true }
        content.addView(bar)
        label("You can leave this screen. The server continues importing; return through Import history.")
        val result = box(0); content.addView(result)
        screenJob = accountScope.launch { try {
            while (true) {
                val job = api.obj("imports/$jobId")
                status.text = job.optString("message", "Importing…")
                val total = job.optInt("progress_total")
                bar.isIndeterminate = total <= 0; bar.max = total.coerceAtLeast(1); bar.progress = job.optInt("progress_done")
                when (job.optString("status")) {
                    "completed" -> {
                        bar.visibility = View.GONE
                        action("Open imported playlist", result) {
                            val pid = job.getLong("result_playlist_id")
                            showTracks(job.optString("requested_name").ifBlank { "Imported playlist" }, "playlists/$pid", pid) { showImport(jobId, onBack) }
                        }
                        return@launch
                    }
                    "failed", "cancelled" -> {
                        bar.visibility = View.GONE; status.text = job.optString("error").takeUnless { it == "null" || it.isBlank() } ?: "Import could not finish"
                        action("Try another link", result) { importSpotify(job.optString("source_url")) }
                        return@launch
                    }
                }
                delay(1000)
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            bar.visibility = View.GONE; status.text = e.message ?: "Could not check import"
            action("Retry", result) { showImport(jobId, onBack) }
        } }
    }
    private fun importHistory() {
        screenJob?.cancel(); backAction = { home() }; frame("Import history", detail = true)
        screenJob = accountScope.launch { try {
            val jobs = api.array("imports").objects()
            if (jobs.isEmpty()) label("No playlist imports yet")
            for (job in jobs) action("${job.optString("requested_name").takeUnless { it == "null" || it.isBlank() } ?: "Spotify playlist"} · ${job.optString("status")}") {
                showImport(job.getLong("id")) { importHistory() }
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { showError(e) } }
    }
    private fun flagPlaylistMatch(track: Track) = launchWork {
        val flagged = Track.from(api.obj("${track.matchPath}/incorrect-match", "POST",
            JSONObject().put("expected_video_id", track.id))).copy(canManagePlaylist = true)
        refreshPlaylist(track.playlistId)
        AlertDialog.Builder(this).setTitle("Recording flagged")
            .setMessage("Find another recording for “${flagged.title}”?")
            .setPositiveButton("Find alternatives") { _, _ -> findPlaylistMatch(flagged) }
            .setNegativeButton("Later", null).show()
    }

    private fun findPlaylistMatch(track: Track) {
        val defaultQuery = listOf(track.sourceArtist.ifBlank { track.artist }, track.sourceTitle.ifBlank { track.title })
            .map(String::trim).filter(String::isNotEmpty).joinToString(" ")
        val form = box()
        val query = input("Artist and song", defaultQuery, target = form).apply {
            setSingleLine(true)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        val results = box(0)
        val scroll = ScrollView(this).apply { addView(results) }
        val dialog = AlertDialog.Builder(this).setTitle(if (track.hasRecording) "Replace recording" else "Choose a recording")
            .setView(form).setNegativeButton("Close", null).create()
        var search: Job? = null
        fun load() {
            search?.cancel(); results.removeAllViews(); label("Searching…", results)
            scroll.scrollTo(0, 0)
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(query.windowToken, 0)
            search = accountScope.launch { try {
                val term = query.text.toString().trim()
                val suffix = if (term.isBlank() || term == defaultQuery) "" else "?q=${Api.encode(term)}"
                val response = api.obj("${track.matchPath}/alternatives$suffix")
                val candidates = response.getJSONArray("tracks").objects().map(Track::from)
                results.removeAllViews()
                if (!response.isNull("youtube_error")) label("YouTube search unavailable. You can try again.", results)
                if (candidates.isEmpty()) label("No alternatives found. Try changing the search.", results)
                for (candidate in candidates) {
                    val provider = if (candidate.id.startsWith("jf_")) "Jellyfin" else "YouTube"
                    val title = candidate.sourceTitle.ifBlank { candidate.title }
                    val detail = listOf(provider, candidate.artist, candidate.album,
                        candidate.duration.takeIf { it > 0 }?.let { formatTime(it * 1000) }.orEmpty())
                        .filter(String::isNotBlank).joinToString(" · ")
                    val choose = View.OnClickListener {
                        AlertDialog.Builder(this@MainActivity).setTitle("Use this recording?").setMessage("$title\n$detail")
                            .setPositiveButton("Use recording") { _, _ -> launchWork {
                                replacePlaylistMatch(track, candidate)
                                dialog.dismiss()
                            } }.setNegativeButton("Cancel", null).show()
                    }
                    val row = LinearLayout(this@MainActivity).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(12), dp(8), dp(12), dp(8))
                        background = rounded()
                        minimumHeight = dp(64)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        setOnClickListener(choose)
                    }
                    val artwork = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
                    row.addView(artwork, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) })
                    loadArtwork(artwork, candidate.artwork.takeIf(String::isNotBlank)
                        ?.let { if (it.startsWith('/')) accountServer + it else it })
                    val copy = text("$title\n$detail", 16f).apply {
                        setPadding(0, 0, 0, 0)
                        if (detail.isNotEmpty()) {
                            text = android.text.SpannableString(text).apply {
                                setSpan(android.text.style.ForegroundColorSpan(secondary), title.length + 1, length, 0)
                                setSpan(android.text.style.RelativeSizeSpan(0.82f), title.length + 1, length, 0)
                            }
                        }
                        isFocusable = true
                        setOnClickListener(choose)
                    }
                    row.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
                    results.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { results.removeAllViews(); label(e.message ?: "Search failed", results) } }
        }
        action("Search recordings", form) { load() }
        query.setOnEditorActionListener { _, action, _ ->
            if (action == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) { load(); true } else false
        }
        form.addView(scroll, LinearLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.48).toInt()))
        authDialog?.dismiss()
        authDialog = dialog
        dialog.setOnDismissListener { search?.cancel(); if (authDialog === dialog) authDialog = null }
        dialog.show()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        load()
    }

    private fun trimPlaylistTrack(track: Track) {
        val form = box().apply { isFocusableInTouchMode = true }
        val scroll = ScrollView(this).apply { addView(form) }
        form.requestFocus()
        val dialog = showAuthDialog(AlertDialog.Builder(this)
            .setTitle("Trim recording").setView(scroll).setNegativeButton("Close", null))
        // AlertDialog sees no text editors when it first shows the loading state.
        dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        var request: Job? = null
        var preview: TrimPreviewPlayer? = null
        dialog.setOnDismissListener {
            request?.cancel()
            preview?.release()
            if (trimPreview === preview?.player) trimPreview = null
            if (authDialog === dialog) authDialog = null
        }

        fun load(action: String, body: JSONObject, onDone: (JSONObject) -> Unit, onError: (String) -> Unit) {
            request = accountScope.launch {
                try {
                    onDone(api.obj("${track.matchPath}/trim/$action", "POST", body.put("expected_video_id", track.id)))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onError(e.message ?: "Could not update the recording")
                }
            }
        }

        fun showEditor(editor: JSONObject, feedback: String = "") {
            form.removeAllViews()
            label(track.title, form)
            label("The trim applies everywhere this recording plays. You can preview or restore the original here.", form)
            val duration = editor.getInt("duration_cs")
            val trim = editor.optJSONObject("trim")
            label("Keep audio between these times (${trimSeconds(duration)} s original)", form)
            fun field(name: String, value: Int): Pair<EditText, SeekBar> {
                label("$name time (seconds)", form)
                val controls = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                val slider = SeekBar(this).apply { max = duration; progress = value; contentDescription = "$name time slider" }
                controls.addView(slider, LinearLayout.LayoutParams(0, dp(48), 1f))
                val number = EditText(this).apply {
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                    setSingleLine(true)
                    setSelectAllOnFocus(true)
                    contentDescription = "$name time in seconds"
                    setText(trimSeconds(value))
                }
                controls.addView(number, LinearLayout.LayoutParams(dp(100), -2))
                form.addView(controls)
                return number to slider
            }
            val (start, startSlider) = field("Start", trim?.getInt("start_cs") ?: 0)
            val (end, endSlider) = field("End", trim?.getInt("end_cs") ?: duration)
            val status = text(feedback, 14f, secondary)
            form.addView(status)

            val originalUrl = editor.getString("original_audio_url")
            preview?.release()
            val miniPlayer = TrimPreviewPlayer(this, beforePlay = { controller?.pause() })
            preview = miniPlayer
            trimPreview = miniPlayer.player
            val playOriginal = action("Play original", form) {
                miniPlayer.play("Original recording", accountServer + originalUrl)
            }
            val playSelection = action("Preview selection", form) {
                val from = trimCentiseconds(start.text.toString())
                val finish = trimCentiseconds(end.text.toString())
                if (from != null && finish != null && from in 0 until finish && finish <= duration) {
                    miniPlayer.play("Selected range", accountServer + originalUrl, from * 10L, finish * 10L)
                }
            }
            val playSaved = editor.optString("trim_audio_url").takeUnless { it.isBlank() || it == "null" }?.let { url ->
                action("Play saved trim", form) { miniPlayer.play("Saved trim", accountServer + url) }
            }
            form.addView(miniPlayer)

            val save = action("Save trim", form) {}
            val reset = if (trim != null) action("Restore original", form) {} else null
            var saving = false
            fun sync() {
                val from = trimCentiseconds(start.text.toString())
                val until = trimCentiseconds(end.text.toString())
                miniPlayer.updateSelection(from?.times(10L), until?.times(10L))
                if (from != null) startSlider.progress = from.coerceIn(0, duration)
                if (until != null) endSlider.progress = until.coerceIn(0, duration)
                val valid = from != null && until != null && from >= 0 && from < until && until <= duration
                val dirty = from != (trim?.getInt("start_cs") ?: 0) || until != (trim?.getInt("end_cs") ?: duration)
                playSelection.isEnabled = valid && !saving
                save.isEnabled = valid && dirty && !saving
                if (!saving && feedback.isEmpty()) status.text = if (valid) "" else "Enter a start before the end, using up to two decimal places."
            }
            fun bind(number: EditText, slider: SeekBar, bound: (Int) -> Int) {
                number.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { sync() }
                    override fun afterTextChanged(s: Editable?) {}
                })
                number.setOnFocusChangeListener { _, focused ->
                    if (!focused) trimCentiseconds(number.text.toString())?.let { number.setText(trimSeconds(it)) }
                }
                slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                        if (fromUser) number.setText(trimSeconds(bound(progress)))
                    }
                    override fun onStartTrackingTouch(bar: SeekBar) {}
                    override fun onStopTrackingTouch(bar: SeekBar) {}
                })
            }
            bind(start, startSlider) { it.coerceAtMost(((trimCentiseconds(end.text.toString()) ?: duration) - 1).coerceIn(0, duration)) }
            bind(end, endSlider) { it.coerceAtLeast(((trimCentiseconds(start.text.toString()) ?: 0).coerceIn(0, duration - 1)) + 1) }

            fun submit(action: String) {
                miniPlayer.stop()
                saving = true
                val buttons = listOf(start, end, startSlider, endSlider, playOriginal, playSelection, playSaved, save, reset)
                buttons.forEach { it?.isEnabled = false }
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
                dialog.setCancelable(false)
                status.text = "Applying…"
                val body = JSONObject().put("expected_revision", trim?.optString("revision") ?: JSONObject.NULL)
                if (action == "save") {
                    body.put("start_cs", trimCentiseconds(start.text.toString()))
                    body.put("end_cs", trimCentiseconds(end.text.toString()))
                }
                fun unlock() {
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                    dialog.setCancelable(true)
                }
                load(action, body, {
                    unlock()
                    showEditor(it, if (action == "save") "Trim saved as the default." else "Original restored as the default.")
                }, { error ->
                    unlock()
                    saving = false
                    buttons.forEach { it?.isEnabled = true }
                    sync()
                    status.text = error
                })
            }
            save.setOnClickListener { submit("save") }
            reset?.setOnClickListener { submit("reset") }
            sync()
        }

        fun prepare() {
            form.removeAllViews()
            label("Preparing the original recording…", form)
            load("prepare", JSONObject(), { showEditor(it) }, {
                form.removeAllViews()
                label(it, form)
                action("Retry", form) { prepare() }
            })
        }
        prepare()
    }

    private fun trimSeconds(cs: Int) = String.format(java.util.Locale.US, "%.2f", cs / 100.0)
    private fun trimCentiseconds(value: String): Int? {
        val normalized = value.replace(',', '.')
        if (!TRIM_SECONDS.matches(normalized)) return null
        val seconds = normalized.toDoubleOrNull() ?: return null
        if (seconds * 100 > Int.MAX_VALUE) return null
        return kotlin.math.round(seconds * 100).toInt()
    }

    private suspend fun replacePlaylistMatch(track: Track, candidate: Track) {
        val body = candidate.json().put("expected_video_id", if (track.hasRecording) track.id else JSONObject.NULL)
        val saved = Track.from(api.obj(track.matchPath, "PATCH", body)).copy(
            canManagePlaylist = true, album = candidate.album, albumId = candidate.albumId,
            uploader = candidate.uploader, channelId = candidate.channelId
        )
        if (track.hasRecording) controller?.sendCustomCommand(
            SessionCommand(PlaybackService.REPLACE_PLAYLIST_RECORDING, Bundle.EMPTY),
            Bundle().apply {
                putLong("playlist_id", track.playlistId)
                putLong("playlist_track_id", track.playlistTrackId)
                putString("previous_id", track.id)
                putBundle("replacement", item(saved).toBundleIncludeLocalConfiguration())
            }
        )
        refreshPlaylist(track.playlistId)
        Toast.makeText(this, "Recording saved", Toast.LENGTH_SHORT).show()
    }
    private fun playlists() {
        action("Import Spotify playlist") { importSpotify() }
        action("Import history") { importHistory() }
        action("Liked tracks") { showTracks("Liked tracks", "likes") }
        action("Recently played") { showTracks("Recently played", "history?limit=100") }
        action("Create playlist") {
            val form = box(); val name = input("Playlist name", target = form)
            val family = Switch(this).apply { text = "Family playlist"; setTextColor(Color.WHITE) }
            form.addView(family)
            AlertDialog.Builder(this).setTitle("New playlist").setView(form).setPositiveButton("Create") { _, _ -> launchWork {
                api.call("playlists", "POST", JSONObject().put("name", name.text.toString()).put("visibility", if (family.isChecked) "household" else "private")); home()
            } }.setNegativeButton("Cancel", null).show()
        }
        screenJob = accountScope.launch { try {
            for (p in api.array("playlists").objects()) action("${p.optString("name")} · ${p.optInt("track_count")} tracks") { showTracks(p.getString("name"), "playlists/${p.getLong("id")}", p.getLong("id")) }
            label("Household playlists")
            for (p in api.array("playlists?scope=household").objects()) action(p.optString("name")) { showTracks(p.getString("name"), "playlists/${p.getLong("id")}", p.getLong("id")) }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { showError(e) } }
    }
    private fun addToPlaybackQueue(track: Track, next: Boolean) {
        if (FamilyListeningSession.state.value.guest) {
            sessionControl("add", JSONObject().put("track", track.sessionJson()).put("next", next))
        } else controller?.let { PlaybackQueue.add(it, item(track), next) }
    }

    private fun sessionAction(action: String, id: String = "", command: JSONObject? = null) {
        val player = controller ?: run { showError(Exception("Player is connecting; try again")); return }
        player.sendCustomCommand(SessionCommand(PlaybackService.FAMILY_SESSION, Bundle.EMPTY), Bundle().apply {
            putString("action", action)
            putString("id", id)
            command?.let { putString("command", it.toString()) }
        })
    }

    private fun sessionControl(action: String, command: JSONObject = JSONObject()) {
        sessionAction("control", command = command.put("action", action))
    }

    private fun openListeningSessions() {
        if (tab == "Sessions") return
        tab = "Sessions"
        home()
    }

    private fun listeningSessionsContent() {
        if (user.isNull("household_id")) {
            label("Join a household to use listening sessions.")
            return
        }
        val panel = content
        screenJob = accountScope.launch {
            var rendered = ""
            var list = JSONArray()
            var listError = ""
            var lastRefresh = 0L
            while (isActive) {
                val shared = FamilyListeningSession.state.value
                val playback = shared.playback
                val now = SystemClock.elapsedRealtime()
                if (!shared.active && now - lastRefresh >= 4000) {
                    lastRefresh = now
                    try {
                        list = api.array("listening-sessions")
                        listError = ""
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { listError = e.message.orEmpty() }
                }
                val key = listOf(shared.id, shared.hosting, shared.listening, shared.error, shared.audioError, shared.busy,
                    shared.info.optString("members"), playback.optString("current"), playback.optString("upcoming"),
                    playback.optBoolean("playing"), playback.optBoolean("loading"), playback.optString("error"),
                    list.toString(), listError).toString()
                if (rendered != key) {
                    rendered = key
                    panel.removeAllViews()
                    if (shared.error.isNotBlank()) label(shared.error, panel)
                    if (shared.active) {
                        label(if (shared.hosting) "Your session" else "${shared.info.optString("host_name")}’s session", panel)
                        val members = shared.info.optJSONArray("members") ?: JSONArray()
                        label(if (members.length() == 0) "Waiting for family members to join." else
                            "Joined: " + (0 until members.length()).joinToString(", ") { members.getString(it) }, panel)
                        if (shared.guest) action(if (shared.listening) "Mute this device" else "Listen here", panel) { sessionAction("listen") }
                        if (shared.audioError.isNotBlank()) label(shared.audioError, panel)
                        action(if (shared.hosting) "End session" else "Leave session", panel) { sessionAction("leave") }.isEnabled = !shared.busy
                        label("Now playing", panel)
                        val current = playback.optJSONObject("current")
                        if (current == null) label("Choose a track or playlist to start playing.", panel)
                        else {
                            panel.addView(text(current.optString("title"), 20f))
                            label(current.optString("artist").takeUnless { it == "null" }.orEmpty(), panel)
                            if (playback.optBoolean("loading")) label("Buffering on the host…", panel)
                            if (!playback.isNull("error")) label(playback.optString("error"), panel)
                            val row = LinearLayout(this@MainActivity).apply { gravity = Gravity.CENTER }
                            row.addView(imageButton(R.drawable.ic_previous, "Previous track") { sessionControl("previous") }, LinearLayout.LayoutParams(dp(64), dp(56)))
                            row.addView(imageButton(if (playback.optBoolean("playing")) R.drawable.ic_pause else R.drawable.ic_play, "Play or pause") { sessionControl("toggle") }, LinearLayout.LayoutParams(dp(64), dp(56)))
                            row.addView(imageButton(R.drawable.ic_next, "Next track") { sessionControl("next") }, LinearLayout.LayoutParams(dp(64), dp(56)))
                            panel.addView(row)
                            val seekRow = LinearLayout(this@MainActivity)
                            val back = Button(this@MainActivity).apply {
                                text = "−10s"
                                setOnClickListener {
                                    val position = FamilyListeningSession.state.value.targetPositionMs / 1000.0
                                    sessionControl("seek", JSONObject().put("seconds", (position - 10).coerceAtLeast(0.0)))
                                }
                            }
                            val forward = Button(this@MainActivity).apply {
                                text = "+10s"
                                setOnClickListener {
                                    val currentState = FamilyListeningSession.state.value
                                    val position = currentState.targetPositionMs / 1000.0
                                    val duration = currentState.playback.optDouble("duration_sec", 0.0)
                                    sessionControl("seek", JSONObject().put("seconds", (position + 10).coerceAtMost(if (duration > 0) duration else position + 10)))
                                }
                            }
                            seekRow.addView(back, LinearLayout.LayoutParams(0, dp(48), 1f))
                            seekRow.addView(forward, LinearLayout.LayoutParams(0, dp(48), 1f))
                            panel.addView(seekRow)
                            action("Shuffle", panel) { sessionControl("shuffle") }
                            action("Change repeat mode", panel) { sessionControl("repeat") }
                        }
                        val upcoming = playback.optJSONArray("upcoming") ?: JSONArray()
                        if (upcoming.length() > 0) label("Up next", panel)
                        for (i in 0 until upcoming.length()) {
                            val track = Track.from(upcoming.getJSONObject(i))
                            action(track.title + if (track.artist.isNotBlank()) " · " + track.artist else "", panel) {
                                sessionControl("play_at", JSONObject().put("index", i).put("video_id", track.id))
                            }
                        }
                    } else {
                        label("Start a session or join a family member. Everyone who joins can choose tracks and playlists.", panel)
                        if (listError.isNotBlank()) label(listError, panel)
                        val own = (0 until list.length()).any { list.getJSONObject(it).optString("host_id") == activeAccount?.userId }
                        action("Start a session", panel) { sessionAction("start") }.isEnabled = !shared.busy && !own
                        label("Join a session", panel)
                        if (list.length() == 0) label("Nobody in your household is hosting right now.", panel)
                        for (i in 0 until list.length()) {
                            val info = list.getJSONObject(i)
                            if (info.optString("host_id") == activeAccount?.userId) label("Your session on another player", panel)
                            else action("Join ${info.optString("host_name")}’s session", panel) {
                                sessionAction("join", info.getString("id"))
                            }.isEnabled = !shared.busy
                        }
                    }
                }
                delay(500)
            }
        }
    }

    private fun settings() {
        label("Signed in as ${user.optString("display_name")} · ${activeAccount?.household.orEmpty()}")
        action("Switch account") { showAccounts() }
        action("Listening sessions") { openListeningSessions() }
        val remember = Switch(this).apply {
            text = "Keep YouTube search and results"; setTextColor(Color.WHITE)
            isChecked = searchHistory().rememberResults
            setPadding(0, dp(12), 0, dp(12))
            setOnCheckedChangeListener { _, checked -> searchHistory().rememberResults = checked }
        }
        content.addView(remember)
        label("Keep your last YouTube results when switching pages. Turn off to clear them when leaving YouTube.")
        action("Library & playback") { libraryPlaybackSettings() }
        if (permission("manage_household_members")) action("Family members") { family() }
        if (permission("set_parent_pin")) action("Parent PIN") { editParentPin() }
        if (user.optBoolean("is_root_admin")) {
            action("Volume normalization") { normalizationSettings() }
            action("Modified recordings") { cachedTrims() }
            action("Create household") { createHousehold() }
        }
        action("Sign out") {
            afterParentApproval(signingOut = true) { _, _ ->
                val account = activeAccount ?: return@afterParentApproval
                val refresh = session.credentials(account)?.refresh.orEmpty()
                resetAccountState()
                session.remove(account)
                activeAccount = null
                user = JSONObject()
                loginScreen()
                if (refresh.isNotEmpty()) scope.launch { revokeSession(account.server, refresh) }
            }
        }
    }
    private fun cachedTrims(offset: Int = 0) {
        screenJob?.cancel()
        backAction = { home() }
        frame("Modified recordings", detail = true)
        label("Saved trims and their originals are kept in the server cache.")
        screenJob = accountScope.launch {
            try {
                val result = api.obj("admin/cache/trims?offset=$offset")
                val entries = result.getJSONArray("entries").objects()
                if (entries.isEmpty()) label("No modified recordings")
                for (entry in entries) {
                    val title = entry.optString("title").takeUnless { it.isBlank() || it == "null" } ?: entry.getString("video_id")
                    val artist = entry.optString("artist").takeUnless { it.isBlank() || it == "null" }
                    val editor = entry.optString("updated_by_username").takeUnless { it.isBlank() || it == "null" }
                    content.addView(text(listOfNotNull(title, artist).joinToString(" · "), 17f))
                    val start = trimSeconds(entry.getInt("start_cs"))
                    val end = trimSeconds(entry.getInt("end_cs"))
                    val duration = trimSeconds(entry.getInt("original_duration_cs"))
                    label("$start–$end s of $duration s · ${entry.getString("video_id")}")
                    label(listOfNotNull(entry.getString("updated_at") + " UTC", editor).joinToString(" · "))
                }
                if (offset > 0) action("Previous page") { cachedTrims(offset - 25) }
                if (result.optBoolean("has_more")) action("Next page") { cachedTrims(offset + 25) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { showError(e) }
        }
    }

    private fun normalizationSettings() = launchWork {
        val settings = api.obj("admin/normalization")
        val form = box()
        val enabled = Switch(this).apply {
            text = "Normalize playback volume"; setTextColor(Color.WHITE)
            isChecked = settings.getBoolean("enabled")
        }
        form.addView(enabled)
        val target = input("Target loudness (LUFS)", target = form).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(settings.getDouble("target_lufs").toString())
        }
        val dialog = showAuthDialog(AlertDialog.Builder(this)
            .setTitle("Volume normalization")
            .setMessage("Sets a shared loudness target on this server. Loud tracks are turned down during playback.")
            .setView(form).setPositiveButton("Save", null).setNegativeButton("Cancel", null))
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        save.setOnClickListener {
            val value = target.text.toString().toDoubleOrNull()
            if (value == null || value !in -30.0..-10.0) {
                target.error = "Enter a target from −30 to −10 LUFS"
                return@setOnClickListener
            }
            save.isEnabled = false
            launchWork {
                try {
                    api.obj("admin/normalization", "PUT", JSONObject().put("enabled", enabled.isChecked).put("target_lufs", value))
                    dialog.dismiss()
                    Toast.makeText(this@MainActivity, "Volume normalization saved", Toast.LENGTH_SHORT).show()
                } finally {
                    save.isEnabled = true
                }
            }
        }
    }
    private fun editParentPin() = launchWork {
        val configured = api.obj("auth/parent-pin/status").optBoolean("has_pin")
        val form = box()
        val pin = parentPinField("New PIN", form)
        val confirm = parentPinField("Confirm PIN", form)
        val dialog = showAuthDialog(AlertDialog.Builder(this)
            .setTitle(if (configured) "Change Parent PIN" else "Set Parent PIN")
            .setMessage("Use 4–12 digits. The PIN protects switching accounts from a supervised profile.")
            .setView(form).setPositiveButton("Save", null).setNegativeButton("Cancel", null))
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        save.setOnClickListener {
            val value = pin.text.toString()
            when {
                value.length !in 4..12 || value.any { it !in '0'..'9' } -> pin.error = "Enter 4–12 digits"
                value != confirm.text.toString() -> confirm.error = "PINs do not match"
                else -> {
                    save.isEnabled = false
                    launchWork {
                        try {
                            api.call("auth/parent-pin", "PUT", JSONObject().put("pin", value))
                            dialog.dismiss()
                            Toast.makeText(this@MainActivity, "Parent PIN saved", Toast.LENGTH_SHORT).show()
                        } finally {
                            save.isEnabled = true
                        }
                    }
                }
            }
        }
    }
    private fun parentPinField(hint: String, target: LinearLayout) = input(hint, secret = true, target = target).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        isSaveEnabled = false
    }
    private fun libraryPlaybackSettings() {
        screenJob?.cancel(); backAction = { home() }; frame("Library & playback", detail = true)
        label("Playback")
        content.addView(Switch(this).apply {
            text = "Allow seeking in compact player"; setTextColor(Color.WHITE)
            isChecked = session.compactSeeking
            setOnCheckedChangeListener { _, checked -> session.compactSeeking = checked; progress?.isEnabled = checked }
        })
        label("Open Now Playing to seek by default. Enable this to also seek from the compact player.")
        jellyfinSettings()
    }
    private fun jellyfinSettings() {
        label("Library")
        val form = box(12).apply { background = rounded(Color.rgb(21, 25, 29)) }
        content.addView(form, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        val status = text("Checking Jellyfin connection…", color = secondary)
        form.addView(status)
        val server = input("Jellyfin server URL", target = form)
        val username = input("Jellyfin username", target = form)
        val password = input("Jellyfin password", secret = true, target = form).apply {
            isSaveEnabled = false
        }
        val feedback = text("", color = secondary).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        var editing = true
        var busy = true
        lateinit var link: Button

        fun updateForm() {
            for (field in listOf(server, username, password)) field.isEnabled = editing && !busy
            link.isEnabled = !busy
            link.text = if (editing) "Link Jellyfin and sync" else "Change Jellyfin connection"
            password.hint = if (editing) "Jellyfin password" else "••••••••"
        }

        fun showConnection(result: JSONObject, submittedUsername: String = "") {
            val connection = result.optJSONObject("connection")
            editing = connection == null
            if (connection == null) {
                server.setText(result.optString("default_server_url", "").takeUnless { it == "null" }.orEmpty())
                status.text = "No Jellyfin account linked"
            } else {
                val name = connection.optString("display_name", "").ifBlank { submittedUsername }
                val lastSync = connection.optString("synced_at", "").takeUnless { it.isBlank() || it == "null" } ?: "Never"
                server.setText(connection.optString("server_url"))
                username.setText(name)
                password.setText("")
                status.text = "Jellyfin connected\n${result.optInt("track_count")} tracks · Last sync: $lastSync"
            }
            updateForm()
        }

        fun runConnectionWork(work: suspend () -> Unit) {
            if (busy) return
            busy = true
            updateForm()
            launchWork {
                try {
                    work()
                } finally {
                    busy = false
                    updateForm()
                }
            }
        }

        suspend fun queueSync(linkedMessage: String = "") {
            feedback.text = linkedMessage + "Queueing library sync…"
            try {
                api.call("jellyfin/sync", "POST")
                feedback.text = linkedMessage + "Library sync queued. You can browse while it runs."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                feedback.text = linkedMessage + "Could not queue library sync. ${e.message.orEmpty()}".trimEnd()
            }
        }

        link = action("Link Jellyfin and sync", form) {
            if (!editing) {
                editing = true
                feedback.text = ""
                updateForm()
                return@action
            }
            val name = username.text.toString().trim()
            if (name.isEmpty()) {
                username.error = "Enter your Jellyfin username"
                return@action
            }
            val credentials = JSONObject().put("server_url", server.text.toString())
                .put("username", name).put("password", password.text.toString())
            runConnectionWork {
                feedback.text = "Linking Jellyfin…"
                val result = try {
                    api.obj("jellyfin/link", "POST", credentials)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    feedback.text = e.message ?: "Could not link Jellyfin"
                    return@runConnectionWork
                }
                password.windowToken?.let { token ->
                    (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                        .hideSoftInputFromWindow(token, 0)
                    Toast.makeText(this@MainActivity, "Jellyfin linked successfully", Toast.LENGTH_SHORT).show()
                }
                showConnection(result, name)
                queueSync("Jellyfin linked successfully.\n")
            }
        }
        form.addView(feedback)
        action("Sync library") { runConnectionWork { queueSync() } }
        action("Unlink Jellyfin") {
            if (busy) return@action
            AlertDialog.Builder(this).setMessage("Unlink your Jellyfin account and remove its Tuneflow index?")
                .setPositiveButton("Unlink") { _, _ -> runConnectionWork {
                    controller?.stop()
                    controller?.clearMediaItems()
                    api.call("jellyfin", "DELETE")
                    if (status.isAttachedToWindow) libraryPlaybackSettings()
                } }.setNegativeButton("Cancel", null).show()
        }
        updateForm()
        screenJob = accountScope.launch {
            try {
                showConnection(api.obj("jellyfin/status"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = e.message ?: "Could not check Jellyfin connection"
            } finally {
                busy = false
                updateForm()
            }
        }
    }
    private fun permission(name: String) = hasPermission(user, name)
    private fun hasPermission(account: JSONObject, name: String) =
        account.optBoolean("is_root_admin") && name != "subject_to_parental_controls" ||
            account.optJSONArray("permissions")?.let { a -> (0 until a.length()).any { a.optString(it) == name } } == true
    private fun family() {
        backAction = { home() }; content.removeAllViews(); titleView.text = "Family"; content.addView(iconButton("‹", "Back") { home() }, LinearLayout.LayoutParams(dp(48), dp(48)))
        action("Create member") { memberForm() }
        launchWork {
            for (member in api.array("users").objects()) action("${member.optString("display_name")} · ${member.optString("username")}") {
                if (permission("manage_parental_controls")) parental(member)
            }
        }
    }
    private fun memberForm() {
        launchWork {
            val roles = api.array("role-profiles").objects()
            val form = box(); val name = input("Display name", target = form); val username = input("Username", target = form); val password = input("Password", secret = true, target = form)
            val role = Spinner(this@MainActivity).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, roles.map { it.optString("name") }) }; form.addView(role)
            AlertDialog.Builder(this@MainActivity).setTitle("Create member").setView(form).setPositiveButton("Create") { _, _ -> launchWork {
                api.call("users", "POST", JSONObject().put("display_name", name.text.toString()).put("username", username.text.toString()).put("password", password.text.toString()).put("role_profile_ids", JSONArray().put(roles[role.selectedItemPosition].getLong("id")))); family()
            } }.setNegativeButton("Cancel", null).show()
        }
    }
    private fun parental(member: JSONObject) {
        launchWork {
            val id = member.getLong("id"); val current = api.obj("parental/$id/settings")
            val form = box()
            val explicit = CheckBox(this@MainActivity).apply { text = "Block explicit content"; isChecked = current.optBoolean("block_explicit") }; form.addView(explicit)
            val search = CheckBox(this@MainActivity).apply { text = "Allow search"; isChecked = current.optBoolean("search_enabled") }; form.addView(search)
            val minutes = input("Daily minutes (blank for unlimited)", if (current.isNull("max_daily_minutes")) "" else current.optString("max_daily_minutes"), target = form)
            AlertDialog.Builder(this@MainActivity).setTitle(member.optString("display_name")).setView(form).setPositiveButton("Save") { _, _ -> launchWork {
                api.call("parental/$id/settings", "PUT", JSONObject().put("block_explicit", explicit.isChecked).put("search_enabled", search.isChecked).put("max_daily_minutes", minutes.text.toString().toIntOrNull() ?: JSONObject.NULL))
            } }.setNegativeButton("Cancel", null).show()
        }
    }
    private fun createHousehold() {
        val form = box(); val name = input("Household name", target = form); val slug = input("Household slug", target = form)
        val username = input("Administrator username", target = form); val display = input("Administrator display name", target = form); val password = input("Administrator password", secret = true, target = form)
        AlertDialog.Builder(this).setTitle("New household").setView(form).setPositiveButton("Create") { _, _ -> launchWork {
            api.call("households", "POST", JSONObject().put("name", name.text.toString()).put("slug", slug.text.toString()).put("admin_username", username.text.toString()).put("admin_display_name", display.text.toString()).put("admin_password", password.text.toString()))
            Toast.makeText(this@MainActivity, "Household created", Toast.LENGTH_LONG).show()
        } }.setNegativeButton("Cancel", null).show()
    }
    override fun onDestroy() {
        if (isFinishing) completeAccountRequest()
        authDialog?.dismiss()
        playerSheet?.dismiss()
        screenJob?.cancel(); tick.removeCallbacksAndMessages(null); scope.cancel()
        controllerFuture?.let { MediaController.releaseFuture(it) }; controller = null
        super.onDestroy()
    }
    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }
}
