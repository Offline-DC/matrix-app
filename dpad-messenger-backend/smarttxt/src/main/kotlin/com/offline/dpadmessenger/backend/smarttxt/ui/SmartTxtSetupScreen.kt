package com.offline.dpadmessenger.backend.smarttxt.ui

import androidx.compose.foundation.background
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.key.onInterceptKeyBeforeSoftKeyboard
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.focusable
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.offline.dpadmessenger.backend.smarttxt.R
import com.offline.dpadmessenger.backend.smarttxt.SmartTxtRepository
import com.offline.dpadmessenger.backend.smarttxt.SmartTxtStatus
import com.offline.dpadmessenger.backend.smarttxt.MacOSConfig
import com.offline.dpadmessenger.backend.smarttxt.RegistrationResult
import com.offline.dpadmessenger.backend.smarttxt.SmartTxtConfig
import com.offline.dpadmessenger.backend.smarttxt.SmartTxtLogin
import com.offline.dpadmessenger.backend.smarttxt.SmartTxtLoginAck
import com.offline.dpadmessenger.backend.smarttxt.SmartTxtLoginBridge
import com.offline.dpadmessenger.ui.components.DpadButton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * "Set up smart txt" onboarding flow. A multi-step state machine mirroring the
 * polish of `SignalLinkScreen` / the gmessages sign-in: the user enters an
 * Apple ID + password and (on the real path) answers a two-factor challenge;
 * registration runs through the active transport → relay → IDS register.
 *
 * With the in-process mock relay (blank URL) this "registers" straight through
 * — the 2FA provider is never invoked — so the chat UI unlocks for testing;
 * with a real relay it does the real interactive round-trip. The relay itself
 * is configured by the host app via [SmartTxtConfig]; there's no in-screen
 * relay entry.
 *
 * The entry point / file name is kept as [SmartTxtSetupScreen] so the gate
 * ([SmartTxtApp]) and any other callers don't break.
 */

/** Local UI steps for the sign-in flow. */
/**
 * INTRO ("Set up smart txt" / Get started) and PRIVACY ("Head's up" / I
 * understand) were removed: Smart Txt now opens straight on the sign-in form
 * (Figma "onboarding - 17"). The iCloud "a Mac is signing in" explanation
 * lives in the launcher's onboarding instead, on its "head's up" screen
 * before Smart Txt is launched.
 *
 * WAITING was where Smart Txt opened from the 2026-11-04 redesign until 17 Nov:
 * the Apple ID and password were typed on the iPhone (Dumb Down 6.3) and
 * arrived as a `smart_txt_login` through SmartTxtLoginBridge, so the flip
 * showed no form, and CREDENTIALS, the form itself, was reached only through
 * "login manually". The owner moved the iMessage step back onto the flip on 17
 * Nov and the iPhone's pages that typed the login are gone, so nothing can
 * arrive on WAITING any more: Smart Txt opens on CREDENTIALS, the "login
 * manually" route, from the start (see `manual`). WAITING and WaitingPage are
 * unreachable until they're removed in their own change.
 */
