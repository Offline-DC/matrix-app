package com.offline.dpadmessenger.backend.smarttxt

import android.util.Log
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The two boxes on Smart Txt's sign-in form that the paired iPhone can fill in.
 * [wire] is the name both phones use for the box, so change it only together
 * with the iOS side.
 */
enum class SmartTxtTextField(val wire: String) {
    APPLE_ID("apple_id"),
    PASSWORD("password");

    companion object {
        fun fromWire(name: String): SmartTxtTextField? = entries.firstOrNull { it.wire == name }
    }
}

/**
 * A value typed into the iPhone's prompt for [field].
 *
 * Not a data class: a data class's toString would print the password into any
 * log line it ends up in, and the Smart Txt log is emailed to the team (the
 * same reason as [SmartTxtLogin]).
 */
class SmartTxtFieldValue(val field: SmartTxtTextField, val value: String) {
    override fun toString(): String = "SmartTxtFieldValue(${field.wire}, <redacted>)"
}

/**
 * Lets the paired iPhone type into Smart Txt's sign-in boxes (owner, 17 Nov):
 * while the person is on a box here, the iPhone shows a prompt with that box's
 * label — "phone number or email" (it was "phone number or Apple ID" until 18
 * Nov) or "password", ui/SignInCopy — and a text field, and what's submitted
 * there lands in the box here.
 *
 * Why: the iMessage step moved back onto the flip the same day, so the
 * sign-in is typed here, on a keypad. An Apple ID and an Apple-strength
 * password are slow and error-prone on T9; the iPhone's keyboard is not.
 *
 * Two directions, both through the host (the launcher owns the relay socket):
 *  - flip → iPhone, [focused]: which box has focus, sent on every change by
 *    [setFocused] through [SmartTxtCompanionSender.sendTextFieldFocus], and
 *    sent again by the host whenever the iPhone joins the relay, so an iPhone
 *    opened after the box was focused still gets its prompt;
 *  - iPhone → flip, [values]: the host hands each value in through
 *    [deliverValue], and the sign-in form, collecting while it is up, SETS the
 *    box to it. Set, not pasted: Type Sync's ordinary text is a blind paste at
 *    the cursor, which appends — a corrected Apple ID sent again would have
 *    landed on the end of the first one.
 *
 * Same shape as [SmartTxtLoginBridge] and [SmartTxtFsaBridge], the other
 * things that cross this boundary.
 */
object SmartTxtFieldBridge {
    private const val TAG = "SmartTxtField"

    private val _focused = MutableStateFlow<SmartTxtTextField?>(null)

    /** The sign-in box that has focus on the flip, or null for none. */
    val focused: StateFlow<SmartTxtTextField?> = _focused.asStateFlow()

    /**
     * Called by the sign-in form as focus settles. Tells the iPhone on a
     * change only: the form calls it on every focus event, and an unchanged
     * box would only make the iPhone redraw its prompt.
     */
    fun setFocused(field: SmartTxtTextField?) {
        if (_focused.value == field) return
        _focused.value = field
        Log.i(TAG, "focused box → ${field?.wire ?: "none"}")
        SmartTxtConfig.companionSender?.sendTextFieldFocus(field)
    }

    private val _values = MutableSharedFlow<SmartTxtFieldValue>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Values from the iPhone's prompt. Collected by the sign-in form while it is up. */
    val values: SharedFlow<SmartTxtFieldValue> = _values.asSharedFlow()

    /**
     * Called by the host when the iPhone sends a value. Safe from any thread.
     * Never logs the value, nor its length (that would say how long the
     * password is). Returns whether a sign-in form was there to take it:
     * with none up (Smart Txt closed, or on another page), it is dropped — the
     * iPhone only shows its prompt while a box here has focus, so a value
     * arriving with no form is a late one, and keeping it to fill a later form
     * would type an old value into it.
     */
    fun deliverValue(field: String, value: String): Boolean {
        val box = SmartTxtTextField.fromWire(field)
        if (box == null) {
            Log.w(TAG, "value for an unknown box '$field' — dropped")
            return false
        }
        if (_values.subscriptionCount.value == 0) {
            Log.i(TAG, "value for ${box.wire} arrived with no sign-in form up — dropped")
            return false
        }
        Log.i(TAG, "value for ${box.wire} arrived; handing it to the sign-in form")
        return _values.tryEmit(SmartTxtFieldValue(box, value))
    }

    // ---- Type Sync text, for setup's sign-in form ---------------------------

    // Lazy: the object is used from plain JVM tests, where touching the main
    // Looper at load would throw.
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    /** Runs [offerTypeSyncText]'s hand-over on the main thread; tests run it in place. */
    internal var postToMain: (Runnable) -> Unit = { mainHandler.post(it) }

    @Volatile
    private var typeSyncSink: ((String) -> Boolean)? = null

