package net.minipod.android.presentation.settings

import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PhoneIphone
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.minipod.android.ui.theme.LocalAppColors
import net.minipod.android.ui.theme.fade

// Mirrors the web app's env-driven URLs from SettingsModal.tsx — same fallback values.
private const val IOS_DOWNLOAD_URL = "https://apps.apple.com/search?term=MiniPod"
private const val ANDROID_DOWNLOAD_URL = "https://play.google.com/store/search?q=MiniPod&c=apps"

private val PurpleAccent = Color(0xFFA855F7)
private val GreenAccent  = Color(0xFF22C55E)
private val LikeRedAcc   = Color(0xFFFF5252)

@Composable
fun AboutScreen(onBack: () -> Unit) {
    val colors = LocalAppColors.current
    val context = LocalContext.current

    val versionName = remember(context) {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.appBg)
    ) {
        SettingsNavBar(title = "About", onBack = onBack)

        // weight(1f) gives the scrollable column a bounded height (parent height − nav bar).
        // Without it the inner Column has no measured viewport and verticalScroll silently
        // does nothing — content rendered but scroll didn't work.
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            // ── Header (mic icon tile + name + tagline) ──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 20.dp, bottom = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(colors.accentSurface)
                        .border(0.8.dp, colors.accentBorder, RoundedCornerShape(18.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Mic, contentDescription = null, tint = colors.accent, modifier = Modifier.size(32.dp))
                }
                Spacer(modifier = Modifier.height(12.dp))
                Text("MiniPod", color = colors.textPrimary, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "Voice-first social audio for Nostr",
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            // ── About MiniPod ──
            SectionLabel("About MiniPod")
            SettingsCard {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        "MiniPod is built for short, personal audio posts. It gives creators a simple place to record, publish, listen, follow, reply by voice, and keep favorite posts close.",
                        color = colors.textSecondary,
                        fontSize = 13.sp,
                        lineHeight = 19.sp
                    )
                    Text(
                        "The app connects to Nostr relays, so your feed is not locked to one central server. Your account, relay choices, theme, wallet connection, and local preferences stay on this device.",
                        color = colors.textSecondary,
                        fontSize = 13.sp,
                        lineHeight = 19.sp
                    )
                }
            }

            // ── What MiniPod Does ──
            SectionLabel("What MiniPod Does")
            SettingsCard {
                FeatureRow(Icons.Default.Mic, "Record audio posts",
                    "Capture and publish short voice updates directly to your Nostr relays.",
                    tint = colors.accent)
                CardDivider()
                FeatureRow(Icons.Default.AutoAwesome, "Explore distinct feeds",
                    "Move between MiniPicks, Follow, Global, and Custom feeds without mixing them together.",
                    tint = PurpleAccent)
                CardDivider()
                FeatureRow(Icons.Default.ChatBubbleOutline, "Reply with voice",
                    "Continue the conversation with audio comments instead of plain text.",
                    tint = GreenAccent)
                CardDivider()
                FeatureRow(Icons.Default.Favorite, "React, save, and share",
                    "Like, zap, bookmark, repost, and share audio posts from one native-style player.",
                    tint = LikeRedAcc)
                CardDivider()
                FeatureRow(Icons.Default.Radio, "Use your relays",
                    "Choose the Nostr relays that power discovery, publishing, and following.",
                    tint = GreenAccent)
            }

            // ── Download ──
            SectionLabel("Download")
            SettingsCard {
                DownloadRow(
                    icon = Icons.Default.PhoneIphone,
                    label = "Download iOS",
                    subtitle = "Open the App Store listing",
                    url = IOS_DOWNLOAD_URL,
                    tint = colors.textPrimary
                )
                CardDivider()
                DownloadRow(
                    icon = Icons.Default.PhoneAndroid,
                    label = "Download Android",
                    subtitle = "Open the Google Play listing",
                    url = ANDROID_DOWNLOAD_URL,
                    tint = GreenAccent
                )
            }

            Spacer(modifier = Modifier.height(20.dp))
            Text(
                "Version ${versionName.ifBlank { "1.0.0" }}",
                color = colors.textSecondary.fade(by = 0.7f),
                fontSize = 11.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 32.dp)
            )
        }
    }
}

@Composable
private fun FeatureRow(icon: ImageVector, title: String, body: String, tint: Color) {
    val colors = LocalAppColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(tint.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(15.dp))
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(body, color = colors.textSecondary, fontSize = 12.sp, lineHeight = 17.sp)
        }
    }
}

@Composable
private fun DownloadRow(
    icon: ImageVector,
    label: String,
    subtitle: String,
    url: String,
    tint: Color
) {
    val colors = LocalAppColors.current
    val context = LocalContext.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }
            }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(tint.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(15.dp))
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, color = colors.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(
                subtitle,
                color = colors.textSecondary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(4.dp))
        Icon(
            Icons.Default.OpenInNew,
            contentDescription = null,
            tint = colors.textSecondary.fade(by = 0.35f),
            modifier = Modifier.size(14.dp)
        )
    }
}
