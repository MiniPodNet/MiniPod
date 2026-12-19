package net.minipod.android.presentation.mp

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.ArrowOutward
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PrivacyTip
import androidx.compose.material.icons.outlined.RemoveCircleOutline
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Wallet
import androidx.compose.material.icons.outlined.WifiTethering
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.launch
import net.minipod.android.core.auth.BiometricGate
import net.minipod.android.core.auth.KeyManager
import net.minipod.android.core.auth.LoginMethod
import net.minipod.android.core.auth.SessionCleaner
import net.minipod.android.core.nostr.NWCManager
import net.minipod.android.core.nostr.NostrName
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.core.services.BlockList
import net.minipod.android.core.services.ProfileService
import net.minipod.android.core.wallet.LegacyEcashRecovery
import net.minipod.android.domain.models.UserProfile
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.ToastType
import net.minipod.android.presentation.profile.ProfileViewModel
import net.minipod.android.presentation.settings.LegalDocument
import net.minipod.android.presentation.settings.LegalScreen
import net.minipod.android.presentation.settings.SettingsViewModel
import net.minipod.android.presentation.wallet.LegacyEcashRecoveryScreen
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

// Settings, Keys, Wallet, Relays, Blocked people and About. Mirrors iOS MPSettingsView.swift.

private val okGreen = Color(0xFF34C759)

private enum class SettingsPage(val title: String) {
    Home("Settings"), Keys("Account key"), Wallet("Wallet"), Relays("Servers"), Blocked("Blocked people"), About("About"), Talk("Ask"),
    Terms(""), Privacy(""), Community(""), Ecash(""), Backup("")
}

@Composable
fun MPSettingsScreen(settingsVM: SettingsViewModel, onDone: () -> Unit) {
    var page by remember { mutableStateOf(SettingsPage.Home) }
    var question by remember { mutableStateOf<SettingsQuestion?>(null) }
    val back = { page = when (page) { SettingsPage.Ecash -> SettingsPage.Wallet; SettingsPage.Backup -> SettingsPage.Keys; else -> SettingsPage.Home } }
    BackHandler(page != SettingsPage.Home) { back() }
    when (page) {
        SettingsPage.Terms -> LegalScreen(LegalDocument.Terms, back)
        SettingsPage.Privacy -> LegalScreen(LegalDocument.Privacy, back)
        SettingsPage.Community -> LegalScreen(LegalDocument.Community, back)
        SettingsPage.Ecash -> LegacyEcashRecoveryScreen(back)
        SettingsPage.Backup -> MPEncryptedBackupPage(back)
        else -> MPSheetPage(page.title, leading = if (page == SettingsPage.Home) null else "Back", onLeading = back, trailing = "Done", onTrailing = onDone) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 40.dp),
                verticalArrangement = Arrangement.spacedBy(if (page == SettingsPage.Home) 8.dp else 14.dp)
            ) {
                when (page) {
                    SettingsPage.Keys -> KeysPage { page = SettingsPage.Backup }
                    SettingsPage.Wallet -> WalletPage(settingsVM) { page = SettingsPage.Ecash }
                    SettingsPage.Relays -> RelaysPage(settingsVM)
                    SettingsPage.Blocked -> BlockedPage()
                    SettingsPage.About -> AboutPage()
                    SettingsPage.Talk -> TalkMemoryPage()
                    else -> HomePage(settingsVM, onOpen = { page = it }, onAsk = { question = it }, onDone = onDone)
                }
            }
        }
    }
    MPChoiceSheet(question, { question?.close?.invoke() }, { it.title }, { it.message }) { it.choices }
}

// region Building blocks

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    MPSectionLabel(title, Modifier.padding(start = 6.dp, top = 14.dp))
    Column(Modifier.fillMaxWidth().mpRow(22)) { content() }
}

@Composable
private fun RowDivider() = MPDivider(Modifier.padding(start = 52.dp))

