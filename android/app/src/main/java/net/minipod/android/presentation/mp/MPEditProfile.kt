package net.minipod.android.presentation.mp

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PriorityHigh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.minipod.android.core.blossom.BlossomUploader
import net.minipod.android.core.nostr.NostrName
import net.minipod.android.domain.models.UserProfile
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.ToastType
import net.minipod.android.core.auth.KeyManager
import org.koin.compose.koinInject

// Edit profile. Mirrors iOS MPEditProfileView.swift: a round photo you tap
// to change (picked from the phone and uploaded, no links to paste), then name, "about you" and
// an optional Lightning address, each with a one-line hint. No banner: the profile doesn't
// show one, and an existing banner is passed back unchanged so saving keeps it.
@Composable
fun MPEditProfile(
    profile: UserProfile?,
    onClose: () -> Unit,
    onSave: suspend (name: String, about: String, picture: String, banner: String, lud16: String) -> String?
) {
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    val keyManager: KeyManager = koinInject()
    val uploader: BlossomUploader = koinInject()
    val scope = rememberCoroutineScope()

    // An account with no name shows its short npub as a stand-in; don't offer that as the name.
    val startName = remember(profile) {
        val n = profile?.displayName?.ifBlank { profile.name } ?: ""
        if (profile != null && n == NostrName.shortNpub(profile.pubkeyHex)) "" else n
    }
    var name by remember(profile) { mutableStateOf(startName) }
    var about by remember(profile) { mutableStateOf(profile?.about ?: "") }
    var lightning by remember(profile) { mutableStateOf(profile?.lud16 ?: "") }
    var photoUrl by remember(profile) { mutableStateOf(profile?.picture ?: "") }
    var photo by remember { mutableStateOf<Uri?>(null) }
    var uploading by remember { mutableStateOf(false) }
    var uploadFailed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var showChoices by remember { mutableStateOf(false) }
    val hasPhoto = photo != null || photoUrl.isNotBlank()
    val canSave = !saving && !uploading && !uploadFailed

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        photo = uri
        uploadFailed = false
        uploading = true
        scope.launch {
            // Shrinks the photo and uploads it; the link goes into the profile on Save.
            val url = withContext(Dispatchers.IO) {
                runCatching {
                    val source = context.contentResolver.openInputStream(uri)!!.use { android.graphics.BitmapFactory.decodeStream(it) }
                    val scale = minOf(1f, 512f / maxOf(source.width, source.height))
                    val small = Bitmap.createScaledBitmap(source, maxOf(1, (source.width * scale).toInt()), maxOf(1, (source.height * scale).toInt()), true)
                    val file = java.io.File(context.cacheDir, "avatar-${System.currentTimeMillis()}.jpg")
                    file.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 86, it) }
                    try { uploader.upload(file, keyManager.makeSigner().getOrThrow()) } finally { file.delete() }
                }.getOrNull()
            }
            uploading = false
            if (url != null) photoUrl = url
            else { uploadFailed = true; toasts.show("Photo didn't upload. Tap it to try again", ToastType.Error) }
        }
    }
    val pickPhoto = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }

    Column(Modifier.fillMaxSize().background(palette.background).imePadding()) {
        // Top bar: Cancel, title, Save.
        Box(Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(horizontal = 6.dp)) {
            Box(Modifier.align(Alignment.CenterStart).heightIn(min = 44.dp).mpTap(enabled = !saving, onClick = onClose).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                Text("Cancel", fontSize = 16.5.sp, color = palette.text)
            }
            Text("Edit profile", Modifier.align(Alignment.Center), fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText)
            Box(Modifier.align(Alignment.CenterEnd).heightIn(min = 44.dp).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                if (saving) MPSpinner(size = 20.dp)
                else Text(
                    "Save", fontSize = 16.5.sp, fontWeight = FontWeight.Bold,
                    color = if (canSave) palette.hiText else palette.secondaryText,
                    modifier = Modifier.mpTap(enabled = canSave) {
                        saving = true
                        scope.launch {
                            val error = onSave(name.trim(), about.trim(), photoUrl.trim(), profile?.banner ?: "", lightning.trim())
                            saving = false
                            if (error == null) { toasts.show("Profile saved", ToastType.Success); onClose() }
                            else toasts.show(error, ToastType.Error)
                        }
                    }
                )
            }
        }

        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(top = 12.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp)
        ) {
            // Photo
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(104.dp).mpTap(enabled = !uploading, label = if (hasPhoto) "Change profile photo" else "Add a profile photo") { showChoices = true }) {
                    if (photo != null) coil.compose.AsyncImage(photo, null, Modifier.size(104.dp).clip(CircleShape), contentScale = ContentScale.Crop)
                    else MPAvatar(name.ifBlank { "?" }, photoUrl.ifBlank { null }, size = 104.dp)
                    Box(Modifier.size(104.dp).clip(CircleShape).border(1.dp, palette.rim, CircleShape))
                    if (uploading) Box(Modifier.size(104.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f)), contentAlignment = Alignment.Center) { MPSpinner() }
                    Box(
                        Modifier.align(Alignment.BottomEnd).size(34.dp).clip(CircleShape).background(palette.background).padding(3.dp)
                            .clip(CircleShape).background(if (uploadFailed) palette.destructive else palette.accent),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(if (uploadFailed) Icons.Outlined.PriorityHigh else Icons.Outlined.PhotoCamera, null, Modifier.size(15.dp), tint = if (uploadFailed) Color.Black else palette.onAccent)
                    }
                }
                Text(
                    when { uploading -> "Uploading photo…"; uploadFailed -> "Upload failed. Tap to try again"; hasPhoto -> "Change photo"; else -> "Add a photo" },
                    fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                    color = if (uploadFailed) palette.destructive else palette.text,
                    modifier = Modifier.mpTap(enabled = !uploading) { showChoices = true }.padding(6.dp)
                )
            }

            Field("Name", "How people see you on MiniPod.") {
                MPTextField(name, { name = it }, "Your name",
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next))
            }
            Field("About you", "A line or two so people know who you are.") {
                MPTextField(about, { about = it }, "What you talk about, where you're from…", singleLine = false, minHeight = 86,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
            }
            Field("Lightning address (optional)", "Where people can send you tips (zaps). It looks like an email, e.g. you@walletofsatoshi.com.") {
                MPTextField(lightning, { lightning = it.trim() }, "you@wallet.com",
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false, imeAction = ImeAction.Done))
            }
            Text(
                "Your profile is public. Anyone on MiniPod and other Nostr apps can see it.",
                Modifier.fillMaxWidth().padding(horizontal = 8.dp), fontSize = 13.sp, color = palette.secondaryText, textAlign = TextAlign.Center
            )
        }
    }

    MPChoiceSheet(true.takeIf { showChoices }, { showChoices = false }, { "Profile photo" }, { null }) {
        buildList {
            add(MPChoice(if (hasPhoto) "Choose a new photo" else "Choose a photo") { showChoices = false; pickPhoto() })
            if (hasPhoto) add(MPChoice("Remove photo", destructive = true) {
                showChoices = false; photo = null; photoUrl = ""; uploadFailed = false
            })
        }
    }
}

@Composable
private fun Field(title: String, hint: String, input: @Composable () -> Unit) {
    val palette = LocalMPPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText)
        input()
        Text(hint, fontSize = 13.sp, color = palette.secondaryText)
    }
}