private enum class SignInStep { WAITING, CREDENTIALS, TWO_FACTOR, FSA, REGISTERING, SUCCESS }

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun SmartTxtSetupScreen(
    modifier: Modifier = Modifier,
    /** Shown on the sign-in page, under the body. Non-null when the user was signed out for a reason
     *  they did not choose - currently only a terminal IDS 6005. Persisted, so it is
     *  still here after a cold start. */
    notice: String? = null,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val status by SmartTxtRepository.status.collectAsState()

    // The form, from the start (17 Nov): the person types their Apple ID here,
    // on the flip. See SignInStep for the waiting page this used to open on.
    var step by remember { mutableStateOf(SignInStep.CREDENTIALS) }
    // Sign-in funnel: one event per page this screen moves to (credentials →
    // 2FA / security key → registering → success). SUCCESS is the completed
    // event; failures are reported where the result lands, below.
    LaunchedEffect(step) {
        if (step == SignInStep.SUCCESS) {
            com.offline.dpadmessenger.backend.core.analytics.Analytics.track(com.offline.dpadmessenger.backend.core.analytics.Events.SIGN_IN_COMPLETED, mapOf("service" to "smart_txt"))
        } else {
            com.offline.dpadmessenger.backend.core.analytics.Analytics.track(com.offline.dpadmessenger.backend.core.analytics.Events.SIGN_IN_STEP, mapOf("service" to "smart_txt", "step" to step.name.lowercase()))
        }
    }

    // Set by "login manually" on the waiting page, and never cleared while this
    // screen is up: from then on it is today's sign-in form, and a login from
    // the iPhone is refused. While false, the sign-in in progress (if any) was
    // started by the iPhone, so it reports each turn back with an ack and a
    // failure returns to the waiting page rather than the form.
    // True from the start since 17 Nov: no iPhone types the login any more
    // (its "sync ur iMessage" pages are gone), so every sign-in is this one.
    // A stray smart_txt_login is still answered, as "manual".
    var manual by remember { mutableStateOf(true) }

    var appleId by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    // Setup's auto sign-in from the phone's Type Sync texts (autoSignInAction,
    // back on 24 Nov 2026): held after a failure until a value changes, and
    // whether each box's last value came from Type Sync rather than the keys.
    var autoSignInHeld by remember { mutableStateOf(false) }
    var appleIdWhole by remember { mutableStateOf(false) }
    var passwordWhole by remember { mutableStateOf(false) }

    var twoFactorCode by remember { mutableStateOf("") }
    // Set while the 2FA provider is awaiting a code from the UI; Verify/Back
    // complete it (code / null).
    var pending2fa by remember { mutableStateOf<CompletableDeferred<String?>?>(null) }

    // FSA (security-key) challenge relayed to the companion phone. `pendingFsa`
    // holds the challenge while on the FSA screen; the companion's response (or a
    // Back cancel) arrives via SmartTxtFsaBridge.
    var pendingFsa by remember { mutableStateOf<com.offline.dpadmessenger.backend.smarttxt.FsaChallenge?>(null) }

    var error by remember { mutableStateOf<String?>(null) }
    // Set when the user backs out of the 2FA page on purpose. Completing the
    // pending code with null makes the native login fail with "A verification
    // code is required to sign in." — true, but not an error the user needs a
    // page for: they chose to leave. The flag turns that one Failure into a
    // quiet return to the filled-in form.
    var cancelledByUser by remember { mutableStateOf(false) }
    // Set by "resend" on the 2FA page. Resending means cancelling the pending
    // code request and logging in again, which makes Apple push a fresh code;
    // the cancel surfaces as a Failure, which this flag turns into a restart
    // instead of the usual bounce back to the sign-in form.
    var resending by remember { mutableStateOf(false) }
    // Loading shown ON the buttons (Sign in / Verify) instead of a full-screen
    // "Registering…" page between steps.
    var signingIn by remember { mutableStateOf(false) }
    var verifying by remember { mutableStateOf(false) }

    // DPAD focus handles so the hardware pad moves predictably down the form.
    val appleIdFr = remember { FocusRequester() }
    val passwordFr = remember { FocusRequester() }
    val twoFactorFr = remember { FocusRequester() }
    val fsaBackFr = remember { FocusRequester() }

    // The chat unlocks the instant the repository flips REGISTERED (the gate
    // swaps this screen out); mirror that here so the flow shows SUCCESS.
    if (status == SmartTxtStatus.REGISTERED && step != SignInStep.SUCCESS) {
        step = SignInStep.SUCCESS
    }

    // Where a failed or abandoned sign-in goes back to.
    fun homeStep() = if (manual) SignInStep.CREDENTIALS else SignInStep.WAITING

    // Tell the iPhone how its login is going. Only for a sign-in the iPhone
    // started: on the manual route nobody on the iPhone is waiting for one.
    fun ack(ackStatus: String) {
        if (manual) return
        android.util.Log.i("SmartTxtSignIn", "smart_txt_login_ack $ackStatus")
        SmartTxtConfig.companionSender?.sendLoginAck(ackStatus)
    }

    // The sign-in coroutine, while one is running (including the moments after
    // a 2FA back-out while the native login unwinds). An iPhone login that
    // arrives then must not start a second one.
    var registration by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    // "skip" on setup's 6.1 ("logging into iMessage", OnboardingSigningInPage)
    // pressed while a sign-in runs (2 Dec 2026). Leaving at once would close
    // Smart Txt and drop a sign-in Apple may be finishing, the reason the form
    // hides its own skip while signing in. So the press is remembered, the
    // sign-in is let end, and only then is the skip made, the way every setup
    // skip is: a back press, which the launcher turns into "skip sign in?". If
    // Apple asks for a 2-factor code or a security key meanwhile, that is
    // declined, as backing out of those pages would (the person chose to
    // skip). If Apple signs the flip in, setup carries on as signed in: Smart
    // Txt moves to the send-from choice, and this screen, with its pending
    // skip, goes.
    var skipAfterSignIn by remember { mutableStateOf(false) }
    val backDispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current
        ?.onBackPressedDispatcher

    fun skipFromSigningIn() {
        if (registration?.isActive == true) {
            if (!skipAfterSignIn) {
                android.util.Log.i("SmartTxtSignIn", "skip pressed while signing in — skipping once the sign-in ends")
                skipAfterSignIn = true
            }
        } else {
            backDispatcher?.onBackPressed()
        }
    }

    // False when it refused to start (an empty box), so a caller that answers
    // the iPhone can say so.
    fun startRegistration(): Boolean {
        if (!canSignIn(appleId, password)) {
            // Never contact Apple with an empty box (see canSignIn).
            android.util.Log.i("SmartTxtSignIn", "sign-in not started: Apple ID or password is empty")
            return false
        }
        error = null
        cancelledByUser = false
        twoFactorCode = ""
        pending2fa = null
        // Loading shows on the Sign in button; we stay on the CREDENTIALS page.
        signingIn = true
        // Dispatchers.IO: the native login blocks the calling thread; keep it OFF
        // the main thread so the UI stays responsive (Compose state writes are
        // safe from a background thread).
        registration = scope.launch(Dispatchers.IO) {
            val result = try { SmartTxtRepository.register(
                context = context,
                config = MacOSConfig.placeholder(),
                appleId = appleId.trim(),
                password = password,
                twoFactorProvider = {
                    if (skipAfterSignIn) {
                        // "skip" was pressed on 6.1: decline the code, as backing
                        // out of the 2FA page would, and skip once this unwinds.
                        cancelledByUser = true
                        null
                    } else {
                        // Login succeeded and Apple wants a code: go STRAIGHT to the 2FA
                        // page (no REGISTERING page), and suspend until the UI collects
                        // it. Verify completes it with the code; Back completes it with
                        // null (cancel).
                        val deferred = CompletableDeferred<String?>()
                        pending2fa = deferred
                        twoFactorCode = ""
                        signingIn = false
                        step = SignInStep.TWO_FACTOR
                        ack(SmartTxtLoginAck.NEEDS_2FA)
                        deferred.await()
                    }
                },
                fsaProvider = { challenge ->
                    if (skipAfterSignIn) {
                        // As for the 2FA code above: skip declines the key.
                        cancelledByUser = true
                        null
                    } else {
                        // Apple wants a security-key verification, answered on the paired
                        // companion phone. Show the FSA screen (which relays the challenge
                        // over typesync) and suspend until the companion's assertion is
                        // delivered (launcher → SmartTxtFsaBridge), or the user backs out.
                        pendingFsa = challenge
                        signingIn = false
                        step = SignInStep.FSA
                        val response =
                            com.offline.dpadmessenger.backend.smarttxt.SmartTxtFsaBridge.awaitResponse()
                        if (response != null) step = SignInStep.REGISTERING
                        response
                    }
                },
            ) } catch (e: kotlinx.coroutines.CancellationException) {
                // This screen left mid sign-in, which cancels the sign-in
                // (Offline-DC/matrix-app#27). Nothing to show here any more, but an
                // iPhone waiting on "enter code on ur dumbphone" must still be told.
                ack(SmartTxtLoginAck.FAILED)
                throw e
            }
            pending2fa = null
            signingIn = false
            verifying = false
            when (result) {
                is RegistrationResult.Failure -> {
                    // Every failed attempt, whichever page it lands on. A user
                    // backing out of 2FA or asking for a new code is not a
                    // failure the user saw, so it is flagged rather than dropped.
                    com.offline.dpadmessenger.backend.core.analytics.Analytics.track(
                        com.offline.dpadmessenger.backend.core.analytics.Events.SIGN_IN_FAILED,
                        mapOf(
                            "service" to "smart_txt",
                            "message" to result.message,
                            "route" to if (manual) "flip" else "iphone",
                            "user_cancelled" to cancelledByUser,
                            "resend" to resending,
                            "error_type" to result.cause?.javaClass?.simpleName,
                        ),
                    )
                    if (resending) {
                        resending = false
                        android.util.Log.i("SmartTxtSignIn", "2FA resend — logging in again for a new code")
                        startRegistration()
                    } else if (cancelledByUser) {
                        cancelledByUser = false
                        android.util.Log.i("SmartTxtSignIn", "2FA backed out by the user — no error page (${result.message})")
                        step = homeStep()
                        // The flip is back on the waiting page, so the iPhone has
                        // to leave "enter code on ur dumbphone" too.
                        ack(SmartTxtLoginAck.FAILED)
                    } else if (manual) {
                        error = result.message
                        // Don't let setup's auto sign-in send these same values
                        // again; see autoSignInAction (the "password loop").
                        autoSignInHeld = true
                        step = SignInStep.CREDENTIALS
                    } else {
                        // iPhone route: no error page on the flip. The person is
                        // looking at the iPhone, which goes back to its form.
                        android.util.Log.i("SmartTxtSignIn", "iPhone sign-in failed: ${result.message}")
                        step = SignInStep.WAITING
                        ack(SmartTxtLoginAck.FAILED)
                    }
                }
                is RegistrationResult.Success -> {
                    // The gate flips to chat on REGISTERED; show a transient
                    // confirmation until it does.
                    step = SignInStep.SUCCESS
                }
            }
            // A skip pressed on 6.1 while this ran (skipFromSigningIn): make it
            // now that the sign-in is over. Not after a success: the flip is
            // signed in and Smart Txt has moved on to the send-from choice.
            if (skipAfterSignIn) {
                skipAfterSignIn = false
                if (result is RegistrationResult.Failure) {
                    android.util.Log.i("SmartTxtSignIn", "sign-in ended (${result.message}) — making the skip pressed on 6.1")
                    kotlinx.coroutines.withContext(Dispatchers.Main) { backDispatcher?.onBackPressed() }
                } else {
                    android.util.Log.i("SmartTxtSignIn", "sign-in succeeded after skip was pressed — carrying on signed in")
                }
            }
        }
        return true
    }

    // A login typed on the iPhone (smart_txt_login, decrypted by the launcher).
    // Never logs the Apple ID or password.
    fun onIphoneLogin(login: SmartTxtLogin) {
        val action = iphoneLoginAction(
            signedIn = step == SignInStep.SUCCESS,
            manual = manual,
            signInRunning = registration?.isActive == true,
            onTwoFactor = step == SignInStep.TWO_FACTOR,
            onSecurityKey = step == SignInStep.FSA,
        )
        android.util.Log.i("SmartTxtSignIn", "iPhone login → $action (step=$step)")
        // Refusals are sent directly, not via ack(), which stays quiet on the
        // manual route. Resends tell the iPhone again where things stand, in
        // case the first answer was lost; see iphoneLoginAction.
        when (action) {
            IphoneLoginAction.REFUSE_SIGNED_IN ->
                SmartTxtConfig.companionSender?.sendLoginAck(SmartTxtLoginAck.ALREADY_SIGNED_IN)
            IphoneLoginAction.REFUSE_MANUAL ->
                SmartTxtConfig.companionSender?.sendLoginAck(SmartTxtLoginAck.MANUAL)
            IphoneLoginAction.RESEND_NEEDS_2FA -> ack(SmartTxtLoginAck.NEEDS_2FA)
            IphoneLoginAction.RESEND_SIGNING_IN -> ack(SmartTxtLoginAck.SIGNING_IN)
            IphoneLoginAction.IGNORE -> Unit
            IphoneLoginAction.START -> {
                appleId = login.appleId
                password = login.password
                // An empty Apple ID or password starts nothing, so the iPhone
                // must not be told "logging in" (10 Nov review).
                ack(if (startRegistration()) SmartTxtLoginAck.SIGNING_IN else SmartTxtLoginAck.FAILED)
            }
        }
    }

    // Listen for iPhone logins for as long as this screen is up. While nothing
    // is listening, SmartTxtLoginBridge answers `failed` itself.
    LaunchedEffect(Unit) {
        SmartTxtLoginBridge.logins.collect { onIphoneLogin(it) }
    }

    // Launcher device setup (2026-11-04 redesign): tell the launcher which page
    // is up, so it can cover the ones with nothing to press with its Figma
    // pages. Outside setup, nothing changes.
    //
    // It also moves from the Apple ID box to the password box and signs in by
    // itself once the smartphone has sent both over Type Sync (autoSignInAction,
    // below). That was removed on 17-18 Nov (b509829): the launcher no longer
    // covered the form, so its "sign in" key was right there, and the rule took
    // any edit that added more than one letter at once for a paste, so a T9
    // word typed into the Apple ID box would have jumped to the password box
    // mid-address. Back on 24 Nov for the phone apps that still send both and
    // wait for the flip to sign in, keyed on text the launcher hands over from
    // Type Sync (SmartTxtFieldBridge.offerTypeSyncText), never on the edit.
    val inOnboarding = com.offline.dpadmessenger.ui.components.LocalOnboardingContinue.current != null
    // Leaving this screen ends what it published: without this the last page
    // (often CREDENTIALS) outlived it, so the next pass's launcher read a stale
    // "set up smart txt" and told the iPhone "smart txt ready" while Smart Txt
    // was still loading, then never again once the form really came up
    // (the value didn't change). F6/F39/F74, 2026-11-06.
    DisposableEffect(Unit) {
        onDispose { SmartTxtOnboardingPage.current.value = null }
    }
    LaunchedEffect(step, signingIn, error, inOnboarding) {
        SmartTxtOnboardingPage.current.value = if (!inOnboarding) null else when {
            step == SignInStep.CREDENTIALS && error != null -> SmartTxtOnboardingPage.FAILED
            // Waiting for the smartphone: the waiting page (the login arrives
            // as smart_txt_login), or the form after "login manually".
            (step == SignInStep.WAITING || step == SignInStep.CREDENTIALS) && !signingIn ->
                SmartTxtOnboardingPage.CREDENTIALS
            step == SignInStep.TWO_FACTOR -> SmartTxtOnboardingPage.TWO_FACTOR
            step == SignInStep.FSA -> SmartTxtOnboardingPage.SECURITY_KEY
            else -> SmartTxtOnboardingPage.SIGNING_IN
        }
    }
    // Setup only: move to the password box, then sign in, as the phone's Type
    // Sync texts arrive (autoSignInAction, the rule until 18 Nov, back for the
    // phone apps that still rely on it).
    LaunchedEffect(appleId, password, step, signingIn, error, inOnboarding, autoSignInHeld, appleIdWhole, passwordWhole) {
        when (autoSignInAction(
            inSetup = inOnboarding,
            onForm = step == SignInStep.CREDENTIALS,
            signingIn = signingIn,
            showingError = error != null,
            heldAfterFailure = autoSignInHeld,
            appleIdBlank = appleId.isBlank(),
            passwordEmpty = password.isEmpty(),
            appleIdWhole = appleIdWhole,
            passwordWhole = passwordWhole,
        )) {
            AutoSignInAction.FOCUS_PASSWORD -> {
                delay(ONBOARDING_FIELD_SETTLE_MS)
                runCatching { passwordFr.requestFocus() }
            }
            AutoSignInAction.SIGN_IN -> {
                // The pause only lets a slow relay finish. Never a second
                // login while one is still unwinding (a 2FA back-out).
                delay(ONBOARDING_SIGN_IN_SETTLE_MS)
                if (registration?.isActive != true) startRegistration()
            }
            AutoSignInAction.NOTHING -> Unit
        }
    }
    // The phone's Type Sync texts, handed over by the launcher
    // (SmartTxtFieldBridge.offerTypeSyncText) while this form is in setup, on
    // the form, with no error and no sign-in running — and only while this
    // screen is in front: a form left behind HOME must not take text meant for
    // the app in front. Anything it declines the launcher pastes as before.
    // The value SETS a box (typeSyncBox says which), as the iPhone prompt's
    // values do, so a value sent again replaces rather than appends; the Apple
    // ID is trimmed, the password never.
    val takeTypeSyncText by androidx.compose.runtime.rememberUpdatedState<(String) -> Boolean> { text ->
        val onForm = inOnboarding && step == SignInStep.CREDENTIALS && error == null &&
            !signingIn && registration?.isActive != true
        if (!onForm) {
            false
        } else {
            val box = typeSyncBox(
                appleIdBlank = appleId.isBlank(),
                appleIdFromPhone = appleIdWhole,
                passwordEmpty = password.isEmpty(),
                focused = com.offline.dpadmessenger.backend.smarttxt.SmartTxtFieldBridge.focused.value,
                sameAsAppleId = appleId.isNotBlank() && text.trim() == appleId.trim(),
                // A corrected Apple ID replaces the one in its box instead of
                // being signed in as the password (1 Dec 2026).
                looksLikeAppleId = looksLikeAppleId(text),
            )
            when (box) {
                com.offline.dpadmessenger.backend.smarttxt.SmartTxtTextField.APPLE_ID -> {
                    val v = text.trim()
                    if (v != appleId) autoSignInHeld = false
                    // Its password comes again after it: wait for that rather
                    // than sign in with the old one.
                    if (typeSyncAppleIdDropsPassword(appleId, v, passwordWhole)) {
                        password = ""
                        passwordWhole = false
                    }
                    appleId = v
                    appleIdWhole = true
                }
                com.offline.dpadmessenger.backend.smarttxt.SmartTxtTextField.PASSWORD -> {
                    if (text != password) autoSignInHeld = false
                    password = text
                    passwordWhole = true
                }
            }
            true
        }
    }
    @Suppress("DEPRECATION")
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val sink: (String) -> Boolean = { takeTypeSyncText(it) }
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME ->
                    com.offline.dpadmessenger.backend.smarttxt.SmartTxtFieldBridge.setTypeSyncSink(sink)
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE ->
                    com.offline.dpadmessenger.backend.smarttxt.SmartTxtFieldBridge.clearTypeSyncSink(sink)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            com.offline.dpadmessenger.backend.smarttxt.SmartTxtFieldBridge.clearTypeSyncSink(sink)
        }
    }
    // Text the phone sent while setup was still on its way here waits in the
    // bridge until this form can take it (29 Nov). The sink set on resume
    // hands it over, except when this form came back from the background:
    // resume comes a frame before the recomposition into setup's mode, so the
    // sink still refuses. Once composed ready (setup, the Apple ID and password
    // page, nothing showing or running), this says so and the bridge tries
    // again. After composition, so the sink reads this composition's state.
    val readyForTypeSync = inOnboarding && step == SignInStep.CREDENTIALS && error == null && !signingIn
    LaunchedEffect(readyForTypeSync) {
        if (readyForTypeSync) com.offline.dpadmessenger.backend.smarttxt.SmartTxtFieldBridge.typeSyncFormReady()
    }
    // Use the launcher's Helvetica (Helvetica Now Text) across the whole sign-in
    // flow by overriding the typography styles this screen, DpadButton, and
    // OutlinedTextField read from the ambient MaterialTheme.
    val helvetica = remember { FontFamily(Font(R.font.helvetica_now_text_black)) }
    val typo = MaterialTheme.typography
    MaterialTheme(
        typography = typo.copy(
            headlineSmall = typo.headlineSmall.copy(fontFamily = helvetica),
            titleSmall = typo.titleSmall.copy(fontFamily = helvetica),
            bodyLarge = typo.bodyLarge.copy(fontFamily = helvetica),
            bodyMedium = typo.bodyMedium.copy(fontFamily = helvetica),
            bodySmall = typo.bodySmall.copy(fontFamily = helvetica),
            labelLarge = typo.labelLarge.copy(fontFamily = helvetica),
        ),
    ) {
    // The sign-in page paints its own white background edge to edge and uses
    // the launcher onboarding's 12dp gutter; every other step keeps this
    // screen's original 24/12dp padding until it is redesigned too.
    val outer = if (step == SignInStep.WAITING || step == SignInStep.CREDENTIALS ||
        step == SignInStep.TWO_FACTOR || step == SignInStep.REGISTERING) modifier.fillMaxSize()
        else modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 12.dp)
    Box(modifier = outer) {
        when (step) {
            // Where Smart Txt opens: the Apple ID and password come from the
            // iPhone, so there is nothing to type here. The centre key (or OK)
            // is the way to the form. See WaitingPage.
            SignInStep.WAITING -> WaitingPage(
                signingIn = signingIn,
                notice = notice,
                onLoginManually = {
                    android.util.Log.i("SmartTxtSignIn", "login manually chosen")
                    manual = true
                    step = SignInStep.CREDENTIALS
                },
            )

            // Figma "onboarding - 17" (dumb product design, node 50:26205):
            // white page, "sign in to smart txt", a line pointing the user at the
            // Dumb Down app (which types into these boxes over TypeSync), two
            // label-over-box fields, and the action on the navbar's centre key
            // ("sign in") rather than an on-screen button. See SignInPage.
            SignInStep.CREDENTIALS -> if (error != null) {
                // A failed sign-in gets its own page (Figma "onboarding - error
                // state", node 2315:3183) instead of a line under the boxes,
                // where a long message ran off the bottom of the screen behind
                // the soft keys. "retry" clears the error and puts the form
                // back. appleId / password live in this composable's state, not
                // the form's, so they are still in the boxes — the user fixes
                // what's wrong (or nothing) and presses "sign in" again.
                SignInErrorPage(
                    message = error.orEmpty(),
                    onRetry = { error = null },
                )
            } else if (inOnboarding && signingIn) {
                // Setup, signing in: Figma's 6.1, "logging into iMessage", in
                // place of the form with its "signing in…" key (2 Dec 2026). The
                // sign-in runs in this screen's scope, not the form's, so taking
                // the form away doesn't touch it; the form's leaving sends the
                // phone "text_field_none", as the sign-in starting did before.
                // Outside setup the form keeps its key. See OnboardingSigningInPage.
                OnboardingSigningInPage(skipPending = skipAfterSignIn, onSkip = { skipFromSigningIn() })
            } else {
                // Coming back to a filled-in form (retry after a failed sign-in,
                // or backing out of the 2FA / security-key page), the password
                // is what usually needs fixing, so focus starts in the password
                // box, with the cursor at the end of it (see SignInField). A
                // fresh form, with no password yet, starts at the Apple ID.
                AutoFocus(if (password.isNotEmpty()) passwordFr else appleIdFr)
                SignInPage(
                    appleId = appleId,
                    onAppleIdChange = { if (it != appleId) autoSignInHeld = false; appleIdWhole = false; appleId = it; error = null },
                    password = password,
                    onPasswordChange = { if (it != password) autoSignInHeld = false; passwordWhole = false; password = it; error = null },
                    appleIdFr = appleIdFr,
                    passwordFr = passwordFr,
                    signingIn = signingIn,
                    notice = notice,
                    onSignIn = { if (!signingIn) startRegistration() },
                )
            }

            // Figma "onboarding - 18" (node 50:26238): white page, "enter ur
            // 2-factor code", six code cells on a black plate (the pairing-code
            // component), navbar "resend" / "verify". See TwoFactorPage.
            SignInStep.TWO_FACTOR -> {
                AutoFocus(twoFactorFr)
                if (inOnboarding) OnboardingTwoFactorPage(
                    code = twoFactorCode,
                    onCodeChange = { new ->
                        twoFactorCode = new.filter { it.isDigit() }.take(6)
                        error = null
                    },
                    codeFr = twoFactorFr,
                    resending = resending || signingIn,
                    onVerify = {
                        if (twoFactorCode.length == 6 && pending2fa != null) {
                            val deferred = pending2fa
                            pending2fa = null
                            step = SignInStep.REGISTERING
                            deferred?.complete(twoFactorCode)
                        }
                    },
                    onResend = {
                        val deferred = pending2fa
                        if (deferred != null && !resending) {
                            resending = true
                            twoFactorCode = ""
                            pending2fa = null
                            deferred.complete(null)
                        }
                    },
                    onBack = {
                        val deferred = pending2fa
                        pending2fa = null
                        if (deferred != null) {
                            cancelledByUser = true
                            // Hold setup's auto sign-in until a value changes,
                            // or it sends the same values to Apple again and
                            // every Back brings a new 2FA prompt (10 Nov review).
                            autoSignInHeld = true
                        }
                        step = homeStep()
                        // Cancel the registration coroutine's await.
                        deferred?.complete(null)
                    },
                ) else TwoFactorPage(
                    code = twoFactorCode,
                    onCodeChange = { new ->
                        twoFactorCode = new.filter { it.isDigit() }.take(6)
                        error = null
                    },
                    codeFr = twoFactorFr,
                    resending = resending || signingIn,
                    onVerify = {
                        if (twoFactorCode.length == 6 && pending2fa != null) {
                            val deferred = pending2fa
                            pending2fa = null
                            step = SignInStep.REGISTERING
                            deferred?.complete(twoFactorCode)
                        }
                    },
                    onResend = {
                        val deferred = pending2fa
                        if (deferred != null && !resending) {
                            resending = true
                            twoFactorCode = ""
                            pending2fa = null
                            deferred.complete(null)
                        }
                    },
                    onBack = {
                        val deferred = pending2fa
                        pending2fa = null
                        if (deferred != null) {
                            cancelledByUser = true
                            // Hold setup's auto sign-in until a value changes,
                            // or it sends the same values to Apple again and
                            // every Back brings a new 2FA prompt (10 Nov review).
                            autoSignInHeld = true
                        }
                        step = homeStep()
                        // Cancel the registration coroutine's await.
                        deferred?.complete(null)
                    },
                )
            }

            SignInStep.FSA -> {
                // Relay the challenge to the companion for as long as this screen is
                // shown. The sender sends it now and re-sends on every relay/companion
                // (re)connection until stop() — and onDispose (leaving this step)
                // calls stop(), so retransmission is bounded to the FSA screen.
                val challenge = pendingFsa
                DisposableEffect(challenge) {
                    if (challenge != null) {
                        com.offline.dpadmessenger.backend.smarttxt.SmartTxtConfig
                            .fsaChallengeSender?.start(challenge)
                    }
                    onDispose {
                        com.offline.dpadmessenger.backend.smarttxt.SmartTxtConfig
                            .fsaChallengeSender?.stop()
                    }
                }
                AutoFocus(fsaBackFr)
                // Request a one-time code from the relay (minted only for this
                // authenticated phone) and show it; the user types it into the
                // web/desktop FSA client. Nobody who only knows the phone number
                // can produce this code.
                val fsaSender = com.offline.dpadmessenger.backend.smarttxt.SmartTxtConfig.fsaChallengeSender
                val companionLinked = remember { fsaSender?.isCompanionLinked() ?: false }
                var webCode by remember { mutableStateOf<String?>(null) }
                if (companionLinked) {
                    DisposableEffect(Unit) {
                        fsaSender?.requestWebCode { code -> webCode = code }
                        onDispose { fsaSender?.stopWebCode() }
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text("Approve with your security key", style = MaterialTheme.typography.headlineSmall)
                    if (companionLinked) {
                        Text(
                            "Download desktop app from dumb.co/fsa " +
                                "and enter this code:",
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            webCode ?: "Getting your code…",
                            style = MaterialTheme.typography.headlineSmall,
                        )
                        CircularProgressIndicator()
                    } else {
                        // No companion phone is linked, so the relay that delivers
                        // the security-key challenge (and mints the desktop code)
                        // can never connect. Point the user at the exact place to
                        // link a device instead of spinning on "Getting your code…".
                        Text(
                            "Smartphone pairing is required to use your security key. Open All Apps, choose " +
                                "\"device setup\" to link your smartphone, then try " +
                                "signing in again to approve with your security key.",
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                        )
                    }
                    DpadButton(
                        text = "Back",
                        onClick = {
                            pendingFsa = null
                            com.offline.dpadmessenger.backend.smarttxt.SmartTxtFsaBridge.cancel()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        focusRequester = fsaBackFr,
                        primary = false,
                    )
                }
            }

            // Figma "onboarding - 19" (node 50:26265): "activating smart txt..."
            // over two hand-drawn speech bubbles. See RegisteringPage.
            // After a 2-factor code (or a security key) while Apple finishes:
            // 6.1 in setup, in place of the old white "activating smart txt..."
            // page (2 Dec 2026); that page stays outside setup.
            SignInStep.REGISTERING -> if (inOnboarding) {
                OnboardingSigningInPage(skipPending = skipAfterSignIn, onSkip = { skipFromSigningIn() })
            } else {
                RegisteringPage()
            }

            SignInStep.SUCCESS -> {
                Column(
                    modifier = Modifier.align(Alignment.Center).fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text("You're all set", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "Opening your conversations…",
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
    }
}

/** Move DPAD focus onto [fr] once its node is attached, retrying a few frames
 *  since the target may not be in the focus tree the instant the step composes. */
@Composable
private fun AutoFocus(fr: FocusRequester) {
    LaunchedEffect(Unit) {
        repeat(10) {
            if (runCatching { fr.requestFocus() }.isSuccess) return@LaunchedEffect
            delay(16)
        }
    }
}

// ── Sign-in page (Figma "onboarding - 17") ──────────────────────────────────

/*
 * (Internal, not private: HandlePickerScreen uses the same tokens.)
 *
 * Colours and type are the launcher's onboarding tokens, copied rather than
 * shared: this module sits downstream of nothing in the launcher (the
 * dependency runs launcher → dpad-messenger-backend → dpad-messenger), so it
 * cannot see DarkMode. Values are Figma's "light" variables.
 */
internal val PageWhite = androidx.compose.ui.graphics.Color(0xFFFFFFFF)
internal val InkStrong = androidx.compose.ui.graphics.Color(0xFF14140C)  // light/text-strong
internal val InkWeak = androidx.compose.ui.graphics.Color(0xFF575757)    // light/text-weak
private val StrokeStrong = androidx.compose.ui.graphics.Color(0xFF898985) // light/stroke-strong
internal val SkyLooking = androidx.compose.ui.graphics.Color(0xFF38ABFC)   // fixed/sky-looking — focused field

/**
 * Helvetica Now Display, bundled in this module's res/font as copies of the
 * launcher's files (Extra Bold for the title, Medium for everything else).
 */
internal val DisplayExtraBold = FontFamily(Font(R.font.helvetica_now_display_extrabold, FontWeight.ExtraBold))
private val DisplayMedium = FontFamily(Font(R.font.helvetica_now_display_medium, FontWeight.Medium))

/** dp2/sans heading at the launcher's onboarding size (34/34, raised from Figma's 28). */
internal val SignInTitle = androidx.compose.ui.text.TextStyle(
    fontFamily = DisplayExtraBold, fontWeight = FontWeight.ExtraBold,
    fontSize = 34.sp, lineHeight = 34.sp, color = InkStrong,
)
/** dp2/body: Medium 16/17.6, weak ink — the body line and both field labels. */
private val SignInBody = androidx.compose.ui.text.TextStyle(
    fontFamily = DisplayMedium, fontWeight = FontWeight.Medium,
    fontSize = 16.sp, lineHeight = 17.6.sp, color = InkWeak,
)
/**
 * Height of each sign-in box. 33sp ≈ 33dp at normal font scale; in sp so a
 * larger system font grows the box with the text. (Figma's box is 27dp, but
 * it has no text in it; 27dp can't hold 14sp type with descenders.)
 */
private val SIGN_IN_INPUT_LINE = 33.sp

/**
 * How far below the top of the text field the middle of a lowercase letter
 * sits, as a fraction of the font size. Used to place the field so lowercase
 * text is centred in the box.
 *
 * = baseline depth − half the x-height. Helvetica Now Display Medium's
 * x-height is 528/1000 (half = 0.264). For the baseline the font carries two
 * ascents: hhea 1110 and OS/2 typo 875. The first version used 1110 (0.846em)
 * and on the 4058W the text sat ~3dp high — exactly 1110 − 875 = 0.235em at
 * 14sp — so Android lays this font out with the typo ascent (the font sets
 * USE_TYPO_METRICS, and Compose has font padding off). 0.875 − 0.264 = 0.611.
 */
private const val SIGN_IN_X_MIDDLE_EM = 0.611f

/**
 * What the user types, inside the box: Medium 14sp, strong ink, and
 * deliberately *no* lineHeight / LineHeightStyle.
 *
 * History, because each attempt fixed one jump and exposed the next (all on
 * the 4058W):
 *  1. lineHeight 15.4sp: an empty field measures from the font's metrics but
 *     a non-empty one from lineHeight, so the box shrank on the first key.
 *  2. lineHeight unset, box sized by its content: the field's height still
 *     grew a pixel or two when a descender ("y", "p") appeared, so the box
 *     grew. → the box got a fixed height (SignInField).
 *  3. Fixed box, field centred in it: the field's height still changed with
 *     descenders, so centring moved the word up when "y" was typed.
 *  4. lineHeight 21sp + LineHeightStyle(Center): steady, but the tail of "y"
 *     was clipped. 5. lineHeight 33sp (the full box): the text sank further
 *     and every word was cut off at the bottom. A single-line BasicTextField
 *     doesn't honour lineHeight the way multi-line text does — the bigger the
 *     line, the lower the glyphs were drawn — so lineHeight is a dead end here.
 *
 * Now: natural font metrics, and the field is pinned by its *top* (not
 * centred) at a fixed offset in the box — see SignInField. Text is laid out
 * from the top of the field using the font's ascent, which doesn't depend on
 * which letters are present, so the baseline never moves; a descender only
 * makes the field taller downwards, into empty space at the bottom of the box.
 */
private val SignInInput = SignInBody.copy(
    fontSize = 14.sp,
    lineHeight = androidx.compose.ui.unit.TextUnit.Unspecified,
    color = InkStrong,
)
/** Errors: the Extra Bold 14/18.2 result line the launcher's pairing screen uses. */
private val SignInError = androidx.compose.ui.text.TextStyle(
    fontFamily = DisplayExtraBold, fontWeight = FontWeight.ExtraBold,
    fontSize = 14.sp, lineHeight = 18.2.sp, color = InkStrong,
)

/**
 * The page Smart Txt opens on: "set up smart txt" and a line pointing the
 * person at the Dumb Down app, where they type their Apple ID and password
 * (6.3, "sync ur iMessage"). The login arrives over Type Sync and the sign-in
 * starts by itself; this page has nothing to type into. Same white page,
 * title and body as SignInPage.
 *
 * Keys. OK (DPAD_CENTER) = "login manually", the way to today's form when the
 * iPhone route doesn't work. It uses SignInErrorPage's armed pattern: it fires
 * on the key-up of a press that went down on this page, so an OK held over
 * from the screen before can't open the form. The centre soft key shows the
 * label, as on every screen. Back is left alone, as on SignInPage: the host
 * decides (during device setup the launcher asks "skip sign in?").
 *
 * While a sign-in from the iPhone is running the centre reads "signing in…",
 * OK does nothing, and back / skip are hidden, as on SignInPage: leaving then
 * would drop a sign-in that may already be registering with Apple.
 */
@Composable
private fun WaitingPage(
    signingIn: Boolean,
    /** Why the user was signed out, if they didn't choose it — see SmartTxtSetupScreen. */
    notice: String?,
    onLoginManually: () -> Unit,
) {
    val pageFr = remember { FocusRequester() }
    var armed by remember { mutableStateOf(false) }
    AutoFocus(pageFr)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PageWhite)
            .focusRequester(pageFr)
            .focusable()
            .onPreviewKeyEvent { e ->
                when {
                    e.isOk() && e.type == KeyEventType.KeyDown -> {
                        if (e.nativeKeyEvent.repeatCount == 0) armed = true
                        true
                    }
                    e.isOk() && e.type == KeyEventType.KeyUp -> {
                        if (armed && !signingIn) onLoginManually()
                        armed = false
                        true
                    }
                    else -> false
                }
            }
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp),
    ) {
        Text("set up smart txt", style = SignInTitle, modifier = Modifier.padding(top = 20.dp))
        Text(
            "open the Dumb Down app on ur smartphone and type ur Apple ID and password there. " +
                "smart txt will sign in here by itself.",
            style = SignInBody,
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
        )
        // Moved here from the sign-in form, which the person no longer sees
        // first; SignInPage still shows it too, for the manual route.
        if (notice != null) {
            Text(notice, style = SignInError, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
        }
        Spacer(Modifier.height(12.dp))
    }

    // Same keys as SignInPage, with "login manually" where "sign in" was.
    val inOnboarding = com.offline.dpadmessenger.ui.components.LocalOnboardingContinue.current != null
    val backDispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current
        ?.onBackPressedDispatcher
    com.offline.dpadmessenger.ui.navbar.SoftKeys(
        left = if (inOnboarding || signingIn || backDispatcher == null) null
        else com.offline.dpadmessenger.ui.navbar.SoftKey("back") { backDispatcher.onBackPressed() },
        center = if (signingIn) com.offline.dpadmessenger.ui.navbar.SoftKey("signing in…")
        else com.offline.dpadmessenger.ui.navbar.SoftKey("login manually") { onLoginManually() },
        right = if (!inOnboarding || signingIn || backDispatcher == null) null
        else com.offline.dpadmessenger.ui.navbar.SoftKey("skip") { backDispatcher.onBackPressed() },
    )
}

/**
 * The sign-in form's words (owner, 18 Nov 2026: "change "Apple ID" to
 * "email"", and the description under the heading: "check the dumb down app
 * on ur smartphone"). The same words with and without setup; only the heading
 * is broken by hand in setup's look, where its 228 px box would otherwise
 * break it at "smart". The first box keeps its Apple ID job (an Apple account
 * is signed in with its email or phone number); only its label changed. The
 * paired iPhone's prompt titles itself with these labels too (its
 * DumbphoneTextFieldPromptCopy), so change them together.
 */
internal object SignInCopy {
    const val TITLE = "sign in to smart txt"
    const val SETUP_TITLE = "sign in to\nsmart txt"
    const val BODY = "check the dumb down app on ur smartphone"
    const val APPLE_ID_LABEL = "phone number or email"
    const val PASSWORD_LABEL = "password"
}

/**
 * The credentials form.
 *
 * Changes from the Material version it replaces, and why:
 *  - **No "Sign in" button.** Figma puts the action on the navbar's centre
 *    key. The bar is display-only, so OK is caught here, on the page, from
 *    whichever field has focus. While signing in the centre label reads
 *    "signing in…" and OK does nothing (no second registration).
 *  - **Show/hide (eye) icon** inside the password box, not in the Figma
 *    frame: Right from the end of the password lands on it (before the end,
 *    Right moves the cursor), OK toggles (the navbar centre reads "show" /
 *    "hide" while it has focus), Left returns.
 *  - **BasicTextField, not OutlinedTextField.** Material's field has a 56dp
 *    minimum height; the design's box is 27dp.
 *  - **Focus is shown on the box** — the stroke turns the brand blue
 *    (fixed/sky-looking, #38ABFC, the same blue as the launcher's links and
 *    progress bar) and thickens to 1.5dp, so the D-pad user can always tell
 *    which box they are typing into.
 *
 * Caveat: if an on-device IME claims DPAD_CENTER while a field is being
 * edited (for a T9 candidate, say), that press won't reach this handler.
 * Typing is expected to come from the Dumb Down app over TypeSync, where no
 * IME is involved; Down from the password box is not needed to reach a
 * button any more.
 */
@Composable
private fun SignInPage(
    appleId: String,
    onAppleIdChange: (String) -> Unit,
    password: String,
    onPasswordChange: (String) -> Unit,
    appleIdFr: FocusRequester,
    passwordFr: FocusRequester,
    signingIn: Boolean,
    /** Why the user was signed out, if they didn't choose it — see SmartTxtSetupScreen. */
    notice: String?,
    onSignIn: () -> Unit,
) {
    val imeShowing = rememberImeShowing()
    var passwordVisible by remember { mutableStateOf(false) }
    val eyeFr = remember { FocusRequester() }
    var eyeFocused by remember { mutableStateOf(false) }
    // Device setup (LocalOnboardingContinue is non-null only then): the setup
    // look below, and "skip" for the way out.
    val inOnboarding = com.offline.dpadmessenger.ui.components.LocalOnboardingContinue.current != null

    // The paired iPhone types into these boxes (owner, 17 Nov; see
    // SmartTxtFieldBridge): while a box has focus here, the iPhone shows a
    // prompt with its label, and what's submitted there sets the box.
    //
    // Focus goes out as it settles, not on every event: moving from one box to
    // the other is a blur then a focus, and without the pause the iPhone would
    // see "none" in between and its prompt would close and reopen. While a
    // sign-in runs, no box counts — the form is busy, and a value sent then
    // would be dropped. Leaving the form (the 2FA page, the error page, Smart
    // Txt closing) says "none" on the way out.
    var appleIdFocused by remember { mutableStateOf(false) }
    var passwordFocused by remember { mutableStateOf(false) }
    LaunchedEffect(appleIdFocused, passwordFocused, signingIn) {
        kotlinx.coroutines.delay(FIELD_FOCUS_SETTLE_MS)
        com.offline.dpadmessenger.backend.smarttxt.SmartTxtFieldBridge.setFocused(
            when {
                signingIn -> null
                appleIdFocused -> com.offline.dpadmessenger.backend.smarttxt.SmartTxtTextField.APPLE_ID
                passwordFocused -> com.offline.dpadmessenger.backend.smarttxt.SmartTxtTextField.PASSWORD
                else -> null
            },
        )
    }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { com.offline.dpadmessenger.backend.smarttxt.SmartTxtFieldBridge.setFocused(null) }
    }
    // Values from the iPhone's prompt, collected for as long as the form is up
    // (the bridge drops what arrives with no form). Through the same callbacks
    // typing uses, so a value clears an old error and puts the cursor at the
    // end, as a change from outside the box always does (see SignInField).
    val currentSigningIn by androidx.compose.runtime.rememberUpdatedState(signingIn)
    val currentOnAppleIdChange by androidx.compose.runtime.rememberUpdatedState(onAppleIdChange)
    val currentOnPasswordChange by androidx.compose.runtime.rememberUpdatedState(onPasswordChange)
    LaunchedEffect(Unit) {
        com.offline.dpadmessenger.backend.smarttxt.SmartTxtFieldBridge.values.collect { v ->
            if (currentSigningIn) return@collect
            when (v.field) {
                com.offline.dpadmessenger.backend.smarttxt.SmartTxtTextField.APPLE_ID -> currentOnAppleIdChange(v.value)
                com.offline.dpadmessenger.backend.smarttxt.SmartTxtTextField.PASSWORD -> currentOnPasswordChange(v.value)
            }
        }
    }

    // One place that decides what OK does, used by every path OK can arrive
    // on (see SignInField): on the eye it toggles the password, anywhere else
    // it signs in. Logged, because "OK did nothing" is otherwise invisible.
    val onOk: () -> Unit = {
        if (eyeFocused) {
            passwordVisible = !passwordVisible
        } else {
            android.util.Log.i("SmartTxtSignIn", "OK pressed — sign in (signingIn=$signingIn)")
            onSignIn()
        }
    }

    // OK while nothing editable has focus (or an IME let it through).
    // On the eye (not a text box) OK is never the IME's, even if its
    // window is still up: TCL's stock keyboard keeps one showing, and
    // deferring here left the eye's OK dead on phones without TT9.
    val okKeys = Modifier.onPreviewKeyEvent { e ->
        if (!e.isOk() || (imeShowing() && !eyeFocused)) return@onPreviewKeyEvent false
        if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) onOk()
        true // swallow the KeyUp too, so it can't act on a field
    }

    // What both looks share: the notice, the two boxes and what they do.
    val form: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit = {
        // Used to sit on the removed intro page. It now goes here, between
        // the body and the fields, so it's read before the user signs in again.
        if (notice != null) {
            Text(notice, style = SignInError, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
        }

        Spacer(Modifier.height(24.dp))

        SignInField(
            label = SignInCopy.APPLE_ID_LABEL,
            value = appleId,
            onValueChange = onAppleIdChange,
            focusRequester = appleIdFr,
            keyboardType = KeyboardType.Email,
            imeAction = androidx.compose.ui.text.input.ImeAction.Next,
            onImeAction = { runCatching { passwordFr.requestFocus() } },
            hidden = false,
            onOk = onOk,
            imeShowing = imeShowing,
            // Down: Apple ID → password.
            onDown = { runCatching { passwordFr.requestFocus() } },
            onUp = null,
            onRight = null,
            onFocusedChange = { appleIdFocused = it },
        )
        Spacer(Modifier.height(8.dp))
        SignInField(
            label = SignInCopy.PASSWORD_LABEL,
            value = password,
            onValueChange = onPasswordChange,
            focusRequester = passwordFr,
            keyboardType = KeyboardType.Password,
            imeAction = androidx.compose.ui.text.input.ImeAction.Done,
            onImeAction = onOk,
            hidden = !passwordVisible,
            onOk = onOk,
            imeShowing = imeShowing,
            onDown = null,
            // Up: password → Apple ID.
            onUp = { runCatching { appleIdFr.requestFocus() } },
            // Right: password → the eye.
            onRight = { runCatching { eyeFr.requestFocus() } },
            onFocusedChange = { passwordFocused = it },
            trailing = {
                // Show / hide the password. Reached with D-pad Right from the
                // password box; OK toggles it (see onOk), Left goes back.
                // Focus is shown the same way as the boxes: brand blue.
                androidx.compose.material3.Icon(
                    imageVector = if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                    contentDescription = if (passwordVisible) "hide password" else "show password",
                    tint = if (eyeFocused) SkyLooking else InkWeak,
                    modifier = Modifier
                        .size(18.dp)
                        .focusRequester(eyeFr)
                        .onFocusEvent { eyeFocused = it.isFocused }
                        .focusable()
                        .onPreviewKeyEvent { e ->
                            if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionLeft) {
                                runCatching { passwordFr.requestFocus() }; true
                            } else false
                        },
                )
            },
        )

        Spacer(Modifier.height(12.dp))
    }

    // IN SETUP, THE SETUP LOOK (owner, 18 Nov 2026: "Use the same style as the
    // other onboarding screens"). Since the flip signs Smart Txt in itself again
    // (17 Nov), this form is the step's first page, between the launcher's own
    // setup pages, and it was the one white page among them. So in setup it is
    // drawn as the library's other setup pages are (OnboardingSmartTxtPages):
    // in phone pixels, on the sunscreen page, with setup's progress bar, the
    // 28 / 28 heading at (12, 21) broken as "sign in to / smart txt", and the
    // 16 / 17.6 body at y 88 -- the 2-factor page's (6.2) places. The boxes are
    // Figma's "text field" as before: no setup frame draws a text box, and its
    // weak-ink label, stroke and sky focus ring read the same on this page. The
    // launcher draws setup's soft-key bar over it, with these keys (its
    // SmartTxtActivity). Outside setup (Smart Txt from home, signed out),
    // Smart Txt's own white page stays, with the same words.
    if (inOnboarding) {
        OnboardingPixels {
            Box(modifier = Modifier.fillMaxSize().background(ObPage)) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(okKeys)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp),
                ) {
                    androidx.compose.foundation.text.BasicText(
                        SignInCopy.SETUP_TITLE,
                        style = ObHeadingStyle,
                        modifier = Modifier.padding(top = 21.dp).width(228.dp),
                    )
                    // The heading's two lines end at y 77; the body starts at 88.
                    androidx.compose.foundation.text.BasicText(
                        SignInCopy.BODY,
                        style = ObBodyStyle,
                        modifier = Modifier.padding(top = 11.dp).width(228.dp),
                    )
                    form()
                }
                // Over the page, so a form that scrolls (a notice above the
                // boxes) passes under the bar, not over it.
                ObProgressBar(Modifier.align(Alignment.TopStart))
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(PageWhite)
                .then(okKeys)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp),
        ) {
            Text(SignInCopy.TITLE, style = SignInTitle, modifier = Modifier.padding(top = 20.dp))
            Text(
                SignInCopy.BODY,
                style = SignInBody,
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            )
            form()
        }
    }

    // The way out sends a real Back press through the Activity's dispatcher,
    // so it does exactly what the hardware Back key does on this page --
    // whatever that is for the host. In the launcher's SmartTxtActivity there
    // is no handler on the sign-in page, so it closes Smart Txt.
    //  - During device setup (LocalOnboardingContinue is non-null only then)
    //    it is soft-right "skip": the launcher then shows "skip sign in?" to
    //    confirm, so leaving here skips the sign-in and moves setup forward.
    //  - Opened from All Apps it is soft-left "back": it just closes Smart Txt
    //    and returns to where the user came from, like every other app.
    // Hidden while signing in: leaving mid-request would drop a sign-in
    // that may already be registering with Apple.
    val backDispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current
        ?.onBackPressedDispatcher
    com.offline.dpadmessenger.ui.navbar.SoftKeys(
        left = if (inOnboarding || signingIn || backDispatcher == null) null
        else com.offline.dpadmessenger.ui.navbar.SoftKey("back") { backDispatcher.onBackPressed() },
        center = when {
            signingIn -> com.offline.dpadmessenger.ui.navbar.SoftKey("signing in\u2026")
            eyeFocused -> com.offline.dpadmessenger.ui.navbar.SoftKey(if (passwordVisible) "hide" else "show") { onOk() }
            else -> com.offline.dpadmessenger.ui.navbar.SoftKey("sign in") { onOk() }
        },
        right = if (!inOnboarding || signingIn || backDispatcher == null) null
        else com.offline.dpadmessenger.ui.navbar.SoftKey("skip") { backDispatcher.onBackPressed() },
    )
}