@Composable
private fun SettingRow(icon: ImageVector, title: String, value: String = "", arrow: Boolean = false, destructive: Boolean = false, onClick: () -> Unit) {
    val palette = LocalMPPalette.current
    val tint = if (destructive) palette.destructive else palette.text
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).mpTap(onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(icon, null, tint = if (destructive) palette.destructive else palette.icon, modifier = Modifier.size(21.dp))
        Text(title, fontSize = 16.sp, color = tint, modifier = Modifier.weight(1f))
        if (value.isNotEmpty()) Text(value, fontSize = 14.sp, color = palette.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (arrow) Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = palette.secondaryText, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun Panel(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().mpRow(22).padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
}

@Composable
private fun PanelLabel(title: String, detail: String) {
    val palette = LocalMPPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = palette.text)
        Text(detail, fontSize = 14.sp, color = palette.secondaryText)
    }
}

@Composable
private fun WideButton(title: String, modifier: Modifier = Modifier, icon: ImageVector? = null, primary: Boolean = false, destructive: Boolean = false, busy: Boolean = false, onClick: () -> Unit) {
    if (primary) MPPrimaryButton(title, modifier, icon = icon, height = 48.dp, busy = busy, onClick = onClick)
    else MPGlassButton(title, modifier.fillMaxWidth(), icon, 48.dp, 16, FontWeight.SemiBold, destructive, onClick = onClick)
}

// endregion

