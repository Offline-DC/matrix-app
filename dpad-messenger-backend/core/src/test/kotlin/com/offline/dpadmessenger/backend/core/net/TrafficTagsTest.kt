package com.offline.dpadmessenger.backend.core.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit level: pins the tag values. The launcher's data usage report matches
 * on these numbers (its NetFeatureTest pins the same three), and Android keeps
 * them in its history for weeks, so a renumbering would file every message
 * under "untagged" with nothing failing at build time.
 */
class TrafficTagsTest {
    @Test
    fun `values match what the launcher reads`() {
        assertEquals(0x0DB00101, TrafficTags.GOOGLE_MESSAGES)
        assertEquals(0x0DB00102, TrafficTags.SIGNAL)
        assertEquals(0x0DB00103, TrafficTags.SMART_TXT)
    }

    @Test
    fun `none sits in the range Android reserves (0xFFFFFF00 and up)`() {
        for (t in listOf(TrafficTags.GOOGLE_MESSAGES, TrafficTags.SIGNAL, TrafficTags.SMART_TXT)) assertTrue(t !in -256..-1)
    }
}
