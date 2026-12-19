package net.minipod.android.core.push

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import net.minipod.android.MainActivity
import net.minipod.android.R
import net.minipod.android.core.audio.TalkAuth
import net.minipod.android.core.audio.TalkSession
import net.minipod.android.core.nostr.EventSigner
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Notifications for new private and group notes. Mirrors iOS PushNotifications.swift.
 *
 * Off until the person turns them on; Firebase isn't even started before that. When on, the
 * phone's push token is left on MiniPod's bridge with the person's npub (proved with a NIP-98
 * event). A watcher then sends an empty message when a gift-wrapped note for that npub reaches a
 * relay; this phone looks for the note itself and shows the alert. The server never sees who sent
 * it or what it says. Turning notifications off or signing out removes the token (offline: once the server is reached).
 */
object PushNotifications {
    const val ENABLED_KEY = "minipod.push.enabled"
    const val ASKED_KEY = "minipod.push.asked"
    const val CHANNEL = "private_notes"
    const val EXTRA_OPEN_PRIVATE = "minipod.push.openPrivate"

    private const val PROJECT = "sharp-1e437"
    private const val SENDER = "119382910365"
    // Firebase's public app settings (the same values a google-services.json would carry).
    private const val API_KEY = "AIzaSyDe76z5BaN6LPgpLVdMqvBgcxkHKb2w97U"
    private const val APP_ID = "1:119382910365:android:3ecaf8da504a7c548c3b74"
    private const val PREVIEW_APP_ID = "1:119382910365:android:997b4bafa640f0af8c3b74"

    var enabled by mutableStateOf(false); private set
    var asked by mutableStateOf(false); private set
    /** Set when an alert is tapped: the app opens Private. */
    val openPrivate = MutableStateFlow(false)
    /** Bumped when an alert arrives while MiniPod is open: check for new notes now. */
    val newNote = MutableStateFlow(0)

    /** Alerts arrive through Google Play services. Phones without it (GrapheneOS, for one) can't get them. */
    var available by mutableStateOf(false); private set

    private lateinit var prefs: SharedPreferences
    private lateinit var appContext: Context
    private var signer: EventSigner? = null
    /** The account this phone may be signed up for, kept across restarts. Set before the sign-up is
     *  sent (it may land even if the answer is lost), so a later switch always removes it. */
    private var registeredFor: String?
        get() = prefs.getString(REGISTERED_FOR_KEY, null)
        set(value) { prefs.edit().putString(REGISTERED_FOR_KEY, value).apply() }
    /** The token last sent to the server, for removing it when Google's can't be read (offline). */
    private var lastToken: String?
        get() = prefs.getString(LAST_TOKEN_KEY, null)
        set(value) { prefs.edit().putString(LAST_TOKEN_KEY, value).apply() }
    private const val REGISTERED_FOR_KEY = "minipod.push.registeredFor"
    private const val LAST_TOKEN_KEY = "minipod.push.lastToken"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()

    fun init(context: Context, prefs: SharedPreferences) {
        appContext = context.applicationContext
        this.prefs = prefs
        available = hasPlayServices()
        enabled = available && prefs.getBoolean(ENABLED_KEY, false)
        asked = prefs.getBoolean(ASKED_KEY, false)
        if (enabled) startFirebase()
    }

    private fun hasPlayServices(): Boolean =
        runCatching { appContext.packageManager.getApplicationInfo("com.google.android.gms", 0).enabled }.getOrDefault(false)

    private fun startFirebase(): Boolean = runCatching {
        if (FirebaseApp.getApps(appContext).isEmpty()) {
            val preview = appContext.packageName.endsWith(".preview")
            FirebaseApp.initializeApp(appContext, FirebaseOptions.Builder()
                .setApplicationId(if (preview) PREVIEW_APP_ID else APP_ID)
                .setApiKey(API_KEY).setProjectId(PROJECT).setGcmSenderId(SENDER).build())
        }
        FirebaseMessaging.getInstance().isAutoInitEnabled = true
        true
    }.getOrDefault(false)