@Composable
private fun HomePage(settingsVM: SettingsViewModel, onOpen: (SettingsPage) -> Unit, onAsk: (SettingsQuestion?) -> Unit, onDone: () -> Unit) {
    val palette = LocalMPPalette.current
    val toasts = LocalToastStore.current
    val keyManager: KeyManager = koinInject()
    val blockList: BlockList = koinInject()
    val nwc: NWCManager = koinInject()
    val cleaner: SessionCleaner = koinInject()
    val relayPool: RelayPool = koinInject()
    val scope = rememberCoroutineScope()
    val signedIn by keyManager.isLoggedIn.collectAsState()
    val npub by keyManager.publicKeyNpub.collectAsState()
    val method by keyManager.loginMethod.collectAsState()
    val blocked by blockList.blocked.collectAsState()
    val wallet by nwc.client.collectAsState()
    val settings by settingsVM.uiState.collectAsState()
    // An account made here whose key is only on this phone.
    val needsBackup = method == LoginMethod.GENERATED && npub !in MPStore.backedUp
    var asking by remember { mutableStateOf<String?>(null) }

    Section("Theme") {
        Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MPStyle.entries.forEach { style ->
                val on = MPStore.style == style
                Column(
                    Modifier.weight(1f).heightIn(min = 70.dp).clip(RoundedCornerShape(16.dp)).background(if (on) palette.glassSelected else Color.Transparent)
                        .border(1.dp, if (on) palette.playingRim else Color.Transparent, RoundedCornerShape(16.dp))
                        .semantics { selected = on }.mpTap { MPStore.pickStyle(style) },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)
                ) {
                    Box(Modifier.size(26.dp).clip(CircleShape).background(style.palette.accent).border(5.dp, style.palette.background, CircleShape).border(1.dp, palette.rim, CircleShape))
                    Text(style.displayName, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.text)
                }
            }
        }
    }
    if (signedIn) Section("Account") {
        SettingRow(Icons.Outlined.Key, "Account key", if (needsBackup) "Not backed up" else if (npub.length > 16) npub.take(10) + "…" + npub.takeLast(4) else npub, arrow = true) { onOpen(SettingsPage.Keys) }
        RowDivider()
        val address = settings.lightningAddress.trim()
        SettingRow(Icons.Outlined.Bolt, "Wallet", if (wallet != null) "Connected" else address.ifEmpty { "Not connected" }, arrow = true) { onOpen(SettingsPage.Wallet) }
        RowDivider()
        SettingRow(Icons.AutoMirrored.Outlined.Logout, "Sign out") { asking = "out" }
        RowDivider()
        SettingRow(Icons.Outlined.DeleteOutline, "Delete account from this device", destructive = true) { asking = "delete" }
    }
    if (signedIn) {
        val turnOn = rememberTurnOnNotifications()
        Section("Notifications") {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 52.dp)
                    .alpha(if (net.minipod.android.core.push.PushNotifications.available) 1f else 0.45f)
                    .mpTap { if (!net.minipod.android.core.push.PushNotifications.available) toasts.show(MPPushText.NO_PLAY_SERVICES, ToastType.Info) else if (net.minipod.android.core.push.PushNotifications.enabled) net.minipod.android.core.push.PushNotifications.turnOff() else turnOn() }
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(Icons.Outlined.Notifications, null, tint = palette.icon, modifier = Modifier.size(21.dp))
                Text("New private and group notes", fontSize = 16.sp, color = palette.text, modifier = Modifier.weight(1f))
                MPToggleKnob(net.minipod.android.core.push.PushNotifications.enabled)
            }
        }
        Text(if (net.minipod.android.core.push.PushNotifications.available) MPPushText.FOOTNOTE else MPPushText.NO_PLAY_SERVICES, fontSize = 12.5.sp, color = palette.secondaryText, modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 6.dp))
    }
    if (signedIn) Section("Ask") {
        SettingRow(Icons.Outlined.GraphicEq, "Memory and instructions", arrow = true) { onOpen(SettingsPage.Talk) }
    }
    // Only once someone is blocked.
    if (blocked.isNotEmpty()) Section("Safety") {
        SettingRow(Icons.Outlined.Block, "Blocked people", "${blocked.size}", arrow = true) { onOpen(SettingsPage.Blocked) }
    }
    Section("Network") {
        val relays = settingsVM.activeRelays
        SettingRow(Icons.Outlined.WifiTethering, "Connection", relays.count { settings.relayStatusByUrl[it] == true }.let { if (it == 0) "Offline" else "Connected · $it of ${relays.size} servers" }, arrow = true) { onOpen(SettingsPage.Relays) }
        RowDivider()
        TorRow()
    }
    Text(TOR_FOOTNOTE, fontSize = 12.5.sp, color = palette.secondaryText, modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 6.dp))
    Section("About") { SettingRow(Icons.Outlined.Info, "About MiniPod", arrow = true) { onOpen(SettingsPage.About) } }
    Section("Legal") {
        SettingRow(Icons.Outlined.Description, "Terms of Service", arrow = true) { onOpen(SettingsPage.Terms) }
        RowDivider()
        SettingRow(Icons.Outlined.PrivacyTip, "Privacy Policy", arrow = true) { onOpen(SettingsPage.Privacy) }
        RowDivider()
        SettingRow(Icons.Outlined.Shield, "Community Guidelines", arrow = true) { onOpen(SettingsPage.Community) }
    }

    fun signOut(deletingChats: Boolean) {
        val account = keyManager.publicKeyHex.value
        val switched = cleaner.signOut()
        val keysLeft = keyManager.keysLeftBehind
        relayPool.ensureConnected()
        scope.launch {
            val deleted = !deletingChats || cleaner.forget(account)
            toasts.show(
                if (keysLeft) "Signed out, but this phone wouldn't delete the key yet. MiniPod finishes deleting it the next time it opens."
                else if (!deleted) "Signed out, but some chats or drafts couldn't be deleted yet" else if (switched) "Signed out. Switched to your other account" else "Signed out",
                if (deleted && !keysLeft) ToastType.Info else ToastType.Error)
            onDone()
        }
    }
    val question = asking?.let { what ->
        SettingsQuestion(
            if (what == "out") "Sign out?" else "Delete account from this device?",
            when {
                what == "delete" -> "This permanently removes your keys and all local data from this device, including any old eCash balance you haven't recovered. Your Nostr profile on public relays is not affected."
                method == LoginMethod.BUNKER || method == LoginMethod.AMBER -> "You can sign back in with your signer."
                needsBackup -> "You haven't backed up your key. It will be removed from this device, and without a copy this account is lost for good. Open Account key first."
                else -> "Your private key will be removed from this device. Make sure you still have your copy, or you won't be able to sign back in."
            } + if (what == "out") " Your chats and drafts stay on this phone unless you delete them too. Some private chats are only kept here and can't come back once deleted." else "",
            if (what == "out") listOf(MPChoice("Sign out") { signOut(false) }, MPChoice("Sign out and delete chats", destructive = true) { signOut(true) })
            else listOf(MPChoice("Delete all data and sign out", destructive = true) {
                scope.launch {
                    val complete = cleaner.deleteAllLocalData()
                    relayPool.ensureConnected()
                    if (complete) toasts.show("Account deleted from this device", ToastType.Info)
                    else toasts.show("Account deleted, but some of it couldn't be removed from this phone. Try Delete account again, or clear MiniPod's storage in Android settings.", ToastType.Error)
                    onDone()
                }
            })
        ) { asking = null }
    }
    LaunchedEffect(asking) { onAsk(question) }
}

