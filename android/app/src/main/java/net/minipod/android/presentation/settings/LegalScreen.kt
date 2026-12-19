package net.minipod.android.presentation.settings

import androidx.compose.foundation.background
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.minipod.android.ui.theme.LocalAppColors

enum class LegalDocument(val title: String) {
    Terms("Terms of Service"),
    Privacy("Privacy Policy"),
    Community("Community Guidelines");

    fun sections(): List<LegalSection> = when (this) {
        Terms -> listOf(
            LegalSection(Icons.Default.Hub, "MiniPod is a Nostr Client",
                "MiniPod is a client for the Nostr protocol — a decentralised, censorship-resistant network. MiniPod does not own, operate, or control any Nostr relay, and does not host, store, or moderate any content. All audio posts are broadcast directly by you to public Nostr relays of your choosing."),
            LegalSection(Icons.Default.Key, "Your Keys, Your Identity",
                "Your Nostr keypair is generated on your device and belongs entirely to you. MiniPod has no access to your private key and cannot reset or recover it. You are solely responsible for keeping your private key safe."),
            LegalSection(Icons.Default.GraphicEq, "Your Content, Your Responsibility",
                "Because Nostr is a permissionless protocol, MiniPod cannot prevent anyone from publishing to the network, nor can we remove content that has already been broadcast to relays. You are responsible for the audio you choose to publish."),
            LegalSection(Icons.Default.Delete, "Removing Your Account",
                "Deleting your account in Settings removes your keys and all local data from this device. Because Nostr is a public protocol, audio already broadcast to relays may continue to be accessible on the network. MiniPod cannot delete content from relays it does not operate."),
            LegalSection(Icons.Default.Autorenew, "Changes",
                "These terms may be updated from time to time. Continued use of the app after changes constitutes acceptance of the revised terms.")
        )
        Privacy -> listOf(
            LegalSection(Icons.Default.Shield, "What MiniPod Collects",
                "MiniPod has no ads, no analytics and no tracking, and never asks for your name, email or phone number. We keep no record of what you listen to. Two features send something to MiniPod's server, and only if you choose to use them: notifications and Ask. Both are explained below."),
            LegalSection(Icons.Default.Key, "Your Private Key",
                "Your Nostr private key (nsec) is kept on your phone, encrypted with a key held by Android's secure Keystore, and is never sent to MiniPod. If you sign in with a signer app, MiniPod never sees the key at all."),
            LegalSection(Icons.Default.GraphicEq, "Audio You Publish",
                "When you publish a clip, it goes directly from your device to a media server and to your Nostr relays. These are independent services not run by MiniPod. Published clips are public, and copies may stay on the network even if you delete them."),
            LegalSection(Icons.Default.Lock, "Private Notes",
                "Private and group notes are encrypted on your device. Only the people in the chat can open them. Voice notes are stored on media servers as scrambled files, uploaded under a one-time key so the server isn't told whose they are (if no server takes the note and one refuses that key, your own key is used with that server only). Relays can see that an encrypted note is waiting for someone, but not what it says. Relays aren't told who sent it."),
            LegalSection(Icons.Default.Notifications, "Notifications",
                "Off until you turn them on. While they are on, MiniPod's server keeps your public key (npub) and this phone's notification token, and sees when an encrypted note arrives for you. It can't see who sent it or what it says. Google delivers the alert, which carries nothing about the note. Turning notifications off or signing out removes your details (if you're offline, as soon as MiniPod can reach its server). They are also removed if you don't open MiniPod for 30 days."),
            LegalSection(Icons.Default.AutoAwesome, "Ask",
                "Ask is an AI assistant that uses Google Gemini. When you use it, your voice, what you type, your instructions and what Ask remembers about you go through MiniPod's server to Google, which handles them under its own terms. MiniPod's server doesn't keep your conversations. It counts the minutes you use, under your public key, to keep use fair. What Ask remembers is kept on your device and, encrypted so only you can read it, on your relays. You can change or delete it in Settings."),
            LegalSection(Icons.Default.PhoneAndroid, "What Stays With You",
                "Your block list, drafts, listening history and preferences are stored only on your device. None of this is sent to MiniPod."),
            LegalSection(Icons.Default.Hub, "Your Connection",
                "Like any app or website, the relays, media servers and picture hosts MiniPod connects to can see your IP address. To hide it, turn on Connect through Tor in Settings (it needs the Orbot app; group chats pause while it's on), or use a VPN. MiniPod's website and server run on Google Cloud with request logs turned off, so MiniPod doesn't keep your IP address."),
            LegalSection(Icons.Default.Mic, "Microphone",
                "The microphone is on only while you record or talk to Ask. Recordings stay on your device until you publish or send them. What you say to Ask is sent as you speak, as explained above."),
            LegalSection(Icons.Default.Email, "Contact",
                "Questions about privacy? Reach us at info@minipod.net.")
        )
        Community -> listOf(
            LegalSection(Icons.Default.Hub, "A Decentralised Network",
                "MiniPod is a client for Nostr — an open, decentralised protocol. MiniPod does not control the network and cannot censor or remove content that has been broadcast to public relays. The Nostr protocol is permissionless by design."),
            LegalSection(Icons.Default.Block, "Blocking Users",
                "You can block any user from their profile. Blocking is local to your device — it immediately removes that user's posts from your feed. MiniPod does not have the ability to remove a user's content from the broader Nostr network."),
            LegalSection(Icons.Default.Flag, "Reporting",
                "If you encounter content you find objectionable, tap the creator's profile and use the Report button. This sends an email to the MiniPod team. While we cannot remove content from the Nostr network, we read every report and take it seriously."),
            LegalSection(Icons.Default.Mic, "Audio Content",
                "Clips on MiniPod are audio. Your profile can have a picture, and you can share a clip as a short video. You are responsible for making sure you have the right to share any audio or pictures you publish."),
            LegalSection(Icons.Default.VerifiedUser, "User Empowerment",
                "Because Nostr is censorship-resistant, your primary tools for managing your experience are blocking and muting. These give you direct control over what appears in your feed without relying on a central authority.")
        )
    }
}

data class LegalSection(val icon: ImageVector, val title: String, val body: String)

@Composable
fun LegalScreen(document: LegalDocument, onBack: () -> Unit) {
    val colors = LocalAppColors.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.appBg)
    ) {
        SettingsNavBar(title = document.title, onBack = onBack)

        // weight(1f) — see AboutScreen / WalletSettingsScreen for why nested fillMaxSize +
        // verticalScroll silently breaks scrolling.
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            document.sections().forEach { section ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.cardBg)
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        section.icon,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .size(22.dp)
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(section.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
                        Text(section.body, fontSize = 13.sp, color = colors.textSecondary, lineHeight = 19.sp)
                    }
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}
