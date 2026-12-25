package net.minipod.android.presentation.mp

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.QrCode
import androidx.compose.material.icons.outlined.Share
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.minipod.android.core.auth.KeyManager
import net.minipod.android.core.nostr.Nip46Client
import net.minipod.android.core.nostr.URLSafety
import net.minipod.android.core.nostr.nips.Nip19
import net.minipod.android.core.nostr.nips.Nip49
import net.minipod.android.core.services.ProfileService
import net.minipod.android.presentation.auth.AuthViewModel
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.ToastType
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

// New people: one screen and one tap. People already on Nostr: open a signer app on this phone
// (NIP-55) or on another device (NIP-46), or paste a private key, an encrypted backup (NIP-49) or
// a bunker:// link into one field. No email, no server. Mirrors iOS MPSignInView.swift.

private enum class SignInStep { Start, SignIn, Signer, Welcome }

/** Someone shown on the welcome screen to follow. */
data class SignInPerson(val pubkey: String, val name: String, val avatar: String?)

@Composable
fun MPSignInScreen(
    onDone: () -> Unit, suggestions: List<SignInPerson> = emptyList(), invitedBy: String? = null,
    /** Suggested to a new account (MiniPicks, and whoever's link brought them): shown ticked on the
     *  create screen, and followed only if still ticked when they tap Create. Nothing is published unseen. */
    followOnJoin: List<String> = emptyList(),
    /** A new account was just made here (not a sign-in). */
    onCreated: () -> Unit = {}
) {
    val contacts: net.minipod.android.core.nostr.ContactListManager = koinInject()
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    val auth: AuthViewModel = koinViewModel(key = "mp-auth")
    val keyManager: KeyManager = koinInject()
    val profiles: ProfileService = koinInject()
    val state by auth.uiState.collectAsState()
    // Whoever sent the invite link. Kept, because the link is handled (and gone) as soon as they're in.
    val inviterKey = remember { invitedBy }
    var inviter by remember { mutableStateOf<net.minipod.android.domain.models.UserProfile?>(null) }
    val inviterName = inviter?.let { it.displayName.trim().ifEmpty { it.name.trim() } }?.take(40)?.ifEmpty { null }
    // The people suggested at sign-up, with a name to show for each; the ones turned off aren't followed.
    val joinPeople = followOnJoin.filter { it.isNotBlank() }.distinct().map { key ->
        key to when {
            key == net.minipod.android.core.nostr.MiniPicksConfig.OWNER_PUBKEY -> "MiniPicks"
            key == invitedBy && inviterName != null -> inviterName
            else -> suggestions.firstOrNull { it.pubkey == key }?.name
                ?: if (key == invitedBy) "the person who invited you" else net.minipod.android.core.nostr.NostrName.shortNpub(key)
        }
    }
    var notFollowing by remember { mutableStateOf(setOf<String>()) }
    LaunchedEffect(inviterKey) {
        inviterKey ?: return@LaunchedEffect
        // On a new install the first relays may only just be connecting: ask again until one has it.
        repeat(6) {
            val found = runCatching { profiles.fetchProfile(inviterKey) }.getOrNull()
            if (found != null && (found.displayName.isNotBlank() || found.name.isNotBlank())) { inviter = found; return@LaunchedEffect }
            kotlinx.coroutines.delay(1_500)
        }
    }
    val scope = rememberCoroutineScope()
    // Outlives this screen, so a slow relay never holds up signing up.
    val background = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    var step by remember { mutableStateOf(SignInStep.Start) }
    var name by remember { mutableStateOf("") }
    var pasted by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var invitation by remember { mutableStateOf<Pair<Nip46Client, String>?>(null) }
    var welcome by remember { mutableStateOf("Signed in") }
    // A new account goes on to the welcome screen; signing in to an old one just closes.
    var created by remember { mutableStateOf(false) }

    // Opened to add another account: the one already in use doesn't count as signed in here.
    val startedAs = remember { keyManager.publicKeyHex.value.takeIf { keyManager.isLoggedIn.value }.orEmpty() }
    val me by keyManager.publicKeyHex.collectAsState()
    LaunchedEffect(state.isLoggedIn, me) {
        if (state.isLoggedIn && me.isNotEmpty() && me != startedAs) {
            invitation = null
            // Someone is waiting to hear from them: straight to that chat, the rest is in Settings.
            if (created && inviterKey != null) { toasts.show("Welcome. Back up your key in Settings", ToastType.Success); onDone() }
            else if (created) step = SignInStep.Welcome else { toasts.show(welcome, ToastType.Success); onDone() }
        }
    }
    fun endInvitation() { invitation?.first?.takeIf { !keyManager.isLoggedIn.value }?.disconnect(); invitation = null; auth.setBusy(false) }
    DisposableEffect(Unit) { auth.clearError(); onDispose { endInvitation() } }
    fun go(next: SignInStep) { if (step == SignInStep.Signer) endInvitation(); step = next; auth.clearError() }
    fun back() = go(if (step == SignInStep.Signer) SignInStep.SignIn else SignInStep.Start)
    BackHandler(step != SignInStep.Start && step != SignInStep.Welcome) { back() }
    MPSecureScreen(step == SignInStep.SignIn)

    val amber = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data?.getBooleanExtra("rejected", false) != true) {
            auth.loginWithAmber(data?.getStringExtra("result").orEmpty().ifBlank { data?.getStringExtra("signature").orEmpty() }, data?.getStringExtra("package").orEmpty())
        }
    }
    fun openSigner() {
        runCatching { amber.launch(Intent(Intent.ACTION_VIEW, Uri.parse("nostrsigner:")).putExtra("type", "get_public_key").putExtra("permissions", signerPermissions)) }
            .onFailure { auth.fail("No signer app found on this phone. Amber is a good one, or use a signer on another device.") }
    }
    fun invite() {
        val new = keyManager.inviteSigner()
        invitation = new
        go(SignInStep.Signer)
        invitation = new
        auth.loginWithSigner(new.first, new.second)
    }

    val text = pasted.trim().let { if (it.lowercase().startsWith("nostr:")) it.drop(6) else it }
    val isBackup = text.lowercase().startsWith("ncryptsec1")
    fun submit() {
        auth.clearError()
        val lower = text.lowercase()
        when {
            isBackup -> scope.launch {
                auth.setBusy(true)
                // Slow on purpose (NIP-49), so off the main thread.
                val key = withContext(Dispatchers.Default) { runCatching { Nip19.encodeNsec(Nip19.bytesToHex(Nip49.decrypt(text, password))) } }
                auth.setBusy(false)
                key.fold({ auth.loginWithNsec(it) }, { auth.fail(it.message ?: "Couldn't open this backup.") })
            }
            lower.startsWith("bunker://") -> auth.loginWithBunker(text)
            lower.startsWith("npub1") -> auth.fail("That's your public key (npub). Signing in needs the private one, which starts with nsec1.")
            // Some apps export the key as plain hex.
            lower.length == 64 && lower.all { it in "0123456789abcdef" } -> auth.loginWithNsec(Nip19.encodeNsec(lower))
            else -> auth.loginWithNsec(text)
        }
    }

    MPSheetPage(
        "", leading = if (step == SignInStep.Start || step == SignInStep.Welcome) null else "Back", onLeading = ::back,
        trailing = if (step == SignInStep.Welcome) "Done" else "Cancel", onTrailing = onDone
    ) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 20.dp).padding(bottom = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            when (step) {
                SignInStep.Start -> {
                    if (inviterName != null) MPAvatar(inviterName, inviter?.picture, Modifier.padding(top = 20.dp), size = 84.dp)
                    else MPLogoMark(Modifier.padding(top = 20.dp), size = 64.dp)
                    if (inviterKey == null) Heading("Welcome to MiniPod", "Reply with your voice, follow people and post your own clips. No email, no phone number.", 26)
                    else Heading(inviterName?.let { "$it invited you" } ?: "You're invited", "Join to start talking. No email, no phone number.", 26)
                    MPTextField(
                        name, { name = it.take(40) }, if (inviterKey == null) "Your name (optional)" else "Your name", Modifier.padding(top = 8.dp), fontSize = 17, minHeight = 54,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done)
                    )
                    if (inviterKey != null) Text("So ${inviterName ?: "they"} can see it’s you. Your name is public.", fontSize = 13.sp, color = palette.secondaryText, modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp))
                    // Following is public on Nostr, so it's shown and can be turned off before anything is sent.
                    joinPeople.forEach { (key, shown) ->
                        val on = key !in notFollowing
                        Row(
                            Modifier.fillMaxWidth().semantics { selected = on }
                                .mpTap(role = Role.Switch) { notFollowing = if (on) notFollowing + key else notFollowing - key }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("Follow $shown", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = palette.text, maxLines = 1)
                                Text("Your follows are public on Nostr.", fontSize = 13.sp, color = palette.secondaryText)
                            }
                            MPToggleKnob(on)
                        }
                    }
                    val create = {
                        val newName = name.trim()
                        created = true
                        val made = auth.createAccount()
                        if (!made) created = false
                        // With nothing ticked this publishes nothing; it only marks the account as new.
                        if (made) contacts.follow(joinPeople.map { it.first }.filter { it !in notFollowing }, isNew = true)
                        if (made) onCreated()
                        if (made && newName.isNotEmpty()) {
                            keyManager.makeSigner().getOrNull()?.let { signer -> background.launch { runCatching { profiles.publishNewProfile(newName, signer) } } }
                        }
                    }
                    MPPrimaryButton(if (inviterKey == null) "Create account" else "Start talking", enabled = inviterKey == null || name.isNotBlank(), busy = state.isLoading) { create() }
                    if (inviterKey != null && name.isBlank()) MPTextButton("Skip, join without a name") { create() }
                    MPGlassButton("I already use Nostr", Modifier.fillMaxWidth(), Icons.Outlined.Key, 46.dp, 15, FontWeight.SemiBold) { welcome = "Signed in"; go(SignInStep.SignIn) }
                    Text((if (inviterKey == null) "" else "${inviterName ?: "The person who invited you"} will see that you joined. ") + "By continuing you agree to the Terms. Clips you post for everyone are public on Nostr. Friends clips, groups and chats are end-to-end encrypted.", fontSize = 12.5.sp, color = palette.secondaryText, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                        listOf("Terms" to "https://minipod.net/terms", "Privacy" to "https://minipod.net/privacy").forEach { (label, url) ->
                            MPTextButton(label, size = 13, weight = FontWeight.Medium) { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }
                        }
                    }
                }
                SignInStep.SignIn -> {
                    Heading("Sign in with Nostr", "A signer app is the safest way: your key never reaches MiniPod.", 24)
                    MPPrimaryButton("Open my signer app", icon = Icons.Outlined.PhoneAndroid, onClick = ::openSigner)
                    MPGlassButton("Signer on another device", Modifier.fillMaxWidth(), Icons.Outlined.QrCode, 46.dp, 15, FontWeight.SemiBold, onClick = ::invite)
                    Text("Primal, Amber or another signer", fontSize = 13.sp, color = palette.secondaryText)
                    Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        MPDivider(Modifier.weight(1f)); Text("or paste", fontSize = 13.sp, color = palette.secondaryText); MPDivider(Modifier.weight(1f))
                    }
                    MPTextField(
                        pasted, { pasted = it; auth.clearError() }, "nsec, backup or bunker link", minHeight = 54,
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = secret, keyboardActions = KeyboardActions(onDone = { submit() }),
                        trailing = {
                            Box(Modifier.heightIn(min = 34.dp).clip(CircleShape).background(palette.idleButton).mpTap {
                                pasted = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
                                auth.clearError()
                            }.padding(horizontal = 14.dp), contentAlignment = Alignment.Center) { Text("Paste", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.text) }
                        }
                    )
                    if (isBackup) MPTextField(
                        password, { password = it; auth.clearError() }, "Password of this backup", minHeight = 54,
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = secret, keyboardActions = KeyboardActions(onDone = { submit() })
                    )
                    state.bunkerAuthUrl?.let { ApprovalButton(it) }
                    MPGlassButton(
                        if (state.isLoading) (if (isBackup) "Opening backup…" else "Signing in…") else "Sign in", Modifier.fillMaxWidth(), height = 52.dp, fontSize = 17, weight = FontWeight.SemiBold,
                        enabled = text.isNotEmpty() && !state.isLoading && (!isBackup || password.isNotEmpty()), onClick = ::submit
                    )
                    Text("A pasted key is kept only on this phone, encrypted.", fontSize = 13.sp, color = palette.secondaryText, textAlign = TextAlign.Center)
                }
                SignInStep.Signer -> {
                    Heading("Approve in your signer", "Scan this code with your signer, or copy the link into it.", 24)
                    val invited = invitation
                    if (invited != null && state.error == null) {
                        // Without permissions it's a smaller code to scan; the signer asks as it goes.
                        val code = remember(invited) { mpQr(invited.first.invitationUri(invited.second, permissions = false)) }
                        if (code != null) Image(
                            code.asImageBitmap(), "Sign-in code for your signer app",
                            Modifier.widthIn(max = 288.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color.White).padding(14.dp),
                            contentScale = androidx.compose.ui.layout.ContentScale.FillWidth, filterQuality = androidx.compose.ui.graphics.FilterQuality.None
                        )
                        MPGlassButton("Copy link", Modifier.fillMaxWidth(), Icons.Outlined.ContentCopy, 46.dp, 15, FontWeight.SemiBold) {
                            mpCopy(context, invited.first.invitationUri(invited.second), sensitive = true)
                            toasts.show("Link copied. Paste it in your signer", ToastType.Success)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            MPSpinner(size = 18.dp)
                            Text("Waiting for your signer…", fontSize = 15.sp, color = palette.secondaryText)
                        }
                        Text(
                            "Primal asks each time you post a clip or send a private note, unless you choose full trust there.",
                            fontSize = 13.sp, color = palette.secondaryText, textAlign = TextAlign.Center
                        )
                        state.bunkerAuthUrl?.let { ApprovalButton(it) }
                    } else MPPrimaryButton("Try again") { invite() }
                }
                SignInStep.Welcome -> MPWelcome(name.trim(), suggestions, onDone)
            }
            state.error?.let {
                Text(
                    it, fontSize = 15.sp, color = palette.text, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }.clip(RoundedCornerShape(14.dp)).background(MPRecordRed.copy(alpha = 0.22f)).padding(12.dp)
                )
            }
        }
    }
}