private class SettingsQuestion(val title: String, val message: String, val choices: List<MPChoice>, val close: () -> Unit)

/**
 * What Talk knows about the person, in their hands: their instructions, what it remembers, an off
 * switch and a way to forget everything. Mirrors iOS MPTalkMemoryView.
 */
@Composable
private fun TalkMemoryPage() {
    val palette = LocalMPPalette.current
    val toasts = LocalToastStore.current
    val keyManager: KeyManager = koinInject()
    val relayPool: RelayPool = koinInject()
    val pubkey by keyManager.publicKeyHex.collectAsState()
    val stored = net.minipod.android.core.audio.TalkMemory.data
    var instructions by remember { mutableStateOf(stored.instructions) }
    var memory by remember { mutableStateOf(stored.memory) }
    var keep by remember { mutableStateOf(stored.remember) }
    var confirmForget by remember { mutableStateOf(false) }
    val store = net.minipod.android.core.audio.TalkMemory
    fun fill() { instructions = store.data.instructions; memory = store.data.memory; keep = store.data.remember }
    fun save() {
        store.save(store.data.copy(instructions = instructions.take(2000), memory = memory.take(3000), remember = keep),
            keyManager.makePrivateSigner().getOrNull(), relayPool, MPStore.prefs)
        fill()
        toasts.show("Saved", ToastType.Success)
    }
    LaunchedEffect(pubkey) {
        store.load(pubkey, MPStore.prefs); fill()
        store.sync(keyManager.makePrivateSigner().getOrNull(), relayPool, MPStore.prefs); fill()
    }
    val changed = instructions != store.data.instructions || memory != store.data.memory || keep != store.data.remember

    PanelLabel("Instructions", "How Ask should answer you. For example: keep answers short, reply in Spanish, call me Sam.")
    MPTextField(instructions, { instructions = it }, "Your instructions", singleLine = false, fontSize = 15, minHeight = 110)
    Row(
        Modifier.fillMaxWidth().mpRow(18).semantics { selected = keep }.mpTap { keep = !keep }.padding(14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("Remember conversations", fontSize = 16.sp, color = palette.text)
            Text("After each conversation, Ask keeps the useful bits.", fontSize = 13.sp, color = palette.secondaryText)
        }
        MPToggleKnob(keep)
    }
    PanelLabel("What Ask remembers", "Change or remove anything. Ask updates this after each conversation.")
    MPTextField(memory, { memory = it }, "Nothing yet", singleLine = false, fontSize = 15, minHeight = 170)
    WideButton("Save", primary = changed) { if (changed) save() }
    if (!confirmForget) WideButton("Forget everything", destructive = true) { confirmForget = true }
    else Panel {
        PanelLabel("Forget everything?", "Ask forgets what it remembers about you and your instructions on this device now, and on your other devices once they next open Ask.")
        WideButton("Forget", destructive = true) { memory = ""; instructions = ""; save(); confirmForget = false }
        WideButton("Cancel") { confirmForget = false }
    }
    Text("Kept on this phone and on your relays, encrypted so only your key can read it. MiniPod's server keeps none of it. It's sent to Google Gemini while you talk.",
        fontSize = 13.sp, color = palette.secondaryText)
}

