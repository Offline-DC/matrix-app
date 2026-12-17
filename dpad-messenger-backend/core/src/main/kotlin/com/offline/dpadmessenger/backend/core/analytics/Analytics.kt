package com.offline.dpadmessenger.backend.core.analytics

import android.content.Context
import android.util.Log
import com.mixpanel.android.mpmetrics.MixpanelAPI
import org.json.JSONObject

/**
 * Product analytics, backed by Mixpanel.
 *
 * WHY IT LIVES IN :core. Every phone-side surface we want to measure is split
 * across two repos: the launcher's own activities (setup, the app grid, the
 * built-in apps) and the messenger backends it hosts from this repo through the
 * composite build (:smarttxt, :gmessages, :signal). All three backends already
 * `api(project(":core"))`, and the launcher sees :core transitively through
 * them, so one facade here is reachable from both sides without a new module or
 * a published artifact. The alternative — an `AnalyticsSink` interface here with
 * the Mixpanel implementation in the launcher — was rejected because the
 * standalone matrix-app :app would then have to grow its own copy of the same
 * Mixpanel wiring.
 *
 * WHY A FACADE AND NOT MixpanelAPI DIRECTLY. Three reasons:
 *  1. Call sites in the backends must not care whether analytics is configured.
 *     A build with no token (a local debug build, the matrix-app demo app, a
 *     JVM unit test) turns every call into a no-op instead of a crash.
 *  2. Events can fire before [init] — a backend's process-start restore runs
 *     from a ContentProvider/WorkManager path before Application.onCreate on
 *     some cold starts. Those are held in a small in-memory queue and replayed
 *     on init rather than silently dropped. Bounded, so a build that never
 *     calls init can't leak.
 *  3. Analytics must never take the phone down. Every Mixpanel call is wrapped;
 *     a failure is logged and swallowed.
 *
 * IDENTITY. The host passes the device IMEI to [identify] once it has it (the
 * launcher reads it over its root shell, which is async and can fail, so it is
 * not available at init). Until then Mixpanel uses its own anonymous id; on
 * identify, Mixpanel's ID merge links the anonymous events to the IMEI, so
 * nothing fired during the first seconds of a boot is orphaned. The IMEI is
 * also written as a user-profile property and a super property so it can be
 * searched and filtered on directly in Mixpanel, not only via distinct_id.
 */
object Analytics {
    private const val TAG = "Analytics"
    private const val MAX_PENDING = 100

    @Volatile
    private var mixpanel: MixpanelAPI? = null

    /** Events fired before [init], replayed in order on init. Guarded by itself. */
    private val pending = ArrayDeque<Pair<String, Map<String, Any?>>>()

    /** True once [init] has been called with a usable token. */
    val isEnabled: Boolean get() = mixpanel != null

    /**
     * Echo every event to logcat (tag `Analytics`) as it is handed to Mixpanel,
     * so a developer can watch them live with `adb logcat -s Analytics`. Set
     * from [init]; hosts pass their debug flag, so release builds stay quiet —
     * event properties include messages the user saw, which don't belong in a
     * shipped phone's log. Mixpanel's own debug logging was the alternative,
     * but it is a manifest switch (no per-build-type control without a
     * manifest placeholder) and buries each event in batching/HTTP chatter.
     */
    @Volatile
    private var logEvents = false

    /**
     * Start Mixpanel. Call once, from Application.onCreate. A blank [token]
     * leaves analytics disabled (every call a no-op) — that is the expected
     * state for local builds that don't set `mixpanel.token`.
     *
     * [superProperties] are attached to every event (app version, channel,
     * device model …). Automatic events are OFF: Mixpanel's `$ae_session` /
     * `$ae_first_open` duplicate what we track explicitly ("App Closed"
     * with our own duration) and would double-count.
     */
    fun init(
        context: Context,
        token: String?,
        superProperties: Map<String, Any?> = emptyMap(),
        logEvents: Boolean = false,
    ) {
        this.logEvents = logEvents
        if (token.isNullOrBlank()) {
            Log.i(TAG, "No Mixpanel token configured; analytics disabled")
            synchronized(pending) { pending.clear() }
            return
        }
        if (mixpanel != null) return
        try {
            val mp = MixpanelAPI.getInstance(context.applicationContext, token, /* trackAutomaticEvents = */ false)
            mp.registerSuperProperties(superProperties.toJson())
            mixpanel = mp
            val queued = synchronized(pending) { pending.toList().also { pending.clear() } }
            queued.forEach { (event, props) -> track(event, props) }
        } catch (t: Throwable) {
            Log.w(TAG, "Mixpanel init failed; analytics disabled", t)
        }
    }

