package net.minipod.android.presentation.settings

import net.minipod.android.core.wallet.LegacyEcashRecovery
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.AddLink
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CurrencyBitcoin
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Hexagon
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Wallet
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.minipod.android.core.nostr.NWCManager
import net.minipod.android.presentation.auth.AuthViewModel
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.ToastType
import net.minipod.android.presentation.components.rememberHaptics
import net.minipod.android.ui.theme.LocalAppColors
import net.minipod.android.ui.theme.fade
import org.koin.compose.koinInject

private val WalletYellow = Color(0xFFFFD84F)
private val WalletGreen  = Color(0xFF22C55E)

private enum class NwcProvider(
    val displayName: String,
    val tagline: String,
    val icon: ImageVector,
    val accentColor: Color,
    val setupUrl: String?,
    val instructions: String
) {
    Alby(
        displayName = "Alby Hub",
        tagline = "Self-custodial, popular with Nostr",
        icon = Icons.Default.Hexagon,
        accentColor = Color(0xFFFFCC00),
        setupUrl = "https://albyhub.com",
        instructions = "In Alby Hub, go to Connections → Add Connection → copy the NWC URI."
    ),
    Coinos(
        displayName = "Coinos",
        tagline = "Free & easy, great for beginners",
        icon = Icons.Default.CurrencyBitcoin,
        accentColor = Color(0xFFF7931A),
        setupUrl = "https://coinos.io",
        instructions = "In Coinos, go to Settings → Nostr Wallet Connect and copy your URI."
    ),
    WalletOfSatoshi(
        displayName = "Wallet of Satoshi",
        tagline = "Simple mobile Lightning wallet",
        icon = Icons.Default.Wallet,
        accentColor = Color(0xFF3AD29F),
        setupUrl = "https://www.walletofsatoshi.com",
        instructions = "In Wallet of Satoshi, go to Receive → Payment Links → enable Nostr Wallet Connect."
    ),
    Custom(
        displayName = "Other Wallet",
        tagline = "Any wallet that supports NWC",
        icon = Icons.Default.AddLink,
        accentColor = Color(0xFFFFD84F),
        setupUrl = null,
        instructions = "Open your wallet's settings and find the Nostr Wallet Connect (NWC) section to copy your URI."
    );

    companion object {
        fun detect(uri: String): NwcProvider? {
            val lower = uri.lowercase()
            return when {
                lower.contains("albyhub") || lower.contains("alby.guide") -> Alby
                lower.contains("coinos") -> Coinos
                lower.contains("walletofsatoshi") -> WalletOfSatoshi
                else -> null
            }
        }
    }
}

