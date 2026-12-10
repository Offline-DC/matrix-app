package com.offline.dpadmessenger.backend.smarttxt

import com.offline.dpadmessenger.data.Message

/**
 * One iMessage/MMS can carry several attachment parts (e.g. three photos sent
 * together), but the shared UI model's [com.offline.dpadmessenger.data.Message]
 * holds at most ONE attachment. So a multi-attachment message is shown as one
 * bubble per attachment:
 *
 *  - the FIRST bubble keeps the real message guid, the text and the first
 *    attachment — so status/read echoes, the SMS tapback-sentence lookup, and
 *    tapbacks and replies on part 0 all still land on it;
 *  - every further attachment gets a bubble of its own, id `<guid>#part<i>`.
 *
 * Anything sent back to Apple must name the real message. Edit, unsend and read
 * receipts are per message and go through [baseGuid]. A tapback or a reply is per
 * PART, so it names the photo it was made on: [wireTarget] gives `"<guid>:<part>"`,
 * which the FFI splits into the guid and iMessage's part index. Coming back, a
 * tapback's or reply's part picks the bubble again ([resolve]).
 *
 * The part index is the one in the attachment's download guid (`"<guid>:<idx>"`,
 * the FFI's index into the message's parts), so it needs no new bookkeeping.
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

    /** The part index of [m]'s attachment (its download guid's `":<idx>"` suffix), or
     *  null without one. */
    private fun attachmentPart(m: Message): Int? =
        m.attachment?.downloadToken?.substringAfterLast(':', "")?.toIntOrNull()

    /**
     * What a tapback or reply on bubble [m] names on the wire: `"<guid>:<part>"` for an
     * extra photo bubble, the plain guid otherwise. The first bubble keeps the plain
     * guid (part 0), exactly what every tapback and reply sent before parts were
     * tracked, since it also carries the message's text.
     */
    fun wireTarget(m: Message): String {
        val base = baseGuid(m.id)
        if (m.id == base) return base
        val part = attachmentPart(m) ?: return base
        return "$base:$part"
    }

    /**
     * The id of the bubble that part [part] of message [guid] is shown as in [list]:
     * the extra bubble whose attachment is that part, else [guid] itself (part 0, the
     * text, the first photo, or a part we never split out).
     */
    fun resolve(list: List<Message>, guid: String, part: Int): String {
        if (part <= 0 || guid.isEmpty()) return guid
        val token = "$guid:$part"
        return list.firstOrNull {
            // Case-blind: Apple's guid case can differ from the one we keyed bubbles by.
            it.id.startsWith("$guid$SEP", ignoreCase = true) &&
                it.attachment?.downloadToken.equals(token, ignoreCase = true)
        }?.id ?: guid
    }
}
