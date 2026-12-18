package net.minipod.android.presentation.mp

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.foundation.layout.heightIn
import net.minipod.android.core.audio.TalkClips
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.MicNone
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import net.minipod.android.core.audio.TalkAuth
import net.minipod.android.core.audio.TalkMemory
import net.minipod.android.core.audio.TalkSession
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.ToastType
import net.minipod.android.presentation.components.rememberHaptics
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

// The Ask tab: MiniPod's voice assistant. Two eyes float over a slowly drifting halftone dot
// field. Talk to it or type; it can also find public clips and play them. Talk is Gemini Live through the MiniPod Talk bridge, after a consent prompt. The person signs
// in with their npub (NIP-98) and Talk brings their instructions and memory. Mirrors iOS MPTalkView.swift.

/** Eye pose and blink timing, kept between frames. */
private class EyesMotion {
    var lookX = 0.0; var lookY = 0.0; var wantX = 0.0; var wantY = 0.0; var happy = 0.0
    var blinkStart = -1.0; var nextBlink = 1.5; var nextGlance = 2.0; var last = 0.0
    /** How much the dots show each mood, eased so changes flow (0..1 each). */
    var listen = 0.0; var think = 0.0; var speak = 0.0; var fieldLast = 0.0
}

/** What Ask is doing, for the eyes and the dots. */
private enum class TalkMood { Idle, Listening, Thinking, Speaking }

