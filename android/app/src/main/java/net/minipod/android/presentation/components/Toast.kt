package net.minipod.android.presentation.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import net.minipod.android.ui.theme.LocalAppColors
import java.util.UUID

enum class ToastType { Success, Error, Info }

data class Toast(
    val id: String = UUID.randomUUID().toString(),
    val message: String,
    val type: ToastType
)

class ToastStore {
    private val _toasts: SnapshotStateList<Toast> = mutableStateListOf()
    val toasts: List<Toast> get() = _toasts

    fun show(message: String, type: ToastType = ToastType.Info) {
        val toast = Toast(message = message, type = type)
        _toasts.add(toast)
    }

    fun dismiss(id: String) {
        _toasts.removeAll { it.id == id }
    }
}

val LocalToastStore = staticCompositionLocalOf<ToastStore> {
    error("ToastStore not provided. Wrap content with CompositionLocalProvider(LocalToastStore provides ...).")
}

@Composable
fun ToastOverlay() {
    val store = LocalToastStore.current
    val colors = LocalAppColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 60.dp, start = 16.dp, end = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        store.toasts.forEach { toast ->
            key(toast.id) {
                ToastRow(toast = toast)
            }
        }
    }
}

@Composable
private fun key(id: String, content: @Composable () -> Unit) {
    androidx.compose.runtime.key(id) { content() }
}

@Composable
private fun ToastRow(toast: Toast) {
    val colors = LocalAppColors.current
    val store = LocalToastStore.current
    var visible by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(true) }

    LaunchedEffect(toast.id) {
        delay(3000)
        visible = false
        delay(220)
        store.dismiss(toast.id)
    }

    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically { -it } + fadeIn(),
        exit  = fadeOut()
    ) {
        val (icon, tint) = iconFor(toast.type, colors.successGreen, colors.errorRed, colors.infoCyan)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .softShadow(elevation = 12.dp, shape = RoundedCornerShape(16.dp))
                .clip(RoundedCornerShape(16.dp))
                // A solid layer underneath, so the page never shows through the toast.
                .background(colors.cardBg.copy(alpha = 1f))
                .background(colors.cardBg)
                .border(1.dp, colors.borderBase, RoundedCornerShape(16.dp))
                .clickable { store.dismiss(toast.id) }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
            Spacer(Modifier.size(10.dp))
            Text(
                toast.message,
                color = colors.textPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2
            )
        }
    }
}

private fun iconFor(type: ToastType, successColor: Color, errorColor: Color, infoColor: Color): Pair<ImageVector, Color> =
    when (type) {
        ToastType.Success -> Icons.Filled.CheckCircle to successColor
        ToastType.Error   -> Icons.Filled.Error to errorColor
        ToastType.Info    -> Icons.Filled.Info to infoColor
    }
