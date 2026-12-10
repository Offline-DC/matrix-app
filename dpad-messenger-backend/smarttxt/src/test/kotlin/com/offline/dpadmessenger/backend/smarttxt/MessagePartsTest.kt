package com.offline.dpadmessenger.backend.smarttxt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessagePartsTest {
    private val guid = "6F1C2A3B-0D4E-4F5A-9B8C-7D6E5F4A3B2C"

    @Test fun `extra part ids map back to the real guid`() {
        val id = MessageParts.partId(guid, 2)
        assertEquals(guid, MessageParts.baseGuid(id))
        assertTrue(MessageParts.isExtraPartOf(id, guid))
    }

    @Test fun `plain ids are left alone`() {
        assertEquals(guid, MessageParts.baseGuid(guid))
        assertEquals("tmp_123", MessageParts.baseGuid("tmp_123"))
        assertFalse(MessageParts.isExtraPartOf(guid, guid))
    }

    @Test fun `parts of another message do not match`() {
        assertFalse(MessageParts.isExtraPartOf(MessageParts.partId("OTHER", 1), guid))
        assertFalse(MessageParts.isExtraPartOf(MessageParts.partId(guid, 1), ""))
    }
}
