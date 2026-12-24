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
 * it or what it says. Every account on the phone is signed up, so a note for one not in use now still
 * alerts. Turning notifications off or signing out removes the token (offline: once the server is reached).
 */
object PushNotifications {
    const val ENABLED_KEY = "minipod.push.enabled"
    const val ASKED_KEY = "minipod.push.asked"
    const val CHANNEL = "private_notes"
    const val EXTRA_OPEN_PRIVATE = "minipod.push.openPrivate"
    const val EXTRA_ACCOUNT = "minipod.push.account"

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
    /** The account the tapped alert was for. */
    @Volatile var openAccount: String? = null
    /** Bumped when an alert arrives while MiniPod is open: check for new notes now. */
    val newNote = MutableStateFlow(0)

    /** Alerts arrive through Google Play services. Phones without it (GrapheneOS, for one) can't get them. */
    var available by mutableStateOf(false); private set

    private lateinit var prefs: SharedPreferences
    private lateinit var appContext: Context
    private var signer: EventSigner? = null
    /** The other accounts whose key is on this phone. */
    @Volatile private var others: List<EventSigner> = emptyList()
    /** The accounts this phone may be signed up for, kept across restarts. Added before the sign-up is
     *  sent (it may land even if the answer is lost), so signing out always removes it. */
    private var registered: Set<String>
        // Before, one account at a time.
        get() = prefs.getStringSet(REGISTERED_KEY, null)?.toSet() ?: setOfNotNull(prefs.getString("minipod.push.registeredFor", null))
        set(value) { prefs.edit().putStringSet(REGISTERED_KEY, value).apply() }
    /** The token last sent to the server, for removing it when Google's can't be read (offline). */
    private var lastToken: String?
        get() = prefs.getString(LAST_TOKEN_KEY, null)
        set(value) { prefs.edit().putString(LAST_TOKEN_KEY, value).apply() }
    private const val REGISTERED_KEY = "minipod.push.registered"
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

    /** Called whenever the account in use changes (null when signed out). [accounts]: every account on
     *  this phone; [others]: those that can sign without being the one in use. */
    fun configure(newSigner: EventSigner?, others: List<EventSigner>, accounts: List<String>) {
        val old = signer
        signer = newSigner
        this.others = others.filter { it.publicKeyHex != newSigner?.publicKeyHex }
        // Nobody yet at the very start: nothing is removed then.
        val by = newSigner ?: old
        if (by != null) {
            val here = accounts.toSet() + setOfNotNull(newSigner?.publicKeyHex)
            val gone = registered - here
            registered = registered.intersect(here)
            if (gone.isNotEmpty()) prefs.edit().also { e -> gone.forEach { e.remove("$TAG_KEY.$it"); e.remove("$INBOX_KEY.$it") } }.apply()
            if (gone.isNotEmpty() || here.isEmpty()) scope.launch {
                inOrder { (currentToken() ?: lastToken)?.let { t -> gone.forEach { remove(t, by, account = it) } } }
                // No account left: this phone's token is retired too, so no alert can reach it even if
                // the server never got the removal. A new one is made at the next sign-up.
                if (here.isEmpty()) runCatching { FirebaseMessaging.getInstance().deleteToken().await() }.onSuccess { lastToken = null }
            }
        }
        if (newSigner != null) scope.launch { inOrder { retryRemovals(newSigner) } }
        if (enabled && newSigner != null) scope.launch { register() }
    }

    // A random word for each account, known only to this phone and MiniPod's server. It comes back with
    // an alert, which says which account to look in and which one a tap opens.
    private const val TAG_KEY = "minipod.push.tag"
    @Synchronized private fun tagOf(account: String): String = prefs.getString("$TAG_KEY.$account", null)
        ?: "%016x".format(java.security.SecureRandom().nextLong()).also { prefs.edit().putString("$TAG_KEY.$account", it).apply() }
    fun accountOf(tag: String?): String? =
        if (tag == null) null else prefs.all.entries.firstOrNull { it.key.startsWith("$TAG_KEY.") && it.value == tag }?.key?.removePrefix("$TAG_KEY.")

