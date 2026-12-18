package net.minipod.android.core.nostr

import org.bouncycastle.asn1.sec.SECNamedCurves
import org.bouncycastle.crypto.params.ECDomainParameters
import java.math.BigInteger
import java.security.SecureRandom

/**
 * Shared secp256k1 key helpers (BouncyCastle), mirroring the derivation
 * `KeyManager` uses for nsec login so ephemeral keys (NIP-46 channel,
 * NWC client, …) produce identical x-only pubkeys cross-platform.
 */
object Secp256k1Keys {

    private val CURVE_PARAMS by lazy {
        val params = SECNamedCurves.getByName("secp256k1")
        ECDomainParameters(params.curve, params.g, params.n, params.h)
    }

    /** 32-byte x-only public key for a 32-byte private key. */
    fun xonlyPubkey(privBytes: ByteArray): ByteArray {
        val privInt = BigInteger(1, privBytes)
        val point = CURVE_PARAMS.g.multiply(privInt).normalize()
        return point.affineXCoord.encoded // always 32 bytes
    }

    /** Fresh 32-byte secp256k1 private key. */
    fun randomPrivkey(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
}
