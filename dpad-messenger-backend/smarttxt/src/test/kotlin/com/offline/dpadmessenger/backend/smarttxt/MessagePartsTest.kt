package com.offline.dpadmessenger.backend.smarttxt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.offline.dpadmessenger.data.Attachment
import com.offline.dpadmessenger.data.AttachmentKind
import com.offline.dpadmessenger.data.Message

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

    /** A bubble of message [guid] showing its part [part] (null: no attachment). */
    private fun bubble(id: String, part: Int?) = Message(
        id = id, roomId = "room", senderId = "x", body = "", timestampMs = 1L,
        attachment = part?.let { Attachment(kind = AttachmentKind.IMAGE, downloadToken = "$guid:$it") },
    )

    @Test fun `a tapback or reply on an extra photo names its part`() {
        assertEquals("$guid:2", MessageParts.wireTarget(bubble(MessageParts.partId(guid, 1), part = 2)))
    }

    @Test fun `the first bubble names the plain guid, as before`() {
        assertEquals(guid, MessageParts.wireTarget(bubble(guid, part = 0)))
        assertEquals(guid, MessageParts.wireTarget(bubble(guid, part = null)))
    }

    @Test fun `an incoming part lands on the bubble showing it`() {
        val list = listOf(
            bubble(guid, 0),
            bubble(MessageParts.partId(guid, 1), 1),
            bubble(MessageParts.partId(guid, 2), 2),
        )
        assertEquals(MessageParts.partId(guid, 2), MessageParts.resolve(list, guid, 2))
        // Apple's case can differ from ours; the bubble is still found.
        assertEquals(MessageParts.partId(guid, 1), MessageParts.resolve(list, guid.lowercase(), 1))
    }

    @Test fun `part 0 or a part with no bubble of its own falls back to the message`() {
        val list = listOf(bubble(guid, 0), bubble(MessageParts.partId(guid, 1), 1))
        assertEquals(guid, MessageParts.resolve(list, guid, 0))
        assertEquals(guid, MessageParts.resolve(list, guid, 7))
    }
}