@Composable
fun WalletSettingsScreen(
    onBack: () -> Unit,
    onOpenWallet: () -> Unit,
    onOpenEcashRecovery: () -> Unit,
    settingsVm: SettingsViewModel,
    authVm: AuthViewModel
) {
    val state by settingsVm.uiState.collectAsState()
    val colors = LocalAppColors.current
    val nwcManager: NWCManager = koinInject()
    val nwcClient by nwcManager.client.collectAsState()
    val savedNwcUri by nwcManager.savedUri.collectAsState()
    val nwcLastError by nwcManager.lastError.collectAsState()
    // The persisted URI tells us the user has tried to set one; the live client tells
    // us whether the socket is up. Show separate UI for the (URI but no client) case
    // so we don't claim "Connected" when the watchdog has given up.
    val isLive = nwcClient != null

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.appBg)
    ) {
        SettingsNavBar(title = "Wallet", onBack = onBack)

        // weight(1f) gives the scrollable column a bounded viewport (parent height − nav bar);
        // nesting fillMaxSize inside another fillMaxSize Column leaves verticalScroll without
        // a measured height and silently disables scrolling.
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (savedNwcUri.isNotBlank()) {
                ConnectedSection(
                    uri = savedNwcUri,
                    isLive = isLive,
                    lastError = nwcLastError,
                    onRetry = { nwcManager.setUri(savedNwcUri) },
                    onDisconnect = { nwcManager.setUri("") }
                )
            } else {
                ConnectSection(settingsVm = settingsVm, nwcManager = nwcManager)
            }

            if (savedNwcUri.isNotBlank()) {
                LinkRow(
                    icon = Icons.Default.AccountBalanceWallet,
                    title = "Balance and payments",
                    subtitle = "From your connected wallet",
                    onOpen = onOpenWallet
                )
            }

            val recovery: LegacyEcashRecovery = koinInject()
            if (remember { recovery.hasBalance() }) {
                LinkRow(
                    icon = Icons.Default.AccountBalanceWallet,
                    title = "Recover old eCash",
                    subtitle = "An earlier version left eCash on this phone",
                    onOpen = onOpenEcashRecovery
                )
            }

            LightningAddressSection(state = state, settingsVm = settingsVm)

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun ConnectedSection(
    uri: String,
    isLive: Boolean,
    lastError: String?,
    onRetry: () -> Unit,
    onDisconnect: () -> Unit
) {
    val colors = LocalAppColors.current
    val toasts = LocalToastStore.current
    val haptics = rememberHaptics()
    val provider = NwcProvider.detect(uri)

    Card {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Badge(
                    icon = if (isLive) Icons.Default.CheckCircle else Icons.Default.WarningAmber,
                    color = if (isLive) WalletGreen else colors.errorRed
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        if (isLive) "Wallet Connected" else "Wallet Offline",
                        fontSize = 15.sp, fontWeight = FontWeight.Medium, color = colors.textPrimary
                    )
                    Text(
                        when {
                            !isLive -> lastError ?: "Could not reach the wallet relay"
                            else    -> provider?.let { "${it.displayName} · NWC" } ?: "Nostr Wallet Connect (NWC)"
                        },
                        fontSize = 12.sp,
                        color = if (isLive) colors.textSecondary else colors.errorRed.copy(alpha = 0.85f)
                    )
                }
                Text(
                    "Disconnect",
                    fontSize = 13.sp, fontWeight = FontWeight.Medium,
                    color = Color.Red.copy(alpha = 0.75f),
                    modifier = Modifier.clickable {
                        haptics.light()
                        onDisconnect()
                        toasts.show("Wallet disconnected", ToastType.Info)
                    }
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.borderBase.copy(alpha = 0.1f))
                    .padding(10.dp)
            ) {
                Text(
                    uri,
                    fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                    color = colors.textSecondary.fade(by = 0.45f),
                    maxLines = 2, overflow = TextOverflow.MiddleEllipsis
                )
            }

            if (!isLive) {
                PillButton(
                    label = "Retry connection",
                    leadingIcon = Icons.Default.Bolt,
                    color = WalletYellow,
                    background = WalletYellow.copy(alpha = 0.12f),
                    border = WalletYellow.copy(alpha = 0.3f),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        haptics.light()
                        onRetry()
                    }
                )
            }
        }
    }

    InfoBanner(
        icon = Icons.Default.Bolt,
        color = if (isLive) WalletGreen else colors.errorRed,
        text = if (isLive)
            "Your wallet is connected via Nostr Wallet Connect. Others can send you zaps and payments flow through your connected wallet."
        else
            "The saved NWC URI is configured but the wallet relay is unreachable. Check that your wallet is online and tap Retry."
    )
}

