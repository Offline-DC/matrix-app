package com.offline.dpadmessenger.backend.smarttxt.vowifi

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Where the user's iPhone line stands on this phone.
 *
 * Three states, because there are three things the settings switch can be: absent,
 * off, on.
 */
sealed class VoWiFiState {
    /** No line is offered: no key from the iPhone for a bundle it still lists. No switch. */
    data object NotActivated : VoWiFiState()

    /**
     * The iPhone offered [offers]: bundles it sent this phone a key for and still lists,
     * newest first. The switch shows, off, for the newest one whose number reads; with
     * none reading it stays hidden.
     */
    data class Disabled(val offers: List<String>) : VoWiFiState() {
        override fun toString(): String =
            "Disabled(offers=${offers.joinToString(prefix = "[", postfix = "]") { "…" + it.takeLast(6) }})"
    }

    /**
     * Switched on for [bundleId]. [config] is the line's provisioning as
     * `nativeVowifiActivate` returned it — sealed by the native side and opaque here,
     * because it carries the SIP password and, on an ePDG carrier, the tunnel's
     * private key.
     */
    data class Active(val bundleId: String, val config: String) : VoWiFiState() {
        // Never print the config, even sealed: logs leave the phone.
        override fun toString(): String = "Active(bundle=…${bundleId.takeLast(6)})"
    }
}

/**
 * The saved [VoWiFiState] and the transitions rustpush's manager events cause.
 *
 * Saved, not derived: the line has to come back up after a restart before anything
 * else has happened, and the only thing that can say "the user switched this on" is a
 * record of them doing it. Plain SharedPreferences rather than the encrypted store
 * [com.offline.dpadmessenger.backend.smarttxt.SmartTxtAccountStore] uses: the one
 * secret here, the config, is already sealed natively, and this is read on the path
 * that brings the line up at launch, where a keystore round trip is wasted time.
 *
 * ## The events
 *
 * - `NewBundleKey` — the iPhone sent this phone the key for a bundle. Every bundle with
 *   a key is kept ([held], newest first): one message from the iPhone can carry keys
 *   for several bundles, which rustpush raises in no set order, so no single key is
 *   "the" offer. A key never takes a line that is on away; for the bundle in use it
 *   means the iPhone turned its own switch off and on, which [VoWiFiLine] answers
 *   with a key exchange.
 * - The manager coming up reports every key rustpush holds ([onHeldKeys]), so keys
 *   that came before this kept them all, or while nothing listened, still count.
 * - `CurrentBundles` — the bundles the iPhone lists now. The offers are the held
 *   bundles it still lists ([offersOf]); none left is [VoWiFiState.NotActivated]. A
 *   line that is on for a bundle no longer listed was withdrawn, and goes off.
 * - `ActivationReady` changes nothing here; [VoWiFiLine] re-provisions and saves the
 *   result through [reprovisioned].
 *
 * Which offer the switch is for is decided where it shows (SmartTxtApp): the newest
 * whose number reads. Turning it on makes that bundle [VoWiFiState.Active].
 */
object VoWiFiManagerState {

    private const val TAG = "VoWiFiState"
    private const val PREFS = "smarttxt_vowifi"
    private const val KEY_KIND = "kind"
    private const val KEY_BUNDLE = "bundle"
    private const val KEY_CONFIG = "config"
    private const val KEY_HELD = "held"
    private const val KEY_PUBLISHED = "published"
    /** Where the state kept its one offer before it kept them all; read once on load. */
    private const val KEY_OFFERED_OLD = "offered"

    private val _state = MutableStateFlow<VoWiFiState>(VoWiFiState.NotActivated)
    val state: StateFlow<VoWiFiState> = _state.asStateFlow()

    /** Every bundle the iPhone has sent this phone a key for, newest first. */
    private var held: List<String> = emptyList()

    /** What the last `CurrentBundles` listed; null until one has come. */
    private var published: Set<String>? = null

    @Volatile private var prefs: SharedPreferences? = null

    /** A log out that came before [init] (a sign-in can start before Smart Txt's
     *  session is ever created): the saved state is wiped when it is loaded. */
    private var clearedBeforeInit = false

