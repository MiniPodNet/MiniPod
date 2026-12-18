package net.minipod.android.presentation.settings

import android.content.SharedPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import net.minipod.android.core.nostr.DefaultRelays
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.ui.theme.AppThemeOption
import net.minipod.android.ui.theme.ColorMode

data class SettingsUiState(
    val relays: List<String> = DefaultRelays.urls,
    val useDefaultRelays: Boolean = true,
    val connectedCount: Int = 0,
    val relayStatusByUrl: Map<String, Boolean> = emptyMap(),
    val lightningAddress: String = "",
    val theme: AppThemeOption = AppThemeOption.Green,
    val colorMode: ColorMode = ColorMode.Dark
)

class SettingsViewModel(
    private val relayPool: RelayPool,
    private val prefs: SharedPreferences
) : ViewModel() {

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState

    init {
        restoreDefaultColorModeIfNeeded()

        val savedRelays = normalizeRelays(
            prefs.getString("relays", null)
                ?.split("\n")
                ?: DefaultRelays.urls
        )
        val useDefault = prefs.getBoolean("useDefaultRelays", true)
        val theme = AppThemeOption.fromName(prefs.getString("theme", null))
        val mode = ColorMode.fromName(prefs.getString("colorMode", null))
        _uiState.value = _uiState.value.copy(
            relays = savedRelays,
            useDefaultRelays = useDefault,
            lightningAddress = prefs.getString("lightningAddress", "") ?: "",
            theme = theme,
            colorMode = mode
        )
        if (savedRelays != prefs.getString("relays", null)?.split("\n")) {
            saveRelays(savedRelays)
        }

        viewModelScope.launch {
            relayPool.connectedCount.collect { count ->
                _uiState.value = _uiState.value.copy(connectedCount = count)
            }
        }
        viewModelScope.launch {
            relayPool.relayStatusByUrl.collect { status ->
                _uiState.value = _uiState.value.copy(relayStatusByUrl = status)
            }
        }

        // The public feed must work without login. Do not rely only on Application.onCreate:
        // logout, process restore, or bad persisted relay prefs can leave the shared pool idle.
        relayPool.connect(activeRelays)
    }

    val activeRelays: List<String>
        get() = if (_uiState.value.useDefaultRelays) {
            DefaultRelays.urls
        } else {
            _uiState.value.relays.ifEmpty { DefaultRelays.urls }
        }

    /** Sets the user's own relay list. */
    fun editRelays(relays: List<String>) {
        if (relays.isEmpty()) return
        _uiState.value = _uiState.value.copy(relays = relays, useDefaultRelays = false)
        prefs.edit().putBoolean("useDefaultRelays", false).apply()
        saveRelays(relays)
        reconnect()
    }

    /** Back to MiniPod's relays, including any change to them in a later version. */
    fun useDefaults() {
        _uiState.value = _uiState.value.copy(relays = DefaultRelays.urls, useDefaultRelays = true)
        prefs.edit().putBoolean("useDefaultRelays", true).apply()
        saveRelays(DefaultRelays.urls)
        reconnect()
    }

    fun saveLightningAddress(addr: String) {
        _uiState.value = _uiState.value.copy(lightningAddress = addr)
        prefs.edit().putString("lightningAddress", addr).apply()
    }

    private fun restoreDefaultColorModeIfNeeded() {
        if (prefs.getBoolean("darkGreenDefaultRestored", false)) return

        val savedMode = prefs.getString("colorMode", null)
        if (ColorMode.Light.name.equals(savedMode, ignoreCase = true)) {
            prefs.edit()
                .putString("colorMode", ColorMode.Dark.name)
                .putBoolean("darkGreenDefaultRestored", true)
                .apply()
            return
        }

        prefs.edit().putBoolean("darkGreenDefaultRestored", true).apply()
    }

    private fun saveRelays(relays: List<String>) {
        prefs.edit().putString("relays", relays.joinToString("\n")).apply()
    }

    private fun reconnect() {
        relayPool.disconnectAll()
        relayPool.connect(activeRelays)
    }

    private fun normalizeRelays(relays: List<String>): List<String> {
        val normalized = relays
            .map { it.trim() }
            .filter { isValidRelayUrl(it) && it.trimEnd('/') !in DefaultRelays.dead }
            .distinct()
        return normalized.ifEmpty { DefaultRelays.urls }
    }

    private fun isValidRelayUrl(url: String): Boolean {
        return net.minipod.android.core.nostr.RelayURLValidator.isAllowed(url)
    }
}