@Composable
private fun ConnectSection(settingsVm: SettingsViewModel, nwcManager: NWCManager) {
    val colors = LocalAppColors.current
    val toasts = LocalToastStore.current
    val haptics = rememberHaptics()

    var selectedProvider by remember { mutableStateOf<NwcProvider?>(null) }
    var isEditing by remember { mutableStateOf(false) }
    var nwcInput by remember { mutableStateOf("") }

    Card {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Badge(icon = Icons.Default.Bolt, color = WalletYellow)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Connect Lightning Wallet", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = colors.textPrimary)
                    Text("Choose a wallet to connect via NWC", fontSize = 12.sp, color = colors.textSecondary)
                }
            }

            // Provider picker
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                NwcProvider.values().forEach { provider ->
                    ProviderRow(
                        provider = provider,
                        isSelected = selectedProvider == provider,
                        onTap = {
                            haptics.light()
                            selectedProvider = if (selectedProvider == provider) null else provider
                            if (selectedProvider != provider) isEditing = false
                        }
                    )
                }
            }

            AnimatedVisibility(
                visible = selectedProvider != null,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                selectedProvider?.let { provider ->
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        HorizontalDivider(color = colors.borderBase.copy(alpha = 0.4f))
                        Text(provider.instructions, fontSize = 12.sp, color = colors.textSecondary.fade(by = 0.8f))
                        provider.setupUrl?.let { url ->
                            ProviderLink(provider = provider, url = url)
                        }
                    }
                }
            }

            HorizontalDivider(color = colors.borderBase.copy(alpha = 0.4f))

            // NWC URI input
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("NWC Connection URI", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = colors.textSecondary)

                if (isEditing) {
                    OutlinedTextField(
                        value = nwcInput,
                        onValueChange = { nwcInput = it },
                        placeholder = { Text("nostr+walletconnect://...", color = colors.textSecondary.fade(by = 0.5f), fontSize = 12.sp, fontFamily = FontFamily.Monospace) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = WalletYellow.copy(alpha = 0.55f),
                            unfocusedBorderColor = colors.borderBase,
                            cursorColor = colors.accent,
                            focusedTextColor = colors.textPrimary,
                            unfocusedTextColor = colors.textPrimary,
                            focusedContainerColor = colors.borderBase.copy(alpha = 0.12f),
                            unfocusedContainerColor = colors.borderBase.copy(alpha = 0.12f)
                        )
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        PillButton(
                            label = "Cancel",
                            color = colors.textSecondary,
                            background = colors.borderBase.copy(alpha = 0.12f),
                            border = Color.Transparent,
                            modifier = Modifier.weight(1f),
                            onClick = { isEditing = false; nwcInput = "" }
                        )
                        val canConnect = nwcInput.startsWith("nostr+walletconnect://")
                        PillButton(
                            label = "Connect",
                            color = WalletYellow,
                            background = WalletYellow.copy(alpha = 0.12f),
                            border = WalletYellow.copy(alpha = 0.3f),
                            modifier = Modifier.weight(1f),
                            enabled = canConnect,
                            onClick = {
                                val trimmed = nwcInput.trim()
                                if (!trimmed.startsWith("nostr+walletconnect://")) return@PillButton
                                val result = nwcManager.setUri(trimmed)
                                if (result.isFailure) {
                                    toasts.show(
                                        result.exceptionOrNull()?.message ?: "Invalid NWC URI",
                                        ToastType.Error
                                    )
                                    return@PillButton
                                }
                                val lud16 = parseNwcLightningAddress(trimmed)
                                if (lud16 != null && settingsVm.uiState.value.lightningAddress.isBlank()) {
                                    settingsVm.saveLightningAddress(lud16)
                                    toasts.show("Wallet connected! Lightning address auto-filled.", ToastType.Success)
                                } else {
                                    toasts.show("Wallet connected via NWC.", ToastType.Success)
                                }
                                haptics.light()
                                isEditing = false
                                nwcInput = ""
                            }
                        )
                    }
                } else {
                    PillButton(
                        label = "Paste NWC URI",
                        leadingIcon = Icons.Default.AddLink,
                        color = WalletYellow,
                        background = WalletYellow.copy(alpha = 0.1f),
                        border = WalletYellow.copy(alpha = 0.25f),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { nwcInput = ""; isEditing = true }
                    )
                }
            }
        }
    }

    InfoBanner(
        icon = Icons.Default.Info, color = WalletYellow,
        text = "NWC (Nostr Wallet Connect) is the standard way to connect a Lightning wallet to Nostr apps. Choose a wallet above, get your NWC URI, then paste it here."
    )
}

