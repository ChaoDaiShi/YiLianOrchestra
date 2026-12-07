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

    @Test
    fun lifeTwinSummaryUsesItsOwnWebCryptoContext() {
        val summary = """{"schema_version":1,"generated_at":"2026-12-07T12:00:00Z","domains":[{"domain":"D06","maturity":"initial_baseline","sample_count":8}]}"""
        val vector = webEnvelope.copy(ciphertext =
            "D04McjxjG6APk2L1HglJMcCGc0RPR2RqzdXyB7UKCJ8GQhYSKKj7MJpGHd1jJPeBuRSbQVY21j8ZF2//EwOW32Pevavxwr8kuUofkysw1pNQhurm3UPTVgpiwM76wh3TX3neIkzHmIl/ZWCfHR0n6/E+8SK1cd1TRpDpwN+cbG5Ll/j+SkQ2AA9/Q8zeG37nrf9Lj3TV")
        assertEquals(summary, openPersonalModel(vector, passphrase, LIFE_TWIN_SUMMARY_AAD))
        assertEquals(vector, sealPersonalModel(summary, passphrase,
            ByteArray(16) { it.toByte() }, ByteArray(12) { (16 + it).toByte() }, LIFE_TWIN_SUMMARY_AAD))
        assertThrows(AEADBadTagException::class.java) { openPersonalModel(vector, passphrase) }
    }
}
