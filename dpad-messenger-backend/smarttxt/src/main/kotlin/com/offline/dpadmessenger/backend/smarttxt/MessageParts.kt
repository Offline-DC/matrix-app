package com.offline.dpadmessenger.backend.smarttxt

/**
 * One iMessage/MMS can carry several attachment parts (e.g. three photos sent
 * together), but the shared UI model's [com.offline.dpadmessenger.data.Message]
 * holds at most ONE attachment. So a multi-attachment message is shown as one
 * bubble per attachment:
 *
 *  - the FIRST bubble keeps the real message guid, the text and the first
 *    attachment — so tapbacks, replies, status/read echoes and the SMS
 *    tapback-sentence lookup that all name the guid still land on it;
 *  - every further attachment gets a bubble of its own, id `<guid>#part<i>`.
 *
 * Anything sent back to Apple (tapback, reply, read receipt, edit, unsend) must
 * name the real message, so it goes through [baseGuid] first.
 */
internal object MessageParts {
    private const val SEP = "#part"

    /** Id of the [index]th extra bubble (index ≥ 1) of message [guid]. */
    fun partId(guid: String, index: Int): String = "$guid$SEP$index"

    /** The real message guid behind a bubble id (identity for a plain id). */
    fun baseGuid(id: String): String = id.substringBefore(SEP)

    /** True when [id] is an extra bubble split off message [guid]. */
    fun isExtraPartOf(id: String, guid: String): Boolean =
        guid.isNotEmpty() && id.startsWith("$guid$SEP")
}
