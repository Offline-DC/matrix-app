package com.offline.dpadmessenger.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A persisted set of blocked user ids, one per backend ([name] keeps them apart —
 * a Signal id and an iMessage handle are different namespaces). Backs [BlockActions].
 *
 * SharedPreferences rather than the message store: the list is tiny, has to be
 * readable on the receive path before anything is stored, and must survive the
 * store being cleared — a "delete all history" should not silently unblock people.
 *
 * [normalize] maps every id to one canonical form before it is stored or compared,
 * e.g. "+1 (555) 010-2020" and "+15550102020" to the same entry.
 */
class LocalBlocklist(
    context: Context,
    name: String,
    private val normalize: (String) -> String = { it.trim().lowercase() },
) {
    private val prefs = context.applicationContext
        .getSharedPreferences("blocklist_$name", Context.MODE_PRIVATE)

    private val _blocked = MutableStateFlow(
        prefs.getStringSet(KEY, emptySet()).orEmpty().map(normalize).filter { it.isNotEmpty() }.toSet(),
    )
    val blocked: StateFlow<Set<String>> = _blocked.asStateFlow()

    fun isBlocked(userId: String): Boolean {
        if (userId.isBlank()) return false
        val set = _blocked.value
        return set.isNotEmpty() && normalize(userId) in set
    }

    /** True when [userIds] has someone in it and every one of them is blocked. */
    fun allBlocked(userIds: Collection<String>): Boolean =
        userIds.isNotEmpty() && userIds.all(::isBlocked)

    @Synchronized
    fun set(userId: String, blocked: Boolean) {
        val id = normalize(userId)
        if (id.isEmpty()) return
        val next = if (blocked) _blocked.value + id else _blocked.value - id
        if (next == _blocked.value) return
        _blocked.value = next
        prefs.edit().putStringSet(KEY, HashSet(next)).apply()
    }

    private companion object {
        const val KEY = "blocked_ids"
    }
}