    /**
     * Associate this install with the device's IMEI. Safe to call repeatedly
     * (e.g. on every boot) — Mixpanel treats a repeat identify with the same id
     * as a no-op.
     */
    fun identify(imei: String) {
        val mp = mixpanel ?: return
        if (imei.isBlank()) return
        guard {
            mp.identify(imei)
            if (logEvents) Log.d(TAG, "identify imei=$imei")
            mp.registerSuperProperties(JSONObject().put("imei", imei))
            mp.people.set("imei", imei)
            mp.people.set("\$name", imei)
        }
    }

    /** Add or overwrite properties sent with every subsequent event. */
    fun registerSuperProperties(props: Map<String, Any?>) {
        val mp = mixpanel ?: return
        guard { mp.registerSuperProperties(props.toJson()) }
    }

    /** Set properties on the user profile (People) for this device. */
    fun setProfile(props: Map<String, Any?>) {
        val mp = mixpanel ?: return
        guard { mp.people.set(props.toJson()) }
    }

    fun track(event: String, props: Map<String, Any?> = emptyMap()) {
        val mp = mixpanel
        if (mp == null) {
            synchronized(pending) {
                if (pending.size >= MAX_PENDING) pending.removeFirst()
                pending.addLast(event to props)
            }
            return
        }
        guard {
            val json = props.toJson()
            mp.track(event, json)
            if (logEvents) Log.d(TAG, "$event $json")
        }
    }

    /**
     * An error the user saw (toast, dialog, error screen) or an error that broke
     * a flow. One event name for every source so a single Mixpanel report can
     * rank them; [source] says where it came from ("smart_txt_sign_in",
     * "launcher_toast", …) and [message] is the text the user saw, or the
     * failure's own message when nothing was shown.
     */
    fun trackError(
        source: String,
        message: String?,
        throwable: Throwable? = null,
        props: Map<String, Any?> = emptyMap(),
    ) {
        track(
            Events.ERROR,
            props + mapOf(
                "source" to source,
                "message" to message?.take(500),
                "error_type" to throwable?.javaClass?.simpleName,
                "error_detail" to throwable?.message?.take(500),
            ),
        )
    }

    /** Push queued events now — call when the app backgrounds so nothing waits for the next session. */
    fun flush() {
        val mp = mixpanel ?: return
        guard { mp.flush() }
    }

    private inline fun guard(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.w(TAG, "Mixpanel call failed", t)
        }
    }

    private fun Map<String, Any?>.toJson(): JSONObject = JSONObject().also { json ->
        for ((k, v) in this) if (v != null) json.put(k, v)
    }
}

/**
 * Event names, in one place so the launcher and the backends can't drift into
 * "Onboarding Step" vs "onboarding_step". Mixpanel convention is Title Case
 * with spaces.
 */
object Events {
    // No "opened" events: every close carries its duration, so the open is
    // implied (close time minus duration_seconds) and an open event would only
    // double the volume.
    /**
     * Leaving one of the launcher's own apps (Smart Txt, Signal, Weather …);
     * `app` names it. Not sent for the launcher itself (home, grid, setup).
     */
    const val APP_CLOSED = "App Closed"
    const val ERROR = "Error"

    /** Setup moved to a new step; the previous one is in `previous_step`. */
    const val ONBOARDING_PROGRESS = "Onboarding Progress"
    const val ONBOARDING_COMPLETED = "Onboarding Completed"
    const val ONBOARDING_ERROR = "Onboarding Error"

    const val ACTIVATION_STEP = "Activation Step"
    const val ACTIVATION_COMPLETED = "Activation Completed"
    const val ACTIVATION_FAILED = "Activation Failed"

    /**
     * Messenger sign-ins (Smart Txt / iMessage, Google Messages, Signal). One
     * set of names with a `service` property, so a single funnel compares all
     * three.
     */
    const val SIGN_IN_STEP = "Sign In Step"
    const val SIGN_IN_COMPLETED = "Sign In Completed"
    const val SIGN_IN_FAILED = "Sign In Failed"
}