    /** Called whenever the signed-in person changes (null when signed out). */
    fun configure(newSigner: EventSigner?) {
        val old = signer
        signer = newSigner
        if (old != null && old.publicKeyHex != newSigner?.publicKeyHex && registeredFor == old.publicKeyHex) {
            registeredFor = null
            // Only the old account's sign-up: if this one signs up meanwhile, the server keeps it.
            scope.launch {
                inOrder { (currentToken() ?: lastToken)?.let { remove(it, old, account = old.publicKeyHex) } }
                // Nobody signed in now: this phone's token is retired too, so no alert can reach it
                // even if the server never got the removal. A new one is made at the next sign-up.
                if (newSigner == null) runCatching { FirebaseMessaging.getInstance().deleteToken().await() }.onSuccess { lastToken = null }
            }
        } else if (old == null && newSigner != null) {
            // Just started: signed up last time for an account that isn't the one in use now.
            val stale = registeredFor
            if (stale != null && stale != newSigner.publicKeyHex) {
                registeredFor = null
                scope.launch { inOrder { (currentToken() ?: lastToken)?.let { remove(it, newSigner, account = stale) } } }
            }
        }
        if (newSigner != null) scope.launch { inOrder { retryRemovals(newSigner) } }
        if (enabled && newSigner != null) scope.launch { register() }
    }

    fun markAsked() {
        asked = true
        prefs.edit().putBoolean(ASKED_KEY, true).apply()
    }

    /** The person said yes (and Android allowed notifications). */
    fun turnOn() {
        markAsked()
        available = hasPlayServices()
        if (!available) return
        enabled = true
        prefs.edit().putBoolean(ENABLED_KEY, true).apply()
        if (startFirebase()) scope.launch { register() }
    }

    fun turnOff() {
        markAsked()
        enabled = false
        prefs.edit().putBoolean(ENABLED_KEY, false).remove(INBOX_KEY).remove(HANDLED_KEY).apply()
        val s = signer
        registeredFor = null
        scope.launch {
            // Offline, Google's token can't be read: the one last sent to the server is removed instead.
            val token = currentToken() ?: lastToken
            if (token != null) inOrder { if (s != null) remove(token, s) else addPendingOff(token) }
            lastToken = null
            runCatching { FirebaseMessaging.getInstance().deleteToken().await() }
            runCatching { FirebaseMessaging.getInstance().isAutoInitEnabled = false }
        }
    }

    // Removals that didn't reach the server yet; tried again until it confirms. Each is a token, and
    // after an account switch also the account ("token<TAB>account"): then only that account's
    // sign-up goes, so it never removes the one made for the account in use now.
    private const val PENDING_OFF_KEY = "minipod.push.pendingOff"
    private fun pendingOff(): List<String> = prefs.getString(PENDING_OFF_KEY, null)?.split("\n")?.filter { it.isNotBlank() }.orEmpty()
    private fun entry(token: String, account: String?) = if (account == null) token else "$token\t$account"
    @Synchronized private fun addPendingOff(token: String, account: String? = null) {
        val e = entry(token, account)
        prefs.edit().putString(PENDING_OFF_KEY, (pendingOff() - e + e).takeLast(10).joinToString("\n")).commit()
    }
    @Synchronized private fun dropPendingOff(token: String, account: String? = null) {
        prefs.edit().putString(PENDING_OFF_KEY, (pendingOff() - entry(token, account)).joinToString("\n")).commit()
    }

    /** Sign-ups and removals go to the server one at a time, in the order they were made, so a slow
     *  one can never land after the one that replaced it. */
    private val serverQueue = kotlinx.coroutines.sync.Mutex()
    private suspend fun <T> inOrder(work: suspend () -> T): T = serverQueue.withLock { work() }

    /** Removal that survives a lost connection: kept until the server confirms it. With [account],
     *  only that account's sign-up is removed (after a switch); without, whatever this phone has. */
    private suspend fun remove(token: String, signer: EventSigner, account: String? = null) {
        addPendingOff(token, account)
        val body = JSONObject().put("token", token).also { if (account != null) it.put("pubkey", account) }
        if (post("/push/unregister", body, signer)) dropPendingOff(token, account)
    }

    private suspend fun retryRemovals(signer: EventSigner) {
        val mine = if (enabled) currentToken() else null
        for (e in pendingOff()) {
            val (t, account) = e.split("\t", limit = 2).let { it[0] to it.getOrNull(1) }
            // This phone's own sign-up for the account in use stays.
            if (t == mine && (account == null || account == signer.publicKeyHex)) dropPendingOff(t, account)
            else remove(t, signer, account)
        }
    }