private val secret = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done)

/** What MiniPod signs, so a signer app can approve it all at once (NIP-55). */
private val signerPermissions = (listOf(0, 3, 5, 6, 7, 13, 16, 443, 1222, 1984, 9734, 10003, 10050, 10051, 22242, 24242, 27235, 30000, 30078, 30443, 31338).map { """{"type":"sign_event","kind":$it}""" } +
    listOf("nip44_encrypt", "nip44_decrypt", "nip04_decrypt").map { """{"type":"$it"}""" }).joinToString(",", "[", "]")

@Composable
private fun Heading(title: String, detail: String, size: Int) {
    val palette = LocalMPPalette.current
    Column(Modifier.padding(top = 10.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, fontSize = size.sp, fontWeight = FontWeight.Bold, color = palette.text, textAlign = TextAlign.Center, modifier = Modifier.semantics { heading() })
        Text(detail, fontSize = 15.sp, color = palette.secondaryText, textAlign = TextAlign.Center)
    }
}

@Composable
private fun ApprovalButton(url: String) {
    val context = LocalContext.current
    Text("Your signer wants you to approve MiniPod in the browser. Come back here afterwards.", fontSize = 14.sp, color = LocalMPPalette.current.secondaryText, textAlign = TextAlign.Center)
    MPGlassButton("Open approval page", Modifier.fillMaxWidth(), height = 46.dp) {
        URLSafety.publicHttps(url)?.let { safe -> runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(safe))) } }
    }
}

