package com.streamhub.tv.core.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/** On the pinned home route the hub's own certificate is trusted, by its SHA-256, and nothing else is. */
class PinnedTlsTest {
    // Two certificates made the way the hub makes its own (hub-server app/infra/tls.py), with their
    // SHA-256 as the hub reports it (cert_sha256): hashlib.sha256(cert DER).hexdigest().
    private val hub = cert(
        """
        -----BEGIN CERTIFICATE-----
        MIIBiTCCAS+gAwIBAgIUVTwFpF046Ba8dMCa/1RI2D13K6AwCgYIKoZIzj0EAwIw
        JTEjMCEGA1UEAwwaU3RyZWFtSHViIDAxMjM0NTY3ODlhYmNkZWYwHhcNMjYxMjE5
        MDAzNDI2WhcNNDYxMjE1MDAzNDI2WjAlMSMwIQYDVQQDDBpTdHJlYW1IdWIgMDEy
        MzQ1Njc4OWFiY2RlZjBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABP6b+lQiMonv
        aquMQ1Eg6yA5SXTexUKg7CQyWovFl66ZiUtkuA468o8dFnWYDyjBMUx7BtfAIxm/
        q9WlTiI1XVSjPTA7MCsGA1UdEQQkMCKCIHN0cmVhbWh1Yi0wMTIzNDU2Nzg5YWJj
        ZGVmLmxvY2FsMAwGA1UdEwEB/wQCMAAwCgYIKoZIzj0EAwIDSAAwRQIhANmG4Ngc
        dBYG+qBk6//y1Mzuvw4+hNV8NQrMSDDmXrZHAiB/VQhaSlF84n/Ku1CeOIut15iN
        Pj9K/BdK2fmDbjtVSA==
        -----END CERTIFICATE-----
        """,
    )
    private val hubSha256 = "98883d22a7af199f9b7a71770ae140a150db7addd9a8e1fc57394edcb1798222"
    private val other = cert(
        """
        -----BEGIN CERTIFICATE-----
        MIIBijCCAS+gAwIBAgIUde5b+ceP5zW4TvybR3D1ROTeU5IwCgYIKoZIzj0EAwIw
        JTEjMCEGA1UEAwwaU3RyZWFtSHViIGZlZGNiYTk4NzY1NDMyMTAwHhcNMjYxMjE5
        MDAzNDI2WhcNNDYxMjE1MDAzNDI2WjAlMSMwIQYDVQQDDBpTdHJlYW1IdWIgZmVk
        Y2JhOTg3NjU0MzIxMDBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABDJErDx/FWFp
        SciVETkkHtWs0zu2BFwvUJ//m0fR07FSdpqn13xB+HRTVdJdAhvxNk2aDuq+c4MK
        9l9b0ReTUOGjPTA7MCsGA1UdEQQkMCKCIHN0cmVhbWh1Yi1mZWRjYmE5ODc2NTQz
        MjEwLmxvY2FsMAwGA1UdEwEB/wQCMAAwCgYIKoZIzj0EAwIDSQAwRgIhALcfRxPG
        jF2tQ3bReQmEfy1Ku2rXKvfS73nz1siDMSxYAiEA3f1wr+JF0yzCzzjUWHWS5bt9
        k+t3V4dVuTk/oJGPeGg=
        -----END CERTIFICATE-----
        """,
    )
    private val otherSha256 = "95c5ea885b1651651934bc3b5ec8a7a0d4ba3a801dcfb7d3a924c154155a6429"

    private fun cert(pem: String): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(pem.trimIndent().byteInputStream()) as X509Certificate

    @Test fun `the fingerprint is the hub's`() {
        assertEquals(hubSha256, PinnedTls.sha256(hub))
        assertEquals(otherSha256, PinnedTls.sha256(other))
    }

    @Test fun `the pinned certificate is trusted`() {
        PinnedTrustManager(hubSha256).checkServerTrusted(arrayOf(hub), "ECDHE_ECDSA")
        // As the hub writes it or not: the pin is hex, whatever the case.
        PinnedTrustManager(hubSha256.uppercase()).checkServerTrusted(arrayOf(hub), "ECDHE_ECDSA")
    }

    @Test fun `any other certificate is refused`() {
        val pinned = PinnedTrustManager(hubSha256)
        assertThrows(CertificateException::class.java) { pinned.checkServerTrusted(arrayOf(other), "ECDHE_ECDSA") }
        // The pinned certificate further down a chain does not vouch for the leaf in front of it.
        assertThrows(CertificateException::class.java) { pinned.checkServerTrusted(arrayOf(other, hub), "ECDHE_ECDSA") }
        assertThrows(CertificateException::class.java) { pinned.checkServerTrusted(emptyArray(), "ECDHE_ECDSA") }
        assertThrows(CertificateException::class.java) { pinned.checkServerTrusted(null, "ECDHE_ECDSA") }
        assertThrows(CertificateException::class.java) { pinned.checkClientTrusted(arrayOf(hub), "ECDHE_ECDSA") }
        assertEquals(0, pinned.acceptedIssuers.size)
    }

    @Test fun `only a SHA-256 is a pin`() {
        assertTrue(PinnedTls.isPin(hubSha256))
        assertFalse(PinnedTls.isPin(null))
        assertFalse(PinnedTls.isPin(""))
        assertFalse(PinnedTls.isPin(hubSha256.dropLast(1)))
        assertFalse(PinnedTls.isPin(hubSha256.dropLast(1) + "g"))
        assertThrows(IllegalArgumentException::class.java) { PinnedTrustManager("not a pin") }
    }

    @Test fun `a socket factory can be made for a pin`() {
        PinnedTls.socketFactory(hubSha256)
        assertThrows(IllegalArgumentException::class.java) { PinnedTls.socketFactory("ab") }
    }
}