    /**
     * Setup's sign-in form, while it is in front, takes the paired phone's Type
     * Sync text through this rather than as a blind paste at the cursor (24 Nov
     * 2026, backwards compatibility with the live iPhone app, launcher only).
     *
     * Why: the live iPhone app's "sync ur messages" page sends the Apple ID and
     * then the password as two Type Sync texts, and expects the flip to move to
     * the password box after the first and sign in after the second, as this
     * form did until 18 Nov (b509829). Since then the form does neither, so
     * both texts landed in the Apple ID box, the password in plain sight, and
     * nothing signed in. The new iPhone app does the same with any launcher it
     * doesn't know as one that signs in on its own page (every stable one).
     * Handed over explicitly, the form knows the text came from the phone —
     * which a key press never does — and can apply the rules it had then
     * (SmartTxtSignInRules.autoSignInAction) without taking a multi-letter T9
     * edit for a paste, the reason they were removed.
     *
     * A sink being set also hands it any text held while setup was on its way
     * to the form ([expectSetupForm]), oldest first.
     */
    fun setTypeSyncSink(sink: ((String) -> Boolean)?) {
        typeSyncSink = sink
        if (sink != null) postToMain(Runnable { handOverHeld() })
    }

    /** Clears [sink], if it is still the one set: a newer form's isn't touched. */
    fun clearTypeSyncSink(sink: (String) -> Boolean) {
        if (typeSyncSink === sink) typeSyncSink = null
    }

    /**
     * Called by the host with each Type Sync text the phone sends. On the main
     * thread, the form's sink is offered it; with no sink, or one that declines
     * (not in setup, not on the form, an error showing, a sign-in running), the
     * host's own [otherwise] runs — its blind paste at the cursor, as before.
     * With no sink while setup is on its way to the form, or behind text
     * already held for it, the text is held for the form instead (see
     * [expectSetupForm]).
     * Never logs the text nor its length (it may be the password).
     */
    fun offerTypeSyncText(text: String, otherwise: () -> Unit) {
        postToMain(Runnable { deliver(Held(text, otherwise)) })
    }

    // ---- Type Sync text that arrives before setup's form is up --------------

    /**
     * The host says whether setup is on its way to this sign-in form: true
     * from the moment setup moves on into Smart Txt for an iPhone, false as
     * soon as it leaves that step (congrats, sign-in skipped, back to call
     * forwarding, setup over). While true and no form has set its sink, Type
     * Sync text is held here, not pasted, and handed to the form when it sets
     * one (29 Nov 2026).
     *
     * Why: the live iPhone app moves to its "enter your Apple ID + password
     * using type sync" page in the same tap that tells the flip to move on,
     * and nothing there says to wait for the flip. The flip then takes about
     * 1-4 s to get its form up: the duck, Smart Txt's activity, a root probe
     * behind a second duck, then the form. An Apple ID sent in that gap went
     * to the blind paste with no box focused and was lost; the password after
     * it landed in the empty Apple ID box, in plain sight; and the Apple ID
     * sent again then went to the password box, so the form signed in with the
     * two swapped. Found by reading the code (another session's check of the
     * live apps against this flip, confirmed by a second reader), not seen on
     * a phone. The gap is as old as the paste: before 24 Nov every Type Sync
     * text was pasted blind, so the live setup always had it.
     *
     * Held only while setup expects the form, so nothing changes anywhere
     * else: outside setup, after it, and on the Android route, the paste runs
     * as before. A text that comes while a form is up and ready, and that the
     * form declines (an error showing, a sign-in running), still gets the
     * paste too. Only text with no form yet is held, and text arriving behind
     * held text, so it can't overtake it.
     *
     * Rejected:
     *  - holding whenever no form is up. Outside setup the phone's Type Sync
     *    types into whatever the person is on; holding it there would be a
     *    change to every text box on the flip.
     *  - pasting held text when the hold ends instead of dropping it. When
     *    setup moves on without the form (congrats, skip) the text is for a
     *    form that is never coming, and a blind paste a minute late would
     *    type an Apple ID or a password into whatever is in front then.
     *  - a longer hold. The person types the Apple ID on the iPhone, sends it,
     *    then the password: [HOLD_FOR_MS] covers a slow flip with room to
     *    spare, and a text older than that is not one the person still
     *    expects to land.
     */
    fun expectSetupForm(expecting: Boolean) {
        if (expectingSetupForm == expecting) return
        expectingSetupForm = expecting
        Log.i(TAG, if (expecting) "setup is on its way to the sign-in form: type sync text is held until it is up"
            else "setup left the sign-in form's step: type sync text is no longer held")
        if (!expecting) postToMain(Runnable { dropHeld("setup left the step") })
    }

    @Volatile
    private var expectingSetupForm = false

