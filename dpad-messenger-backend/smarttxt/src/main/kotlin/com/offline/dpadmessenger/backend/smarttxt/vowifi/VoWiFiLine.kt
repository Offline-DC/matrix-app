package com.offline.dpadmessenger.backend.smarttxt.vowifi

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Who answers for calls on the line: the launcher's dialer (`ImsBackend`).
 *
 * Same threading rule as [ImsLineListener], which these are forwarded from: called on
 * the line's own threads, so return quickly and do the work elsewhere.
 */
interface ImsCallHandler {
    fun onRinging(line: ImsLine, callId: String, fromUri: String)
    fun onOpen(line: ImsLine, callId: String)
    fun onEnded(line: ImsLine, callId: String)
    fun onMediaFailed(line: ImsLine, callId: String, reason: String)
    fun onClosed(line: ImsLine)
}

/**
 * Keeps the borrowed line registered for as long as it is switched on.
 *
 * While [VoWiFiManagerState] says [VoWiFiState.Active], this connects the line
 * (`nativeVowifiConnectSip`) and holds it. A failed connect is retried, 10 s apart at
 * first and doubling to 10 minutes: a line that is on must come back by itself after a
 * Wi-Fi outage or a carrier hiccup, without the user going near Settings, and a carrier
 * that refuses must not be hammered. A line that closes under us (`onClosed`: the tunnel
 * or the SIP connection died) is connected again the same way — held on to, it would
 * leave the switch on with nothing listening for calls.
 *
 * The line comes down when the switch goes off, when the iPhone withdraws the line, and
 * on log out — at once, calls and all, because in every one of those the line is no
 * longer the user's to use.
 *
 * ## When the iPhone changes the line
 *
 * - `ActivationReady` for the bundle in use: the iPhone re-provisioned. This fetches the
 *   new provisioning (`reactivateVowifiBundle`), saves it, and the line is rebuilt on
 *   it — once no call is in progress, so nobody is cut off mid-sentence by a change
 *   they can't see.
 * - `NewBundleKey` for the bundle in use: the iPhone turned its own switch off and on
 *   and sent a new key. This runs the key exchange (`exchangeVowifiBundleKey`); the
 *   iPhone's answer arrives as `ActivationReady` and is handled as above.
 */
object VoWiFiLine {

    private const val TAG = "VoWiFiLine"
    private const val FIRST_RETRY_MS = 10_000L
    private const val MAX_RETRY_MS = 10 * 60_000L
    /** A line up at least this long before it closed is reconnected at once; one that
     *  closed sooner waits out the back-off first. */
    private const val STABLE_MS = 2 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _line = MutableStateFlow<ImsLine?>(null)

    /** The line while it is registered; null while it is down or coming up. */
    val line: StateFlow<ImsLine?> = _line.asStateFlow()

    /** Set by the launcher. Null drops the line's call events (no dialer to show them). */
    @Volatile var handler: ImsCallHandler? = null

    /** Calls in progress on any line, by Call-ID: what "no call in progress" means. */
    private val calls = MutableStateFlow<Map<String, ImsLine>>(emptyMap())

    /** Calls that ended before [placeCall] had recorded them (an INVITE refused at
     *  once), so the late record doesn't wedge a rebuild waiting for a call that
     *  is long gone. Small: one or two entries live for a moment. */
    private val endedEarly = ArrayDeque<String>()

    /** The line that is up: [closed] completes when it closes under us; [upAt] is
     *  when it came up (elapsedRealtime). */
    private class Held(val line: ImsLine, val config: String, val closed: CompletableDeferred<Unit>, val upAt: Long)

    @Volatile private var held: Held? = null
    private var keeper: Job? = null

    /** Serialises re-provisioning and key exchanges: two in flight would race to save. */
    private val provisioning = Mutex()

    /** Start keeping the line. Idempotent. */
    @Synchronized
    fun start() {
        if (keeper?.isActive == true) return
        keeper = scope.launch {
            VoWiFiManagerState.state.collectLatest { s ->
                if (s is VoWiFiState.Active) keepUp(s) else tearDown("not switched on")
            }
        }
    }

