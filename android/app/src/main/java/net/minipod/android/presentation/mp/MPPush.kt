package net.minipod.android.presentation.mp

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import net.minipod.android.core.push.PushNotifications
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.ToastType

// Notifications for new private and group notes: the one-time question and the switch's action.
// Mirrors iOS MPPushText and the alert in ListenView.

object MPPushText {
    const val QUESTION = "Get notified of new notes?"
    const val FOOTNOTE = "Works for every account on this phone. MiniPod's server will know their npubs and when a note arrives for one of them. It never sees who sent it or what it says. Turning this off removes them."
    const val NO_PLAY_SERVICES = "Alerts need Google Play services, which this phone doesn't have. New notes show when you open MiniPod."
}

private fun canNotify(context: Context) = Build.VERSION.SDK_INT < 33 ||
    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

/** Turns notifications on, asking Android first when it needs to. [done] runs either way. */
@Composable
fun rememberTurnOnNotifications(done: () -> Unit = {}): () -> Unit {
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) PushNotifications.turnOn()
        else { PushNotifications.markAsked(); toasts.show("Allow notifications for MiniPod in your phone's Settings", ToastType.Info) }
        done()
    }
    return {
        if (canNotify(context)) { PushNotifications.turnOn(); done() }
        else launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}

/** Asked once, after signing in or when Chats first opens; also from "Turn on notifications" there. */
@Composable
fun MPPushQuestion(onDone: () -> Unit) {
    val turnOn = rememberTurnOnNotifications(onDone)
    val notNow = { PushNotifications.markAsked(); onDone() }
    AlertDialog(
        onDismissRequest = notNow,
        title = { Text(MPPushText.QUESTION) },
        text = { Text(MPPushText.FOOTNOTE + " You can change this in Settings.") },
        confirmButton = { TextButton(onClick = turnOn) { Text("Turn on") } },
        dismissButton = { TextButton(onClick = notNow) { Text("Not now") } }
    )
}
