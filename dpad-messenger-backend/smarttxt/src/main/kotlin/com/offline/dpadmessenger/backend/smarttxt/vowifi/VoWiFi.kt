package com.offline.dpadmessenger.backend.smarttxt.vowifi

import android.content.Context
import android.util.Log
import com.offline.dpadmessenger.backend.smarttxt.RustPushNative
import com.offline.dpadmessenger.backend.smarttxt.SmartTxtSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Calls on the user's iPhone line, over Wi-Fi — the Smart Txt side.
 *
 * The iPhone (the SIM phone on the same Apple ID) shares its line; rustpush's VoWiFi
 * manager, running inside Smart Txt's native client, sees the offer and provisions the
 * line with the carrier; [VoWiFiLine] keeps it registered; the launcher's dialer places
 * and answers calls on it.
 *
 * - [VoWiFiManagerState]: the saved state (not offered / offered, off / on) and what the
 *   manager's events do to it.
 * - [VoWiFiLine]: the line, kept up while switched on.
 * - [ImsLine] / [ImsAudio]: one registered line, and one call's audio.
 *
 * The Smart Txt settings switch turns it on and off; see `SmartTxtApp`.
 */
object VoWiFi {

    private const val TAG = "VoWiFi"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _readyTick = MutableStateFlow(0)

    /**
     * Bumped each time the native manager comes up. It comes up a beat after the
     * client (its iCloud store has to open first), and the settings switch can only
     * read the iPhone's number once it has: the screen re-asks when this moves.
     */
    val readyTick: StateFlow<Int> = _readyTick.asStateFlow()

    private val _turningOn = MutableStateFlow(false)

    /** True while [turnOn] runs (it can take a couple of minutes): the switch shows it. */
    val turningOn: StateFlow<Boolean> = _turningOn.asStateFlow()

    private val _turnOnFailures = MutableSharedFlow<String>(extraBufferCapacity = 1)

    /** Why the last [turnOn] failed, in words for the user. */
    val turnOnFailures: SharedFlow<String> = _turnOnFailures.asSharedFlow()

    /**
     * The switch going on. Runs here, in a scope of the process's, rather than in the
     * settings screen's: activation provisions the line with the carrier, and walking
     * away from Settings while it runs must not throw away a line that was just set up.
     */
    fun turnOn(session: SmartTxtSession, bundleId: String) {
        if (!_turningOn.compareAndSet(false, true)) return
        scope.launch {
            try {
                activateVowifiBundle(session, bundleId)
                    .onSuccess { VoWiFiManagerState.activated(bundleId, it) }
                    .onFailure { _turnOnFailures.tryEmit(it.message ?: "Couldn't turn on calls. Try again.") }
            } finally {
                _turningOn.value = false
            }
        }
    }

    /** The switch going off: the line comes down, the offer (and the switch) stay. */
    fun turnOff() = VoWiFiManagerState.switchedOff()

    /** Load the saved state and keep the line up when it is on. Idempotent; called
     *  wherever Smart Txt's background connection is started. */
    fun start(context: Context) {
        VoWiFiManagerState.init(context)
        // While the line is on, Smart Txt's log ring runs from launcher start, not
        // only once Smart Txt is opened: the line works in the background, and on
        // 14 Dec the record of it going deaf was gone — logcat had pruned the
        // launcher's lines within minutes, and nothing else kept them.
        if (VoWiFiManagerState.state.value is VoWiFiState.Active) {
            com.offline.dpadmessenger.backend.smarttxt.SmartTxtLogRing.ensureStarted(context.applicationContext)
        }
        VoWiFiLine.start()
    }