/**
 * True while the input method has its own window up — on the Flip that is
 * the T9 keyboard's symbol / candidate row. OK then belongs to the IME (it
 * picks the highlighted "@", say), so none of our OK handlers may take it.
 * Read from the ROOT insets: this activity keeps traditional window fitting,
 * so the IME inset is consumed before Compose's own WindowInsets would see
 * it, but getRootWindowInsets still reports it.
 */
@Composable
private fun rememberImeShowing(): () -> Boolean {
    val view = androidx.compose.ui.platform.LocalView.current
    return remember(view) {
        {
            androidx.core.view.ViewCompat.getRootWindowInsets(view)
                ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
        }
    }
}

/**
 * How long an OK handed to the IME waits for the IME to use it (type a symbol
 * or candidate, or fire Next / Done) before it counts as a plain OK. TT9
 * commits a picked symbol on the key-down itself, well inside this; long
 * enough for a slow commit on a busy phone, short enough that sign-in still
 * feels like it answered the press.
 */
private const val IME_OK_GRACE_MS = 400L

/**
 * Makes an OK that a text box handed to the IME still count when the IME
 * does nothing with it.
 *
 * Why OK is handed over at all: while the IME has a window up, OK may be the
 * IME's -- TT9 picks the highlighted symbol with it, and acting on it here
 * once signed in with an "@" that was never typed. Why that is not enough:
 * "its window is up" is not "it is choosing something". TCL's stock iQQi
 * keyboard (what a phone has until Dumb TT9 is installed and made default)
 * keeps a window up the whole time a box is focused and ignores OK, so every
 * OK was handed over and lost -- sign-in and 2FA "verify" could not be
 * pressed at all (test 4058W, 2026-10-08).
 *
 * So [handOver] gives the IME [IME_OK_GRACE_MS]; if by then the text is
 * unchanged (no symbol or candidate committed) and nobody called [cancel]
 * (the box's onValueChange and its Next / Done action do), the OK runs here.
 * Rejected: dropping the hand-over, which brings the "@" bug back; and
 * detecting the keyboard by package name, which fixes iQQi and leaves the
 * next keyboard that behaves the same way broken.
 */
