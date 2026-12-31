package com.offline.dpadmessenger.backend.smarttxt.vowifi

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What the iPhone's offers and withdrawals do to the saved state — the pure halves
 * of [VoWiFiManagerState]'s transitions, and the AMR frame splitting [ImsAudio] does
 * on the encoder's output.
 */
class VoWiFiTransitionsTest {

    private val on = VoWiFiState.Active("b1", "sealed")
    private val m = VoWiFiManagerState

    @Test
    fun `a key with nothing on offers that bundle`() {
        val held = m.withKey(emptyList(), "b1")
        assertEquals(VoWiFiState.Disabled(listOf("b1")), m.settle(VoWiFiState.NotActivated, m.offersOf(held, null), null))
    }

    @Test
    fun `every key is kept, newest first`() {
        assertEquals(listOf("b2", "b1"), m.withKey(listOf("b1"), "b2"))
        assertEquals(listOf("b1", "b2"), m.withKey(listOf("b2", "b1"), "b1"))
    }

    @Test
    fun `an offer never takes a line that is on away`() {
        assertEquals(on, m.settle(on, listOf("b2", "b1"), null))
        assertEquals(on, m.settle(on, listOf("b2", "b1"), setOf("b1", "b2")))
    }

    @Test
    fun `CurrentBundles filters the offers`() {
        assertEquals(listOf("b1"), m.offersOf(listOf("b2", "b1"), setOf("b1", "b9")))
        assertEquals(listOf("b2", "b1"), m.offersOf(listOf("b2", "b1"), null))
    }

    @Test
    fun `offers the iPhone no longer lists go back to not activated`() {
        assertEquals(VoWiFiState.NotActivated, m.settle(VoWiFiState.Disabled(listOf("b1")), m.offersOf(listOf("b1"), setOf("b9")), setOf("b9")))
    }

    @Test
    fun `a withdrawn line goes off, to the offers still listed`() {
        assertEquals(VoWiFiState.Disabled(listOf("b2")), m.settle(on, m.offersOf(listOf("b2", "b1"), setOf("b2")), setOf("b2")))
        assertEquals(VoWiFiState.NotActivated, m.settle(on, m.offersOf(listOf("b1"), emptySet()), emptySet()))
    }

    @Test
    fun `an encoder buffer holding two frames is split into two`() {
        // AMR-NB 12.2 (FT 7, 244 bits = 31 bytes) then NO_DATA (FT 15, header only).
        val nb122 = ByteArray(32).also { it[0] = ((7 shl 3) or 4).toByte() }
        val noData = byteArrayOf(((15 shl 3) or 4).toByte())
        val frames = AmrFrames.split(nb122 + noData, wide = false)
        assertEquals(listOf(32, 1), frames.map { it.size })
    }

    @Test
    fun `a truncated frame is dropped rather than sent short`() {
        val wb2385 = ByteArray(40).also { it[0] = ((8 shl 3) or 4).toByte() } // needs 61 bytes
        assertEquals(0, AmrFrames.split(wb2385, wide = true).size)
    }
}