@Composable
private fun ProviderRow(provider: NwcProvider, isSelected: Boolean, onTap: () -> Unit) {
    val colors = LocalAppColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (isSelected) provider.accentColor.copy(alpha = 0.07f) else colors.borderBase.copy(alpha = 0.06f))
            .border(
                0.6.dp,
                if (isSelected) provider.accentColor.copy(alpha = 0.25f) else colors.borderBase.copy(alpha = 0.15f),
                RoundedCornerShape(10.dp)
            )
            .clickable { onTap() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(provider.accentColor.copy(alpha = if (isSelected) 0.2f else 0.1f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(provider.icon, contentDescription = null, tint = provider.accentColor, modifier = Modifier.size(15.dp))
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(provider.displayName, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = colors.textPrimary)
            Text(provider.tagline, fontSize = 12.sp, color = colors.textSecondary)
        }
        Icon(
            if (isSelected) Icons.Default.CheckCircle else Icons.Default.ChevronRight,
            contentDescription = null,
            tint = if (isSelected) provider.accentColor else colors.textSecondary.fade(by = 0.4f),
            modifier = Modifier.size(if (isSelected) 16.dp else 12.dp)
        )
    }
}

@Composable
private fun ProviderLink(provider: NwcProvider, url: String) {
    val context = LocalContext.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .background(provider.accentColor.copy(alpha = 0.1f))
            .border(0.6.dp, provider.accentColor.copy(alpha = 0.25f), RoundedCornerShape(9.dp))
            .clickable {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }
            }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(Icons.Default.OpenInNew, contentDescription = null, tint = provider.accentColor, modifier = Modifier.size(12.dp))
        Text("Open ${provider.displayName}", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = provider.accentColor, modifier = Modifier.weight(1f))
        Icon(Icons.Default.ChevronRight, contentDescription = null, tint = provider.accentColor, modifier = Modifier.size(11.dp))
    }
}

@Composable
private fun LightningAddressSection(state: SettingsUiState, settingsVm: SettingsViewModel) {
    val colors = LocalAppColors.current
    val toasts = LocalToastStore.current

    var isEditing by remember { mutableStateOf(false) }
    var lightningInput by remember { mutableStateOf("") }

    Card {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Badge(icon = Icons.Default.Bolt, color = WalletYellow)
                Text("Lightning Address", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = colors.textPrimary)
            }

            if (isEditing) {
                OutlinedTextField(
                    value = lightningInput,
                    onValueChange = { lightningInput = it },
                    placeholder = { Text("you@wallet.com", color = colors.textSecondary.fade(by = 0.5f)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Done),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = WalletYellow.copy(alpha = 0.55f),
                        unfocusedBorderColor = colors.borderBase,
                        cursorColor = colors.accent,
                        focusedTextColor = colors.textPrimary,
                        unfocusedTextColor = colors.textPrimary,
                        focusedContainerColor = colors.borderBase.copy(alpha = 0.12f),
                        unfocusedContainerColor = colors.borderBase.copy(alpha = 0.12f)
                    )
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    PillButton(
                        label = "Cancel",
                        color = colors.textSecondary,
                        background = colors.borderBase.copy(alpha = 0.12f),
                        border = Color.Transparent,
                        modifier = Modifier.weight(1f),
                        onClick = { isEditing = false; lightningInput = "" }
                    )
                    PillButton(
                        label = "Save",
                        color = WalletYellow,
                        background = WalletYellow.copy(alpha = 0.12f),
                        border = WalletYellow.copy(alpha = 0.3f),
                        modifier = Modifier.weight(1f),
                        enabled = lightningInput.trim().isNotEmpty(),
                        onClick = {
                            val trimmed = lightningInput.trim()
                            settingsVm.saveLightningAddress(trimmed)
                            isEditing = false
                            lightningInput = ""
                            toasts.show(if (trimmed.isEmpty()) "Lightning address cleared" else "Lightning address saved", ToastType.Success)
                        }
                    )
                }
            } else {
                val addr = state.lightningAddress.trim()
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.borderBase.copy(alpha = 0.12f))
                        .padding(12.dp)
                ) {
                    Text(
                        if (addr.isEmpty()) "Not set" else addr,
                        fontSize = 14.sp,
                        color = if (addr.isEmpty()) colors.textSecondary.fade(by = 0.4f) else colors.textSecondary
                    )
                }
                PillButton(
                    label = if (addr.isEmpty()) "Add Address" else "Edit Address",
                    leadingIcon = if (addr.isEmpty()) Icons.Default.Add else Icons.Default.Edit,
                    color = WalletYellow,
                    background = WalletYellow.copy(alpha = 0.1f),
                    border = WalletYellow.copy(alpha = 0.25f),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        lightningInput = state.lightningAddress
                        isEditing = true
                    }
                )
            }
        }
    }

    InfoBanner(
        icon = Icons.Default.Bolt, color = WalletYellow,
        text = "Your Lightning address lets others send you zaps (Bitcoin tips). Auto-filled when you connect via NWC."
    )
}