private class ImeOkFallback(private val scope: kotlinx.coroutines.CoroutineScope) {
    private var job: kotlinx.coroutines.Job? = null

    fun handOver(currentValue: () -> String, onOk: () -> Unit) {
        val before = currentValue()
        cancel()
        job = scope.launch {
            delay(IME_OK_GRACE_MS)
            if (currentValue() == before) {
                android.util.Log.i("SmartTxtSignIn", "IME did nothing with OK in ${IME_OK_GRACE_MS}ms — taking it as OK")
                job = null
                onOk()
            }
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
    }
}

@Composable
private fun rememberImeOkFallback(): ImeOkFallback {
    val scope = rememberCoroutineScope()
    return remember(scope) { ImeOkFallback(scope) }
}

private fun androidx.compose.ui.input.key.KeyEvent.isOk(): Boolean =
    key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter

/**
 * Figma "text field" (1737:4138): label above a 27dp, 8dp-radius stroked box.
 *
 * Why OK is caught three ways. On device, pressing OK with a box focused did
 * nothing: an input method gets hardware keys *before* the Compose tree, and
 * with a text field focused it took DPAD_CENTER for itself, so the page's
 * onPreviewKeyEvent never saw it. So, in order of who gets the key first:
 *  1. onInterceptKeyBeforeSoftKeyboard — runs ahead of the IME, the only hook
 *     that can claim OK before it does;
 *  2. the IME action (Next / Done), for an IME that turns OK into an editor
 *     action instead of passing the key on;
 *  3. the page's onPreviewKeyEvent, for when nothing editable has focus.
 * All three call the same onOk, and only a fresh press (repeatCount 0) acts.
 *
 * Except while the IME has a window on screen (the T9 symbol / candidate
 * row): then OK is left alone for the IME to select with, and only the
 * editor action (2) can sign in. Without that rule (1) stole the OK that was
 * meant to pick "@" from the symbol row and signed in with half an address.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun SignInField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    focusRequester: FocusRequester,
    keyboardType: KeyboardType,
    imeAction: androidx.compose.ui.text.input.ImeAction,
    onImeAction: () -> Unit,
    hidden: Boolean,
    onOk: () -> Unit,
    /** See SignInPage: while the IME has a window up, OK is the IME's. */
    imeShowing: () -> Boolean,
    onDown: (() -> Unit)?,
    onUp: (() -> Unit)?,
    onRight: (() -> Unit)?,
    trailing: (@Composable () -> Unit)? = null,
    /** The box gained (true) or lost (false) focus. For the iPhone's prompt; see SignInPage. */
    onFocusedChange: (Boolean) -> Unit = {},
) {
    var focused by remember { mutableStateOf(false) }

    // An OK handed to the IME that it does nothing with still acts -- see
    // ImeOkFallback. Without it, a keyboard that keeps its window up (TCL's
    // stock iQQi, i.e. any phone without Dumb TT9) left sign-in unstartable.
    val currentValue by androidx.compose.runtime.rememberUpdatedState(value)
    val imeOkFallback = rememberImeOkFallback()

    // The cursor is kept here, not left to the String overload of
    // BasicTextField. That overload starts every new field with the cursor at
    // the front, and this form is a new field each time it comes back: after a
    // failed sign-in, "retry" puts the form back with the password still in
    // the box but the cursor before its first character. Right from the
    // password box goes to the eye, so the user couldn't move into the text at
    // all, and anything typed from the Dumb Down app (pasted at the cursor) went
    // in front of what was already there. So the cursor starts at the end of
    // what's in the box, and a change made from outside the field puts it at
    // the end again.
    var fieldState by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    val fieldValue = if (fieldState.text == value) fieldState
        else TextFieldValue(value, TextRange(value.length))
    val currentSelection by androidx.compose.runtime.rememberUpdatedState(fieldValue.selection)
    // Fixed box height (sp, so it tracks font scale), and the offset from the
    // box's top to the field's top that puts the middle of lowercase letters
    // on the box's centre line. Both from sp, so they scale together.
    val density = androidx.compose.ui.platform.LocalDensity.current
    val signInBoxHeight = with(density) { SIGN_IN_INPUT_LINE.toDp() }
    val signInTextTop = with(density) {
        maxOf(signInBoxHeight / 2 - (SignInInput.fontSize * SIGN_IN_X_MIDDLE_EM).toDp(), 0.dp)
    }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = SignInBody, modifier = Modifier.fillMaxWidth())
        androidx.compose.foundation.text.BasicTextField(
            value = fieldValue,
            onValueChange = { new ->
                fieldState = new
                // Only a change to the text is the caller's business; the
                // cursor moving (D-pad Left / Right) is the field's own.
                if (new.text != currentValue) { imeOkFallback.cancel(); onValueChange(new.text) }
            },
            singleLine = true,
            textStyle = SignInInput,
            cursorBrush = androidx.compose.ui.graphics.SolidColor(InkStrong),
            visualTransformation = if (hidden) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                onNext = { imeOkFallback.cancel(); onImeAction() },
                onDone = { imeOkFallback.cancel(); onImeAction() },
            ),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .onFocusEvent {
                    if (it.isFocused != focused) onFocusedChange(it.isFocused)
                    focused = it.isFocused
                }
                .onInterceptKeyBeforeSoftKeyboard { e ->
                    if (!e.isOk()) return@onInterceptKeyBeforeSoftKeyboard false
                    // The symbol row is up: OK must select the highlighted
                    // symbol, not sign in. Seen on device — picking "@" from
                    // the T9 symbols fired a sign-in with the "@" never typed.
                    if (imeShowing()) {
                        if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) {
                            android.util.Log.i("SmartTxtSignIn", "OK left to the IME (its window is showing)")
                            imeOkFallback.handOver({ currentValue }, onOk)
                        }
                        return@onInterceptKeyBeforeSoftKeyboard false
                    }
                    if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) onOk()
                    true
                }
                .onPreviewKeyEvent { e ->
                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when {
                        e.key == Key.DirectionDown && onDown != null -> { onDown(); true }
                        e.key == Key.DirectionUp && onUp != null -> { onUp(); true }
                        // Right: password → eye, but only from the end of the
                        // text. Before the end, Right moves the cursor (the field
                        // handles that itself), so the user can go back and forth
                        // through the password with Left / Right to fix it.
                        e.key == Key.DirectionRight && onRight != null &&
                            currentSelection.collapsed &&
                            currentSelection.end >= currentValue.length -> { onRight(); true }
                        else -> false
                    }
                },
            decorationBox = { inner ->
                androidx.compose.foundation.layout.Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        // A fixed height, not one measured from the text.
                        // Measured, the box changed height with what was in
                        // it: first empty vs. non-empty (fixed in
                        // SignInInput), then — still, on the 4058W — by a
                        // pixel or two when the first letter had a descender
                        // ("y", "p") versus none, because the laid-out line's
                        // bounds follow the glyphs actually present. A fixed
                        // box can't follow anything. SIGN_IN_INPUT_LINE is
                        // sized to hold the font's full ascent + descent with
                        // room to spare, so "y"/"p"/"g" fit without clipping
                        // (the text is placed by its top, not centred — see
                        // the inner Box below). It is in sp, so a larger
                        // system font scale grows the box with the text
                        // instead of clipping it.
                        .height(signInBoxHeight)
                        .border(
                            if (focused) 1.5.dp else 1.dp,
                            if (focused) SkyLooking else StrokeStrong,
                            androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                        )
                        // Horizontal only; the text's vertical place comes
                        // from signInTextTop below.
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // TopStart + a fixed top padding, not CenterStart: the
                    // field's height changes with descenders, and centring
                    // turned that into the word hopping (see SignInInput).
                    Box(
                        modifier = Modifier.weight(1f).fillMaxHeight().padding(top = signInTextTop),
                        contentAlignment = Alignment.TopStart,
                    ) { inner() }
                    if (trailing != null) {
                        Spacer(Modifier.width(4.dp))
                        trailing()
                    }
                }
            },
        )
    }
}