    private suspend fun keepUp(s: VoWiFiState.Active) {
        held?.let { h ->
            if (h.config != s.config) {
                if (calls.value.isNotEmpty()) Log.i(TAG, "new provisioning — rebuilding the line after the call")
                calls.first { it.isEmpty() }
                tearDown("re-provisioned")
            }
        }
        var wait = FIRST_RETRY_MS
        while (true) {
            // The line that is up is held until it closes under us, then connected again.
            held?.let { h ->
                h.closed.await()
                tearDown("closed")
                if (SystemClock.elapsedRealtime() - h.upAt >= STABLE_MS) {
                    wait = FIRST_RETRY_MS
                } else {
                    // Dropped as soon as it registered: back off as for a failed connect,
                    // so it isn't rebuilt in a tight loop.
                    Log.w(TAG, "line closed soon after coming up — reconnecting in ${wait / 1000}s")
                    delay(wait)
                    wait = (wait * 2).coerceAtMost(MAX_RETRY_MS)
                }
            }
            // Completed by this line's onClosed, which can come before connect returns.
            val closed = CompletableDeferred<Unit>()
            // NonCancellable: the native connect can't be interrupted, and a line it
            // registers after this block was cancelled has to be destroyed, not leaked.
            val connected = withContext(NonCancellable) {
                ImsLine.connect(s.config) { line -> listenerFor(line, closed) }
            }
            val line = connected.getOrNull()
            if (!currentCoroutineContext().isActive) {
                line?.destroy()
                return
            }
            if (line != null) {
                held = Held(line, s.config, closed, SystemClock.elapsedRealtime())
                _line.value = line
                Log.i(TAG, "line up ($line)")
                continue
            }
            Log.w(TAG, "line didn't come up (${connected.exceptionOrNull()?.message}) — retrying in ${wait / 1000}s")
            delay(wait)
            wait = (wait * 2).coerceAtMost(MAX_RETRY_MS)
        }
    }

    private fun tearDown(why: String) {
        val h = held ?: return
        held = null
        _line.value = null
        Log.i(TAG, "line down ($why)")
        h.line.destroy()
    }

    private fun listenerFor(line: ImsLine, closed: CompletableDeferred<Unit>) = object : ImsLineListener {
        override fun onRinging(callId: String, fromUri: String) {
            calls.update { it + (callId to line) }
            handler?.onRinging(line, callId, fromUri)
        }

        override fun onOpen(callId: String) {
            handler?.onOpen(line, callId)
        }

        override fun onEnded(callId: String) {
            var known = false
            calls.update { known = callId in it; it - callId }
            if (!known) synchronized(endedEarly) {
                endedEarly.addLast(callId)
                while (endedEarly.size > 8) endedEarly.removeFirst()
            }
            handler?.onEnded(line, callId)
        }

        override fun onMediaFailed(callId: String, reason: String) {
            handler?.onMediaFailed(line, callId, reason)
        }

        override fun onClosed() {
            try {
                calls.update { all -> all.filterValues { it !== line } }
                handler?.onClosed(line)
            } finally {
                closed.complete(Unit) // wakes the keeper, which connects again
            }
        }
    }

    /**
     * Call [number] on the line, if it is up. Blocks for the INVITE; call off the main
     * thread. The line the call is on, and its Call-ID.
     */
    fun placeCall(number: String): Result<Pair<ImsLine, String>> {
        val line = _line.value ?: return Result.failure(IllegalStateException("the line is down"))
        return line.placeCall(number).map { callId ->
            val goneAlready = synchronized(endedEarly) { endedEarly.remove(callId) }
            if (!goneAlready) calls.update { it + (callId to line) }
            line to callId
        }
    }

    /**
     * The dialer is done with [callId]: ended on screen, or a ring it filed as missed
     * without showing. Counts as over here too, so a call whose own `Ended` never
     * comes (rustpush drops an INVITE transaction it has held for 30 s, and with it
     * the event) can't hold a rebuild back for ever.
     */
    fun callFinished(callId: String) {
        calls.update { it - callId }
    }

    /** `ActivationReady`: re-provision if it is for the bundle in use. */
    fun onActivationReady(bundleId: String) {
        val s = VoWiFiManagerState.state.value
        if (s !is VoWiFiState.Active || s.bundleId != bundleId) return
        scope.launch {
            provisioning.withLock {
                reactivateVowifiBundle(bundleId)
                    .onSuccess { VoWiFiManagerState.reprovisioned(bundleId, it) }
                    .onFailure { Log.w(TAG, "re-provisioning failed: ${it.message}") }
            }
        }
    }

    /** `NewBundleKey` for the bundle in use: answer with the key exchange. */
    fun onNewBundleKey(bundleId: String) {
        val s = VoWiFiManagerState.state.value
        if (s !is VoWiFiState.Active || s.bundleId != bundleId) return
        scope.launch {
            provisioning.withLock {
                exchangeVowifiBundleKey(bundleId)
                    .onFailure { Log.w(TAG, "key exchange failed: ${it.message}") }
            }
        }
    }
}
