package net.minipod.android.core.auth

import android.content.Context
import android.net.Uri
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.minipod.android.core.nostr.EventSigner
import net.minipod.android.core.nostr.NostrEvent
import net.minipod.android.core.nostr.UnsignedEvent
import net.minipod.android.core.nostr.isValid
import net.minipod.android.core.nostr.nips.Nip19
import java.security.MessageDigest

/**
 * NIP-55 signer — delegates signing to an on-device Android signer app (e.g. Amber).
 *
 * Login captures the user's pubkey + the signer's package via a `get_public_key` Intent
 * (handled in the UI layer). Actual signing then goes through the signer's **ContentResolver**
 * API, which works in the background (no per-event popup) once the user has granted MiniPod
 * permission in the signer. This is the integration Amber and other Android clients use.
 *
 * Spec: https://github.com/nostr-protocol/nips/blob/master/55.md
 */
class AmberSigner(
    private val context: Context,
    override val publicKeyHex: String,
    private val signerPackage: String,
    private val gson: Gson
) : net.minipod.android.core.nostr.PrivateSigner {

    /** The signer app gave no answer in the background; it may want the person's yes first. Asking later can work. */
    class NoAnswer : IllegalStateException("Your signer app didn't answer. Open it and allow MiniPod.")

    /**
     * Things MiniPod signs by itself must not keep opening the signer app: signing in to a relay or
     * the alert service and saving Ask's memory never do, announcing the inbox at most once per launch.
     */
    private fun mayAskOnScreen(kind: Int) = when (kind) {
        22242, 27235, 30078 -> false
        net.minipod.android.core.nostr.nips.Nip17.INBOX_RELAYS_KIND -> !askedForInbox.getAndSet(true)
        else -> true
    }
    private val askedForInbox = java.util.concurrent.atomic.AtomicBoolean()

    /** Shows the signer app so the person can say yes. Only for what they just did, never for a check. */
    private suspend fun askOnScreen(type: String, payload: String, pubkeyHex: String?): android.content.Intent {
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse("nostrsigner:$payload"))
            .setPackage(signerPackage)
            .putExtra("type", type)
            .putExtra("id", java.util.UUID.randomUUID().toString())
            .putExtra("current_user", publicKeyHex)
        if (pubkeyHex != null) intent.putExtra("pubkey", pubkeyHex)
        val answer = SignerPrompt.ask(intent) ?: throw NoAnswer()
        return answer.data?.takeIf { answer.resultCode == android.app.Activity.RESULT_OK && !it.getBooleanExtra("rejected", false) }
            ?: error("Your signer app said no")
    }

    /** NIP-55: NIP44_ENCRYPT, NIP44_DECRYPT and NIP04_DECRYPT through the signer app. */
    private suspend fun cipher(type: String, text: String, pubkeyHex: String): String = withContext(Dispatchers.IO) {
        require(signerPackage.isNotBlank()) { "No signer app configured" }
        val cursor = context.contentResolver.query(
            Uri.parse("content://$signerPackage.$type"), arrayOf(text, pubkeyHex, publicKeyHex), null, null, null
        )
        if (cursor == null) {
            if (type != "NIP44_ENCRYPT") throw NoAnswer()
            return@withContext askOnScreen("nip44_encrypt", text, pubkeyHex).getStringExtra("result")
                ?: error("Your signer app gave no answer")
        }
        cursor.use { c ->
            if (!c.moveToFirst()) error("Your signer app said no")
            val rejected = c.getColumnIndex("rejected").takeIf { it >= 0 }?.let { c.getString(it) }
            if (rejected == "true") error("Your signer app said no")
            val idx = c.getColumnIndex("result")
            if (idx < 0) error("Your signer app gave no answer")
            c.getString(idx) ?: error("Your signer app gave no answer")
        }
    }

    override suspend fun nip44Encrypt(plaintext: String, pubkeyHex: String) = cipher("NIP44_ENCRYPT", plaintext, pubkeyHex)
    override suspend fun nip44Decrypt(payload: String, pubkeyHex: String) = cipher("NIP44_DECRYPT", payload, pubkeyHex)
    override suspend fun nip04Decrypt(payload: String, pubkeyHex: String) = cipher("NIP04_DECRYPT", payload, pubkeyHex)

    override suspend fun sign(event: UnsignedEvent): NostrEvent = withContext(Dispatchers.IO) {
        require(signerPackage.isNotBlank()) { "No signer app configured" }

        val eventObj = linkedMapOf<String, Any>(
            "pubkey" to event.pubkey,
            "created_at" to event.created_at,
            "kind" to event.kind,
            "tags" to event.tags,
            "content" to event.content
        )
        val eventJson = gson.toJson(eventObj)

        // NIP-55 ContentResolver: query content://<package>.SIGN_EVENT with the payload,
        // an empty id, and the logged-in user pubkey as the projection args.
        val uri = Uri.parse("content://$signerPackage.SIGN_EVENT")
        val cursor = context.contentResolver.query(
            uri,
            arrayOf(eventJson, "", publicKeyHex),
            null, null, null
        )
        if (cursor == null) {
            if (!mayAskOnScreen(event.kind)) throw NoAnswer()
            val answer = askOnScreen("sign_event", eventJson, null)
            answer.getStringExtra("event")?.let { json ->
                runCatching { gson.fromJson(json, NostrEvent::class.java) }.getOrNull()
                    ?.takeIf { it.pubkey == publicKeyHex && it.isValid() && it.isWhatWasAsked(event) }
                    ?.let { return@withContext it }
            }
            val sig = (answer.getStringExtra("signature") ?: answer.getStringExtra("result")) ?: error("Signer returned no signature")
            return@withContext NostrEvent(
                id = sha256Hex(event.serialized()), pubkey = event.pubkey, created_at = event.created_at,
                kind = event.kind, tags = event.tags, content = event.content, sig = sig
            ).also { check(it.isValid()) { "Your signer app gave a signature that doesn't fit" } }
        }

        cursor.use { c ->
            if (!c.moveToFirst()) error("Signer rejected the request")

            fun column(name: String): String? {
                val idx = c.getColumnIndex(name)
                return if (idx >= 0) c.getString(idx) else null
            }

            if (column("rejected") == "true") error("Signing was rejected in your signer app")

            // Prefer the full signed event when the signer returns it.
            column("event")?.let { json ->
                runCatching { gson.fromJson(json, NostrEvent::class.java) }.getOrNull()
                    ?.takeIf { it.sig.isNotBlank() && it.pubkey == publicKeyHex && it.isValid() && it.isWhatWasAsked(event) }
                    ?.let { return@withContext it }
            }

            // Fall back to rebuilding the event from the returned signature.
            val sig = column("result") ?: error("Signer returned no signature")
            NostrEvent(
                id = sha256Hex(event.serialized()),
                pubkey = event.pubkey,
                created_at = event.created_at,
                kind = event.kind,
                tags = event.tags,
                content = event.content,
                sig = sig
            ).also { check(it.isValid()) { "Your signer app signed with a different account. Switch back to this account in it, or sign in again." } }
        }
    }

    /** A signer that changed the words or tags signed something else. */
    private fun NostrEvent.isWhatWasAsked(asked: UnsignedEvent) =
        kind == asked.kind && content == asked.content && tags == asked.tags

    private fun sha256Hex(input: String): String =
        Nip19.bytesToHex(MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)))
}