@Composable
private fun RelaysPage(settingsVM: SettingsViewModel) {
    val palette = LocalMPPalette.current
    val toasts = LocalToastStore.current
    val state by settingsVM.uiState.collectAsState()
    var address by remember { mutableStateOf("") }
    val relays = settingsVM.activeRelays
    Text("Your clips are sent to every relay here and read from all of them, so no single relay holds everything.", fontSize = 14.5.sp, color = palette.secondaryText, modifier = Modifier.padding(horizontal = 4.dp))
    Column(Modifier.fillMaxWidth().mpPanel(22.dp)) {
        relays.forEachIndexed { i, url ->
            if (i > 0) MPDivider(Modifier.padding(start = 38.dp))
            val on = state.relayStatusByUrl[url] == true
            Row(
                Modifier.fillMaxWidth().heightIn(min = 50.dp).semantics { stateDescription = if (on) "Connected" else "Not connected" }.padding(start = 16.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(if (on) okGreen else palette.secondaryText.copy(alpha = 0.5f)))
                Text(url.removePrefix("wss://"), fontSize = 15.5.sp, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Box(Modifier.size(40.dp).mpTap(enabled = relays.size > 1, label = "Remove $url") { settingsVM.editRelays(relays - url) }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.RemoveCircleOutline, null, tint = palette.secondaryText, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        MPTextField(
            address, { address = it }, "wss://relay.example.com", Modifier.weight(1f), minHeight = 48,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri)
        )
        Box(Modifier.heightIn(min = 48.dp).clip(CircleShape).background(palette.accent).mpTap {
            val url = address.trim().trimEnd('/')
            if (net.minipod.android.core.nostr.RelayURLValidator.isAllowed(url) && url !in relays) { settingsVM.editRelays(relays + url); address = "" }
            else toasts.show("That isn't a relay address that can be added", ToastType.Error)
        }.padding(horizontal = 18.dp), contentAlignment = Alignment.Center) { Text("Add", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = palette.onAccent) }
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        MPTextButton("Reset to MiniPod defaults", size = 15, weight = FontWeight.SemiBold) { settingsVM.useDefaults() }
    }
}

@Composable
private fun KeysPage(onBackup: () -> Unit) {
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    val keyManager: KeyManager = koinInject()
    val npub by keyManager.publicKeyNpub.collectAsState()
    var revealed by remember { mutableStateOf(false) }
    val nsec = remember(npub) { keyManager.currentNsec() }
    MPSecureScreen(revealed)
    if (nsec != null) Panel {
        PanelLabel("Backup", "Your key is your account, and there's no password reset. Keep a copy.")
        WideButton("Make an encrypted backup", icon = Icons.Outlined.Lock) {
            BiometricGate.authenticate(context as? FragmentActivity, "Back up your MiniPod account", "Confirm it's you") { onBackup() }
        }
    }
    Panel {
        PanelLabel("Public key", "Share this so people can find and follow you.")
        KeyText(npub)
        WideButton("Copy public key", icon = Icons.Outlined.ContentCopy) { mpCopy(context, npub); toasts.show("Public key copied", ToastType.Success) }
    }
    Panel {
        PanelLabel("Private key", "Anyone with this key can post as you. Never share it.")
        if (nsec == null) Text("Your private key is held by your signer app, not on this device.", fontSize = 15.sp, color = palette.secondaryText)
        else {
            KeyText(if (revealed) nsec else "•".repeat(48), dim = !revealed)
            WideButton(if (revealed) "Hide" else "Reveal private key", icon = if (revealed) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility) {
                if (revealed) revealed = false
                else BiometricGate.authenticate(context as? FragmentActivity, "Show your private key", "Confirm it's you") { revealed = true }
            }
            if (revealed) WideButton("Copy private key", icon = Icons.Outlined.ContentCopy, destructive = true) {
                mpCopy(context, nsec, sensitive = true)
                MPStore.markBackedUp(npub)
                toasts.show("Private key copied. Keep it somewhere safe", ToastType.Info)
            }
        }
    }
}

/** Keeps the screen out of screenshots and the recent-apps view while a private key shows. */
@Composable
fun MPSecureScreen(on: Boolean) {
    val window = (LocalContext.current as? android.app.Activity)?.window
    DisposableEffect(on) {
        if (on) window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (on) window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

@Composable
fun KeyText(text: String, dim: Boolean = false) {
    val palette = LocalMPPalette.current
    Text(
        text, fontSize = 13.sp, fontFamily = FontFamily.Monospace, color = if (dim) palette.secondaryText else palette.text,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(palette.glassFill).padding(12.dp)
    )
}

@Composable
private fun WalletPage(settingsVM: SettingsViewModel, onEcash: () -> Unit) {
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    val nwc: NWCManager = koinInject()
    val keyManager: KeyManager = koinInject()
    val profiles: ProfileService = koinInject()
    val ecash: LegacyEcashRecovery = koinInject()
    val scope = rememberCoroutineScope()
    val client by nwc.client.collectAsState()
    val balance by nwc.balanceSats.collectAsState()
    val settings by settingsVM.uiState.collectAsState()
    var uri by remember { mutableStateOf("") }
    var address by remember { mutableStateOf(settings.lightningAddress) }
    var saving by remember { mutableStateOf(false) }
    val hasEcash = remember { ecash.hasBalance() }
    val plain = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false)

    Panel {
        PanelLabel("Send tips", "Connect a Lightning wallet with Nostr Wallet Connect (Alby, Primal, Coinos and others) to zap clips.")
        if (client != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(okGreen))
                Text("Wallet connected", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.text, modifier = Modifier.weight(1f))
                balance?.let { Text("%,d sats".format(it), fontSize = 15.sp, color = palette.secondaryText) }
            }
            WideButton("Disconnect", destructive = true) { nwc.setUri(""); toasts.show("Wallet disconnected", ToastType.Info) }
        } else {
            MPTextField(uri, { uri = it }, "nostr+walletconnect://…", fontSize = 15, minHeight = 48, keyboardOptions = plain)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WideButton("Paste", Modifier.weight(1f), Icons.Outlined.ContentPaste) {
                    uri = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                }
                WideButton("Connect", Modifier.weight(1f), primary = true) {
                    if (uri.isNotBlank() && nwc.setUri(uri).isSuccess) { uri = ""; toasts.show("Wallet connected", ToastType.Success) }
                    else toasts.show("That isn't a wallet connection link", ToastType.Error)
                }
            }
        }
    }
    Panel {
        PanelLabel("Receive tips", "Your Lightning address, shown on your profile so listeners can zap you.")
        MPTextField(address, { address = it }, "you@wallet.com", fontSize = 15, minHeight = 48, keyboardOptions = plain.copy(keyboardType = KeyboardType.Email))
        // Goes on the public profile, where zap senders look for it.
        WideButton(if (saving) "Saving…" else "Save address", primary = true, busy = saving) {
            val trimmed = address.trim()
            if (trimmed.isNotEmpty() && !(trimmed.contains("@") && trimmed.contains("."))) { toasts.show("That doesn't look like a Lightning address", ToastType.Error); return@WideButton }
            val signer = keyManager.makeSigner().getOrNull()
            if (signer == null) { toasts.show("Sign in to receive tips", ToastType.Info); return@WideButton }
            saving = true
            scope.launch {
                val saved = runCatching { profiles.publishLightningAddress(trimmed, signer) }.getOrDefault(false)
                saving = false
                if (!saved) { toasts.show("Couldn't update your profile, so nothing was changed. Try again", ToastType.Error); return@launch }
                settingsVM.saveLightningAddress(trimmed)
                toasts.show(if (trimmed.isEmpty()) "Address removed" else "Address saved to your profile", ToastType.Success)
            }
        }
    }
    if (hasEcash) Column(Modifier.fillMaxWidth().mpRow(18)) { SettingRow(Icons.Outlined.Wallet, "Recover old eCash balance", arrow = true, onClick = onEcash) }
}

@Composable
private fun BlockedPage() {
    val palette = LocalMPPalette.current
    val blockList: BlockList = koinInject()
    val profiles: ProfileService = koinInject()
    val blocked by blockList.blocked.collectAsState()
    var people by remember { mutableStateOf<Map<String, UserProfile>>(emptyMap()) }
    LaunchedEffect(Unit) { people = profiles.cachedProfiles(blocked); people = runCatching { profiles.fetchProfiles(blocked.toList()) }.getOrElse { people } }
    if (blocked.isEmpty()) Text("Nobody is blocked.", fontSize = 15.sp, color = palette.secondaryText, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 30.dp))
    blocked.sorted().forEach { pubkey ->
        val name = people[pubkey]?.displayNameOrName ?: NostrName.shortNpub(pubkey)
        Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).mpPanel(18.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MPAvatar(name, people[pubkey]?.picture)
            Text(name, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            MPGlassButton("Unblock", height = 36.dp, fontSize = 14, weight = FontWeight.SemiBold) { blockList.unblock(pubkey) }
        }
    }
}

