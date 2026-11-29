package io.github.androidimdad.agypocket.net

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.TlsVersion
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.security.Principal
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSessionContext

class PinnedTlsTest {
    private val servers = mutableListOf<MockWebServer>()

    @After
    fun tearDown() {
        servers.forEach { it.shutdown() }
    }

    // --- Pin computation ---------------------------------------------------

    @Test
    fun pinOfAFixedCertificateMatchesOpenssl() {
        // Expected value from:
        // openssl x509 -outform der | openssl dgst -sha256 -binary | base64 | tr '+/' '-_' | tr -d '='
        assertEquals(FIXED_CERT_PIN, CertificatePins.pinOf(fixedCert))
        assertEquals(43, FIXED_CERT_PIN.length)
    }

    @Test
    fun pinsOfDifferentCertificatesDiffer() {
        val a = HeldCertificate.Builder().ecdsa256().build().certificate
        val b = HeldCertificate.Builder().ecdsa256().build().certificate
        assertFalse(CertificatePins.pinOf(a) == CertificatePins.pinOf(b))
        assertTrue(CertificatePins.matches(a, CertificatePins.pinOf(a)))
        assertFalse(CertificatePins.matches(a, CertificatePins.pinOf(b)))
    }

    @Test
    fun rejectsMalformedPins() {
        listOf("", "short", FIXED_CERT_PIN + "A", FIXED_CERT_PIN.dropLast(1) + "+").forEach { pin ->
            try {
                PinnedTls(pin)
                fail("expected IllegalArgumentException for '$pin'")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
    }

    // --- Trust manager -----------------------------------------------------

    @Test
    fun trustManagerAcceptsTheMatchingCertificate() {
        val tls = PinnedTls(FIXED_CERT_PIN)
        assertFalse(tls.pinCheckPassed)
        tls.trustManager.checkServerTrusted(arrayOf(fixedCert), "ECDHE_ECDSA")
        assertTrue(tls.pinCheckPassed)
    }

    @Test
    fun trustManagerRejectsAnyOtherCertificate() {
        val tls = PinnedTls(FIXED_CERT_PIN)
        val other = HeldCertificate.Builder().ecdsa256().build().certificate
        try {
            tls.trustManager.checkServerTrusted(arrayOf(other), "ECDHE_ECDSA")
            fail("expected PinMismatchException")
        } catch (expected: PinMismatchException) {
            // expected
        }
        assertFalse(tls.pinCheckPassed)
    }

    @Test
    fun trustManagerChecksOnlyTheLeaf() {
        // A matching certificate further up the chain does not help a non-matching leaf.
        val tls = PinnedTls(FIXED_CERT_PIN)
        val other = HeldCertificate.Builder().ecdsa256().build().certificate
        try {
            tls.trustManager.checkServerTrusted(arrayOf(other, fixedCert), "ECDHE_ECDSA")
            fail("expected PinMismatchException")
        } catch (expected: PinMismatchException) {
            // expected
        }
    }

    @Test
    fun trustManagerRejectsEmptyChainsAndClients() {
        val tls = PinnedTls(FIXED_CERT_PIN)
        expectCertificateException { tls.trustManager.checkServerTrusted(emptyArray(), "ECDHE_ECDSA") }
        expectCertificateException { tls.trustManager.checkServerTrusted(null, "ECDHE_ECDSA") }
        expectCertificateException { tls.trustManager.checkClientTrusted(arrayOf(fixedCert), "ECDHE_ECDSA") }
        assertEquals(0, tls.trustManager.acceptedIssuers.size)
        assertFalse(tls.pinCheckPassed)
    }

    // --- Hostname verifier -------------------------------------------------

    @Test
    fun hostnameVerifierFailsUntilThePinCheckPassed() {
        val tls = PinnedTls(FIXED_CERT_PIN)
        val session = FakeSession(arrayOf(fixedCert))
        // The session even presents the right certificate, but no handshake verified it.
        assertFalse(tls.hostnameVerifier.verify("192.168.1.20", session))
        tls.trustManager.checkServerTrusted(arrayOf(fixedCert), "ECDHE_ECDSA")
        assertTrue(tls.hostnameVerifier.verify("192.168.1.20", session))
    }

    @Test
    fun hostnameVerifierFailsAfterAFailedPinCheck() {
        val tls = PinnedTls(FIXED_CERT_PIN)
        val other = HeldCertificate.Builder().ecdsa256().build().certificate
        expectCertificateException { tls.trustManager.checkServerTrusted(arrayOf(other), "ECDHE_ECDSA") }
        assertFalse(tls.hostnameVerifier.verify("192.168.1.20", FakeSession(arrayOf(other))))
        assertFalse(tls.hostnameVerifier.verify("192.168.1.20", FakeSession(arrayOf(fixedCert))))
    }

    @Test
    fun hostnameVerifierChecksTheSessionCertificate() {
        val tls = PinnedTls(FIXED_CERT_PIN)
        tls.trustManager.checkServerTrusted(arrayOf(fixedCert), "ECDHE_ECDSA")
        val other = HeldCertificate.Builder().ecdsa256().build().certificate
        assertFalse(tls.hostnameVerifier.verify("192.168.1.20", FakeSession(arrayOf(other))))
        assertFalse(tls.hostnameVerifier.verify("192.168.1.20", FakeSession(null)))
        assertFalse(tls.hostnameVerifier.verify("192.168.1.20", null))
    }

    @Test
    fun aNewInstanceStartsUnverified() {
        val first = PinnedTls(FIXED_CERT_PIN)
        first.trustManager.checkServerTrusted(arrayOf(fixedCert), "ECDHE_ECDSA")
        val second = PinnedTls(FIXED_CERT_PIN)
        assertFalse(second.hostnameVerifier.verify("192.168.1.20", FakeSession(arrayOf(fixedCert))))
    }

    // --- Real TLS 1.3 handshakes ------------------------------------------

    @Test
    fun handshakeSucceedsWithTheMatchingPinOverTls13() {
        val serverCert = selfSignedServerCert()
        val server = startServer(serverCert)
        server.enqueue(MockResponse().setBody("ok"))
        val tls = PinnedTls(CertificatePins.pinOf(serverCert.certificate))
        val client = tls.applyTo(OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS)).build()

        client.newCall(Request.Builder().url(server.url("/v1")).build()).execute().use { response ->
            assertEquals("ok", response.body!!.string())
            assertEquals(TlsVersion.TLS_1_3, response.handshake!!.tlsVersion)
        }
        assertTrue(tls.pinCheckPassed)
    }

    @Test
    fun handshakeFailsWithAnotherPin() {
        val server = startServer(selfSignedServerCert())
        server.enqueue(MockResponse().setBody("should not be served"))
        val tls = PinnedTls(CertificatePins.pinOf(HeldCertificate.Builder().ecdsa256().build().certificate))
        val client = tls.applyTo(OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS)).build()

        try {
            client.newCall(Request.Builder().url(server.url("/v1")).build()).execute().close()
            fail("expected the handshake to fail")
        } catch (e: IOException) {
            assertEquals(LinkProblem.PIN_MISMATCH, LinkSocket.classify(e))
        }
        assertFalse(tls.pinCheckPassed)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun handshakeFailsWithASystemTrustedLookingCertificateToo() {
        // A certificate whose SAN matches the host we dial is still refused without the pin:
        // the system trust store and normal hostname checks play no part.
        val matchingName = HeldCertificate.Builder()
            .ecdsa256()
            .addSubjectAlternativeName("127.0.0.1")
            .addSubjectAlternativeName("localhost")
            .build()
        val server = startServer(matchingName)
        server.enqueue(MockResponse().setBody("no"))
        val tls = PinnedTls(FIXED_CERT_PIN)
        val client = tls.applyTo(OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS)).build()
        try {
            client.newCall(Request.Builder().url(server.url("/")).build()).execute().close()
            fail("expected the handshake to fail")
        } catch (e: IOException) {
            assertEquals(LinkProblem.PIN_MISMATCH, LinkSocket.classify(e))
        }
    }