// ── Sign-in error page (Figma "onboarding - error state") ───────────────────

// Light-mode values of the Figma "feedback" component's danger tokens (the
// design context reports the dark-mode fallbacks; these are sampled from the
// light-mode frame): primary/background, danger fill / stroke / text.
private val ErrorPageBg = androidx.compose.ui.graphics.Color(0xFFFFFEF5)
private val DangerFill = androidx.compose.ui.graphics.Color(0xFFFAF3EB)
private val DangerStroke = androidx.compose.ui.graphics.Color(0xFFF2897E)
private val DangerText = androidx.compose.ui.graphics.Color(0xFF9E2D28)

/** dp2/body bold: Extra Bold 16 / 1.1. */
private val FeedbackTitle = androidx.compose.ui.text.TextStyle(
    fontFamily = DisplayExtraBold, fontWeight = FontWeight.ExtraBold,
    fontSize = 16.sp, lineHeight = 17.6.sp, color = DangerText,
)
/** dp2/body smaller: Medium 14 / 1.1. */
private val FeedbackBody = androidx.compose.ui.text.TextStyle(
    fontFamily = DisplayMedium, fontWeight = FontWeight.Medium,
    fontSize = 14.sp, lineHeight = 15.4.sp, color = InkStrong,
)

/**
 * Shown in place of the sign-in form when signing in fails (Figma "onboarding
 * - error state", node 2315:3183): the page in primary/background, the
 * "feedback" card centred on it — 12dp radius, danger fill with a 1dp danger
 * stroke, 12dp padding; the 18dp warning icon and "couldn't sign in" (dp2/body
 * bold, danger text) 4dp apart, then the message (dp2/body smaller) 8dp below
 * — and the navbar's centre key reading "retry".
 *
 * Why a page: the old inline error sat under the password box, and with the
 * title, body and both boxes above it a long message (several are four to six
 * lines) was cut off by the soft keys — and a D-pad user can't scroll to it.
 * Here the card has the whole screen and the page scrolls if a message is
 * ever taller than that.
 *
 * Figma's frame draws the card over the dimmed sign-in page (a full-screen
 * "cover"); here the page is simply the cover colour, which looks the same
 * and needs no second copy of the form underneath.
 *
 * Keys. OK (DPAD_CENTER) = retry, using the armed pattern: it fires on the
 * key-up of a press that went *down* on this page, so the OK that started the
 * sign-in — or one held across the failure — can't dismiss the error before
 * it's read. Back also retries. The centre soft key is display-only, as on
 * every screen. Left "report" sends the Smart Txt logs to support — the job
 * of the "Report error" button that used to sit under the inline error; not
 * in the Figma frame, but dropping it would remove the only way to send logs
 * from a failed sign-in.
 */