@Composable
private fun AboutPage() {
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val version = remember {
        runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            "${info.versionName} (${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info)})"
        }.getOrDefault("")
    }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)) {
        MPLogoMark(size = 72.dp)
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("MiniPod", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = palette.text)
            Text("Version $version", style = MPFont.meta, color = palette.secondaryText)
        }
        Text("Short voice clips from people, not algorithms. Listen hands-free, reply with your voice, and keep your own account.", fontSize = 16.sp, color = palette.text, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 8.dp))
        Column(Modifier.fillMaxWidth().mpPanel(24.dp).padding(horizontal = 14.dp)) {
            Fact(Icons.Outlined.WifiTethering, "Built on Nostr", "Your clips and followers live on open relays, not on our servers.")
            MPDivider()
            Fact(Icons.Outlined.VisibilityOff, "No tracking", "MiniPod collects no analytics and shows no ads.")
            MPDivider()
            Fact(Icons.Outlined.Code, "Open source", "Anyone can read and check the code.")
            MPDivider()
            Fact(Icons.Outlined.Key, "Your keys", "Your account is a key you own. Keep it safe; we can't recover it.")
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 50.dp).mpPanel(16.dp).mpTap { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://minipod.net"))) } }.padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Website", fontSize = 16.sp, fontWeight = FontWeight.Medium, color = palette.text, modifier = Modifier.weight(1f))
            Icon(Icons.Outlined.ArrowOutward, null, tint = palette.text, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun Fact(icon: ImageVector, title: String, text: String) {
    val palette = LocalMPPalette.current
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp).semantics(mergeDescendants = true) { }, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, null, tint = palette.icon, modifier = Modifier.padding(top = 2.dp).size(22.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
            Text(text, fontSize = 14.5.sp, color = palette.secondaryText)
        }
    }
}