    /** "Turn on notifications" on the list of chats was dismissed. */
    var rowHidden: Boolean
        get() = prefs.getBoolean("minipod.push.rowHidden", false)
        set(value) { prefs.edit().putBoolean("minipod.push.rowHidden", value).apply() }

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
        prefs.edit().putBoolean(ENABLED_KEY, false).remove(HANDLED_KEY)
            .also { e -> prefs.all.keys.filter { it.startsWith(INBOX_KEY) }.forEach(e::remove) }.apply()
        val s = signer
        registered = emptySet()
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
            // This phone's own sign-ups stay.
            if (t == mine && (account == null || account == signer.publicKeyHex || account in registered || others.any { it.publicKeyHex == account })) dropPendingOff(t, account)
            else remove(t, signer, account)
        }
    }

    private suspend fun currentToken(): String? =
        if (FirebaseApp.getApps(appContext).isEmpty()) null
        else runCatching { FirebaseMessaging.getInstance().token.await() }.getOrNull()

    /** Also called by the messaging service when Google gives this phone a new token. */
    suspend fun register(token: String? = null) {
        val t = token ?: currentToken() ?: return
        // Google gave this phone a new token: the old one's sign-ups go.
        inOrder {
            if (!enabled || signer == null) return@inOrder
            dropPendingOff(t)
            lastToken?.takeIf { it != t }?.let { addPendingOff(it) }
            lastToken = t
        }
        // The one in use goes last: it may have to wait for its signer app.
        for (s in others + listOfNotNull(signer)) inOrder {
            // Turned off, or signed out, while waiting its turn: not signed up.
            val account = s.publicKeyHex
            if (!enabled || (signer?.publicKeyHex != account && others.none { it.publicKeyHex == account })) return@inOrder
            dropPendingOff(t, account)
            registered = registered + account
            post("/push/register", JSONObject().put("platform", "android").put("token", t).put("env", "production")
                .put("multi", true).put("tag", tagOf(account)), s)
        }
    }

    // Every note a person sends also goes to their own inbox, and the server can't tell that copy
    // from someone else's note (telling it would say who sent what). The phone works it out: by
    // opening the note, or with a signer app, by remembering that it just sent one.
    @Volatile private var lastSent = 0L
    private val lastFound = java.util.concurrent.ConcurrentHashMap<String, Long>()
    fun noteSent() { lastSent = System.currentTimeMillis() }
    fun justSent() = System.currentTimeMillis() - lastSent < 15_000
    fun markFound(account: String) { lastFound[account] = System.currentTimeMillis() }
    fun justFound(account: String) = System.currentTimeMillis() - (lastFound[account] ?: 0L) < 30_000

    // Kept on this phone for the alert check: each account's inbox relays (looking them up takes too
    // long when the app was asleep) and the notes already dealt with, so none is announced twice.
    private const val INBOX_KEY = "minipod.push.inbox"
    private const val HANDLED_KEY = "minipod.push.handled"
    fun rememberInbox(pubkey: String, relays: List<String>) {
        if (enabled) prefs.edit().putString("$INBOX_KEY.$pubkey", relays.joinToString("\n")).apply()
    }
    fun inboxOf(pubkey: String): List<String> = prefs.getString("$INBOX_KEY.$pubkey", null)?.split("\n")?.filter { it.isNotBlank() }.orEmpty()
    fun handled(): Set<String> = prefs.getString(HANDLED_KEY, null)?.split(",").orEmpty().toSet()
    @Synchronized fun markHandled(ids: List<String>) {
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

    /** [account]: who it's for, when known. Each account has its own alert, so one doesn't replace another's. */
    fun show(context: Context, text: String, account: String? = null) {
        ensureChannel(context)
        val open = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_OPEN_PRIVATE, true).putExtra(EXTRA_ACCOUNT, account)
        val tap = PendingIntent.getActivity(context, account?.hashCode() ?: 1, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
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
        if (allowed) runCatching { NotificationManagerCompat.from(context).notify(account, 1059, notification) }
        newNote.value++
    }
}
