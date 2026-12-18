package net.minipod.android.presentation.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import net.minipod.android.core.auth.KeyManager
import net.minipod.android.core.nostr.RelayPool

data class AuthUiState(
    val isLoggedIn:     Boolean = false,
    val publicKeyNpub:  String  = "",
    val publicKeyHex:   String  = "",
    val isLoading:      Boolean = false,
    val error:          String? = null,
    val bunkerAuthUrl:  String? = null
)

class AuthViewModel(
    private val keyManager: KeyManager,
    private val relayPool:  RelayPool,
    private val sessionCleaner: net.minipod.android.core.auth.SessionCleaner
) : ViewModel() {

    private val _uiState = MutableStateFlow(AuthUiState())
    val uiState: StateFlow<AuthUiState> = _uiState

    init {
        viewModelScope.launch {
            keyManager.isLoggedIn.collectLatest { loggedIn ->
                _uiState.value = _uiState.value.copy(
                    isLoggedIn    = loggedIn,
                    publicKeyNpub = keyManager.publicKeyNpub.value,
                    publicKeyHex  = keyManager.publicKeyHex.value
                )
                if (loggedIn) relayPool.ensureConnected()
            }
        }
    }

    fun loginWithNsec(nsec: String) {
        if (nsec.isBlank()) { setError("Please enter your nsec key"); return }
        _uiState.value = _uiState.value.copy(isLoading = true, error = null)
        keyManager.loginWithNsec(nsec).fold(
            onSuccess = { _uiState.value = _uiState.value.copy(isLoading = false) },
            onFailure = { _uiState.value = _uiState.value.copy(isLoading = false, error = it.message) }
        )
    }

    fun generateAndLogin() {
        _uiState.value = _uiState.value.copy(isLoading = true, error = null)
        keyManager.generateAndLogin().fold(
            onSuccess = { _uiState.value = _uiState.value.copy(isLoading = false) },
            onFailure = { _uiState.value = _uiState.value.copy(isLoading = false, error = it.message) }
        )
    }

    fun loginWithBunker(uri: String) {
        val trimmed = uri.trim()
        if (!trimmed.startsWith("bunker://")) { setError("URI must start with bunker://"); return }
        _uiState.value = _uiState.value.copy(isLoading = true, error = null, bunkerAuthUrl = null)
        viewModelScope.launch {
            keyManager.loginWithBunker(
                trimmed,
                onAuthUrl = { url ->
                    // Signer needs browser approval: show the link but keep waiting to connect.
                    _uiState.value = _uiState.value.copy(isLoading = true, error = null, bunkerAuthUrl = url)
                }
            ).fold(
                onSuccess = { _uiState.value = _uiState.value.copy(isLoading = false, bunkerAuthUrl = null) },
                onFailure = { e ->
                    _uiState.value = _uiState.value.copy(isLoading = false, error = e.message)
                }
            )
        }
    }

    /** Signs in with a signer on another device that answered the invitation. */
    fun loginWithSigner(client: net.minipod.android.core.nostr.Nip46Client, secret: String) {
        _uiState.value = _uiState.value.copy(isLoading = true, error = null, bunkerAuthUrl = null)
        client.onAuthChallenge = { url -> _uiState.value = _uiState.value.copy(bunkerAuthUrl = url) }
        viewModelScope.launch {
            keyManager.loginWithSigner(client, secret).fold(
                onSuccess = { _uiState.value = _uiState.value.copy(isLoading = false, bunkerAuthUrl = null) },
                onFailure = { e -> _uiState.value = _uiState.value.copy(isLoading = false, error = e.message) }
            )
        }
    }

    /** A new account, signed in at once. Returns false if the key couldn't be kept. */
    fun createAccount(): Boolean = keyManager.generateAndLogin()
        .onFailure { setError("Couldn't save your key on this device. Please try again.") }.isSuccess

    fun fail(message: String) = setError(message)
    fun setBusy(busy: Boolean) { _uiState.value = _uiState.value.copy(isLoading = busy) }

    /** NIP-55 login via an on-device signer (Amber). [pubkey] hex/npub, [signerPackage] the signer app. */
    fun loginWithAmber(pubkey: String, signerPackage: String) {
        if (pubkey.isBlank()) { setError("Signer didn't return a public key"); return }
        _uiState.value = _uiState.value.copy(isLoading = true, error = null)
        keyManager.loginWithAmber(pubkey, signerPackage).fold(
            onSuccess = { _uiState.value = _uiState.value.copy(isLoading = false) },
            onFailure = { _uiState.value = _uiState.value.copy(isLoading = false, error = it.message) }
        )
    }

    fun logout() {
        sessionCleaner.signOut()
        // Keep the public relay pool alive: the feed is usable without login.
        relayPool.ensureConnected()
    }

    /** Signs out and removes listening history and cached audio from this phone. */
    fun deleteAllLocalData(onDone: () -> Unit) {
        viewModelScope.launch {
            sessionCleaner.deleteAllLocalData()
            relayPool.ensureConnected()
            onDone()
        }
    }

    /** Returns the current nsec for reveal/copy. Caller decides when to show it (e.g. after a confirm). */
    fun currentNsec(): String? = keyManager.currentNsec()

    fun clearError() { _uiState.value = _uiState.value.copy(error = null) }

    private fun setError(msg: String) {
        _uiState.value = _uiState.value.copy(isLoading = false, error = msg)
    }
}