    private suspend fun currentToken(): String? =
        if (FirebaseApp.getApps(appContext).isEmpty()) null
        else runCatching { FirebaseMessaging.getInstance().token.await() }.getOrNull()

    /** Also called by the messaging service when Google gives this phone a new token. */
    suspend fun register(token: String? = null) {
        val t = token ?: currentToken() ?: return
        inOrder {
            // Turned off, or signed out, while waiting its turn: not signed up.
            val s = signer ?: return@inOrder
            if (!enabled) return@inOrder
            dropPendingOff(t)
            // Google gave this phone a new token: the old one's sign-up goes.
            lastToken?.takeIf { it != t }?.let { addPendingOff(it) }
            lastToken = t
            registeredFor = s.publicKeyHex
            post("/push/register", JSONObject().put("platform", "android").put("token", t).put("env", "production"), s)
        }
    }

    // Every note a person sends also goes to their own inbox, and the server can't tell that copy
    // from someone else's note (telling it would say who sent what). The phone works it out: by
    // opening the note, or with a signer app, by remembering that it just sent one.
    @Volatile private var lastSent = 0L
    @Volatile private var lastFound = 0L
    fun noteSent() { lastSent = System.currentTimeMillis() }
    fun justSent() = System.currentTimeMillis() - lastSent < 15_000
    fun markFound() { lastFound = System.currentTimeMillis() }
    fun justFound() = System.currentTimeMillis() - lastFound < 30_000

    // Kept on this phone for the alert check: the person's inbox relays (looking them up takes too
    // long when the app was asleep) and the notes already dealt with, so none is announced twice.
    private const val INBOX_KEY = "minipod.push.inbox"
    private const val HANDLED_KEY = "minipod.push.handled"
    fun rememberInbox(pubkey: String, relays: List<String>) {
        if (enabled) prefs.edit().putString(INBOX_KEY, (listOf(pubkey) + relays).joinToString("\n")).apply()
    }
    fun inboxOf(pubkey: String): List<String> {
        val saved = prefs.getString(INBOX_KEY, null)?.split("\n").orEmpty()
        return if (saved.firstOrNull() == pubkey) saved.drop(1) else emptyList()
    }
    fun handled(): Set<String> = prefs.getString(HANDLED_KEY, null)?.split(",").orEmpty().toSet()
    fun markHandled(ids: List<String>) {
        if (ids.isEmpty()) return
        prefs.edit().putString(HANDLED_KEY, (handled() + ids).toList().takeLast(200).joinToString(",")).apply()
    }

    private fun baseUrl(): String? {
        val bridge = if (::prefs.isInitialized) prefs.getString(TalkSession.BRIDGE_KEY, null) ?: TalkSession.DEFAULT_BRIDGE
            else TalkSession.DEFAULT_BRIDGE
        val origin = TalkSession.originOf(bridge)
        return origin.trimEnd('/').replaceFirst("wss://", "https://").replaceFirst("ws://", "http://")
    }

    private suspend fun post(path: String, body: JSONObject, signer: EventSigner): Boolean {
        val url = (baseUrl() ?: return false) + path
        val bytes = body.toString().toByteArray()
        return runCatching {
            val auth = TalkAuth.proof(url, "POST", signer, bytes)
            withContext(Dispatchers.IO) {
                val request = Request.Builder().url(url)
                    .header("Authorization", "Nostr $auth")
                    .post(bytes.toRequestBody("application/json".toMediaType())).build()
                http.newCall(request).execute().use { it.code == 200 }
            }
        }.getOrDefault(false)
    }

    // ── Showing alerts ──

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Private and group notes", NotificationManager.IMPORTANCE_HIGH))
        }
    }

    fun show(context: Context, text: String) {
        ensureChannel(context)
        val open = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_OPEN_PRIVATE, true)
        val tap = PendingIntent.getActivity(context, 1, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_minipod)
            .setContentTitle("MiniPod")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .build()
        // Android 13 and later ask the person first; without their yes nothing is shown.
        val allowed = android.os.Build.VERSION.SDK_INT < 33 || androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (allowed) runCatching { NotificationManagerCompat.from(context).notify(1059, notification) }
        newNote.value++
    }
}