internal fun mpQr(text: String): Bitmap? = runCatching {
    val bits = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(com.google.zxing.EncodeHintType.MARGIN to 0))
    Bitmap.createBitmap(bits.width, bits.height, Bitmap.Config.ARGB_8888).apply {
        for (x in 0 until bits.width) for (y in 0 until bits.height) setPixel(x, y, if (bits[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
    }
}.getOrNull()

// region Encrypted backup

/** A copy of the key that only a password opens, for Files, a password manager or an email. */
@Composable
fun MPEncryptedBackupPage(onClose: () -> Unit) {
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    val keyManager: KeyManager = koinInject()
    val npub by keyManager.publicKeyNpub.collectAsState()
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var backup by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    MPSecureScreen(true)
    // Counts as saved only once the file has really been written.
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val text = backup
        if (uri != null && text != null) {
            val note = "MiniPod account backup (encrypted)\n$npub\n\n$text\n\nTo use it: in MiniPod choose \"I already use Nostr\", paste the line starting with ncryptsec1 and enter your password.\n"
            val ok = runCatching { context.contentResolver.openOutputStream(uri)!!.use { it.write(note.toByteArray()) } }.isSuccess
            if (ok) MPStore.markBackedUp(npub)
            toasts.show(if (ok) "Backup saved" else "Couldn't write the backup. Try again", if (ok) ToastType.Success else ToastType.Error)
        }
    }

    MPSheetPage("", trailing = "Close", onTrailing = onClose) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 20.dp).padding(bottom = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            val done = backup
            if (done != null) {
                Heading("Encrypted backup", "Keep it anywhere: Files, a password manager or an email to yourself. It can't be opened without your password, and MiniPod can't reset it.", 24)
                MPPrimaryButton("Save as a file", icon = Icons.Outlined.Share) { runCatching { save.launch("MiniPod-backup.txt") }.onFailure { toasts.show("No app to save files with. Use Copy", ToastType.Error) } }
                MPGlassButton("Copy", Modifier.fillMaxWidth(), Icons.Outlined.ContentCopy, 48.dp, 16, FontWeight.SemiBold) {
                    mpCopy(context, done); MPStore.markBackedUp(npub); toasts.show("Encrypted backup copied", ToastType.Success)
                }
                MPTextButton("Done", weight = FontWeight.SemiBold, onClick = onClose)
                return@Column
            }
            Heading("Encrypted backup", "Choose a password only you know. You'll need it to open the backup, in MiniPod or another Nostr app.", 24)
            MPTextField(password, { password = it; error = null }, "Password (12 characters or more)", minHeight = 54, visualTransformation = PasswordVisualTransformation(), keyboardOptions = secret)
            MPTextField(again, { again = it; error = null }, "Password again", minHeight = 54, visualTransformation = PasswordVisualTransformation(), keyboardOptions = secret)
            error?.let { Text(it, fontSize = 14.sp, color = palette.destructive) }
            MPPrimaryButton(if (working) "Encrypting…" else "Create backup", enabled = password.length >= 12 && again.isNotEmpty(), busy = working) {
                val nsec = keyManager.currentNsec()
                when {
                    password != again -> error = "The two passwords aren't the same."
                    nsec == null -> error = "There's no key on this device to back up."
                    else -> scope.launch {
                        working = true
                        val secretText = password
                        withContext(Dispatchers.Default) { runCatching { Nip49.encrypt(Nip19.decode(nsec).second, secretText) } }
                            .onSuccess { password = ""; again = ""; backup = it }
                            .onFailure { error = it.message ?: "Couldn't create the backup. Try again." }
                        working = false
                    }
                }
            }
        }
    }
}

