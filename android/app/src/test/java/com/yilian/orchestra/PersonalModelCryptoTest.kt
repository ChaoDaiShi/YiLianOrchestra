package com.yilian.orchestra

import javax.crypto.AEADBadTagException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PersonalModelCryptoTest {
    private val passphrase = "万象序同步🌊 pass"
    private val document = """{"records":[],"cinema":{"enabled":false,"budget":"","preference":null}}"""
    private val webEnvelope = PersonalModelEnvelope(
        alg = "A256GCM-PBKDF2-SHA256",
        salt = "AAECAwQFBgcICQoLDA0ODw==",
        nonce = "EBESExQVFhcYGRob",
        ciphertext = "D04NdDdpBKUjxz3cMEwEPIvSJwUMAjt/isL9ErICMppQWkpRduusKpUVWpQ0dteSsQyJXU52lABdXj/+Eg2SlDfD6v3GxOAVIV3J478IdgGE49J21OXZ",
    )

    @Test
    fun fixedWebCryptoVectorWorksInBothDirections() {
        assertEquals(document, openPersonalModel(webEnvelope, passphrase))
        assertEquals(webEnvelope, sealPersonalModel(document, passphrase,
            ByteArray(16) { it.toByte() }, ByteArray(12) { (16 + it).toByte() }))
    }

    @Test
    fun differentPassphraseCannotOpenTheEnvelope() {
        assertThrows(AEADBadTagException::class.java) {
            openPersonalModel(webEnvelope, "different passphrase")
        }
    }
}
