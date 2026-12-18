package net.minipod.android.core.wallet

import android.util.Base64
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import net.minipod.android.core.auth.KeystoreService
import java.security.MessageDigest

/**
 * MiniPod no longer has an eCash wallet, but earlier versions stored Cashu proofs on the
 * device. Those proofs are bearer money that only exist here, so they are never deleted
 * silently. This reads them and exports standard `cashuA` tokens the user can redeem in any
 * Cashu wallet. It makes no network requests. Mirrors iOS `LegacyEcashRecovery`.
 */
class LegacyEcashRecovery(
    private val keystore: KeystoreService,
    private val gson: Gson
) {
    data class Balance(val mintURL: String, val sats: Long, val token: String)

    private data class Proof(val id: String, val amount: Long, val secret: String, val C: String)
    private data class TokenEntry(val mint: String, val proofs: List<Proof>)
    private data class Token(val token: List<TokenEntry>, val unit: String)

    fun balances(): List<Balance> = storedMintURLs().mapNotNull { mintURL ->
        val json = keystore.load(proofsKey(mintURL)) ?: return@mapNotNull null
        val proofs: List<Proof> = runCatching {
            gson.fromJson<List<Proof>>(json, object : TypeToken<List<Proof>>() {}.type)
        }.getOrNull().orEmpty()
        if (proofs.isEmpty()) return@mapNotNull null

        val mint = CORRECTED_MINT_URLS[mintURL] ?: mintURL
        val encoded = gson.toJson(Token(listOf(TokenEntry(mint, proofs)), "sat")).toByteArray(Charsets.UTF_8)
        val base64Url = Base64.encodeToString(encoded, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        Balance(mintURL = mint, sats = proofs.sumOf { it.amount }, token = "cashuA$base64Url")
    }

    fun hasBalance(): Boolean = balances().isNotEmpty()

    /** Permanently removes all legacy wallet data from this device. */
    fun deleteAll() {
        storedMintURLs().forEach { url ->
            keystore.delete(proofsKey(url))
            keystore.delete(pendingKey(url))
        }
        keystore.delete(MINT_LIST_KEY)
        keystore.delete(PENDING_QUOTES_KEY)
        keystore.delete(NUTZAP_KEY)
    }

    private fun storedMintURLs(): List<String> = keystore.load(MINT_LIST_KEY)?.let {
        runCatching { gson.fromJson<List<String>>(it, object : TypeToken<List<String>>() {}.type) }.getOrNull()
    }.orEmpty()

    private fun proofsKey(mintURL: String) = "minipod.cashu.proofs.${shortHash(mintURL)}"
    private fun pendingKey(mintURL: String) = "minipod.cashu.pending.${shortHash(mintURL)}"

    private fun shortHash(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)

    private companion object {
        const val MINT_LIST_KEY = "minipod.cashu.mints"
        const val PENDING_QUOTES_KEY = "minipod.cashu.pendingQuotes"
        const val NUTZAP_KEY = "minipod.cashu.nutzap.privkey"

        // Older versions lowercased the whole mint URL, which breaks this case-sensitive path.
        val CORRECTED_MINT_URLS = mapOf(
            "https://mint.minibits.cash/bitcoin" to "https://mint.minibits.cash/Bitcoin"
        )
    }
}
