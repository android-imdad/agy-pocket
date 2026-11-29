package io.github.androidimdad.agypocket.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingUriTest {
    private val pin = "q3uS0n2x8P0r5s2u9DkqQ6m3W1yQxQv1kR0bZ8eYJ0A"
    private val token = "Zm9vYmFyYmF6cXV4cXV1eHF1dXhxdXV4cXV1eHF1dXg"

    /** The example URI from PROTOCOL.md. */
    private val docExample =
        "agypocket://pair?v=1&name=Studio%20Mac&addrs=192.168.1.20:47347,10.0.0.5:47347&fp=$pin&t=$token"

    private fun valid(uri: String): PairingInfo {
        val result = PairingUri.parse(uri)
        assertTrue("expected valid, got $result", result is PairingUriResult.Valid)
        return (result as PairingUriResult.Valid).info
    }

    private fun invalid(uri: String): PairingUriResult.Invalid {
        val result = PairingUri.parse(uri)
        assertTrue("expected invalid, got $result", result is PairingUriResult.Invalid)
        return result as PairingUriResult.Invalid
    }

    private fun uri(
        v: String? = "1",
        name: String? = "Studio%20Mac",
        addrs: String? = "192.168.1.20:47347",
        fp: String? = pin,
        t: String? = token,
    ): String {
        val params = listOfNotNull(
            v?.let { "v=$it" },
            name?.let { "name=$it" },
            addrs?.let { "addrs=$it" },
            fp?.let { "fp=$it" },
            t?.let { "t=$it" },
        )
        return "agypocket://pair?" + params.joinToString("&")
    }

    @Test
    fun parsesTheDocumentationExample() {
        val info = valid(docExample)
        assertEquals("Studio Mac", info.name)
        assertEquals(listOf(HostPort("192.168.1.20", 47347), HostPort("10.0.0.5", 47347)), info.addrs)
        assertEquals(pin, info.pin)
        assertEquals(token, info.token)
    }

    @Test
    fun ignoresUnknownParamsAndParamOrder() {
        val info = valid("agypocket://pair?t=$token&extra=1&fp=$pin&addrs=10.0.0.5:1&name=Mac&v=1")
        assertEquals("Mac", info.name)
        assertEquals(listOf(HostPort("10.0.0.5", 1)), info.addrs)
    }

    @Test
    fun acceptsSurroundingWhitespaceAndUpperCaseScheme() {
        assertEquals("Studio Mac", valid("  AGYPOCKET://PAIR?" + docExample.substringAfter('?') + "\n").name)
    }

    @Test
    fun reportsEachMissingParam() {
        assertEquals(PairingUriResult.Invalid(PairingUriError.MISSING_PARAM, "v"), invalid(uri(v = null)))
        assertEquals(PairingUriResult.Invalid(PairingUriError.MISSING_PARAM, "name"), invalid(uri(name = null)))
        assertEquals(PairingUriResult.Invalid(PairingUriError.MISSING_PARAM, "addrs"), invalid(uri(addrs = null)))
        assertEquals(PairingUriResult.Invalid(PairingUriError.MISSING_PARAM, "fp"), invalid(uri(fp = null)))
        assertEquals(PairingUriResult.Invalid(PairingUriError.MISSING_PARAM, "t"), invalid(uri(t = null)))
    }

    @Test
    fun rejectsOtherVersions() {
        assertEquals(PairingUriError.BAD_VERSION, invalid(uri(v = "2")).error)
        assertEquals(PairingUriError.BAD_VERSION, invalid(uri(v = "0")).error)
        assertEquals(PairingUriError.BAD_VERSION, invalid(uri(v = "1.0")).error)
        assertEquals(PairingUriError.BAD_VERSION, invalid(uri(v = "")).error)
    }

    @Test
    fun decodesPercentEncodedUtf8Names() {
        assertEquals("João's Mac", valid(uri(name = "Jo%C3%A3o%27s%20Mac")).name)
        assertEquals("工作站 💻", valid(uri(name = "%E5%B7%A5%E4%BD%9C%E7%AB%99%20%F0%9F%92%BB")).name)
        assertEquals("C%2B%2B box", valid(uri(name = "C%252B%252B%20box")).name)
        assertEquals("C++ box", valid(uri(name = "C%2B%2B%20box")).name)
        // Form encoding: a literal '+' is a space.
        assertEquals("Studio Mac", valid(uri(name = "Studio+Mac")).name)
        // Raw (unencoded) UTF-8 is accepted too.
        assertEquals("Café", valid(uri(name = "Café")).name)
    }

    @Test
    fun rejectsBadNames() {
        assertEquals(PairingUriError.BAD_NAME, invalid(uri(name = "")).error)
        assertEquals(PairingUriError.BAD_NAME, invalid(uri(name = "%20%20")).error)
        assertEquals(PairingUriError.BAD_NAME, invalid(uri(name = "Bad%2")).error)
        assertEquals(PairingUriError.BAD_NAME, invalid(uri(name = "Bad%ZZ")).error)
        // 0xC3 alone is not valid UTF-8.
        assertEquals(PairingUriError.BAD_NAME, invalid(uri(name = "Bad%C3")).error)
    }

    @Test
    fun keepsMultipleAddressesInOrder() {
        val info = valid(uri(addrs = "192.168.1.20:47347,10.0.0.5:47347,172.16.0.9:5000"))
        assertEquals(
            listOf(HostPort("192.168.1.20", 47347), HostPort("10.0.0.5", 47347), HostPort("172.16.0.9", 5000)),
            info.addrs,
        )
    }

    @Test
    fun acceptsPercentEncodedAddressSeparatorsAndDropsDuplicates() {
        val info = valid(uri(addrs = "192.168.1.20%3A47347%2C10.0.0.5%3A1,192.168.1.20:47347"))
        assertEquals(listOf(HostPort("192.168.1.20", 47347), HostPort("10.0.0.5", 1)), info.addrs)
    }

    @Test
    fun rejectsBadAddresses() {
        listOf(
            "",
            "192.168.1.20",
            "192.168.1.20:",
            "192.168.1.20:0",
            "192.168.1.20:65536",
            "192.168.1.20:-1",
            "256.1.1.1:47347",
            "1.2.3:47347",
            "01.2.3.4:47347",
            "mac.local:47347",
            "[fe80::1]:47347",
            "192.168.1.20:47347,",
        ).forEach { addrs ->
            assertEquals("addrs=$addrs", PairingUriError.BAD_ADDRESS, invalid(uri(addrs = addrs)).error)
        }
    }

    @Test
    fun rejectsPinsOfTheWrongLengthOrAlphabet() {
        assertEquals(PairingUriError.BAD_PIN, invalid(uri(fp = pin.dropLast(1))).error) // 42
        assertEquals(PairingUriError.BAD_PIN, invalid(uri(fp = pin + "A")).error) // 44
        assertEquals(PairingUriError.BAD_PIN, invalid(uri(fp = "")).error)
        assertEquals(PairingUriError.BAD_PIN, invalid(uri(fp = "$pin=")).error) // padded
        assertEquals(PairingUriError.BAD_PIN, invalid(uri(fp = "+" + pin.drop(1))).error) // standard alphabet
        // 43 chars, but the last one sets padding bits, so it is not a canonical 32-byte encoding.
        assertEquals(PairingUriError.BAD_PIN, invalid(uri(fp = pin.dropLast(1) + "B")).error)
    }

    @Test
    fun rejectsBadTokens() {
        assertEquals(PairingUriError.BAD_TOKEN, invalid(uri(t = token.dropLast(1))).error)
        assertEquals(PairingUriError.BAD_TOKEN, invalid(uri(t = token + "g")).error)
        assertEquals(PairingUriError.BAD_TOKEN, invalid(uri(t = "")).error)
    }

    @Test
    fun rejectsOtherUris() {
        listOf(
            "",
            "https://example.com/pair?v=1",
            "agypocket://unpair?v=1",
            "agypocket://pairing?v=1",
            "agypocket://pair",
            "agypocket:pair?v=1",
        ).forEach { assertEquals(it, PairingUriError.NOT_A_PAIRING_URI, invalid(it).error) }
    }

    @Test
    fun toStringDoesNotLeakTheToken() {
        assertTrue(token !in valid(docExample).toString())
    }
}