// endregion

// One screen right after Create account: the account is ready, what's left to make it theirs
// (a photo, alerts, a few people), and one button to start. All of it can be skipped.
// Mirrors the welcome step of iOS MPSignInView.swift.
@Composable
private fun MPWelcome(name: String, suggestions: List<SignInPerson>, onDone: () -> Unit) {
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    val keyManager: KeyManager = koinInject()
    val profiles: ProfileService = koinInject()
    val uploader: net.minipod.android.core.blossom.BlossomUploader = koinInject()
    val contacts: net.minipod.android.core.nostr.ContactListManager = koinInject()
    val following by contacts.followedPubkeys.collectAsState()
    val background = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    val scope = rememberCoroutineScope()
    var photo by remember { mutableStateOf<Uri?>(null) }
    var photoUrl by remember { mutableStateOf<String?>(null) }
    var uploading by remember { mutableStateOf(false) }
    val push = net.minipod.android.core.push.PushNotifications
    val turnOn = rememberTurnOnNotifications()

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        photo = uri
        uploading = true
        scope.launch {
            // Shrinks the photo, uploads it, and adds it to the new profile.
            val url = withContext(Dispatchers.IO) {
                runCatching {
                    val source = context.contentResolver.openInputStream(uri)!!.use { android.graphics.BitmapFactory.decodeStream(it) }
                    val scale = minOf(1f, 512f / maxOf(source.width, source.height))
                    val small = Bitmap.createScaledBitmap(source, maxOf(1, (source.width * scale).toInt()), maxOf(1, (source.height * scale).toInt()), true)
                    val file = java.io.File(context.cacheDir, "avatar-${System.currentTimeMillis()}.jpg")
                    file.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 86, it) }
                    val signer = keyManager.makeSigner().getOrThrow()
                    uploader.upload(file, signer).also { u ->
                        file.delete()
                        background.launch { runCatching { profiles.publishNewProfile(name, signer, picture = u) } }
                    }
                }.getOrNull()
            }
            uploading = false
            if (url != null) photoUrl = url else { photo = null; toasts.show("Couldn't upload the photo. Try again", ToastType.Error) }
        }
    }
    val pickPhoto = { pick.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }

    Box(Modifier.padding(top = 20.dp).size(88.dp).mpTap { pickPhoto() }) {
        if (photo != null) coil.compose.AsyncImage(
            photo, "Your photo", Modifier.size(88.dp).clip(CircleShape), contentScale = androidx.compose.ui.layout.ContentScale.Crop
        ) else MPAvatar(name.ifEmpty { "M" }, null, size = 88.dp)
        if (uploading) Box(Modifier.size(88.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f)), contentAlignment = Alignment.Center) { MPSpinner() }
        Box(
            Modifier.align(Alignment.BottomEnd).size(30.dp).clip(CircleShape).background(palette.accent),
            contentAlignment = Alignment.Center
        ) { androidx.compose.material3.Icon(Icons.Outlined.PhotoCamera, if (photoUrl == null) "Add a photo" else "Change photo", Modifier.size(16.dp), tint = palette.onAccent) }
    }
    Heading(if (name.isEmpty()) "You're in" else "Welcome, $name", "Your account is ready. A few things you can do now, or later in Settings.", 24)

    // Where the key is. The account only lives on this phone until it's backed up.
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(palette.idleButton).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        androidx.compose.material3.Icon(Icons.Outlined.Shield, null, Modifier.size(22.dp), tint = palette.accent)
        Column(Modifier.weight(1f)) {
            Text("Your key is only on this phone", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = palette.text)
            Text("Back it up in Settings so you can't lose your account.", fontSize = 13.sp, color = palette.secondaryText)
        }
    }

    if (photoUrl == null) MPGlassButton(if (uploading) "Uploading photo…" else "Add a photo", Modifier.fillMaxWidth(), Icons.Outlined.PhotoCamera, 46.dp, 15, FontWeight.SemiBold, enabled = !uploading) { pickPhoto() }
    if (push.enabled) Text("Notifications on", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = palette.secondaryText, modifier = Modifier.padding(vertical = 12.dp))
    else MPGlassButton("Notify me about private and group notes", Modifier.fillMaxWidth(), Icons.Outlined.Notifications, 46.dp, 15, FontWeight.SemiBold, onClick = turnOn)

    if (suggestions.isNotEmpty()) {
        Text(
            "PEOPLE TO FOLLOW", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.2.sp, color = palette.secondaryText,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
        )
        suggestions.forEach { person ->
            val on = person.pubkey in following
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MPAvatar(person.name, person.avatar, size = 40.dp)
                Text(person.name, Modifier.weight(1f), fontSize = 15.5.sp, fontWeight = FontWeight.Medium, color = palette.text, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Box(
                    Modifier.heightIn(min = 34.dp).clip(CircleShape).background(if (on) palette.idleButton else palette.accent)
                        .mpTap { contacts.toggle(person.pubkey) { toasts.show("Couldn't load your follows. Try again", ToastType.Error) } }
                        .semantics { contentDescription = if (on) "Following ${person.name}. Tap to unfollow" else "Follow ${person.name}" }
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) { Text(if (on) "Following" else "Follow", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = if (on) palette.secondaryText else palette.onAccent) }
            }
        }
    }
    MPPrimaryButton("Start listening", Modifier.padding(top = 10.dp), onClick = onDone)
}
