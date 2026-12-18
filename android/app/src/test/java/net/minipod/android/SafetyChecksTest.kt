package net.minipod.android

import net.minipod.android.core.nostr.Bolt11
import net.minipod.android.core.nostr.RelayURLValidator
import net.minipod.android.core.nostr.URLSafety
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyChecksTest {

    @Test
    fun bolt11ReadsAmounts() {
        assertEquals(100_000L * 1_000, Bolt11.amountMsats("lnbc1m1pxyz"))      // 0.001 BTC
        assertEquals(2_500L * 1_000, Bolt11.amountMsats("lnbc25u1pxyz"))       // 25 µBTC
        assertEquals(1_000L, Bolt11.amountMsats("lnbc10n1pxyz"))               // 1 sat
        assertEquals(1L, Bolt11.amountMsats("lnbc10p1pxyz"))                   // 1 msat
        assertEquals(21_000L, Bolt11.amountMsats("LIGHTNING:lnbc210n1pxyz"))   // 21 sats
    }

    @Test
    fun bolt11RejectsBadInvoices() {
        assertNull(Bolt11.amountMsats("lnbc1pxyz"))      // no amount
        assertNull(Bolt11.amountMsats("lntb10n1pxyz"))   // testnet
        assertNull(Bolt11.amountMsats("lnbc05n1pxyz"))   // leading zero
        assertNull(Bolt11.amountMsats("lnbc15p1pxyz"))   // fractional msat
        assertNull(Bolt11.amountMsats("not an invoice"))
    }

    @Test
    fun onlyPublicHttpsUrlsAreAllowed() {
        assertTrue(URLSafety.isPublicHttps("https://blossom.primal.net/abc.m4a"))
        assertFalse(URLSafety.isPublicHttps("http://blossom.primal.net/abc.m4a"))
        assertFalse(URLSafety.isPublicHttps("file:///sdcard/a.m4a"))
        assertFalse(URLSafety.isPublicHttps("https://localhost/a.m4a"))
        assertFalse(URLSafety.isPublicHttps("https://192.168.1.10/a.m4a"))
        assertFalse(URLSafety.isPublicHttps("https://10.0.0.2/a.m4a"))
        assertFalse(URLSafety.isPublicHttps("https://127.0.0.1/a.m4a"))
        assertFalse(URLSafety.isPublicHttps("https://2130706433/a.m4a"))
        assertFalse(URLSafety.isPublicHttps("https://[::1]/a.m4a"))
        assertFalse(URLSafety.isPublicHttps("https://printer.local/a.m4a"))
    }

    @Test
    fun relaysMustBeEncryptedUnlessOnDevice() {
        assertTrue(RelayURLValidator.isAllowed("wss://relay.damus.io"))
        assertFalse(RelayURLValidator.isAllowed("ws://relay.damus.io"))
        assertTrue(RelayURLValidator.isAllowed("ws://localhost:7777"))
        assertTrue(RelayURLValidator.isAllowed("ws://127.0.0.1:7777"))
        assertFalse(RelayURLValidator.isAllowed("https://relay.damus.io"))
        assertFalse(RelayURLValidator.isAllowed("wss://"))
    }
}
