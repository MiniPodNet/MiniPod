package net.minipod.android.core.nostr.nips

object Nip19 {

    private const val CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private val CHARSET_MAP = CHARSET.mapIndexed { i, c -> c to i }.toMap()

    fun decode(bech32: String): Pair<String, ByteArray> {
        val lower = bech32.lowercase()
        val sepIndex = lower.lastIndexOf('1')
        require(sepIndex > 0) { "Invalid bech32: no separator" }
        val hrp = lower.substring(0, sepIndex)
        val data = lower.substring(sepIndex + 1)
        require(data.length >= 6) { "Invalid bech32: too short" }
        val all = data.map {
            CHARSET_MAP[it] ?: error("Invalid bech32 character: $it")
        }
        // Without checksum verification, a typo in an nsec/npub would silently decode to a
        // different-but-plausible 32-byte payload. Verify per BIP-0173.
        require(verifyChecksum(hrp, all)) { "Invalid bech32 checksum" }
        val bytes = convertBits(all.dropLast(6), 5, 8, false).map { it.toByte() }.toByteArray()
        return hrp to bytes
    }

    /** Bech32 with any prefix (ncryptsec). */
    fun encode(hrp: String, data: ByteArray): String = encodeBech32(hrp, data)

    fun encodeNsec(privkeyHex: String): String {
        val bytes = hexToBytes(privkeyHex)
        return encodeBech32("nsec", bytes)
    }

    fun encodeNpub(pubkeyHex: String): String {
        val bytes = hexToBytes(pubkeyHex)
        return encodeBech32("npub", bytes)
    }

    fun encodeNote(eventIdHex: String): String {
        val bytes = hexToBytes(eventIdHex)
        return encodeBech32("note", bytes)
    }

    /**
     * Encodes an event pointer as a TLV `nevent1...` string (NIP-19).
     * Relay hints let a receiving client find the event even when it lives on a
     * relay outside that client's default set — always pass them when known.
     */
    fun encodeNevent(
        eventIdHex: String,
        relays: List<String> = emptyList(),
        authorHex: String? = null,
        kind: Int? = null
    ): String {
        val idBytes = hexToBytes(eventIdHex)
        require(idBytes.size == 32) { "Event id must be 32 bytes" }

        val tlv = ArrayList<Byte>()
        tlv.add(0x00)
        tlv.add(32)
        idBytes.forEach { tlv.add(it) }

        for (relay in relays) {
            val relayBytes = relay.toByteArray(Charsets.UTF_8)
            // TLV length field is a single byte; skip hints that can't fit.
            if (relayBytes.isEmpty() || relayBytes.size > 255) continue
            tlv.add(0x01)
            tlv.add(relayBytes.size.toByte())
            relayBytes.forEach { tlv.add(it) }
        }

        val authorBytes = authorHex?.let { runCatching { hexToBytes(it) }.getOrNull() }
        if (authorBytes != null && authorBytes.size == 32) {
            tlv.add(0x02)
            tlv.add(32)
            authorBytes.forEach { tlv.add(it) }
        }

        if (kind != null && kind >= 0) {
            tlv.add(0x03)
            tlv.add(4)
            tlv.add(((kind shr 24) and 0xff).toByte())
            tlv.add(((kind shr 16) and 0xff).toByte())
            tlv.add(((kind shr 8) and 0xff).toByte())
            tlv.add((kind and 0xff).toByte())
        }

        return encodeBech32("nevent", tlv.toByteArray())
    }

    private fun encodeBech32(hrp: String, data: ByteArray): String {
        val converted = convertBits(data.map { it.toInt() and 0xff }, 8, 5, true)
        val checksum = createChecksum(hrp, converted)
        val encoded = (converted + checksum).joinToString("") { CHARSET[it].toString() }
        return "${hrp}1$encoded"
    }

    fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Hex string must have even length" }
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun convertBits(data: List<Int>, fromBits: Int, toBits: Int, pad: Boolean): List<Int> {
        var acc = 0
        var bits = 0
        val result = mutableListOf<Int>()
        val maxv = (1 shl toBits) - 1
        for (value in data) {
            acc = (acc shl fromBits) or value
            bits += fromBits
            while (bits >= toBits) {
                bits -= toBits
                result.add((acc shr bits) and maxv)
            }
        }
        if (pad && bits > 0) {
            result.add((acc shl (toBits - bits)) and maxv)
        }
        return result
    }

    private fun polymod(values: List<Int>): Long {
        val generator = longArrayOf(0x3b6a57b2L, 0x26508e6dL, 0x1ea119faL, 0x3d4233ddL, 0x2a1462b3L)
        var chk = 1L
        for (v in values) {
            val top = chk shr 25
            chk = ((chk and 0x1ffffff) shl 5) xor v.toLong()
            for (i in 0..4) {
                if ((top shr i) and 1L != 0L) chk = chk xor generator[i]
            }
        }
        return chk
    }

    private fun hrpExpand(hrp: String): List<Int> {
        val result = mutableListOf<Int>()
        hrp.forEach { result.add(it.code shr 5) }
        result.add(0)
        hrp.forEach { result.add(it.code and 31) }
        return result
    }

    private fun createChecksum(hrp: String, data: List<Int>): List<Int> {
        val values = hrpExpand(hrp) + data + listOf(0, 0, 0, 0, 0, 0)
        val polymod = polymod(values) xor 1
        return (0..5).map { ((polymod shr (5 * (5 - it))) and 31).toInt() }
    }

    private fun verifyChecksum(hrp: String, data: List<Int>): Boolean =
        polymod(hrpExpand(hrp) + data) == 1L
}
