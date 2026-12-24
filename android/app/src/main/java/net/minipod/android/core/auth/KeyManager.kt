package net.minipod.android.core.auth

import timber.log.Timber
import android.content.Context
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import net.minipod.android.core.nostr.EventSigner
import net.minipod.android.core.nostr.LocalEventSigner
import net.minipod.android.core.nostr.Nip46Client
import net.minipod.android.core.nostr.nips.BunkerSession
import net.minipod.android.core.nostr.nips.Nip19
import okhttp3.OkHttpClient
import org.bouncycastle.asn1.sec.SECNamedCurves
import org.bouncycastle.crypto.params.ECDomainParameters
import java.math.BigInteger
import java.security.SecureRandom

enum class LoginMethod { NSEC, GENERATED, BUNKER, AMBER }

sealed class KeyError(message: String) : Exception(message) {
    object InvalidNsec : KeyError("That isn't a complete private key. It should start with nsec1.")
    object InvalidBunkerURI : KeyError("That isn't a complete signer link. It should start with bunker://")
    object NotLoggedIn : KeyError("Sign in required")
}

class KeyManager(
    private val appContext: Context,
    private val keystoreService: KeystoreService,
    private val httpClient: OkHttpClient,
    private val gson: Gson
) {

    private companion object {
        const val KEY_NSEC        = "minipod.nsec"
        const val KEY_METHOD      = "minipod.loginMethod"
        const val KEY_BUNKER      = "minipod.bunkerURI"
        const val KEY_BUNKER_CLIENT = "minipod.bunkerClientKey"
        const val KEY_AMBER_PKG   = "minipod.amber.package"
        const val KEY_AMBER_PUB   = "minipod.amber.pubkey"
        const val DEFAULT_AMBER_PACKAGE = "com.greenart7c3.nostrsigner"
        /** Every account signed in on this phone (keys included), so people can switch. */
        const val KEY_ACCOUNTS    = "minipod.accounts"
        /** The wallet and Lightning address in use; each account keeps its own copy. */
        const val KEY_NWC_URI     = "minipod.nwcUri"
        const val SETTINGS_PREFS  = "minipod_settings_v2"
        const val KEY_LIGHTNING   = "lightningAddress"

        // secp256k1 curve parameters (BouncyCastle)
        private val CURVE_PARAMS by lazy {
            val params = SECNamedCurves.getByName("secp256k1")
            ECDomainParameters(params.curve, params.g, params.n, params.h)
        }

        fun deriveXonlyPubkey(privBytes: ByteArray): ByteArray {
            val privInt = BigInteger(1, privBytes)
            val point   = CURVE_PARAMS.g.multiply(privInt).normalize()
            val xBytes  = point.affineXCoord.encoded   // always 32 bytes
            return xBytes
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _isLoggedIn      = MutableStateFlow(false)
    val isLoggedIn: StateFlow<Boolean> = _isLoggedIn

    private val _publicKeyHex    = MutableStateFlow("")
    val publicKeyHex: StateFlow<String> = _publicKeyHex

    private val _publicKeyNpub   = MutableStateFlow("")
    val publicKeyNpub: StateFlow<String> = _publicKeyNpub

    private val _loginMethod     = MutableStateFlow(LoginMethod.NSEC)
    val loginMethod: StateFlow<LoginMethod> = _loginMethod

    var privateKeyBytes: ByteArray = ByteArray(0)
        private set

    private var bunkerClient: Nip46Client? = null
    private var amberSigner: AmberSigner? = null

    /** One account kept on this phone. Its key stays in encrypted storage, like the active one's. */
    private data class SavedAccount(
        val pubkey: String,
        val method: String,
        val nsec: String? = null,
        val bunkerUri: String? = null,
        val bunkerClient: String? = null,
        val amberPackage: String? = null
    )
    // Read from encrypted storage off the main thread at start (opening it can take seconds on a slow
    // phone). Anything that needs the list before then waits for it, so it's never written half-known.
    private val accountsRead = java.util.concurrent.CountDownLatch(1)
    @Volatile private var loader: Thread? = null
    private var savedList: List<SavedAccount> = emptyList()
    private var saved: List<SavedAccount>
        get() { if (Thread.currentThread() !== loader) accountsRead.await(); return savedList }
        set(value) { savedList = value }
    private val _accountPubkeys = MutableStateFlow<List<String>>(emptyList())
    /** The accounts on this phone, in the order they were added (the active one included). */
    val accountPubkeys: StateFlow<List<String>> = _accountPubkeys

    /** Told (old, new) after the signed-in account changes; "" means none. */
    private val accountListeners = mutableListOf<(String, String) -> Unit>()
    fun addAccountListener(listener: (String, String) -> Unit) { synchronized(accountListeners) { accountListeners += listener } }

    // ── Accounts on this phone ────────────────────────────────────────────

    /**
     * True when the last sign-out couldn't delete everything it should have. That account then
     * never opens again by itself: the next start deletes what's left before anything is restored.
     */
    var keysLeftBehind = false
        private set

    /** Accounts signed out of this phone whose keys may still be stored (see [keysLeftBehind]). */
    private val signedOutPrefs by lazy { appContext.getSharedPreferences("minipod_signed_out", Context.MODE_PRIVATE) }
    private var signedOut: Set<String>
        get() = signedOutPrefs.getStringSet("accounts", emptySet()).orEmpty().toSet()
        set(value) { signedOutPrefs.edit().putStringSet("accounts", value).commit() }

    init {
        scope.launch {
            loader = Thread.currentThread()
            try { loadSaved() } finally { loader = null; accountsRead.countDown() }
            loadStoredKey()
        }
    }

    private fun loadSaved() {
        saved = keystoreService.load(KEY_ACCOUNTS)
            ?.let { runCatching { gson.fromJson(it, Array<SavedAccount>::class.java).toList() }.getOrNull() }
            ?.filter { it.pubkey.length == 64 }
            .orEmpty()
        // An account signed out while the phone wouldn't save the shorter list stays signed out.
        val gone = signedOut
        if (gone.isNotEmpty() && saved.any { it.pubkey in gone }) {
            saved = saved.filterNot { it.pubkey in gone }
            persistSaved()
        }
        _accountPubkeys.value = saved.map { it.pubkey }
    }

    /** False when the phone wouldn't write the list. */
    private fun persistSaved(): Boolean {
        _accountPubkeys.value = saved.map { it.pubkey }
        return if (saved.isEmpty()) keystoreService.update(save = emptyMap(), remove = listOf(KEY_ACCOUNTS))
        else keystoreService.save(KEY_ACCOUNTS, gson.toJson(saved))
    }

    /** Deletes the stored login. False if the phone wouldn't write the change. */
    private fun removeStoredKeys(): Boolean = keystoreService.update(
        save = emptyMap(),
        remove = listOf(KEY_NSEC, KEY_METHOD, KEY_BUNKER, KEY_BUNKER_CLIENT, KEY_AMBER_PUB, KEY_AMBER_PKG)
    )

    /** Adds (or updates) the active account in the list. */
    private fun remember(entry: SavedAccount) {
        saved = saved.indexOfFirst { it.pubkey == entry.pubkey }.let { i ->
            if (i >= 0) saved.toMutableList().also { it[i] = entry } else saved + entry
        }
        persistSaved()
    }

    /**
     * Moves the wallet and Lightning address in use from one account to the other, then tells
     * listeners. Each account's copy is kept under its own key, so switching back restores it.
     */
    private fun announce(old: String, new: String) {
        if (old == new) return
        val settings = appContext.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
        val edit = settings.edit()
        if (old.isNotEmpty()) {
            if (saved.any { it.pubkey == old }) {
                keystoreService.save("$KEY_NWC_URI.$old", keystoreService.load(KEY_NWC_URI).orEmpty())
                edit.putString("$KEY_LIGHTNING.$old", settings.getString(KEY_LIGHTNING, ""))
            } else {
                keystoreService.update(save = emptyMap(), remove = listOf("$KEY_NWC_URI.$old"))
                edit.remove("$KEY_LIGHTNING.$old")
            }
        }
        if (new.isNotEmpty()) {
            // An account seen before gets its own back; a new one starts empty. On launch (no
            // account before) the wallet in use already belongs to this one.
            val uri = keystoreService.load("$KEY_NWC_URI.$new") ?: if (old.isNotEmpty()) "" else null
            if (uri != null) {
                if (uri.isBlank()) keystoreService.update(save = emptyMap(), remove = listOf(KEY_NWC_URI))
                else keystoreService.save(KEY_NWC_URI, uri)
            }
            val address = settings.getString("$KEY_LIGHTNING.$new", null) ?: if (old.isNotEmpty()) "" else null
            if (address != null) edit.putString(KEY_LIGHTNING, address)
        }
        edit.apply()
        synchronized(accountListeners) { accountListeners.toList() }.forEach { runCatching { it(old, new) } }
    }

    /** The account in use, before something else signs in. */
    private fun currentIfOther(newPubkey: String): String =
        _publicKeyHex.value.takeIf { _isLoggedIn.value && it != newPubkey }.orEmpty()

    /** Switches to another account on this phone. False if it couldn't be opened. */
    suspend fun switchTo(pubkey: String): Boolean {
        if (pubkey == _publicKeyHex.value && _isLoggedIn.value) return true
        val entry = saved.firstOrNull { it.pubkey == pubkey } ?: return false
        return when (entry.method) {
            LoginMethod.BUNKER.name -> {
                val uri = entry.bunkerUri ?: return false
                // The saved channel key is reused, so the signer recognises this app.
                entry.bunkerClient?.let { keystoreService.update(mapOf(KEY_BUNKER to uri, KEY_BUNKER_CLIENT to it)) }
                loginWithBunker(uri).isSuccess
            }
            LoginMethod.AMBER.name -> loginWithAmber(pubkey, entry.amberPackage ?: DEFAULT_AMBER_PACKAGE).isSuccess
            else -> {
                val nsec = entry.nsec ?: return false
                runCatching { performLogin(nsec, runCatching { LoginMethod.valueOf(entry.method) }.getOrDefault(LoginMethod.NSEC)) }.isSuccess
            }
        }
    }

    /** Signs every account out of this phone (Delete account from this device). */
    fun removeAllAccounts() {
        val all = saved.map { it.pubkey }
        saved = emptyList()
        val listGone = persistSaved()
        logout()
        // The list of accounts (with their keys) stayed: none of them may open again by itself.
        if (!listGone) { keysLeftBehind = true; signedOut = signedOut + all }
        // A wallet connection holds a secret: if it couldn't be deleted, say so like a key left behind.
        val walletsGone = keystoreService.update(save = emptyMap(), remove = all.map { "$KEY_NWC_URI.$it" })
        if (!walletsGone) keysLeftBehind = true
        appContext.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE).edit().apply {
            all.forEach { remove("$KEY_LIGHTNING.$it") }
        }.apply()
    }

    // ── Public API ────────────────────────────────────────────────────────

    fun loginWithNsec(nsec: String): Result<Unit> = runCatching {
        performLogin(nsec.trim().lowercase(), LoginMethod.NSEC)
    }

    fun generateAndLogin(): Result<Pair<String, String>> = runCatching {
        val privBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val privHex   = Nip19.bytesToHex(privBytes)
        val pubHex    = Nip19.bytesToHex(deriveXonlyPubkey(privBytes))
        val nsec      = Nip19.encodeNsec(privHex)
        val npub      = Nip19.encodeNpub(pubHex)
        performLogin(nsec, LoginMethod.GENERATED)
        nsec to npub
    }

    /**
     * Connect a NIP-46 remote signer via a `bunker://` URI. If the signer requires interactive
     * approval it surfaces a one-time auth URL through [onAuthUrl] while the connection stays open.
     */
    suspend fun loginWithBunker(
        uri: String,
        onAuthUrl: ((String) -> Unit)? = null
    ): Result<Unit> = runCatching {
        val parsed = BunkerSession.parseUri(uri.trim())
        // Reuse the channel key from an earlier login with this same bunker, so the signer
        // still recognises this app after a restart instead of asking to approve it again.
        val savedClient = keystoreService.load(KEY_BUNKER_CLIENT)
            ?.takeIf { keystoreService.load(KEY_BUNKER) == uri.trim() }
            ?.let { runCatching { Nip19.hexToBytes(it) }.getOrNull() }
        val client = Nip46Client(
            remotePubkeyHex = parsed.remotePubkey,
            relayUrls = parsed.relays,
            connectSecret = parsed.secret,
            httpClient = httpClient,
            gson = gson,
            savedClientPrivkey = savedClient
        )
        client.onAuthChallenge = onAuthUrl
        runCatching { client.connect() }.onFailure { client.disconnect(); throw it }
        useSigner(client, uri.trim())
    }

    /** Starts signing in with a signer on another device: the client to wait on, and its secret. */
    fun inviteSigner(): Pair<Nip46Client, String> {
        val client = Nip46Client("", Nip46Client.SIGNER_RELAYS, null, httpClient, gson)
        val secret = java.util.UUID.randomUUID().toString().replace("-", "")
        return client to secret
    }

    suspend fun loginWithSigner(client: Nip46Client, secret: String): Result<Unit> = runCatching {
        runCatching { client.waitForSigner(secret) }.onFailure { client.disconnect(); throw it }
        useSigner(client, client.sessionUri)
    }

    /** Signs in with a connected signer and keeps the session for later launches. */
    private fun openApprovalPage(link: String) {
        val uri = runCatching { android.net.Uri.parse(link) }.getOrNull()?.takeIf { it.scheme.equals("https", true) } ?: return
        runCatching {
            appContext.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun useSigner(client: Nip46Client, uri: String) {
        val userPubkeyHex = client.publicKeyHex
        if (userPubkeyHex.length != 64) throw KeyError.InvalidBunkerURI
        val npub = Nip19.encodeNpub(userPubkeyHex)
        val old = currentIfOther(userPubkeyHex)
        if (userPubkeyHex in signedOut) signedOut = signedOut - userPubkeyHex   // signed in with it again, on purpose
        if (old.isNotEmpty()) bunkerClient?.takeIf { it !== client }?.disconnect()

        privateKeyBytes      = ByteArray(0)
        amberSigner          = null
        bunkerClient         = client
        // Once signed in, the signer's approval page opens in the browser and the request waits for
        // the yes (nsec.app and others ask there for each new kind of request).
        client.onAuthChallenge = ::openApprovalPage
        _publicKeyHex.value  = userPubkeyHex
        _publicKeyNpub.value = npub
        _loginMethod.value   = LoginMethod.BUNKER
        _isLoggedIn.value    = true

        keystoreService.update(
            save = mapOf(
                KEY_BUNKER to uri,
                KEY_BUNKER_CLIENT to client.clientPrivkeyHex,
                KEY_METHOD to LoginMethod.BUNKER.name
            ),
            remove = listOf(KEY_NSEC, KEY_AMBER_PUB, KEY_AMBER_PKG)
        )
        remember(SavedAccount(userPubkeyHex, LoginMethod.BUNKER.name, bunkerUri = uri, bunkerClient = client.clientPrivkeyHex))
        announce(old, userPubkeyHex)
    }

    /**
     * NIP-55 login via an on-device Android signer (e.g. Amber). [pubkey] may be hex or npub;
     * [signerPackage] is the signer app's package (used for the ContentResolver sign calls).
     */
    fun loginWithAmber(pubkey: String, signerPackage: String): Result<Unit> = runCatching {
        val raw = pubkey.trim()
        val pubHex = if (raw.startsWith("npub")) {
            val (hrp, bytes) = Nip19.decode(raw)
            require(hrp == "npub" && bytes.size == 32) { "Invalid signer pubkey" }
            Nip19.bytesToHex(bytes)
        } else raw.lowercase()
        require(pubHex.length == 64 && pubHex.all { it in "0123456789abcdef" }) { "Invalid signer pubkey" }

        val pkg = signerPackage.ifBlank { DEFAULT_AMBER_PACKAGE }
        val npub = Nip19.encodeNpub(pubHex)
        val old = currentIfOther(pubHex)
        if (pubHex in signedOut) signedOut = signedOut - pubHex   // signed in with it again, on purpose
        bunkerClient?.disconnect()

        privateKeyBytes      = ByteArray(0)
        bunkerClient         = null
        amberSigner          = AmberSigner(appContext, pubHex, pkg, gson)
        _publicKeyHex.value  = pubHex
        _publicKeyNpub.value = npub
        _loginMethod.value   = LoginMethod.AMBER
        _isLoggedIn.value    = true

        keystoreService.update(
            save = mapOf(KEY_AMBER_PUB to pubHex, KEY_AMBER_PKG to pkg, KEY_METHOD to LoginMethod.AMBER.name),
            remove = listOf(KEY_NSEC, KEY_BUNKER, KEY_BUNKER_CLIENT)
        )
        remember(SavedAccount(pubHex, LoginMethod.AMBER.name, amberPackage = pkg))
        announce(old, pubHex)
    }

    /**
     * Reconnects a remote signer (bunker) whose relay sockets closed while the app was in
     * the background. Uses the saved channel key, so the signer doesn't ask again.
     */
    fun reconnectSignerIfNeeded() {
        if (_loginMethod.value != LoginMethod.BUNKER) return
        val client = bunkerClient
        if (client != null && client.connectionState.value != Nip46Client.ConnectionState.Disconnected) return
        val uri = keystoreService.load(KEY_BUNKER) ?: return
        scope.launch {
            loginWithBunker(uri).onFailure { Timber.w(it, "Remote signer reconnect failed") }
        }
    }

    /**
     * Signs the active account out of this phone. When another account is on the phone it
     * switches to it (in the background for a remote signer) and returns true.
     */
    fun logout(): Boolean {
        val old = _publicKeyHex.value
        saved = saved.filterNot { it.pubkey == old }
        val listSaved = persistSaved()
        bunkerClient?.disconnect()
        bunkerClient           = null
        amberSigner            = null
        privateKeyBytes        = ByteArray(0)
        _publicKeyHex.value    = ""
        _publicKeyNpub.value   = ""
        _loginMethod.value     = LoginMethod.NSEC
        _isLoggedIn.value      = false
        val keysGone = removeStoredKeys()
        // Told to Settings, and remembered: that account must never open again by itself.
        keysLeftBehind = !(keysGone && listSaved)
        if (keysLeftBehind && old.isNotEmpty()) signedOut = signedOut + old
        announce(old, "")
        val next = saved.firstOrNull() ?: return false
        scope.launch { switchTo(next.pubkey) }
        return true
    }

    fun makeSigner(): Result<EventSigner> = runCatching {
        amberSigner?.let { return@runCatching it }
        bunkerClient?.let { return@runCatching it }
        if (!_isLoggedIn.value || privateKeyBytes.size != 32 || _publicKeyHex.value.length != 64) {
            throw KeyError.NotLoggedIn
        }
        LocalEventSigner(
            privateKeyBytes = privateKeyBytes,
            publicKeyHex = _publicKeyHex.value
        )
    }

    /** The user's key for private notes: signs and encrypts. The key on the phone and signer apps both can. */
    fun makePrivateSigner(): Result<net.minipod.android.core.nostr.PrivateSigner> =
        makeSigner().mapCatching { it as? net.minipod.android.core.nostr.PrivateSigner ?: throw KeyError.NotLoggedIn }

    /** Signers for every account whose key is on this phone. One in a signer app isn't here: it can
     *  only sign while it's the account in use. Waits for encrypted storage, so not on the main thread. */
    fun localSigners(): List<net.minipod.android.core.nostr.LocalEventSigner> = saved.mapNotNull { account ->
        val bytes = account.nsec?.let { runCatching { Nip19.decode(it) }.getOrNull() }
            ?.let { (hrp, b) -> b.takeIf { hrp == "nsec" && it.size == 32 } } ?: return@mapNotNull null
        net.minipod.android.core.nostr.LocalEventSigner(bytes, account.pubkey)
    }

    fun currentNsec(): String? {
        if (!_isLoggedIn.value || privateKeyBytes.size != 32) return null
        return Nip19.encodeNsec(Nip19.bytesToHex(privateKeyBytes))
    }

    // ── Private ───────────────────────────────────────────────────────────

    private fun performLogin(nsec: String, method: LoginMethod, restoring: Boolean = false) {
        if (!nsec.startsWith("nsec1")) throw KeyError.InvalidNsec
        val privBytes = runCatching { Nip19.decode(nsec) }.getOrNull()
            ?.let { (hrp, bytes) -> bytes.takeIf { hrp == "nsec" && it.size == 32 } } ?: throw KeyError.InvalidNsec

        val pubHex  = Nip19.bytesToHex(deriveXonlyPubkey(privBytes))
        if (pubHex in signedOut) {
            // Left behind by a sign-out that couldn't finish: deleted now, never opened by itself.
            if (restoring) { if (removeStoredKeys()) signedOut = signedOut - pubHex; throw KeyError.InvalidNsec }
            signedOut = signedOut - pubHex   // the person signed in with it again
        }
        val npub    = Nip19.encodeNpub(pubHex)
        val old     = currentIfOther(pubHex)
        bunkerClient?.disconnect()

        bunkerClient         = null
        amberSigner          = null
        privateKeyBytes      = privBytes
        _publicKeyHex.value  = pubHex
        _publicKeyNpub.value = npub
        _loginMethod.value   = method
        _isLoggedIn.value    = true

        keystoreService.update(
            save = mapOf(KEY_NSEC to nsec, KEY_METHOD to method.name),
            remove = listOf(KEY_BUNKER, KEY_BUNKER_CLIENT, KEY_AMBER_PUB, KEY_AMBER_PKG)
        )
        remember(SavedAccount(pubHex, method.name, nsec = nsec))
        announce(old, pubHex)
    }

    private fun loadStoredKey() {
        val method = keystoreService.load(KEY_METHOD)
            ?.let { runCatching { LoginMethod.valueOf(it) }.getOrNull() }
            ?: LoginMethod.NSEC

        if (method == LoginMethod.AMBER) {
            val pub = keystoreService.load(KEY_AMBER_PUB) ?: return
            if (pub in signedOut) { if (removeStoredKeys()) signedOut = signedOut - pub; return }
            val pkg = keystoreService.load(KEY_AMBER_PKG) ?: DEFAULT_AMBER_PACKAGE
            // A failed restore must never delete the stored login; the user just stays signed out.
            runCatching { loginWithAmber(pub, pkg) }
                .onFailure { Timber.w(it, "Couldn't restore the Amber login") }
            return
        }

        if (method == LoginMethod.BUNKER) {
            val uri = keystoreService.load(KEY_BUNKER) ?: return
            // A remote-signer session left by a sign-out that couldn't finish isn't on the account list.
            if (signedOut.isNotEmpty() && saved.none { it.bunkerUri == uri }) { removeStoredKeys(); return }
            // Do NOT logout() on failure here: a bunker reconnect at cold start commonly fails
            // transiently (relays not yet reachable, no connectivity, signer device asleep), and
            // wiping the stored URI would force the user to re-scan their bunker credentials.
            // Mirrors iOS `try? await loginWithBunker(uri:)` — keep the URI for the next attempt.
            scope.launch { loginWithBunker(uri) }
            return
        }

        val nsec = keystoreService.load(KEY_NSEC) ?: return
        runCatching { performLogin(nsec, method, restoring = true) }
            .onFailure { Timber.w("Couldn't restore the saved key; it was kept") }
    }
}