@Composable
private fun SignInErrorPage(message: String, onRetry: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(message) { com.offline.dpadmessenger.backend.core.analytics.Analytics.trackError(source = "smart_txt_sign_in", message = message) }
    val scope = rememberCoroutineScope()
    val pageFr = remember { FocusRequester() }
    var armed by remember { mutableStateOf(false) }
    var reporting by remember { mutableStateOf(false) }
    AutoFocus(pageFr)

    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(ErrorPageBg)
            .focusRequester(pageFr)
            .focusable()
            .onPreviewKeyEvent { e ->
                when {
                    e.key == Key.Back && e.type == KeyEventType.KeyUp -> { onRetry(); true }
                    e.key == Key.Back -> true
                    e.isOk() && e.type == KeyEventType.KeyDown -> {
                        if (e.nativeKeyEvent.repeatCount == 0) armed = true
                        true
                    }
                    e.isOk() && e.type == KeyEventType.KeyUp -> {
                        if (armed) { armed = false; onRetry() }
                        true
                    }
                    else -> false
                }
            }
    ) {
        // Centred in the page, as in Figma (the card's middle is the frame's
        // middle), but inside a scroll so an unusually long message can still
        // be read: the inner Box is at least the page's height, which is what
        // makes Center centre — a scroll alone measures with unbounded height.
        val pageHeight = maxHeight
        Box(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
        ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = pageHeight)
                .padding(horizontal = 12.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(DangerFill, androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                .border(1.dp, DangerStroke, androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            androidx.compose.foundation.layout.Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                androidx.compose.material3.Icon(
                    painter = androidx.compose.ui.res.painterResource(R.drawable.ic_feedback_warning),
                    contentDescription = null,
                    tint = DangerText,
                    modifier = Modifier.size(18.dp),
                )
                Text("couldn\u2019t sign in", style = FeedbackTitle, modifier = Modifier.weight(1f))
            }
            Text(message, style = FeedbackBody, modifier = Modifier.fillMaxWidth())
        }
        }
        }
    }

    com.offline.dpadmessenger.ui.navbar.SoftKeys(
        left = com.offline.dpadmessenger.ui.navbar.SoftKey(if (reporting) "sending\u2026" else "report") {
            if (!reporting) {
                reporting = true
                com.offline.dpadmessenger.backend.core.analytics.TrackedToast.makeText(context, "Reporting error to support...", android.widget.Toast.LENGTH_SHORT).show()
                scope.launch {
                    val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.offline.dpadmessenger.backend.smarttxt.SmartTxtLogExporter.export(context.applicationContext)
                    }
                    reporting = false
                    val msg = result.fold(
                        onSuccess = { ref -> "Report sent to support. Reference: $ref" },
                        onFailure = { e -> "Couldn't send report: ${e.message ?: "unknown error"}" },
                    )
                    com.offline.dpadmessenger.backend.core.analytics.TrackedToast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        },
        center = com.offline.dpadmessenger.ui.navbar.SoftKey("retry"),
    )
}

