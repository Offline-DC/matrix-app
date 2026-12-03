package com.offline.dpadmessenger.data

import kotlinx.coroutines.flow.StateFlow

/**
 * Capability for a [MessageRepository] that keeps a LOCAL blocklist: people the user
 * blocked from the press-and-hold menus. Nothing is sent to the service or the other
 * person; this device just stops taking their messages. A message from a blocked
 * sender is dropped on arrival — never stored, never shown, never notified. History
 * already on the phone stays until the user deletes it.
 *
 * Ids are the repository's own user ids, the same strings it puts in
 * [Message.senderId]. Implementations normalise them (see [LocalBlocklist]) so a
 * number written two ways is still one entry.
 *
 * Mirrors how [ThreadActions] and [AttachmentResendCapable] gate their UI: the Block
 * rows only appear when the backing repository implements this.
 */
interface BlockActions {
    /** The blocked user ids, normalised. */
    val blockedUsers: StateFlow<Set<String>>

    /** Whether [userId] is blocked, normalising it the way the repository does. */
    fun isBlocked(userId: String): Boolean

    /** The other person in a 1:1 conversation — what "Block" on a conversation
     *  blocks — or null for a group or an unknown room. */
    fun directCounterpart(roomId: String): String?

    /** Block or unblock [userId]. */
    suspend fun setBlocked(userId: String, blocked: Boolean)
}
