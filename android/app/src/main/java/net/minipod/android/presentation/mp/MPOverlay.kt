package net.minipod.android.presentation.mp

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Sheets, dialogs and text fields for the screens. Sheets are drawn in the app's own window,
// so toasts stay visible above them and Back closes the top one.

/** A full-screen sheet that slides up while [value] isn't null. */
@Composable
fun <T : Any> MPSheet(value: T?, onDismiss: () -> Unit, content: @Composable (T) -> Unit) {
    var last by remember { mutableStateOf(value) }
    if (value != null) last = value
    AnimatedVisibility(
        visible = value != null,
        enter = slideInVertically(tween(260)) { it / 3 } + fadeIn(tween(180)),
        exit = slideOutVertically(tween(200)) { it / 3 } + fadeOut(tween(160))
    ) {
        BackHandler(enabled = value != null, onBack = onDismiss)
        Box(
            Modifier.fillMaxSize().background(LocalMPPalette.current.background)
                // Taps don't fall through to the screen underneath.
                .clickable(remember { MutableInteractionSource() }, null) { }
        ) { last?.let { content(it) } }
    }
}

/** A sheet's frame: a title row with text buttons on either side, then the content. */
@Composable
fun MPSheetPage(
    title: String,
    leading: String? = null, onLeading: () -> Unit = {},
    trailing: String? = null, onTrailing: () -> Unit = {},
    content: @Composable () -> Unit
) {
    val palette = LocalMPPalette.current
    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding()) {
        Box(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
            Text(
                title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = palette.text, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 72.dp).semantics { heading() }
            )
            Row(Modifier.fillMaxWidth()) {
                if (leading != null) MPTextButton(leading, onClick = onLeading)
                Spacer(Modifier.weight(1f))
                if (trailing != null) MPTextButton(trailing, weight = FontWeight.SemiBold, onClick = onTrailing)
            }
        }
        content()
    }
}

@Composable
fun MPTextButton(text: String, modifier: Modifier = Modifier, size: Int = 16, weight: FontWeight = FontWeight.Normal, color: Color = LocalMPPalette.current.text, onClick: () -> Unit) {
    Box(modifier.heightIn(min = 44.dp).mpTap(onClick = onClick).padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
        Text(text, fontSize = size.sp, fontWeight = weight, color = color)
    }
}

class MPChoice(val title: String, val destructive: Boolean = false, val onClick: () -> Unit)

/** A question with a list of answers, sliding up from the bottom. */
@Composable
fun <T : Any> MPChoiceSheet(value: T?, onDismiss: () -> Unit, title: (T) -> String, message: (T) -> String?, choices: (T) -> List<MPChoice>) {
    val palette = LocalMPPalette.current
    var last by remember { mutableStateOf(value) }
    if (value != null) last = value
    AnimatedVisibility(value != null, enter = fadeIn(tween(150)), exit = fadeOut(tween(150))) {
        BackHandler(enabled = value != null, onBack = onDismiss)
        val shown = last ?: return@AnimatedVisibility
        Box(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f))
                .clickable(remember { MutableInteractionSource() }, null, onClick = onDismiss),
            contentAlignment = Alignment.BottomCenter
        ) {
            Column(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp)
                    .mpGlass(RoundedCornerShape(28.dp), floating = true)
                    .clickable(remember { MutableInteractionSource() }, null) { }
                    .padding(horizontal = 12.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(title(shown), fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = palette.text, textAlign = TextAlign.Center, modifier = Modifier.semantics { heading() })
                message(shown)?.let {
                    Text(it, style = MPFont.meta, color = palette.secondaryText, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp, start = 12.dp, end = 12.dp))
                }
                Spacer(Modifier.padding(top = 8.dp))
                choices(shown).forEach { choice ->
                    MPDivider()
                    Box(
                        Modifier.fillMaxWidth().heightIn(min = 50.dp).mpTap { onDismiss(); choice.onClick() },
                        contentAlignment = Alignment.Center
                    ) { Text(choice.title, fontSize = 16.5.sp, fontWeight = FontWeight.Medium, color = if (choice.destructive) palette.destructive else palette.text) }
                }
                MPDivider()
                Box(Modifier.fillMaxWidth().heightIn(min = 50.dp).mpTap(onClick = onDismiss), contentAlignment = Alignment.Center) {
                    Text("Cancel", fontSize = 16.5.sp, color = palette.secondaryText)
                }
            }
        }
    }
}

/** A quiet rounded text field. */
@Composable
fun MPTextField(
    value: String, onChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier,
    singleLine: Boolean = true, fontSize: Int = 16, minHeight: Int = 50,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    panel: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null
) {
    val palette = LocalMPPalette.current
    Row(
        modifier.fillMaxWidth().heightIn(min = minHeight.dp)
            .then(if (panel) Modifier.mpPanel(16.dp).padding(horizontal = 14.dp) else Modifier),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        leading?.invoke()
        Box(Modifier.weight(1f).padding(vertical = 10.dp)) {
            if (value.isEmpty()) Text(placeholder, fontSize = fontSize.sp, color = palette.secondaryText, maxLines = if (singleLine) 1 else 3)
            BasicTextField(
                value, onChange, singleLine = singleLine, modifier = Modifier.fillMaxWidth().semantics { },
                textStyle = TextStyle(fontSize = fontSize.sp, color = palette.text),
                cursorBrush = SolidColor(palette.accent),
                visualTransformation = visualTransformation, keyboardOptions = keyboardOptions, keyboardActions = keyboardActions
            )
        }
        trailing?.invoke()
    }
}