    /**
     * A Type Sync text with the host's paste for it, and, once held, when.
     * Not a data class, so no toString can print the text.
     */
    private class Held(val text: String, val otherwise: () -> Unit) {
        var heldAtMs = 0L
    }

    /** Touched on the main thread only: every path in posts there first. */
    private val held = ArrayDeque<Held>()

    /**
     * The clock for [HOLD_FOR_MS]; tests set their own. Read only while
     * something is held, so the paste path, and the plain JVM tests of it,
     * never touch Android's clock.
     */
    internal var nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }

    /**
     * At most two: the live iPhone app sends exactly two texts, the Apple ID
     * and the password. A third while two wait is dropped, not held: keeping
     * the newest two would hand the form the password first, which it takes
     * for the Apple ID (an empty Apple ID box gets the first text).
     */
    private const val HOLD_MAX = 2

    /** How long a held text waits for the form before it is dropped. */
    private const val HOLD_FOR_MS = 60_000L

    /**
     * On main. Offers [h] to the form's sink, after anything already held, so
     * a live text never overtakes the ones before it. With no sink: held while
     * setup expects the form, otherwise the host's paste, as before.
     */
    private fun deliver(h: Held) {
        dropExpired()
        val sink = typeSyncSink
        if (sink != null) {
            handOverHeld()
            // Still something held: the form isn't ready for it yet, so this
            // one waits behind it rather than overtaking it.
            if (held.isEmpty() || !expectingSetupForm) {
                offerTo(sink, h)
                return
            }
        }
        if (!expectingSetupForm) {
            h.otherwise()
            return
        }
        if (held.size >= HOLD_MAX) {
            Log.i(TAG, "type sync text dropped: $HOLD_MAX already wait for the sign-in form")
            return
        }
        h.heldAtMs = nowMs()
        held.addLast(h)
        Log.i(TAG, "type sync text held for the sign-in form (${held.size} waiting)")
    }

    /**
     * The sign-in form says it can take Type Sync text now: in setup, on the
     * Apple ID and password page, nothing running. Hands it anything held.
     *
     * Why a signal of its own, on top of the hand-over when the sink is set
     * (review, 29 Nov): a form brought back from the background (Smart Txt
     * opened from home earlier, then reached again by setup) sets its sink on
     * resume, a frame BEFORE it recomposes into setup's mode. Its sink still
     * answers as the form outside setup, and refuses. Pasting what it refused
     * would be the very blind paste this hold exists to avoid, so a refused
     * text stays held, and this, called once the form has recomposed ready,
     * hands it over.
     */
    fun typeSyncFormReady() {
        postToMain(Runnable { handOverHeld() })
    }

    /**
     * On main, when a form sets its sink or says it is ready, and before a
     * live text goes to it. Hands the held texts over in order, in this one
     * message, so no other text runs in between. One after another is enough
     * for the form: it sets its boxes in Compose state, which the next call
     * reads at once, so the second text sees the first one's Apple ID and
     * goes to the password box (SmartTxtSignInRules.typeSyncBox).
     *
     * Stops at the first text the form refuses and keeps it, and those after
     * it, held: the form isn't ready yet ([typeSyncFormReady]), or never will
     * be, and then they are dropped when the minute is up or setup leaves.
     * Never pasted.
     */
    private fun handOverHeld() {
        dropExpired()
        while (held.isNotEmpty()) {
            val sink = typeSyncSink ?: return
            val took = runCatching { sink(held.first().text) }.getOrDefault(false)
            if (!took) {
                Log.i(TAG, "the sign-in form can't take held type sync text yet (${held.size} still held)")
                return
            }
            held.removeFirst()
            Log.i(TAG, "held type sync text taken by the sign-in form")
        }
    }

    private fun offerTo(sink: (String) -> Boolean, h: Held) {
        val took = runCatching { sink(h.text) }.getOrDefault(false)
        if (took) Log.i(TAG, "type sync text taken by the sign-in form") else h.otherwise()
    }

    private fun dropExpired() {
        if (held.isEmpty()) return
        val now = nowMs()
        var n = 0
        while (held.isNotEmpty() && now - held.first().heldAtMs > HOLD_FOR_MS) {
            held.removeFirst()
            n++
        }
        if (n > 0) Log.i(TAG, "$n held type sync text(s) dropped: the sign-in form didn't open in ${HOLD_FOR_MS / 1000}s")
    }

    private fun dropHeld(why: String) {
        if (held.isEmpty()) return
        Log.i(TAG, "${held.size} held type sync text(s) dropped: $why")
        held.clear()
    }

    /** Clears the hold and anything held. Static state, so tests must not leak it. */
    internal fun resetTypeSyncForTest() {
        typeSyncSink = null
        expectingSetupForm = false
        held.clear()
    }
}
