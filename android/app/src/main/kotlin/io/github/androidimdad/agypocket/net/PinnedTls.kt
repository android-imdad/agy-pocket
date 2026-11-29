package io.github.androidimdad.agypocket.net

import io.github.androidimdad.agypocket.protocol.PairingUri
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.TlsVersion
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.X509ExtendedTrustManager

/** The server's leaf certificate does not match the pin stored at pairing. */
class PinMismatchException(message: String) : CertificateException(message)

/** Certificate pin helpers. A pin is base64url-no-padding(SHA-256(leaf certificate DER)). */
object CertificatePins {
    fun pinOf(der: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(der))

    fun pinOf(certificate: X509Certificate): String = pinOf(certificate.encoded)

    /** Constant-time comparison of [certificate]'s pin with [expectedPin]. */
    fun matches(certificate: X509Certificate, expectedPin: String): Boolean =
        MessageDigest.isEqual(
            pinOf(certificate).toByteArray(Charsets.US_ASCII),
            expectedPin.toByteArray(Charsets.US_ASCII),
        )
}

/**
 * TLS configuration for one connection attempt to one Mac.
 *
 * The trust manager ignores the system trust store and accepts a server only when its
 * leaf certificate's pin equals [expectedPin]. The hostname verifier returns true only
 * after this instance's trust manager accepted a certificate *and* the session it is
 * asked about presents that same pinned certificate. The daemon's self-signed
 * certificate never names the LAN IP we dial, so a normal hostname check cannot pass;
 * the pin is what authenticates the Mac.
 *
 * Create a new instance per connection attempt: each one owns a fresh [SSLContext], so
 * no TLS session is resumed across attempts and the pin check runs on every handshake.
 */
class PinnedTls(private val expectedPin: String) {
    init {
        require(PairingUri.isKeyText(expectedPin)) { "pin must be 43 base64url characters (32 bytes)" }
    }

    private val pinVerified = AtomicBoolean(false)

    /** True once a handshake on this instance presented a certificate matching the pin. */
    val pinCheckPassed: Boolean get() = pinVerified.get()

    val trustManager: X509ExtendedTrustManager = object : X509ExtendedTrustManager() {
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            verifyServer(chain)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
            verifyServer(chain)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
            verifyServer(chain)
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("client certificates are not accepted")
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
            throw CertificateException("client certificates are not accepted")
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
            throw CertificateException("client certificates are not accepted")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    val hostnameVerifier: HostnameVerifier = HostnameVerifier { _, session -> sessionMatchesPin(session) }

    private val sslContext: SSLContext = SSLContext.getInstance("TLSv1.3").apply {
        init(null, arrayOf(trustManager), SecureRandom())
    }

    /** Applies pinned TLS 1.3 to [builder]: custom trust manager, hostname verifier, TLS 1.3 only. */
    fun applyTo(builder: OkHttpClient.Builder): OkHttpClient.Builder =
        builder
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier(hostnameVerifier)
            .connectionSpecs(listOf(TLS_1_3_ONLY))

    private fun verifyServer(chain: Array<out X509Certificate>?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("server sent no certificate")
        if (!CertificatePins.matches(leaf, expectedPin)) {
            throw PinMismatchException("server certificate does not match the paired Mac's pin")
        }
        pinVerified.set(true)
    }

    private fun sessionMatchesPin(session: SSLSession?): Boolean {
        if (session == null || !pinVerified.get()) return false
        val leaf = try {
            session.peerCertificates.firstOrNull() as? X509Certificate
        } catch (e: SSLPeerUnverifiedException) {
            null
        } ?: return false
        return CertificatePins.matches(leaf, expectedPin)
    }

    companion object {
        val TLS_1_3_ONLY: ConnectionSpec = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
            .tlsVersions(TlsVersion.TLS_1_3)
            .build()
    }
}
