package io.github.androidimdad.agypocket.protocol

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Base64

/** An `ipv4:port` address from the pairing URI. */
data class HostPort(val host: String, val port: Int) {
    override fun toString(): String = "$host:$port"

    companion object {
        /** Parses `a.b.c.d:port`. Returns null for anything else (IPv6, hostnames, bad ports). */
        fun parseIpv4(text: String): HostPort? {
            val colon = text.lastIndexOf(':')
            if (colon <= 0 || colon == text.length - 1) return null
            val host = text.substring(0, colon)
            val portText = text.substring(colon + 1)
            if (!isIpv4(host)) return null
            if (portText.length > 5 || !portText.all { it in '0'..'9' }) return null
            val port = portText.toInt()
            if (port !in 1..65535) return null
            return HostPort(host, port)
        }

        private fun isIpv4(host: String): Boolean {
            val parts = host.split('.')
            if (parts.size != 4) return false
            return parts.all { part ->
                part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' } &&
                    (part.length == 1 || part[0] != '0') && part.toInt() <= 255
            }
        }
    }
}

/** The contents of a valid `agypocket://pair?...` URI. */
data class PairingInfo(
    val name: String,
    val addrs: List<HostPort>,
    /** base64url (no padding) SHA-256 of the Mac's certificate DER. */
    val pin: String,
    /** Single-use pairing token, base64url (no padding). */
    val token: String,
) {
    override fun toString(): String = "PairingInfo(name=$name, addrs=$addrs, pin=$pin, token=<redacted>)"
}

enum class PairingUriError {
    /** Not an `agypocket://pair` URI at all. */
    NOT_A_PAIRING_URI,

    /** A required parameter is missing; `detail` names it. */
    MISSING_PARAM,

    /** `v` is not `1`. */
    BAD_VERSION,

    /** `name` is empty or not valid percent-encoded UTF-8. */
    BAD_NAME,

    /** `addrs` is empty or has an entry that is not `ipv4:port`. */
    BAD_ADDRESS,

    /** `fp` is not 43 base64url characters encoding 32 bytes. */
    BAD_PIN,

    /** `t` is not 43 base64url characters encoding 32 bytes. */
    BAD_TOKEN,
}

sealed interface PairingUriResult {
    data class Valid(val info: PairingInfo) : PairingUriResult

    data class Invalid(val error: PairingUriError, val detail: String = "") : PairingUriResult
}

/**
 * Parser for the pairing URI in PROTOCOL.md:
 * `agypocket://pair?v=1&name=<mac name>&addrs=<ip:port>,<ip:port>&fp=<pin>&t=<token>`.
 *
 * Query values are decoded as `application/x-www-form-urlencoded` (`%XX` UTF-8 escapes,
 * and `+` as a space). Unknown parameters are ignored; when a parameter repeats, the
 * first one wins.
 */
object PairingUri {
    const val SCHEME = "agypocket"
    const val HOST = "pair"
    private const val PREFIX = "$SCHEME://$HOST"

    /** Length of a base64url-no-padding encoding of 32 bytes. */
    const val KEY_TEXT_LENGTH = 43

    fun parse(raw: String): PairingUriResult {
        val text = raw.trim()
        if (!text.startsWith(PREFIX, ignoreCase = true)) {
            return PairingUriResult.Invalid(PairingUriError.NOT_A_PAIRING_URI)
        }
        var rest = text.substring(PREFIX.length)
        if (rest.startsWith("/")) rest = rest.substring(1)
        if (!rest.startsWith("?")) return PairingUriResult.Invalid(PairingUriError.NOT_A_PAIRING_URI)
        val query = rest.substring(1).substringBefore('#')

        val params = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val rawKey = if (eq < 0) pair else pair.substring(0, eq)
            val rawValue = if (eq < 0) "" else pair.substring(eq + 1)
            val key = formDecode(rawKey) ?: continue
            if (key in params) continue
            // Keep the raw value; each parameter is decoded and validated below so a
            // bad escape is reported against the right parameter.
            params[key] = rawValue
        }

        val v = params["v"] ?: return missing("v")
        if (formDecode(v) != PROTOCOL_VERSION.toString()) {
            return PairingUriResult.Invalid(PairingUriError.BAD_VERSION, v)
        }

        val rawName = params["name"] ?: return missing("name")
        val name = formDecode(rawName)
        if (name == null || name.isBlank()) {
            return PairingUriResult.Invalid(PairingUriError.BAD_NAME, rawName)
        }

        val rawAddrs = params["addrs"] ?: return missing("addrs")
        val addrsText = formDecode(rawAddrs)
            ?: return PairingUriResult.Invalid(PairingUriError.BAD_ADDRESS, rawAddrs)
        val addrs = ArrayList<HostPort>()
        for (entry in addrsText.split(',')) {
            val trimmed = entry.trim()
            val addr = HostPort.parseIpv4(trimmed)
                ?: return PairingUriResult.Invalid(PairingUriError.BAD_ADDRESS, trimmed)
            if (addr !in addrs) addrs += addr
        }
        if (addrs.isEmpty()) return PairingUriResult.Invalid(PairingUriError.BAD_ADDRESS, addrsText)

        val rawPin = params["fp"] ?: return missing("fp")
        val pin = formDecode(rawPin)
        if (pin == null || !isKeyText(pin)) return PairingUriResult.Invalid(PairingUriError.BAD_PIN, rawPin)

        val rawToken = params["t"] ?: return missing("t")
        val token = formDecode(rawToken)
        if (token == null || !isKeyText(token)) {
            return PairingUriResult.Invalid(PairingUriError.BAD_TOKEN, "length ${rawToken.length}")
        }

        return PairingUriResult.Valid(PairingInfo(name = name.trim(), addrs = addrs, pin = pin, token = token))
    }

    /**
     * True when [text] is the canonical base64url (no padding) encoding of exactly 32 bytes:
     * 43 characters from `[A-Za-z0-9_-]` that re-encode to themselves.
     */
    fun isKeyText(text: String): Boolean {
        if (text.length != KEY_TEXT_LENGTH) return false
        if (!text.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }) return false
        val bytes = try {
            Base64.getUrlDecoder().decode(text)
        } catch (e: IllegalArgumentException) {
            return false
        }
        return bytes.size == 32 && Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == text
    }

    private fun missing(name: String) = PairingUriResult.Invalid(PairingUriError.MISSING_PARAM, name)

    /** Decodes `%XX` escapes (as UTF-8) and `+` as space. Returns null for malformed input. */
    internal fun formDecode(text: String): String? {
        if ('%' !in text && '+' !in text) return text
        val out = ByteArrayOutputStream(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '+' -> {
                    out.write(' '.code)
                    i++
                }
                c == '%' -> {
                    if (i + 2 >= text.length) return null
                    val hi = Character.digit(text[i + 1], 16)
                    val lo = Character.digit(text[i + 2], 16)
                    if (hi < 0 || lo < 0) return null
                    out.write(hi * 16 + lo)
                    i += 3
                }
                else -> {
                    // Copy the literal run up to the next escape in one go, so surrogate
                    // pairs stay together when encoded to UTF-8.
                    var end = i + 1
                    while (end < text.length && text[end] != '%' && text[end] != '+') end++
                    out.write(text.substring(i, end).toByteArray(Charsets.UTF_8))
                    i = end
                }
            }
        }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(out.toByteArray()))
                .toString()
        } catch (e: CharacterCodingException) {
            null
        }
    }
}
