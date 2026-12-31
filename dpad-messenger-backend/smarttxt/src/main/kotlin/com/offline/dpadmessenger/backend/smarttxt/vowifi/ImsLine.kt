package com.offline.dpadmessenger.backend.smarttxt.vowifi

import android.util.Log
import androidx.annotation.Keep
import com.offline.dpadmessenger.backend.smarttxt.RustPushNative
import org.json.JSONObject

/**
 * What the line reports, called by the native side (ims_call.rs) on its own threads.
 *
 * Kept by name: the native side looks these methods up by name and signature at call
 * time, so R8 must not rename them (the launcher's proguard-rules.pro keeps them too).
 *
 * **Return quickly and never call back into the line on the calling thread.** These run
 * on the line's event thread or a media thread, and the native side may be holding a
 * call's media lock while it waits for that thread to finish; a callback that turns
 * round and hangs up from inside itself can deadlock. Post the work somewhere else.
 */
@Keep
interface ImsLineListener {
    /** An INVITE: [fromUri] is the SIP From URI (`tel:+1…` or `sip:+1…@…`). */
    fun onRinging(callId: String, fromUri: String)

    /** The call connected — answered by the far end, or by us. Once per call. */
    fun onOpen(callId: String)

    fun onEnded(callId: String)

    /** The call's audio could not be started or kept going. The call is unusable. */
    fun onMediaFailed(callId: String, reason: String)

    /** The line is gone (it was destroyed). Every call on it went with it. */
    fun onClosed()
}

/** The negotiated codec, as Android's MediaCodec names it. */
data class ImsCodec(val mime: String, val sampleRate: Int, val bitRate: Int) {
    val wide: Boolean get() = mime == MIME_AMR_WB

    companion object {
        const val MIME_AMR_NB = "audio/3gpp"
        const val MIME_AMR_WB = "audio/amr-wb"

        private val NB_RATES = intArrayOf(4750, 5150, 5900, 6700, 7400, 7950, 10200, 12200)
        private val WB_RATES = intArrayOf(6600, 8850, 12650, 14250, 15850, 18250, 19850, 23050, 23850)

        /** `{"codec":"AMR-WB","sampleRate":16000,"mode":2}` → the encoder settings. */
        internal fun parse(json: JSONObject): ImsCodec? {
            val wide = when (json.optString("codec")) {
                "AMR" -> false
                "AMR-WB" -> true
                else -> return null
            }
            val rates = if (wide) WB_RATES else NB_RATES
            val mode = json.optInt("mode", rates.lastIndex).coerceIn(0, rates.lastIndex)
            return ImsCodec(
                mime = if (wide) MIME_AMR_WB else MIME_AMR_NB,
                sampleRate = if (wide) 16000 else 8000,
                bitRate = rates[mode],
            )
        }
    }
}

/**
 * One registered line: a handle on the native connection.
 *
 * Every method blocks on the native side (SIP round trips, a second or so) — call them
 * off the main thread. They never throw: a line that has gone away answers with a
 * failure, which is the same thing the caller would have to handle anyway.
 */
class ImsLine private constructor() {

    /** Set once [connect] returns. Events can arrive a moment before that, which is
     *  why this is not a constructor argument: the listener needs the object first. */
    @Volatile var handle: Long = 0L
        private set

    /** Call [number] (digits, optionally a leading `+`). The SIP Call-ID. */
    fun placeCall(number: String): Result<String> = runCatching {
        val o = JSONObject(RustPushNative.nativeVowifiPlaceCall(handle, number))
        o.optString("callId").takeIf { it.isNotEmpty() } ?: error(o.optString("error", "couldn't place the call"))
    }

    fun accept(callId: String): Boolean =
        runCatching { RustPushNative.nativeVowifiAccept(handle, callId) }.getOrDefault(false)

    /** End the call at whatever stage. For a call still ringing in there is nothing
     *  the line can send, so the caller hears it ring until they give up. */
    fun hangUp(callId: String) {
        runCatching { RustPushNative.nativeVowifiHangUp(handle, callId) }
            .onFailure { Log.w(TAG, "hang up failed: ${it.javaClass.simpleName}") }
    }

    /** Start the call's RTP once it is open. The codec, for [ImsAudio]. */
    fun startMedia(callId: String): Result<ImsCodec> = runCatching {
        val o = JSONObject(RustPushNative.nativeVowifiStartMedia(handle, callId))
        if (o.has("error")) error(o.getString("error"))
        ImsCodec.parse(o) ?: error("unsupported codec")
    }

    fun setMuted(callId: String, muted: Boolean) {
        runCatching { RustPushNative.nativeVowifiSetMuted(handle, callId, muted) }
    }

    /** A key going down on the keypad: its tone starts, as an RTP telephone event. */
    fun keyDown(callId: String, digit: Char) {
        runCatching { RustPushNative.nativeVowifiKeyDown(handle, callId, digit.code) }
    }

    fun keyUp(callId: String) {
        runCatching { RustPushNative.nativeVowifiKeyUp(handle, callId) }
    }

    internal fun readFrame(callId: String, timeoutMs: Int): ByteArray? =
        runCatching { RustPushNative.nativeVowifiReadFrame(handle, callId, timeoutMs) }.getOrNull()

    internal fun writeFrame(callId: String, frame: ByteArray) {
        runCatching { RustPushNative.nativeVowifiWriteFrame(handle, callId, frame) }
    }

    internal fun destroy() {
        val h = handle
        if (h != 0L) runCatching { RustPushNative.nativeVowifiDestroySip(h) }
    }

    override fun toString(): String = "ImsLine(#$handle)"

    companion object {
        private const val TAG = "ImsLine"

        /**
         * Register a line from a sealed [config]. Blocks for the registration — seconds,
         * longer on a carrier that tunnels through an ePDG. [listenerFor] builds the
         * listener for the line object before it is connected, so an event that
         * arrives during registration already knows which line it is about.
         */
        internal fun connect(config: String, listenerFor: (ImsLine) -> ImsLineListener): Result<ImsLine> = runCatching {
            if (!RustPushNative.loaded) error("native library not loaded")
            val line = ImsLine()
            val o = JSONObject(RustPushNative.nativeVowifiConnectSip(config, listenerFor(line)))
            val h = o.optLong("handle", 0L)
            if (h == 0L) error(o.optString("error", "the line didn't register"))
            line.handle = h
            line
        }
    }
}