@Composable
private fun LinkRow(icon: ImageVector, title: String, subtitle: String, onOpen: () -> Unit) {
    val colors = LocalAppColors.current
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpen() }
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Badge(icon = icon, color = colors.accent)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = colors.textPrimary)
                    Text(subtitle, fontSize = 12.sp, color = colors.textSecondary)
                }
                Icon(Icons.Default.ChevronRight, contentDescription = null, tint = colors.textSecondary.fade(by = 0.4f), modifier = Modifier.size(12.dp))
            }
        }
    }
}

// ── Helpers ───────────────────────────────────────────────────────────────────

@Composable
private fun Card(content: @Composable () -> Unit) {
    val colors = LocalAppColors.current
    val isDark = colors.isDark
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.cardBg.copy(alpha = if (isDark) 0.88f else 0.97f))
            .border(0.6.dp, colors.borderBase.copy(alpha = if (isDark) 0.3f else 0.22f), RoundedCornerShape(14.dp))
    ) {
        content()
    }
}

@Composable
private fun Badge(icon: ImageVector, color: Color) {
    Box(
        modifier = Modifier
            .size(30.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(color.copy(alpha = 0.15f)),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(14.dp))
    }
}

@Composable
private fun InfoBanner(icon: ImageVector, color: Color, text: String) {
    val colors = LocalAppColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(color.copy(alpha = 0.07f))
            .border(0.6.dp, color.copy(alpha = 0.18f), RoundedCornerShape(10.dp))
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top
    ) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(13.dp))
        Text(text, fontSize = 12.sp, color = colors.textSecondary.fade(by = 0.85f))
    }
}

@Composable
private fun PillButton(
    label: String,
    color: Color,
    background: Color,
    border: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(background)
            .border(0.6.dp, border, RoundedCornerShape(10.dp))
            .clickable(enabled = enabled) { onClick() }
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leadingIcon != null) {
            Icon(leadingIcon, contentDescription = null, tint = color.copy(alpha = if (enabled) 1f else 0.4f), modifier = Modifier.size(13.dp))
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            label,
            fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            color = color.copy(alpha = if (enabled) 1f else 0.4f)
        )
    }
}

private fun parseNwcLightningAddress(uri: String): String? {
    return runCatching {
        val parsed = Uri.parse(uri) ?: return@runCatching null
        parsed.getQueryParameter("lud16")?.takeIf { it.isNotBlank() }
    }.getOrNull()
}