    /** Load the saved state. Safe to call repeatedly; only the first call reads. */
    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        if (clearedBeforeInit) {
            clearedBeforeInit = false
            p.edit().clear().apply()
        }
        val bundle = p.getString(KEY_BUNDLE, null)
        val config = p.getString(KEY_CONFIG, null)
        held = (ids(p.getString(KEY_HELD, null)) + listOfNotNull(p.getString(KEY_OFFERED_OLD, null), bundle)).distinct()
        published = if (p.contains(KEY_PUBLISHED)) ids(p.getString(KEY_PUBLISHED, null)).toSet() else null
        _state.value = if (p.getString(KEY_KIND, null) == "active" && bundle != null && config != null) {
            VoWiFiState.Active(bundle, config)
        } else {
            settle(VoWiFiState.NotActivated, offersOf(held, published), published)
        }
        Log.i(TAG, "loaded ${_state.value}")
    }

    /** The iPhone sent the key for [bundle]: it becomes the newest offer. */
    @Synchronized
    fun onNewBundleKey(bundle: String) {
        held = withKey(held, bundle)
        set(settle(_state.value, offersOf(held, published), published))
    }

    /**
     * Every key rustpush holds, reported when its manager comes up. Kept after the
     * ones already here: rustpush doesn't record which came when.
     */
    @Synchronized
    fun onHeldKeys(bundleIds: Collection<String>) {
        held = held + (bundleIds.sorted() - held.toSet())
        set(settle(_state.value, offersOf(held, published), published))
    }

    /** The bundles the iPhone lists now: the offers are the held ones still in it. */
    @Synchronized
    fun onCurrentBundles(bundleIds: Collection<String>) {
        published = bundleIds.toSet()
        set(settle(_state.value, offersOf(held, published), published))
    }

    /**
     * The switch went on and activation produced [config]. Only for a bundle still
     * offered: activation takes long enough for the iPhone to withdraw the line in the
     * middle, and a line that is gone must not come back as "on".
     */
    @Synchronized
    fun activated(bundleId: String, config: String) {
        if (_state.value !is VoWiFiState.Active && bundleId in offersOf(held, published)) {
            set(VoWiFiState.Active(bundleId, config))
        } else {
            Log.w(TAG, "activation finished for a bundle no longer offered — dropped")
        }
    }

    /**
     * New provisioning for the bundle in use (the iPhone changed the line). Ignored if
     * the line was switched off or withdrawn while it was being fetched.
     */
    @Synchronized
    fun reprovisioned(bundleId: String, config: String) {
        val now = _state.value
        if (now is VoWiFiState.Active && now.bundleId == bundleId) set(VoWiFiState.Active(bundleId, config))
    }

    /** The switch went off. The offers stay, so the switch does too. */
    @Synchronized
    fun switchedOff() {
        if (_state.value is VoWiFiState.Active) set(settle(VoWiFiState.NotActivated, offersOf(held, published), published))
    }

    /** Log out: the line belonged to that login. */
    @Synchronized
    fun clear() {
        held = emptyList()
        published = null
        if (prefs == null) clearedBeforeInit = true
        set(VoWiFiState.NotActivated)
    }

    private fun set(next: VoWiFiState) {
        if (next != _state.value) Log.i(TAG, "${_state.value} -> $next")
        _state.value = next
        val p = prefs ?: return
        p.edit().apply {
            when (next) {
                VoWiFiState.NotActivated -> {
                    putString(KEY_KIND, "none"); remove(KEY_BUNDLE); remove(KEY_CONFIG)
                }
                is VoWiFiState.Disabled -> {
                    putString(KEY_KIND, "disabled"); remove(KEY_BUNDLE); remove(KEY_CONFIG)
                }
                is VoWiFiState.Active -> {
                    putString(KEY_KIND, "active"); putString(KEY_BUNDLE, next.bundleId); putString(KEY_CONFIG, next.config)
                }
            }
            putString(KEY_HELD, held.joinToString(","))
            val listed = published
            if (listed != null) putString(KEY_PUBLISHED, listed.joinToString(",")) else remove(KEY_PUBLISHED)
            remove(KEY_OFFERED_OLD)
        }.apply()
    }

    /** Bundle ids are hex, so a comma-joined string holds a list of them. */
    private fun ids(joined: String?): List<String> = joined?.split(',')?.filter { it.isNotEmpty() } ?: emptyList()

    /** [held] with [bundle] as the newest key. */
    internal fun withKey(held: List<String>, bundle: String): List<String> = listOf(bundle) + (held - bundle)

    /** The offers: the held bundles the last `CurrentBundles` listed, newest first —
     *  all of them before any has come. */
    internal fun offersOf(held: List<String>, published: Set<String>?): List<String> =
        if (published == null) held else held.filter { it in published }

    /** The state with these [offers]: a line that is on stays on while its bundle is
     *  still listed (an offer never takes it away); otherwise off with the offers, or
     *  not activated with none. */
    internal fun settle(current: VoWiFiState, offers: List<String>, published: Set<String>?): VoWiFiState = when {
        current is VoWiFiState.Active && (published == null || current.bundleId in published) -> current
        offers.isEmpty() -> VoWiFiState.NotActivated
        else -> VoWiFiState.Disabled(offers)
    }
}
