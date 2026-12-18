package net.minipod.android.core.auth

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Asks the signer app on screen (NIP-55). Needed when it won't answer in the background because it
 * wants the person's yes first, as Primal does for each clip and private note unless it's fully trusted.
 */
class SignerPrompt(private val activity: ComponentActivity) {
    private var waiting: CompletableDeferred<ActivityResult>? = null
    private val launcher = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        waiting?.complete(it)
    }

    private suspend fun ask(intent: Intent): ActivityResult? = withContext(Dispatchers.Main) {
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@withContext null
        val answer = CompletableDeferred<ActivityResult>()
        waiting = answer
        if (runCatching { launcher.launch(intent) }.isFailure) return@withContext null
        answer.await()
    }

    /** The activity is going away: whoever waits gets "no answer" instead of waiting forever. */
    fun close() {
        waiting?.cancel()
        if (current === this) current = null
    }

    companion object {
        @Volatile var current: SignerPrompt? = null
        private val oneAtATime = Mutex()

        /** Null when MiniPod isn't on screen, so nothing can be asked. */
        suspend fun ask(intent: Intent): ActivityResult? = oneAtATime.withLock {
            val prompt = current ?: return null
            try { prompt.ask(intent) } catch (e: kotlinx.coroutines.CancellationException) {
                kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.let { if (!it.isActive) throw e }
                null
            }
        }
    }
}
