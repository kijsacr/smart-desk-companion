package com.smartdesk.companion.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Tailscale host validation (ensuring cleartext HTTP is strictly
 * restricted to 100.64.0.0/10 or *.ts.net).
 */
class TailnetAddressValidatorTest {

    @Test
    fun `accepts Tailscale CGNAT IPv4 addresses and ts-net hostnames`() {
        assertTrue(TailnetAddressValidator.isAllowedTailnetHost("100.64.0.1"))
        assertTrue(TailnetAddressValidator.isAllowedTailnetHost("100.100.100.100"))
        assertTrue(TailnetAddressValidator.isAllowedTailnetHost("100.127.255.254"))
        assertTrue(TailnetAddressValidator.isAllowedTailnetHost("my-laptop.tail1234.ts.net"))
        assertTrue(TailnetAddressValidator.isAllowedTailnetHost("ARCH-BOOK.Tail-Ab12.TS.NET"))
    }

    @Test
    fun `rejects LAN, loopback, public IPs, and spoofed domains`() {
        assertFalse(TailnetAddressValidator.isAllowedTailnetHost("192.168.1.10"))
        assertFalse(TailnetAddressValidator.isAllowedTailnetHost("10.0.0.5"))
        assertFalse(TailnetAddressValidator.isAllowedTailnetHost("127.0.0.1"))
        assertFalse(TailnetAddressValidator.isAllowedTailnetHost("100.63.255.255"))
        assertFalse(TailnetAddressValidator.isAllowedTailnetHost("100.128.0.1"))
        assertFalse(TailnetAddressValidator.isAllowedTailnetHost("example.com"))
        assertFalse(TailnetAddressValidator.isAllowedTailnetHost("evil.ts.net.attacker.com"))
        assertFalse(TailnetAddressValidator.isAllowedTailnetHost("ts.net"))
        assertFalse(TailnetAddressValidator.isAllowedTailnetHost("0.0.0.0"))
    }

    @Test
    fun `parses host and optional port cleanly`() {
        val p1 = TailnetAddressValidator.parseAndValidate("http://100.88.12.34:8765/")
        assertNotNull(p1)
        assertEquals("100.88.12.34", p1!!.host)
        assertEquals(8765, p1.port)
        assertEquals("http://100.88.12.34:8765", p1.baseUrl)

        val p2 = TailnetAddressValidator.parseAndValidate("laptop.tail99.ts.net")
        assertNotNull(p2)
        assertEquals("laptop.tail99.ts.net", p2!!.host)
        assertEquals(8765, p2.port)

        assertNull(TailnetAddressValidator.parseAndValidate("192.168.0.5:8765"))
        assertNull(TailnetAddressValidator.parseAndValidate("100.64.0.1:99999"))
    }
}