    /**
     * One of the native manager's events, from the transport's poll (types `vowifi_*`).
     * These come through Smart Txt's queued push pipeline; the line's own events
     * (ringing and the rest) deliberately don't — see [ImsLineListener].
     */
    fun onManagerEvent(type: String, event: JSONObject) {
        when (type) {
            "vowifi_ready" -> {
                event.optJSONArray("bundle_ids")?.let { ids ->
                    VoWiFiManagerState.onHeldKeys((0 until ids.length()).map { ids.getString(it) })
                }
                _readyTick.update { it + 1 }
            }
            "vowifi_new_bundle_key" -> {
                val bundle = event.optString("bundle").takeIf { it.isNotEmpty() } ?: return
                // The key exchange is for the bundle in use; decided before the state
                // moves, since a NewBundleKey for any OTHER bundle is a fresh offer.
                VoWiFiLine.onNewBundleKey(bundle)
                VoWiFiManagerState.onNewBundleKey(bundle)
            }
            "vowifi_current_bundles" -> {
                val ids = event.optJSONArray("bundle_ids") ?: return
                VoWiFiManagerState.onCurrentBundles((0 until ids.length()).map { ids.getString(it) })
            }
            "vowifi_activation_ready" -> {
                val bundle = event.optString("bundle_id").takeIf { it.isNotEmpty() } ?: return
                VoWiFiLine.onActivationReady(bundle)
            }
            else -> Log.w(TAG, "unknown manager event $type")
        }
    }

    /** Log out: the line belonged to that login. The native logout drops the line and
     *  the manager's files on its side. */
    fun logout() {
        VoWiFiManagerState.clear()
    }
}

private fun JSONObject.errorOr(): String = optString("error").ifEmpty { "something went wrong" }

/**
 * The iPhone's number for [bundleId] (rustpush's `get_bundle_number`), or null when it
 * can't be read — in which case the switch doesn't appear: a switch that can't say
 * whose line it is would be a switch nobody should press.
 */
/**
 * The bundle the settings switch is for, with its number: the first of [bundleIds]
 * (newest offer first) whose number reads. Null when none does, which keeps the switch
 * hidden; the native side logs each failure.
 */
suspend fun readableVowifiBundle(bundleIds: List<String>): Pair<String, String>? {
    for (bundle in bundleIds) getVowifiBundleNumber(bundle)?.let { return bundle to it }
    return null
}

suspend fun getVowifiBundleNumber(bundleId: String): String? = withContext(Dispatchers.IO) {
    if (!RustPushNative.loaded) return@withContext null
    runCatching { JSONObject(RustPushNative.nativeVowifiBundleNumber(bundleId)).optString("number") }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
}

/**
 * Switch the line on: sync KVS, run the PIN exchange with the iPhone, wait (up to 30 s)
 * for it to assign this phone a slot, then provision with the carrier. The sealed
 * config on success. Takes up to a couple of minutes; [session] has to be connected,
 * because the manager lives in its native client.
 */
suspend fun activateVowifiBundle(session: SmartTxtSession, bundleId: String): Result<String> = withContext(Dispatchers.IO) {
    if (!RustPushNative.loaded || !session.isConnected()) {
        return@withContext Result.failure(IllegalStateException("Smart Txt isn't connected right now. Try again in a minute."))
    }
    runCatching {
        val o = JSONObject(RustPushNative.nativeVowifiActivate(bundleId))
        o.optString("config").takeIf { it.isNotEmpty() } ?: error(o.errorOr())
    }
}

/** Provision again for the bundle in use (`activate_carrier`). The new sealed config. */
suspend fun reactivateVowifiBundle(bundleId: String): Result<String> = withContext(Dispatchers.IO) {
    runCatching {
        val o = JSONObject(RustPushNative.nativeVowifiReactivate(bundleId))
        o.optString("config").takeIf { it.isNotEmpty() } ?: error(o.errorOr())
    }
}

/** Answer a new key for the bundle in use: sync KVS and run the PIN exchange. */
suspend fun exchangeVowifiBundleKey(bundleId: String): Result<Unit> = withContext(Dispatchers.IO) {
    runCatching {
        val o = JSONObject(RustPushNative.nativeVowifiExchangeKey(bundleId))
        if (!o.optBoolean("ok")) error(o.errorOr())
    }
}