private const val GREETING = "Ask me anything"

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MPTalkScreen(
    onStartTalking: () -> Unit, onFinishedTalking: () -> Unit = {}, onBarHidden: (Boolean) -> Unit = {}, onSignIn: () -> Unit = {},
    /** Plays a clip Ask found, on Home. */
    onPlayClip: (net.minipod.android.domain.models.AudioPost) -> Unit = {}
) {
    val palette = LocalMPPalette.current
    val keyManager: net.minipod.android.core.auth.KeyManager = org.koin.compose.koinInject()
    val relayPool: net.minipod.android.core.nostr.RelayPool = org.koin.compose.koinInject()
    val contacts: net.minipod.android.core.nostr.ContactListManager = org.koin.compose.koinInject()
    val blockList: net.minipod.android.core.services.BlockList = org.koin.compose.koinInject()
    val feedService: net.minipod.android.core.services.FeedService = org.koin.compose.koinInject()
    val profileService: net.minipod.android.core.services.ProfileService = org.koin.compose.koinInject()
    val signedIn by keyManager.isLoggedIn.collectAsState()
    val pubkey by keyManager.publicKeyHex.collectAsState()
    val scope = rememberCoroutineScope()
    val toasts = LocalToastStore.current
    val haptics = rememberHaptics()
    val session = remember { TalkSession(MPStore.prefs) }
    val clips = remember { TalkClips(feedService, profileService) }
    // v2: the consent now also covers memory, so everyone sees it once more.
    var consented by remember { mutableStateOf(MPStore.prefs.getBoolean("minipod.talk.consent.v2", false)) }
    var showConsent by remember { mutableStateOf(false) }
    /** Typed before the person allowed Ask. */
    var waitingText by remember { mutableStateOf<String?>(null) }
    /** A start waiting for the signer's proof: a second tap, leaving or another account cancels it. */
    var starting by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var typing by remember { mutableStateOf<String?>(null) }
    var bridge by remember { mutableStateOf<String?>(null) }
    var answer by remember { mutableStateOf(GREETING) }
    var said by remember { mutableStateOf("") }
    var happyUntil by remember { mutableLongStateOf(0L) }
    val gate = rememberMicGate { toasts.show("Allow the microphone to talk", ToastType.Error) }
    val latestPlay by androidx.compose.runtime.rememberUpdatedState(onPlayClip)
    DisposableEffect(Unit) {
        clips.onPlay = { post -> session.stop(); latestPlay(post) }
        session.onTool = { name, args -> clips.run(name, args, contacts.followedPubkeys.value, blockList.blocked.value) }
        // After each conversation, Talk updates what it remembers (unless the person turned that off).
        session.onEnded = { said ->
            keyManager.makePrivateSigner().getOrNull()?.let { TalkMemory.learn(said, session.bridgeUrl, it, relayPool, MPStore.prefs) }
        }
        onDispose { session.release(); onBarHidden(false) }
    }
    LaunchedEffect(pubkey, signedIn) {
        if (!signedIn) return@LaunchedEffect
        TalkMemory.load(pubkey, MPStore.prefs)
        TalkMemory.sync(keyManager.makePrivateSigner().getOrNull(), relayPool, MPStore.prefs)
    }
    // The tab bar would cover the consent sheet's button.
    LaunchedEffect(showConsent) { onBarHidden(showConsent) }
    LaunchedEffect(session.phase) { if (session.phase == TalkSession.Phase.Speaking) happyUntil = System.currentTimeMillis() + 1200 }
    // A typed conversation left open would use up the day's minutes while nobody is asking.
    val typedIdle = session.isTyped && session.phase == TalkSession.Phase.Listening && !session.isThinking
    LaunchedEffect(typedIdle) {
        if (!typedIdle) return@LaunchedEffect
        kotlinx.coroutines.delay(90_000)
        said = session.heard
        if (session.reply.isNotEmpty()) answer = session.reply
        session.stop()
    }

    fun begin(typed: String? = null) {
        onStartTalking()
        val signer = keyManager.makeSigner().getOrNull()
        if (signer == null) { onSignIn(); return }
        TalkMemory.load(pubkey, MPStore.prefs)
        if (typed == null) clips.clear()
        val d = TalkMemory.data
        val context: Map<String, Any> = mapOf(
            "instructions" to d.instructions, "memory" to if (d.remember) d.memory else "",
            "guide" to net.minipod.android.core.audio.TalkGuide.TEXT, "clips" to true
        )
        val account = pubkey
        starting?.cancel()
        starting = scope.launch {
            val proof = runCatching { TalkAuth.proof(TalkSession.originOf(session.bridgeUrl), "GET", signer) }.getOrNull()
            // Only if nobody stopped it meanwhile and the same account is still in use.
            if (!isActive || keyManager.publicKeyHex.value != account) return@launch
            session.start(proof, context, typed)
        }.also { job -> job.invokeOnCompletion { if (starting === job) starting = null } }
    }
    fun talk() {
        haptics.medium()
        if (session.isActive) { session.stop(); return }
        starting?.let { it.cancel(); starting = null; return }
        if (!signedIn) { onSignIn(); return }
        waitingText = null
        gate { if (consented) begin() else showConsent = true }
    }
    fun sendTyped(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        if (session.isActive) { clips.hide(); session.sendText(t); return }
        clips.clear()
        if (consented) begin(t) else { waitingText = t; showConsent = true }
    }

    val phase = session.phase
    val mood = when (phase) {
        TalkSession.Phase.Connecting -> TalkMood.Thinking
        TalkSession.Phase.Speaking -> TalkMood.Speaking
        TalkSession.Phase.Listening -> if (session.isThinking) TalkMood.Thinking else if (session.isTyped) TalkMood.Idle else TalkMood.Listening
        else -> TalkMood.Idle
    }
    // Only while something is happening: the eyes and dots say the rest.
    val status = when (phase) {
        TalkSession.Phase.Idle -> ""; TalkSession.Phase.Connecting -> "CONNECTING"
        TalkSession.Phase.Listening -> if (session.isTyped) (if (session.isThinking) "THINKING" else "") else "LISTENING"
        TalkSession.Phase.Speaking -> "SPEAKING"; is TalkSession.Phase.Failed -> "NOT CONNECTED"
    }
    val statusColor = when (phase) {
        TalkSession.Phase.Listening -> Color(0xFF3DDC84); TalkSession.Phase.Speaking -> palette.signal
        TalkSession.Phase.Connecting -> Color(0xFFF2C46B); is TalkSession.Phase.Failed -> Color(0xFFFF5A52); TalkSession.Phase.Idle -> Color(0xFF4A4A4E)
    }
    // When the conversation ends, whatever was playing before carries on.
    var wasTalking by remember { mutableStateOf(false) }
    LaunchedEffect(session.isActive) {
        if (wasTalking && !session.isActive) onFinishedTalking()
        wasTalking = session.isActive
    }
    val shownSaid = if (session.isActive) session.heard else said
    val shownAnswer = when {
        phase is TalkSession.Phase.Failed -> phase.message
        session.isActive -> session.reply.ifEmpty {
            if (session.isTyped) (if (session.isThinking) "One moment…" else "What else?")
            else if (phase == TalkSession.Phase.Connecting) "Connecting…" else "I’m listening."
        }
        else -> answer
    }

    // One clock for both drawings.
    var t by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) { val start = withFrameNanos { it }; while (true) { withFrameNanos { t = (it - start) / 1e9f }; kotlinx.coroutines.delay(25) } }   // about 30 drawings a second are plenty
    val eyes = remember { EyesMotion() }
    val signal = palette.signal

    Box(Modifier.fillMaxSize().background(palette.background)) {
        Canvas(Modifier.fillMaxSize().clearAndSetSemantics { }) {
            // The dots drift slowly. Listening: soft rings move in towards the eyes. Thinking: a slow
            // sweep turns around them. Speaking: rings pulse out from them.
            val time = t.toDouble()
            val fdt = min(0.1, max(0.0, time - eyes.fieldLast)); eyes.fieldLast = time
            val ease = min(1.0, fdt * 3)
            eyes.listen += ((if (mood == TalkMood.Listening) 1.0 else 0.0) - eyes.listen) * ease
            eyes.think += ((if (mood == TalkMood.Thinking) 1.0 else 0.0) - eyes.think) * ease
            eyes.speak += ((if (mood == TalkMood.Speaking) 1.0 else 0.0) - eyes.speak) * ease
            val step = 15.dp.toPx()
            val ex = size.width / 2; val ey = size.height * 0.3f
            var y = step / 2
            while (y < size.height) {
                var x = step / 2
                while (x < size.width) {
                    val nx = x / density * 0.0085; val ny = y / density * 0.0085
                    var v = 0.5 + 0.28 * sin(nx * 1.3 + time * 0.08 + sin(ny * 1.7 - time * 0.21) * 1.6) +
                        0.22 * sin(ny * 1.1 - time * 0.07 + cos(nx * 0.9 + time * 0.17) * 2.1)
                    val dx = (x - ex).toDouble(); val dy = ((y - ey) * 1.1).toDouble()
                    val d = hypot(dx, dy) / size.width
                    v = v * 0.55 + max(0.0, 1 - d * 1.8) * 0.22
                    // Calm when idle: the field sits back.
                    v *= 0.9 + 0.1 * max(eyes.listen, max(eyes.think, eyes.speak))
                    if (eyes.listen > 0.01) v += eyes.listen * max(0.0, sin(d * 15 + time * 2.4)).pow(6) * 0.32 * max(0.0, 1 - d * 0.9)
                    if (eyes.speak > 0.01) v += eyes.speak * max(0.0, sin(d * 12 - time * 2.2)).pow(4) * 0.42 * max(0.0, 1 - d * 0.8)
                    if (eyes.think > 0.01) {
                        val angle = kotlin.math.atan2(dy, dx) - time * 1.3
                        v += eyes.think * max(0.0, cos(angle)).pow(10) * 0.38 * max(0.0, 1 - d * 1.1)
                    }
                    v = v.coerceIn(0.0, 1.0)
                    val r = (0.4 + 4.2 * v.pow(1.6)).toFloat() * density
                    // Wide screens (the centred column): the dots fade out at the sides instead of ending in a line.
                    val edge = if (size.width > 500 * density) min(1f, min(x, size.width - x) / (size.width * 0.12f)) else 1f
                    drawCircle(signal.copy(alpha = (0.12 + 0.48 * v).toFloat() * edge), r, Offset(x, y))
                    x += step
                }
                y += step
            }
        }

        Column(Modifier.fillMaxSize().statusBarsPadding().padding(bottom = 136.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp).padding(top = 4.dp), contentAlignment = Alignment.Center) {
                if (status.isNotEmpty()) Row(
                    Modifier.semantics { contentDescription = "Status: $status" },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(statusColor))
                    Text(status, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, letterSpacing = 2.sp, color = palette.secondaryText)
                }
                if (session.isActive || shownAnswer != GREETING || clips.shown.isNotEmpty()) Row(Modifier.fillMaxWidth()) {
                    Spacer(Modifier.weight(1f))
                    MPCircleButton(Icons.Outlined.Add, "New conversation", size = 40.dp) {
                        session.stop(); clips.clear(); said = ""; answer = GREETING
                    }
                }
            }
            Canvas(
                Modifier.padding(top = 14.dp).size(240.dp, 200.dp).clearAndSetSemantics { }.combinedClickable(
                    interactionSource = null, indication = null, onClick = {},
                    // Test builds: press and hold the eyes to change the Talk bridge address.
                    onLongClick = { if (MPStore.isTestBuild) bridge = session.bridgeUrl }
                )
            ) {
                val now = t.toDouble()
                val dt = min(0.05, max(0.0, now - eyes.last)); eyes.last = now
                var blink = 1.0
                if (now > eyes.nextBlink && eyes.blinkStart < 0) eyes.blinkStart = now
                if (eyes.blinkStart >= 0) {
                    val p = (now - eyes.blinkStart) / 0.22
                    if (p < 1) blink = 1 - 0.9 * sin(p * PI) else {
                        eyes.blinkStart = -1.0
                        eyes.nextBlink = now + 3.5 + Random.nextDouble(0.0, 3.0)
                    }
                }
                if (now > eyes.nextGlance) {
                    when (mood) {
                        // Listening: looks at you. Thinking: looks up and to the side.
                        TalkMood.Listening -> { eyes.wantX = Random.nextDouble(-3.0, 3.0); eyes.wantY = 0.0 }
                        TalkMood.Thinking -> { eyes.wantX = Random.nextDouble(7.0, 12.0) * (if (Random.nextBoolean()) 1 else -1); eyes.wantY = -7.0 }
                        // Speaking: stays with you, with small slow looks. Idle: looks around a little.
                        TalkMood.Speaking -> { eyes.wantX = Random.nextDouble(-3.0, 3.0); eyes.wantY = Random.nextDouble(-1.0, 1.0) }
                        else -> { eyes.wantX = Random.nextDouble(-8.0, 8.0); eyes.wantY = Random.nextDouble(-3.0, 3.0) }
                    }
                    eyes.nextGlance = now + 3 + Random.nextDouble(0.0, 3.0)
                }
                val isHappy = System.currentTimeMillis() < happyUntil
                eyes.lookX += ((if (isHappy) 0.0 else eyes.wantX) - eyes.lookX) * min(1.0, dt * 3)
                eyes.lookY += ((if (isHappy) 0.0 else eyes.wantY) - eyes.lookY) * min(1.0, dt * 3)
                eyes.happy += ((if (isHappy) 1.0 else 0.0) - eyes.happy) * min(1.0, dt * 10)
                val dp = density
                val cx = size.width / 2 + eyes.lookX.toFloat() * dp; val cy = size.height / 2 + eyes.lookY.toFloat() * dp
                // Speaking: a slow, gentle breath. Listening: a little taller, paying attention.
                val bounce = 1 + 0.03 * eyes.speak * sin(now * 2.2) + 0.06 * eyes.listen
                val w = 22 * dp; val h = max(5.0, 59 * blink * bounce).toFloat() * dp; val gap = 48 * dp
                // The eyes take the theme's strongest text colour, so they still show on Light.
                val white = palette.hiText
                for (side in listOf(-1f, 1f)) {
                    val x = cx + side * gap / 2
                    // A soft glow behind each eye.
                    drawCircle(Brush.radialGradient(listOf(white.copy(alpha = 0.22f), Color.Transparent), Offset(x, cy), 34 * dp), 34 * dp, Offset(x, cy))
                    if (eyes.happy > 0.5) {
                        drawArc(white, 200f, 140f, false, Offset(x - 17 * dp, cy + 11 * dp - 17 * dp), Size(34 * dp, 34 * dp),
                            style = Stroke(8 * dp, cap = StrokeCap.Round))
                    } else {
                        drawRoundRect(white, Offset(x - w / 2, cy - h / 2), Size(w, h), CornerRadius(w / 2, w / 2))
                    }
                }
                // Thinking: three small dots under the eyes, lighting up in turn.
                if (mood == TalkMood.Thinking) for (i in 0 until 3) {
                    val glow = 0.25 + 0.75 * max(0.0, sin(now * 5 - i * 0.9)).pow(2)
                    drawCircle(white.copy(alpha = glow.toFloat()), 4 * dp, Offset(size.width / 2 + (i - 1) * 16 * dp, size.height / 2 + 56 * dp))
                }
            }
            Column(
                Modifier.padding(horizontal = 30.dp, vertical = 14.dp)
                    .background(Brush.radialGradient(listOf(palette.background.copy(alpha = 0.82f), palette.background.copy(alpha = 0f)))),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (shownSaid.isNotEmpty()) Text(shownSaid, fontSize = 14.5.sp, color = Color(0xFFA9A9AE), maxLines = 3, textAlign = TextAlign.Center)
                Text(shownAnswer, fontSize = 18.sp, fontWeight = FontWeight.Medium, color = palette.hiText, textAlign = TextAlign.Center, lineHeight = 24.sp)
            }
            // Up to three of the clips Ask found; the same numbers it says out loud.
            if (clips.shown.isNotEmpty()) Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                clips.shown.take(3).forEachIndexed { i, post ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 50.dp).mpCard()
                            .mpTap(label = "Play ${TalkClips.title(post)} by ${post.username}") { clips.onPlay(post) }.padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("${i + 1}", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = palette.secondaryText, modifier = Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(TalkClips.title(post), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText, maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            Text("${post.username} · ${post.formattedDuration}", fontSize = 12.5.sp, color = palette.secondaryText, maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }
                        Icon(Icons.Filled.PlayArrow, null, tint = palette.signal, modifier = Modifier.size(18.dp))
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(34.dp)) {
                MPCircleButton(Icons.Outlined.Keyboard, "Type instead", size = 46.dp) {
                    if (!signedIn) onSignIn() else typing = ""
                }
                Box(
                    Modifier.size(78.dp).shadow(11.dp, CircleShape, ambientColor = signal, spotColor = signal).clip(CircleShape)
                        .background(Brush.radialGradient(listOf(Color(0xFF2E2E32), Color(0xFF141416))))
                        .border(3.dp, signal, CircleShape).mpTap(label = if (session.isActive) "Stop talking" else "Talk") { talk() },
                    contentAlignment = Alignment.Center
                ) { Icon(if (session.isActive) Icons.Filled.Stop else Icons.Outlined.MicNone, null, tint = Color.White, modifier = Modifier.size(28.dp)) }
                MPCircleButton(
                    if (session.muted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                    if (session.muted) "Unmute replies" else "Mute replies", size = 46.dp
                ) { session.muted = !session.muted }
            }
        }

    // Inside the Box: the screen sits in a Column, so anything after the Box would land off screen.
    MPChoiceSheet(true.takeIf { showConsent }, { showConsent = false }, { "Ask uses Google Gemini" },
        { "What you say or type is sent to Google Gemini to understand you and answer, with the titles of public clips it finds for you. Ask also remembers useful things you tell it, like your name and interests. You can see, change or delete that in Settings → Ask. Nothing is sent until you ask." }) {
        listOf(MPChoice("Allow") {
            consented = true
            MPStore.prefs.edit().putBoolean("minipod.talk.consent.v2", true).apply()
            val text = waitingText
            waitingText = null
            if (text != null) begin(text) else gate { begin() }
        })
    }
    typing?.let { current ->
        TalkTextDialog("Type your question", null, current, "Ask anything", "Send", onCancel = { typing = null }) { typing = null; sendTyped(it) }
    }
    bridge?.let { current ->
        TalkTextDialog("Talk bridge address", "Leave empty for the MiniPod bridge. Emulator to Mac: ws://10.0.2.2:8787", current,
            TalkSession.DEFAULT_BRIDGE, "Save", onCancel = { bridge = null }) {
            session.bridgeUrl = it.trim().ifEmpty { TalkSession.DEFAULT_BRIDGE }; bridge = null
        }
    }
    }
}

@Composable
private fun TalkTextDialog(title: String, message: String?, initial: String, placeholder: String, action: String, onCancel: () -> Unit, onDone: (String) -> Unit) {
    val palette = LocalMPPalette.current
    var text by remember { mutableStateOf(initial) }
    Dialog(onDismissRequest = onCancel) {
        Column(
            Modifier.clip(RoundedCornerShape(24.dp)).background(palette.background).border(1.dp, palette.rim, RoundedCornerShape(24.dp)).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText)
            message?.let { Text(it, fontSize = 13.5.sp, color = palette.secondaryText) }
            MPTextField(text, { text = it }, placeholder)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                MPTextButton("Cancel", onClick = onCancel)
                Spacer(Modifier.width(12.dp))
                MPTextButton(action, weight = FontWeight.SemiBold, color = palette.signal) { onDone(text) }
            }
        }
    }
}