/** Edit profile, in the theme's colours. */
@Composable
fun MPEditProfileHost(state: MPProfileState, onClose: () -> Unit) {
    val vm: ProfileViewModel = koinViewModel(key = "mp-profile")
    val profiles: ProfileService = koinInject()
    Box(Modifier.fillMaxSize().background(LocalMPPalette.current.background).statusBarsPadding()) {
        MPEditProfile(state.profile, onClose) { name, bio, avatar, banner, lud16 ->
            vm.saveMetadata(name, bio, avatar, banner, lud16).also { error ->
                if (error == null) {
                    profiles.invalidate(state.pubkey)
                    state.profile = (state.profile ?: UserProfile(state.pubkey)).copy(
                        displayName = name.trim(), name = name.trim(), about = bio.trim(), picture = avatar.trim(), banner = banner.trim(), lud16 = lud16.trim()
                    )
                }
            }
        }
    }
}

private const val TOR_FOOTNOTE = "With Tor on, relays and media servers see a Tor address instead of yours. It needs the Orbot app running. Group chats pause while it's on, because they can't use Tor yet."

/** "Connect through Tor" (Orbot). Switching restarts MiniPod, so no connection stays on the old route. */
@Composable
private fun TorRow() {
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    val scope = rememberCoroutineScope()
    val palette = LocalMPPalette.current
    val on = net.minipod.android.core.network.TorProxy.isOn
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .mpTap {
                scope.launch {
                    if (!on && !net.minipod.android.core.network.TorProxy.orbotRunning()) {
                        toasts.show("Orbot isn't running. Open Orbot, start it, then try again.", ToastType.Info)
                        return@launch
                    }
                    net.minipod.android.core.network.TorProxy.save(context, !on)
                    val restart = context.packageManager.getLaunchIntentForPackage(context.packageName)
                        ?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    if (restart != null) context.startActivity(restart)
                    Runtime.getRuntime().exit(0)
                }
            }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(Icons.Outlined.Security, null, tint = palette.icon, modifier = Modifier.size(21.dp))
        Text("Connect through Tor", fontSize = 16.sp, color = palette.text, modifier = Modifier.weight(1f))
        MPToggleKnob(on)
    }
}