    // --- Helpers -----------------------------------------------------------

    private fun selfSignedServerCert(): HeldCertificate =
        // The daemon's certificate does not name the LAN IP the phone dials.
        HeldCertificate.Builder().ecdsa256().commonName("agy-pocket").addSubjectAlternativeName("agy-pocket.invalid").build()

    private fun startServer(certificate: HeldCertificate): MockWebServer {
        val handshake = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        return MockWebServer().apply {
            useHttps(handshake.sslSocketFactory(), false)
            start(InetAddress.getByName("127.0.0.1"), 0)
            servers += this
        }
    }

    private fun expectCertificateException(block: () -> Unit) {
        try {
            block()
            fail("expected CertificateException")
        } catch (expected: CertificateException) {
            // expected
        }
    }

    private class FakeSession(private val peers: Array<Certificate>?) : SSLSession {
        override fun getPeerCertificates(): Array<Certificate> = peers ?: throw SSLPeerUnverifiedException("none")
        override fun getId(): ByteArray = ByteArray(0)
        override fun getSessionContext(): SSLSessionContext? = null
        override fun getCreationTime(): Long = 0
        override fun getLastAccessedTime(): Long = 0
        override fun invalidate() = Unit
        override fun isValid(): Boolean = true
        override fun putValue(name: String?, value: Any?) = Unit
        override fun getValue(name: String?): Any? = null
        override fun removeValue(name: String?) = Unit
        override fun getValueNames(): Array<String> = emptyArray()
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getPeerPrincipal(): Principal = throw SSLPeerUnverifiedException("none")

