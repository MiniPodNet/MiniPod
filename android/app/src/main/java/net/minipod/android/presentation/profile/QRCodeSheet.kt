package net.minipod.android.presentation.profile

import android.content.Intent
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.QrCode
import net.minipod.android.presentation.components.ToastType
import net.minipod.android.presentation.components.rememberHaptics
import net.minipod.android.ui.theme.ColorMode
import net.minipod.android.ui.theme.LocalAppColors
import net.minipod.android.ui.theme.LocalColorMode

/**
 * Someone else's page, as a link anyone can open. Mirrors iOS `QRCodeSheet.swift`.
 */
@Composable
fun QRCodeSheet(pubkey: String, displayName: String?, onDismiss: () -> Unit) {
    val colors = LocalAppColors.current
    val isDark = LocalColorMode.current == ColorMode.Dark
    val toasts = LocalToastStore.current
    val haptics = rememberHaptics()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val link by produceState<String?>(null, pubkey) { value = net.minipod.android.core.ShortLinks.profile(pubkey) }
    val qr = remember(link) { link?.let { QrCode.encode(it) } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.appBg)
            .statusBarsPadding()
    ) {
        // Top bar — centered title + Done on the trailing edge.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            contentAlignment = Alignment.Center
        ) {
            Text("Share profile", color = colors.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Text(
                "Done",
                color = colors.accent, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .clickable { onDismiss() }
            )
        }

        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            // QR card
            Column(
                modifier = Modifier
                    .padding(horizontal = 32.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(colors.cardBg.copy(alpha = if (isDark) 0.88f else 0.97f))
                    .border(0.6.dp, colors.borderBase.copy(alpha = 0.3f), RoundedCornerShape(24.dp))
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(252.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White)
                        .padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (qr != null) {
                        Image(
                            bitmap = qr,
                            contentDescription = "A code that opens this profile",
                            filterQuality = FilterQuality.None,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.size(220.dp)
                        )
                    }
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (!displayName.isNullOrEmpty()) {
                        Text(displayName, color = colors.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    }
                    Text(
                        link?.removePrefix("https://") ?: " ",
                        color = colors.textSecondary,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        modifier = Modifier.padding(horizontal = 24.dp)
                    )
                }
            }

            Spacer(Modifier.height(32.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                QrAction(icon = Icons.Filled.ContentCopy, label = "Copy link", accent = colors.accent) {
                    val url = link ?: return@QrAction
                    clipboard.setText(AnnotatedString(url))
                    haptics.light()
                    toasts.show("Link copied", ToastType.Success)
                }
                QrAction(icon = Icons.Filled.Share, label = "Share", accent = colors.accent) {
                    val url = link ?: return@QrAction
                    haptics.light()
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, "${displayName ?: "Someone"} on MiniPod: $url")
                    }
                    context.startActivity(Intent.createChooser(intent, "Share profile"))
                }
            }
        }
    }
}

@Composable
private fun QrAction(icon: ImageVector, label: String, accent: Color, onClick: () -> Unit) {
    val colors = LocalAppColors.current
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.clickable { onClick() }
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(accent.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = label, tint = accent, modifier = Modifier.size(20.dp))
        }
        Text(label, color = colors.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}
