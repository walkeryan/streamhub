package com.streamhub.tv.core.data.repo

import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * Trust for the hub's pinned HTTPS home route. The hub serves it with a self-signed certificate and tells a
 * signed-in player its SHA-256 (GET /connections, `cert_sha256`); that one certificate is trusted there and
 * nothing else: not the system's authorities, not another certificate for the same name. Being the pinned
 * certificate is the whole check, so the host name is not looked at (the hub cannot know which address its
 * clients reach it by).
 */
object PinnedTls {
    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

    /** Is [pin] a SHA-256 written as the hub writes it (64 hex digits)? */
    fun isPin(pin: String?): Boolean = pin != null && HEX64.matches(pin)

    /** SHA-256 of [cert]'s DER encoding, lower-case hex: what the hub reports as `cert_sha256`. */
    fun sha256(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }

    /** Sockets that complete a handshake only with the certificate whose SHA-256 is [pin]. */
    fun socketFactory(pin: String): SSLSocketFactory =
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(PinnedTrustManager(pin)), null) }.socketFactory

    /**
     * In place of the name check, for connections made with [socketFactory]: the pin, not the name, is the
     * server's identity, so a session passes when its leaf certificate is the pinned one (as the handshake
     * already made sure) whatever name or address was dialled.
     */
    fun hostnameVerifier(pin: String): HostnameVerifier {
        val expected = pin.lowercase()
        return HostnameVerifier { _, session ->
            runCatching { (session.peerCertificates.firstOrNull() as? X509Certificate)?.let(::sha256) == expected }
                .getOrDefault(false)
        }
    }
}

/** Accepts a server whose leaf certificate is the pinned one, by its SHA-256, and refuses everything else. */
class PinnedTrustManager(pin: String) : X509TrustManager {
    private val pin: String = pin.lowercase()

    init { require(PinnedTls.isPin(pin)) { "a pin is 64 hex digits" } }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("no certificate")
        if (PinnedTls.sha256(leaf) != pin) throw CertificateException("not the hub's pinned certificate")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("no client is trusted here")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