        @Deprecated("javax.security.cert is deprecated; not used by PinnedTls")
        override fun getPeerCertificateChain(): Array<javax.security.cert.X509Certificate> =
            throw UnsupportedOperationException()

        override fun getLocalPrincipal(): Principal? = null
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getProtocol(): String = "TLSv1.3"
        override fun getPeerHost(): String = "192.168.1.20"
        override fun getPeerPort(): Int = 47347
        override fun getPacketBufferSize(): Int = 16_384
        override fun getApplicationBufferSize(): Int = 16_384
    }

    companion object {
        /** Self-signed ECDSA P-256 certificate made with openssl for this test. */
        private const val FIXED_CERT_PEM = """-----BEGIN CERTIFICATE-----
MIIBJDCBzAIJAOM1vHNUsBNdMAoGCCqGSM49BAMCMBoxGDAWBgNVBAMMD2FneS1w
b2NrZXQtdGVzdDAgFw0yNjExMjkxMzU2MzFaGA8yMTI2MTEwNTEzNTYzMVowGjEY
MBYGA1UEAwwPYWd5LXBvY2tldC10ZXN0MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcD
QgAEk2XGwvHBWvJvX56rfDMEZ76ghusR2RcyG/6PYn43yh9JpiLDhqKy4bC9T0dK
b54NqL2t54pule4KoGRW5NN5GTAKBggqhkjOPQQDAgNHADBEAiAwH1RvAFMojaJg
lWz/uqysIRshSsJmkF4PnLjgl4FzhgIgVgWOn6WJO0tPG6TrSUn8t2VbFC+qWAQw
I+bA+31J+HY=
-----END CERTIFICATE-----"""

        private const val FIXED_CERT_PIN = "aZVmnl0VNYFORSbwVg53H2B_J6DZc5vceDCqihDCtZM"

        private val fixedCert: X509Certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(FIXED_CERT_PEM.byteInputStream()) as X509Certificate
    }
}