// ── Two-factor page (Figma "onboarding - 18") ───────────────────────────────

/**
 * Black plate's padding around the six code cells. 10dp, up from the pairing
 * component's (and Figma's) 8dp, for a little more black around the blue.
 * The cells are sized from what's left, so they shrink slightly to make room.
 */
private val PLATE_PADDING = 10.dp

/**
 * 2FA cells as a fraction of the full column width the plate could give them.
 * 0.85: on a ~320dp screen that is ~36 × 52dp instead of ~42 × 61dp (Figma's
 * cells are 30 × 43 in its 240dp frame). 38sp digits still fit with room.
 */
private const val CODE_CELL_SCALE = 0.85f

private val Cheltenham = FontFamily(Font(R.font.cheltenham_extra_condensed_bold, FontWeight.Bold))
private val PlateBlack = androidx.compose.ui.graphics.Color(0xFF0F0F0F)   // fixed/background
private val CellText = androidx.compose.ui.graphics.Color(0xFFFAFAF0)     // fixed/text-strong-on-dark-bg
private val Sunscreen = androidx.compose.ui.graphics.Color(0xFFFAF594)    // fixed/brand (sunscreen)

/** "verification code" label: dp2/body smaller (Medium 14/15.4), weak ink at 50%. */
private val CodeLabel = SignInBody.copy(fontSize = 14.sp, lineHeight = 15.4.sp)

