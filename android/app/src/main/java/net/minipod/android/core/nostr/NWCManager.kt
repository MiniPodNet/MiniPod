package net.minipod.android.core.nostr

import android.content.SharedPreferences
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import net.minipod.android.core.auth.KeystoreService
import okhttp3.OkHttpClient
import timber.log.Timber

/**
 * Holds the active [NWCClient] for the app. Mirrors what iOS does with
 * `NWCClient` ownership in the wallet view-model — but consolidated here so
 * the Settings screen, the Wallet screen, and any future zap path all share
 * one connection.
 *
 * - [setUri] is called from [net.minipod.android.presentation.settings.SettingsViewModel]
 *   whenever the user pastes / clears the NWC URI in Settings.
 * - When connected the manager polls [NWCClient.getBalance] every 30 s and
 *   exposes the result via [balanceSats]. The Wallet screen renders directly
 *   from this flow.
 * - On clear / disconnect, the client's private-key bytes are zeroed.
 */
class NWCManager(
    private val httpClient: OkHttpClient,
    private val gson: Gson,
    private val keystore: KeystoreService,
    /** Plaintext SharedPreferences kept only for one-time migration of legacy nwcUri values. */
    private val legacyPrefs: SharedPreferences
) {
    companion object {
        const val FREE_UP_TO_SATS = 10_000L
        private const val KEY_NWC_URI = "minipod.nwcUri"
        private const val LEGACY_KEY = "nwcUri"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _client = MutableStateFlow<NWCClient?>(null)
    val client: StateFlow<NWCClient?> = _client

    private val _balanceSats = MutableStateFlow<Long?>(null)
    /** `null` = unknown / not yet fetched. `0` = fetched, wallet has no balance. */
    val balanceSats: StateFlow<Long?> = _balanceSats

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError

    /** The persisted NWC URI (encrypted at rest). Empty string means no wallet configured. */
    private val _savedUri = MutableStateFlow("")
    val savedUri: StateFlow<String> = _savedUri

    private var pollJob: Job? = null
    private var watchdogJob: Job? = null
    private var currentUri: String = ""

    init {
        // One-time migration: move plaintext URI into encrypted storage. The URI contains
        // a wallet secret — same sensitivity tier as the nsec.
        val legacy = legacyPrefs.getString(LEGACY_KEY, "").orEmpty()
        if (legacy.isNotBlank() && keystore.load(KEY_NWC_URI).isNullOrBlank()) {
            keystore.save(KEY_NWC_URI, legacy)
            legacyPrefs.edit().remove(LEGACY_KEY).apply()
        } else if (legacy.isNotBlank()) {
            // Already in keystore — clear the legacy plaintext copy.
            legacyPrefs.edit().remove(LEGACY_KEY).apply()
        }

        // Restore so the wallet view doesn't blink "not connected" while the
        // SettingsViewModel re-emits its initial state.
        val saved = keystore.load(KEY_NWC_URI).orEmpty()
        _savedUri.value = saved
        if (saved.isNotBlank()) setUri(saved)
    }

    /**
     * Switch to the given URI. Empty / blank → disconnect everything.
     *
     * Returns `Result.success` when the URI parsed and a client was created
     * (the WebSocket may still be in-flight). Returns `Result.failure` for an
     * unparseable URI so the caller (Settings) can avoid persisting bad input.
     */
    fun setUri(uri: String): Result<Unit> {
        val trimmed = uri.trim()

        if (trimmed.isBlank()) {
            disconnect()
            keystore.delete(KEY_NWC_URI)
            _savedUri.value = ""
            return Result.success(Unit)
        }
        // No-op if we're already on this exact URI — avoids tearing down a
        // healthy connection when SettingsViewModel re-emits the same value.
        if (trimmed == currentUri && _client.value != null) return Result.success(Unit)

        return runCatching {
            // Construct first — if the URI is malformed, NWCClient.init throws and we keep
            // the existing connection alive instead of dropping the user offline on a typo.
            val newClient = NWCClient(trimmed, httpClient, gson)
            disconnect()
            newClient.connect()
            _client.value = newClient
            currentUri = trimmed
            _lastError.value = null
            keystore.save(KEY_NWC_URI, trimmed)
            _savedUri.value = trimmed
            startPolling(newClient)
            startWatchdog(newClient)
        }.onFailure {
            Timber.w(it, "NWCManager.setUri failed")
            _lastError.value = it.message ?: "Failed to parse NWC URI"
        }
    }

    /**
     * Reconnects a saved wallet whose socket died while the app was in the background.
     * The watchdog gives up after a few tries, so this runs whenever the app returns.
     */
    fun reconnectIfNeeded() {
        val uri = _savedUri.value
        if (uri.isBlank()) return
        val live = _client.value
        if (live != null && live.isConnected.value) return
        currentUri = ""
        setUri(uri)
    }

    /** The balance is only looked up while the app is on screen. */
    @Volatile var inBackground = false

    fun disconnect() {
        pollJob?.cancel()
        pollJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        _client.value?.disconnect()
        _client.value = null
        _balanceSats.value = null
        currentUri = ""
    }

    /** Manual refresh (Wallet screen pull-to-refresh / opening the screen). */
    fun refreshBalance() {
        val c = _client.value ?: return
        scope.launch {
            runCatching { c.getBalance() }
                .onSuccess { _balanceSats.value = it; _lastError.value = null }
                .onFailure { Timber.w(it, "NWCManager.refreshBalance"); _lastError.value = it.message }
        }
    }

    /**
     * Payments over [FREE_UP_TO_SATS] need the fingerprint, face or screen lock first, as in most
     * Nostr wallets: small zaps stay one tap, larger ones can't be sent by whoever holds the phone.
     * [checked] when the screen asking already did that check.
     */
    suspend fun payInvoice(bolt11: String, checked: Boolean = false): Result<String> {
        val c = _client.value ?: return Result.failure(NWCClient.Error.NotConnected)
        val msats = Bolt11.amountMsats(bolt11)
        if (!checked && (msats == null || msats / 1000 > FREE_UP_TO_SATS)) {
            val what = msats?.let { "Send ${it / 1000} sats" } ?: "Send this payment"
            if (!net.minipod.android.core.auth.BiometricGate.check(what, "Confirm to send this payment"))
                return Result.failure(Exception("Payment cancelled"))
        }
        return runCatching { c.payInvoice(bolt11) }.also {
            // Refresh balance after a payment in either outcome — failures sometimes
            // succeed at the wallet level after a timeout, and successes obviously change balance.
            refreshBalance()
        }
    }

    suspend fun makeInvoice(amountSats: Long, description: String): Result<String> {
        val c = _client.value ?: return Result.failure(NWCClient.Error.NotConnected)
        return runCatching { c.makeInvoice(amountSats, description) }
    }

    private fun startPolling(client: NWCClient) {
        pollJob?.cancel()
        pollJob = scope.launch {
            // Initial fetch immediately so the UI has a balance to show.
            runCatching { client.getBalance() }
                .onSuccess { _balanceSats.value = it }
                .onFailure { Timber.w(it, "NWCManager initial getBalance"); _lastError.value = it.message }

            while (true) {
                delay(30_000)
                if (_client.value !== client) break  // we got switched out
                if (inBackground) continue
                runCatching { client.getBalance() }
                    .onSuccess { _balanceSats.value = it; _lastError.value = null }
                    .onFailure { Timber.w(it, "NWCManager poll getBalance"); _lastError.value = it.message }
            }
        }
    }

    /**
     * Watch the client's WebSocket health. When the socket goes down (network
     * blip, relay drop) we retry connect a few times so balance polling can
     * resume without the user having to re-paste the URI.
     */
    private fun startWatchdog(client: NWCClient) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            var attempt = 0
            // The flow emits its initial `false` synchronously before the WebSocket
            // handshake completes — only treat *transitions* false-after-connected
            // as drops worth reconnecting from.
            var sawConnected = false
            client.isConnected.collect { connected ->
                if (_client.value !== client) return@collect
                if (connected) { attempt = 0; sawConnected = true; return@collect }
                if (!sawConnected) return@collect
                if (attempt >= 5) return@collect
                attempt++
                val backoff = (1_000L * (1 shl (attempt - 1))).coerceAtMost(30_000L)
                delay(backoff)
                if (_client.value !== client) return@collect
                runCatching { client.connect() }
                    .onFailure { Timber.w(it, "NWCManager reconnect attempt $attempt") }
            }
        }
    }
}
