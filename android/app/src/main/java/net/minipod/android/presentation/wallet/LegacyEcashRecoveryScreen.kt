package net.minipod.android.presentation.wallet

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import net.minipod.android.core.auth.BiometricGate
import net.minipod.android.core.wallet.LegacyEcashRecovery
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.ToastType
import net.minipod.android.presentation.settings.SettingsNavBar
import net.minipod.android.ui.theme.LocalAppColors
import org.koin.compose.koinInject

/** Shown only when an earlier app version left eCash on this device. */
@Composable
fun LegacyEcashRecoveryScreen(onBack: () -> Unit) {
    val recovery: LegacyEcashRecovery = koinInject()
    val colors = LocalAppColors.current
    val toasts = LocalToastStore.current
    val context = LocalContext.current
    var balances by remember { mutableStateOf(recovery.balances()) }
    var confirmDelete by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize().background(colors.appBg)) {
        SettingsNavBar(title = "Recover eCash", onBack = onBack)
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                "MiniPod no longer includes an eCash wallet. Copy each token below and redeem it in a Cashu wallet such as Minibits or Nutstash. A token works like cash: anyone who has it can spend it, so don't share it.",
                fontSize = 14.sp,
                color = colors.textSecondary
            )
            balances.forEach { balance ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.cardBg)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("${balance.sats} sats", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
                    Text(balance.mintURL, fontSize = 12.sp, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Button(onClick = {
                        BiometricGate.authenticate(
                            activity = context as? FragmentActivity,
                            title = "Copy your eCash token",
                            subtitle = "Anyone with this token can spend it"
                        ) {
                            copySensitive(context, balance.token)
                            toasts.show("Token copied", ToastType.Success)
                        }
                    }) { Text("Copy token") }
                }
            }
            TextButton(onClick = { confirmDelete = true }, modifier = Modifier.fillMaxWidth()) {
                Text("I've redeemed my tokens", color = colors.errorRed)
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete eCash from this device?") },
            text = { Text("Any token you haven't redeemed will be lost. This can't be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    recovery.deleteAll()
                    balances = emptyList()
                    confirmDelete = false
                    onBack()
                }) { Text("Delete", color = colors.errorRed) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
        )
    }
}

/** Marks the clip as sensitive so Android hides it from the clipboard preview. */
private fun copySensitive(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = ClipData.newPlainText("eCash token", text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    } else {
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    }
    clipboard.setPrimaryClip(clip)
}