/**
 * The 2FA code page.
 *
 * The six cells are the launcher's pairing-code component (4dp gaps, 10dp
 * padding — PLATE_PADDING — on a 12dp-radius black plate) in Figma's 30×43 proportions, but
 * scaled so the plate fills the full gutter-to-gutter width — Figma's 216dp
 * plate fills its 240dp frame the same way, and on the handset's wider screen
 * a fixed 216dp plate looked small. The cell waiting for the next digit gets
 * the 1dp sunscreen border.
 *
 * Under the cells is a real BasicTextField drawn through decorationBox, not a
 * key handler on a Box: digits can then come from the T9 keypad *or* from the
 * Dumb Down app over TypeSync, which types into the focused text field. OK
 * handling is the sign-in page's (intercept before the IME unless the IME has
 * a window up, plus the IME's Done action).
 *
 * Soft keys per Figma: left "resend" (cancels the pending request and logs in
 * again, so Apple sends a new code — the old "Resend" button only cleared the
 * boxes), centre "verify" (only once all six digits are in; until then the
 * centre is blank so it never promises a press that does nothing). The old
 * "Back" button is gone; hardware Back still returns to the sign-in form.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun TwoFactorPage(
    code: String,
    onCodeChange: (String) -> Unit,
    codeFr: FocusRequester,
    /** A new code is being requested — keys are ignored and the bar says so. */
    resending: Boolean,
    onVerify: () -> Unit,
    onResend: () -> Unit,
    onBack: () -> Unit,
) {
    val imeShowing = rememberImeShowing()
    val complete = code.length == 6
    val onOk: () -> Unit = { if (complete && !resending) onVerify() }
    // Same fallback as the sign-in boxes (ImeOkFallback): with a keyboard
    // that keeps its window up, "verify" was otherwise unreachable.
    val currentCode by androidx.compose.runtime.rememberUpdatedState(code)
    val imeOkFallback = rememberImeOkFallback()
    // Back is the flip's delete key: it clears the last digit, and only on an
    // empty box (and a fresh press, so holding it to clear can't overshoot)
    // does it leave the page. Caught before the keyboard as well as on the
    // page: Dumb TT9 takes Back as its own delete, which never reached this
    // box, so a wrong digit could not be fixed (4058W, 6 Nov). Same rule as
    // the setup page's OnboardingTwoFactorPage.
    val onBackKey: (androidx.compose.ui.input.key.KeyEvent) -> Boolean = { e ->
        if (e.key != Key.Back) false else {
            if (e.type == KeyEventType.KeyDown) {
                when (backKeyAction(code.length, e.nativeKeyEvent.repeatCount)) {
                    BackKeyAction.DELETE_DIGIT -> if (!resending) onCodeChange(code.dropLast(1))
                    BackKeyAction.LEAVE_PAGE -> onBack()
                    BackKeyAction.NOTHING -> Unit
                }
            }
            true
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PageWhite)
            .onPreviewKeyEvent { e ->
                if (e.key == Key.Back) return@onPreviewKeyEvent onBackKey(e)
                if (!e.isOk() || imeShowing()) return@onPreviewKeyEvent false
                if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) onOk()
                true
            }
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp),
    ) {
        Text("enter ur 2-factor code", style = SignInTitle, modifier = Modifier.padding(top = 20.dp))
        Text(
            "use the 6-digit verification code Apple sent to ur trusted devices.",
            style = SignInBody,
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
        )

        Spacer(Modifier.height(24.dp))

        // Label left-aligned on the 12dp gutter and the plate stretched to
        // fill the gutter-to-gutter width, as in Figma (whose 216dp plate
        // exactly fills its 240dp frame minus the gutters). An earlier version
        // kept Figma's fixed 216dp and centred label + plate as a pair, because
        // on the handset's wider screen a fixed plate pinned left sat visibly
        // off to one side — but that left the label floating mid-screen and
        // the code cells small. Filling the width keeps both edges on the
        // gutter like every other element on the page, and makes the cells
        // bigger (see the decorationBox below).
        Text(
            "verification code",
            style = CodeLabel,
            modifier = Modifier.fillMaxWidth().alpha(0.5f),
        )
        Spacer(Modifier.height(8.dp))

        androidx.compose.foundation.text.BasicTextField(
            value = code,
            onValueChange = { imeOkFallback.cancel(); if (!resending) onCodeChange(it) },
            singleLine = true,
            // Not disabled while resending: a disabled field drops focus, and
            // nothing would put it back when the new code request lands.
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.NumberPassword,
                imeAction = androidx.compose.ui.text.input.ImeAction.Done,
            ),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { imeOkFallback.cancel(); onOk() }),
            // The cells draw the digits; the field's own text is never shown.
            textStyle = SignInInput.copy(color = androidx.compose.ui.graphics.Color.Transparent),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(androidx.compose.ui.graphics.Color.Transparent),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(codeFr)
                .onInterceptKeyBeforeSoftKeyboard { e ->
                    if (e.key == Key.Back) return@onInterceptKeyBeforeSoftKeyboard onBackKey(e)
                    if (!e.isOk()) return@onInterceptKeyBeforeSoftKeyboard false
                    if (imeShowing()) {
                        if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) {
                            android.util.Log.i("SmartTxtSignIn", "2FA: OK left to the IME (its window is showing)")
                            imeOkFallback.handOver({ currentCode }, onOk)
                        }
                        return@onInterceptKeyBeforeSoftKeyboard false
                    }
                    if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) onOk()
                    true
                },
            decorationBox = { inner ->
                Box {
                    // Keep the real text node composed (it carries the input
                    // connection) but out of sight behind the plate.
                    Box(Modifier.size(1.dp).alpha(0f)) { inner() }
                    // Cells scale with the plate: the plate fills the full
                    // width, and each cell is CODE_CELL_SCALE of the width six
                    // equal columns would get (after the plate's padding and
                    // five 4dp gaps), in Figma's 30×43 proportions. The cells
                    // are then spread edge to edge across the plate, so the
                    // leftover width goes into the gaps. They used to take the
                    // full column width; on review they read a touch too big,
                    // and shrinking them inside a full-width plate keeps the
                    // plate's edges on the gutter like the label above it.
                    // The digits are a fixed 38sp (Figma: 28sp in a 43dp cell),
                    // asked for so the code reads at a known size.
                    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val cellW = (maxWidth - PLATE_PADDING * 2 - 20.dp) / 6 * CODE_CELL_SCALE
                    val cellH = cellW * (43f / 30f)
                    val digitSize = 38.sp
                    androidx.compose.foundation.layout.Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(PlateBlack, androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                            .padding(PLATE_PADDING),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        val cellShape = androidx.compose.foundation.shape.RoundedCornerShape(4.dp)
                        for (i in 0 until 6) {
                            val isCurrent = !resending && i == code.length
                            Box(
                                modifier = Modifier
                                    .size(width = cellW, height = cellH)
                                    .background(SkyLooking, cellShape)
                                    .then(
                                        if (isCurrent) Modifier.border(1.dp, Sunscreen, cellShape)
                                        else Modifier
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    code.getOrNull(i)?.toString() ?: "",
                                    style = androidx.compose.ui.text.TextStyle(
                                        fontFamily = Cheltenham,
                                        fontSize = digitSize,
                                        lineHeight = digitSize,
                                        color = CellText,
                                        textAlign = TextAlign.Center,
                                    ),
                                )
                            }
                        }
                    }
                    }
                }
            },
        )

        if (resending) {
            Text(
                "sending a new code\u2026",
                style = SignInError,
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            )
        }
        Spacer(Modifier.height(12.dp))
    }

    com.offline.dpadmessenger.ui.navbar.SoftKeys(
        left = if (resending) null else com.offline.dpadmessenger.ui.navbar.SoftKey("resend") { onResend() },
        center = when {
            resending -> com.offline.dpadmessenger.ui.navbar.SoftKey("sending\u2026")
            complete -> com.offline.dpadmessenger.ui.navbar.SoftKey("verify") { onOk() }
            else -> null
        },
    )
}

// ── Activating page (Figma "onboarding - 19") ───────────────────────────────

/** Gap kept between the lower bubble and the bottom of the page (the soft-key bar). */
private val BUBBLE_BOTTOM_MARGIN = 8.dp

/**
 * Shown while registration runs — after the 2FA code is accepted, or after a
 * security-key approval. White page, "activating smart txt...", and two copies
 * of the hand-drawn speech bubble: one at Figma's (-28, 73), one mirrored left
 * to right at (68, 172), both 200×167dp and both deliberately bleeding off the
 * screen edges — scaled to fit the space under the title (see the comment in
 * the body). Positioned absolutely (offset from the top-left, unbounded)
 * because the overlap and the bleed are the composition; a Column would pull
 * them back inside the screen.
 *
 * The bubble is ic_speech_bubble in drawable-nodpi, downscaled from Figma's
 * 1800×1500 export to 600×500 (3× the slot) — the full-size PNG would decode
 * to ~10MB on a phone with very little memory. The mirror is a graphicsLayer
 * scaleX = -1, which is what Figma's rotate(180) + scaleY(-1) amounts to.
 *
 * No soft keys (the bar is hidden) and no progress indicator in the design; the "..." in the title
 * is the only sign of work. Static on purpose until a motion spec exists.
 */
@Composable
private fun RegisteringPage() {
    Column(modifier = Modifier.fillMaxSize().background(PageWhite)) {
        Text(
            "activating smart txt...",
            style = SignInTitle,
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 20.dp),
        )
        // The bubbles get whatever space is left under the title, and are
        // scaled to fit it in *both* directions.
        //
        // Figma's composition, in its 240dp frame: bubble 1 at x −28 (bleeding
        // 28 off the left), bubble 2 mirrored with its right edge at 268
        // (bleeding 28 off the right), both 200×167, bubble 2 starting 99dp
        // below bubble 1 — 266dp tall overall. The first port drew that at
        // fixed dp, which on the handset's wider screen left a gap at the
        // right. The second scaled everything by screen width / 240, which
        // reached both edges but made the composition ~355dp tall, and on the
        // 4058W the bottom of bubble 2 was cut off by the soft-key bar.
        //
        // Now the scale is the smaller of "fill the width" and "fit the height
        // left under the title", and each bubble is anchored to its own edge
        // (x = −28k for the left one, width − 172k for the right one), so both
        // still bleed off their sides by Figma's proportion even when the
        // height is what limits the size. The 34sp title is laid out first,
        // so a two-line title or a large font setting just shrinks the bubbles.
        androidx.compose.foundation.layout.BoxWithConstraints(
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) {
            val k = minOf(
                maxWidth / 240.dp,
                (maxHeight - BUBBLE_BOTTOM_MARGIN) / 266.dp,
            ).coerceAtLeast(0f)
            SpeechBubble(x = (-28).dp * k, y = 0.dp, scale = k, mirrored = false)
            SpeechBubble(x = maxWidth - 172.dp * k, y = 99.dp * k, scale = k, mirrored = true)
        }
    }
    // No soft-key bar at all on this page: there is nothing to press while
    // registration runs, and the empty black strip only took screen space from
    // the bubbles. HideSoftKeys also claims the bar empty first, so the sign-in
    // page's "sign in" can't linger, and puts the bar back when this page goes.
    com.offline.dpadmessenger.ui.navbar.HideSoftKeys()
}

@Composable
private fun SpeechBubble(
    x: androidx.compose.ui.unit.Dp,
    y: androidx.compose.ui.unit.Dp,
    /** Multiplier on Figma's 200×167dp bubble; see RegisteringPage. */
    scale: Float,
    mirrored: Boolean,
) {
    androidx.compose.foundation.Image(
        painter = androidx.compose.ui.res.painterResource(R.drawable.ic_speech_bubble),
        contentDescription = null,
        contentScale = androidx.compose.ui.layout.ContentScale.Fit,
        modifier = Modifier
            .wrapContentSize(align = Alignment.TopStart, unbounded = true)
            .offset(x = x, y = y)
            .size(width = 200.dp * scale, height = 167.dp * scale)
            .then(
                if (mirrored) Modifier.graphicsLayer(scaleX = -1f) else Modifier
            ),
    )
}

/**
 * How long focus must stay put on the sign-in form before the iPhone hears
 * which box has it (SmartTxtFieldBridge). Moving between the boxes is a blur
 * then a focus a frame or two apart; 150 ms covers that on the 4058 without the
 * iPhone's prompt lagging noticeably behind the box.
 */
private const val FIELD_FOCUS_SETTLE_MS = 150L

/** Before moving to the password box after the phone's Apple ID (autoSignInAction). */
private const val ONBOARDING_FIELD_SETTLE_MS = 0L

/** Before signing in after the phone's password: lets a slow relay finish (autoSignInAction). */
private const val ONBOARDING_SIGN_IN_SETTLE_MS = 800L
