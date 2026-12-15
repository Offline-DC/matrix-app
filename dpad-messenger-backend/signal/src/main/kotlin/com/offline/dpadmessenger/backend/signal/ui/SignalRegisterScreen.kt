package com.offline.dpadmessenger.backend.signal.ui

import android.annotation.SuppressLint
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.offline.dpadmessenger.backend.signal.CodeTransport
import com.offline.dpadmessenger.backend.signal.SignalAccount
import com.offline.dpadmessenger.backend.signal.SignalAccountStore
import com.offline.dpadmessenger.backend.signal.SignalPendingProfile
import androidx.activity.compose.BackHandler
import kotlinx.coroutines.delay
import com.offline.dpadmessenger.backend.signal.SignalConfig
import com.offline.dpadmessenger.backend.signal.SignalProtocolPrefs
import com.offline.dpadmessenger.backend.signal.SignalRegistrationApi
import com.offline.dpadmessenger.backend.signal.SignalRegistrationClient
import com.offline.dpadmessenger.backend.signal.SignalRegistrationState
import com.offline.dpadmessenger.backend.signal.SignalTrust
import com.offline.dpadmessenger.ui.navbar.SoftKey
import com.offline.dpadmessenger.ui.navbar.SoftKeys
import kotlinx.coroutines.launch

/**
 * Sets this phone up as the user's PRIMARY Signal device: number and name, the
 * captcha, the texted code, done. Shown by [SignalApp] in place of the QR link
 * screen when the host says the phone is standalone ([SignalConfig.standalone]).
 *
 * It is a thin renderer over [SignalRegistrationClient.state] — every decision
 * about what comes next is made there, where it is unit-tested. What lives here
 * is only what cannot be decided without a screen: the two text fields' contents
 * and which button has focus.
 *
 * The user has already been told what registering does and agreed to it, on the
 * launcher's warning page, before this is reachable. That is why the first
 * screen here goes straight to "send code" without repeating the consequences.
 *
 * Copy is lowercase and short on purpose: it shares a 240-pixel-wide screen
 * with a text field and the T9 candidate strip.
 */
@Composable
fun SignalRegisterFlow(
    /** The SIM's number if the host knows it, any format. Prefilled, still editable. */
    knownNumber: String?,
    onRegistered: (SignalAccount) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client = remember {
        val prefs = SignalProtocolPrefs(context.applicationContext)
        SignalRegistrationClient(
            api = SignalRegistrationApi(SignalTrust.buildOkHttp(context.applicationContext)),
            savePreKeys = object : SignalRegistrationClient.PreKeySink {
                override fun putSignedPreKey(id: Int, bytes: ByteArray) = prefs.putSignedPreKey(id, bytes)
                override fun putKyberPreKey(id: Int, bytes: ByteArray) = prefs.putKyberPreKey(id, bytes)
                override fun putPreKey(id: Int, bytes: ByteArray) = prefs.putPreKey(id, bytes)
            },
            // Saved the moment the account exists — see onAccountCreated.
            onAccountCreated = { SignalAccountStore(context.applicationContext).save(it) },
        )
    }
    val state by client.state.collectAsState()

    // One line per screen change, under a tag of its own, so a failed setup can
    // be read off `adb logcat -s SignalReg SignalCaptcha`. Never the state's
    // toString(): Registered carries the account password.
    LaunchedEffect(state) { android.util.Log.i(REG_TAG, "state: ${describeForLog(state)}") }

    var number by rememberSaveable { mutableStateOf(knownNumber.orEmpty()) }
    var name by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }

    // The screen sleeps at ~30s on these phones and a verification session does
    // not wait for it; same reasoning as the link screen.
    val view = LocalView.current
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    when (val s = state) {
        SignalRegistrationState.Idle -> NumberStep(
            number = number,
            name = name,
            onNumber = { number = it },
            onName = { name = it },
            onSend = { e164 -> scope.launch { client.start(e164, name) } },
            modifier = modifier,
        )

        is SignalRegistrationState.Working -> Centered(modifier) {
            // Back must not close the screen mid-request — least of all during
            // "setting up", when the account is being created.
            BackHandler { }
            CircularProgressIndicator(color = SetupInkStrong)
            Spacer(Modifier.height(12.dp))
            Body(s.what + "…")
        }

        is SignalRegistrationState.NeedCaptcha -> CaptchaStep(
            retry = s.retry,
            onToken = { token ->
                android.util.Log.i(CAPTCHA_TAG, "token captured (${token.length} chars) -> sending to signal")
                scope.launch { client.submitCaptcha(token) }
            },
            onBack = { client.reset() },
            modifier = modifier,
        )

        is SignalRegistrationState.WaitingForCode -> CodeStep(
            state = s,
            code = code,
            onCode = { code = it },
            onSubmit = { scope.launch { client.submitCode(code.trim()) } },
            onCallMe = { scope.launch { client.requestCode(CodeTransport.VOICE) } },
            // Back from the code screen goes to the number screen, not out of
            // Signal: the T9 delete key is also Back once the field is empty.
            onBack = { code = ""; client.reset() },
            modifier = modifier,
        )

        is SignalRegistrationState.RegistrationLocked -> Centered(modifier) {
            Title("signal is locked")
            Spacer(Modifier.height(8.dp))
            Body(
                "ur old phone put a PIN lock on this number.\n\n" +
                    "on the old phone: signal → settings → account → turn off registration lock.\n\n" +
                    "no old phone? keep signal closed on it and try again in ${s.daysRemaining} " +
                    if (s.daysRemaining == 1) "day." else "days.",
            )
        }

        is SignalRegistrationState.Failed -> {
            val retryFocus = remember { FocusRequester() }
            AutoFocus(retryFocus)
            Centered(modifier) {
                Title("didn't work")
                Spacer(Modifier.height(8.dp))
                Body(s.message)
                Spacer(Modifier.height(16.dp))
                // Back to the number screen, not a blind re-send: half the
                // reasons for landing here are a mistyped number.
                SetupButton(
                    text = "try again",
                    onClick = { code = ""; client.reset() },
                    focusRequester = retryFocus,
                    onDown = null,
                    onUp = null,
                )
            }
        }

        is SignalRegistrationState.Registered -> {
            LaunchedEffect(s.account.aci) {
                // A profile write that did not land is retried on later
                // launches (SignalRepository) — keep the name for it.
                if (!s.profileWritten) SignalPendingProfile.set(context.applicationContext, name)
                onRegistered(s.account)
            }
            Centered(modifier) {
                CircularProgressIndicator(color = SetupInkStrong)
                Spacer(Modifier.height(12.dp))
                Body("ur on signal. opening…")
            }
        }
    }
}

/** What is wrong with the number page as typed, or null when it can be sent. */
internal enum class NumberProblem { NAME, NUMBER }

/**
 * The first thing on the number page that stops "send code", top to bottom, or
 * null. A plain function so the test can hold the order: the name is asked
 * for first because it is the first box, and focus goes to whichever is named.
 */
internal fun numberProblem(name: String, number: String): NumberProblem? = when {
    name.isBlank() -> NumberProblem.NAME
    normalizeE164(number) == null -> NumberProblem.NUMBER
    else -> null
}

/**
 * Name, number, "send code" — Smart Txt's sign-in page with a button under it.
 *
 * D-pad order is name → number → send code, each hop explicit (see
 * [SetupField]). OK in a box moves on the same way, so a person who only ever
 * presses OK still gets through. The centre soft key always says what OK does.
 */
@Composable
private fun NumberStep(
    number: String,
    name: String,
    onNumber: (String) -> Unit,
    onName: (String) -> Unit,
    onSend: (String) -> Unit,
    modifier: Modifier,
) {
    val nameFr = remember { FocusRequester() }
    val numberFr = remember { FocusRequester() }
    val sendFr = remember { FocusRequester() }
    // Shown only after "send code" was pressed with something missing: a
    // complaint about an empty box before anyone has typed in it is noise.
    var problem by remember { mutableStateOf<NumberProblem?>(null) }
    fun go(fr: FocusRequester) { runCatching { fr.requestFocus() } }
    val trySend = {
        problem = numberProblem(name, number)
        when (problem) {
            NumberProblem.NAME -> go(nameFr)
            NumberProblem.NUMBER -> go(numberFr)
            null -> normalizeE164(number)?.let(onSend)
        }
        Unit
    }
    AutoFocus(nameFr)
    Column(
        modifier = modifier.fillMaxSize().background(SetupPageWhite)
            .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp),
    ) {
        Text("set up signal", style = SetupTitleStyle, modifier = Modifier.padding(top = 20.dp))
        Text(
            "signal will text a code to this phone.",
            style = SetupBodyStyle,
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
        )
        Spacer(Modifier.height(20.dp))
        SetupField(
            label = "ur name",
            value = name,
            onValueChange = { onName(it.take(26)); if (problem == NumberProblem.NAME) problem = null },
            focusRequester = nameFr,
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Next,
            onOk = { go(numberFr) },
            onDown = { go(numberFr) },
            onUp = null,
        )
        Spacer(Modifier.height(8.dp))
        SetupField(
            label = "this phone's number",
            value = number,
            onValueChange = { onNumber(it); if (problem == NumberProblem.NUMBER) problem = null },
            focusRequester = numberFr,
            keyboardType = KeyboardType.Phone,
            imeAction = ImeAction.Done,
            onOk = { go(sendFr) },
            onDown = { go(sendFr) },
            onUp = { go(nameFr) },
        )
        problem?.let {
            Text(
                when (it) {
                    NumberProblem.NAME -> "type ur name first."
                    NumberProblem.NUMBER -> "that number doesn't look right. type all 10 digits."
                },
                style = SetupErrorStyle,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
        }
        Spacer(Modifier.height(16.dp))
        SetupButton(
            text = "send code",
            onClick = trySend,
            focusRequester = sendFr,
            onDown = null,
            onUp = { go(numberFr) },
            dimmed = numberProblem(name, number) != null,
        )
        Spacer(Modifier.height(12.dp))
    }
    SoftKeys(center = SoftKey("send code") { trySend() })
}

/**
 * The texted code. D-pad order: code → done → "no text? call me".
 */
@Composable
private fun CodeStep(
    state: SignalRegistrationState.WaitingForCode,
    code: String,
    onCode: (String) -> Unit,
    onSubmit: () -> Unit,
    onCallMe: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier,
) {
    BackHandler { onBack() }
    val codeFr = remember { FocusRequester() }
    val doneFr = remember { FocusRequester() }
    val callFr = remember { FocusRequester() }
    var short by remember { mutableStateOf(false) }
    var onCall by remember { mutableStateOf(false) }
    fun go(fr: FocusRequester) { runCatching { fr.requestFocus() } }
    val tryDone = {
        if (code.length == 6) { short = false; onSubmit() } else { short = true; go(codeFr) }
    }
    AutoFocus(codeFr)
    Column(
        modifier = modifier.fillMaxSize().background(SetupPageWhite)
            .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp),
    ) {
        Text("enter the code", style = SetupTitleStyle, modifier = Modifier.padding(top = 20.dp))
        Text(
            when {
                state.wrongCode -> "that code didn't match. check the text and try again."
                state.tooSoon -> "too soon for another one. the code already sent to ${state.e164} still works."
                state.transport == CodeTransport.VOICE -> "signal is calling ${state.e164} with a code."
                else -> "signal texted a code to ${state.e164}."
            },
            style = if (state.wrongCode) SetupErrorStyle else SetupBodyStyle,
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
        )
        Spacer(Modifier.height(20.dp))
        SetupField(
            label = "6 digits",
            value = code,
            onValueChange = { v -> onCode(v.filter(Char::isDigit).take(6)); short = false },
            focusRequester = codeFr,
            keyboardType = KeyboardType.Number,
            imeAction = ImeAction.Done,
            // OK with all six typed is "done"; before that it just moves to
            // the button, where pressing says what is missing.
            onOk = { if (code.length == 6) tryDone() else go(doneFr) },
            onDown = { go(doneFr) },
            onUp = null,
        )
        if (short) {
            Text("the code is 6 digits.", style = SetupErrorStyle, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        }
        Spacer(Modifier.height(16.dp))
        SetupButton(
            text = "done",
            onClick = tryDone,
            focusRequester = doneFr,
            onDown = { go(callFr) },
            onUp = { go(codeFr) },
            dimmed = code.length != 6,
        )
        Spacer(Modifier.height(8.dp))
        SetupButton(
            text = "no text? call me",
            onClick = onCallMe,
            focusRequester = callFr,
            onDown = null,
            onUp = { go(doneFr) },
            onFocusedChange = { onCall = it },
        )
        Spacer(Modifier.height(12.dp))
    }
    SoftKeys(
        left = SoftKey("back") { onBack() },
        center = if (onCall) SoftKey("call me") { onCallMe() } else SoftKey("done") { tryDone() },
    )
}

/**
 * Signal's captcha page in a WebView.
 *
 * The page is hCaptcha behind `signalcaptchas.org`; when it is satisfied it
 * navigates to `signalcaptcha://<token>`, which is not a real page — the app is
 * meant to catch that navigation and keep the token ([captchaTokenFrom]). Same
 * mechanism as Signal-Android's `CaptchaFragment`.
 *
 * A WebView and not the phone's browser because Chromium is disabled on these
 * phones, and because a browser would have nowhere to send `signalcaptcha://`.
 * The puzzle needs a pointer, which a D-pad is not: [SignalConfig.onCaptchaShown]
 * lets the host turn its mouse cursor on while this is up and off after.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun CaptchaStep(retry: Boolean, onToken: (String) -> Unit, onBack: () -> Unit, modifier: Modifier) {
    BackHandler { onBack() }
    DisposableEffect(Unit) {
        SignalConfig.onCaptchaShown?.invoke(true)
        onDispose { SignalConfig.onCaptchaShown?.invoke(false) }
    }
    // Re-assert the pointer while the puzzle is up. The host switches its
    // cursor off whenever one of its own (non-cursor) screens comes to the
    // front, and that includes this very screen coming back after the display
    // slept or a call ended — after which the puzzle would be unusable with no
    // sign of why. The host's "on" is idempotent, so asking again is free.
    LaunchedEffect(Unit) {
        while (true) {
            delay(2_000)
            SignalConfig.onCaptchaShown?.invoke(true)
        }
    }
    // Bumped when the WebView's renderer process dies, to build a fresh WebView.
    var generation by remember { mutableStateOf(0) }
    Column(modifier = modifier.fillMaxSize()) {
        // No instruction line above the puzzle on the first try: every pixel of
        // a 240x320 screen is needed for it, and the page says what to do.
        if (retry) {
            Text(
                text = "that didn't take. do the puzzle again.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
        androidx.compose.runtime.key(generation) {
            AndroidView(
                modifier = Modifier.fillMaxWidth().weight(1f),
                factory = { ctx ->
                    WebView(ctx).apply {
                        android.util.Log.i(CAPTCHA_TAG, "opening $CAPTCHA_URL (webview: ${settings.userAgentString})")
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        // Measured against the live page at this panel's width: the
                        // checkbox widget is 302 px wide and the puzzle it opens is
                        // 320 x 400, on a 240 px screen. 75% makes 320 px fit across.
                        setInitialScale(CAPTCHA_SCALE_PERCENT)
                        settings.builtInZoomControls = true
                        settings.displayZoomControls = false
                        // The page's own console and errors, in logcat. Without
                        // this a puzzle that fails inside the page fails silently.
                        webChromeClient = object : android.webkit.WebChromeClient() {
                            override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                                android.util.Log.i(CAPTCHA_TAG, "console ${m.messageLevel()}: ${m.message()} (${m.sourceId()}:${m.lineNumber()})")
                                return true
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                val url = request.url.toString()
                                val token = captchaTokenFrom(url)
                                if (token == null) {
                                    android.util.Log.i(CAPTCHA_TAG, "navigating: ${url.take(120)}")
                                    return false
                                }
                                onToken(token)
                                return true
                            }

                            override fun onPageFinished(view: WebView, url: String) {
                                android.util.Log.i(CAPTCHA_TAG, "page finished: ${url.take(120)}")
                                // Signal's page centres the widget in a box exactly
                                // one screen tall. On a screen this short, whatever
                                // does not fit ends up ABOVE the top edge, where no
                                // amount of scrolling reaches it. Pin it to the top
                                // and make the page tall enough to scroll the whole
                                // puzzle into view.
                                view.evaluateJavascript(CAPTCHA_LAYOUT_FIX, null)
                            }

                            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                                android.util.Log.w(CAPTCHA_TAG, "load error ${error.errorCode} ${error.description} for ${request.url.toString().take(120)}")
                            }

                            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: android.webkit.WebResourceResponse) {
                                android.util.Log.w(CAPTCHA_TAG, "http ${response.statusCode} for ${request.url.toString().take(120)}")
                            }

                            // The renderer is a separate process and Android Go
                            // kills it under memory pressure (seen on the first
                            // bench run). Returning true keeps the launcher alive;
                            // the dead WebView is replaced with a new one.
                            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                                android.util.Log.w(CAPTCHA_TAG, "renderer gone (crashed=${detail.didCrash()}) -> reloading the puzzle")
                                generation++
                                return true
                            }
                        }
                        loadUrl(CAPTCHA_URL)
                    }
                },
                // Without this the WebView outlives the screen and keeps hCaptcha's
                // scripts running behind the code-entry page.
                onRelease = { runCatching { it.stopLoading(); it.destroy() } },
            )
        }
        SoftKeys(right = SoftKey("back") { onBack() })
    }
}

internal const val REG_TAG = "SignalReg"
internal const val CAPTCHA_TAG = "SignalCaptcha"

/**
 * Top-align Signal's captcha page and let it scroll. Injected after load; the
 * page is theirs, so this only adds a style element and can be dropped the day
 * the page handles short screens itself.
 */
private const val CAPTCHA_LAYOUT_FIX = """
(function () {
  var s = document.createElement('style');
  s.textContent = 'html,body{height:auto!important;min-height:640px!important}' +
    '#container{height:auto!important;justify-content:flex-start!important;align-items:flex-start!important;padding-top:4px!important}';
  document.head.appendChild(s);
  window.scrollTo(0, 0);
})();
"""

/** What a state may say in logcat: no password, no full phone number, no code. */
internal fun describeForLog(state: SignalRegistrationState): String = when (state) {
    is SignalRegistrationState.Registered ->
        "Registered(preKeysUploaded=${state.preKeysUploaded}, profileWritten=${state.profileWritten})"
    is SignalRegistrationState.WaitingForCode ->
        "WaitingForCode(number=…${state.e164.takeLast(4)}, transport=${state.transport}, wrongCode=${state.wrongCode}, tooSoon=${state.tooSoon})"
    is SignalRegistrationState.Failed -> "Failed(${state.reason}: ${state.message})"
    else -> state.toString()
}

/** Signal-Android's `BuildConfig.SIGNAL_CAPTCHA_URL` for production registration. */
internal const val CAPTCHA_URL = "https://signalcaptchas.org/registration/generate.html"
private const val CAPTCHA_SCHEME = "signalcaptcha://"
private const val CAPTCHA_SCALE_PERCENT = 75

/** The token in a `signalcaptcha://…` navigation, or null for any ordinary URL (which the WebView should just load). */
internal fun captchaTokenFrom(url: String): String? =
    if (url.startsWith(CAPTCHA_SCHEME)) url.substring(CAPTCHA_SCHEME.length).takeIf { it.isNotBlank() } else null

/**
 * Turn what a person types into E.164, or null if it cannot be one.
 *
 * Deliberately small and US-shaped: the phones only work on US lines (Gigs /
 * T-Mobile), so a bare 10-digit number is a US number and gets `+1`. A number
 * typed with a leading `+` is taken as already international and only stripped
 * of punctuation. This is a convenience so the common case needs no `+` on a
 * T9 keypad — Signal's server is still the judge of whether the number is real
 * (it answers 422, shown as "signal didn't accept …").
 */
internal fun normalizeE164(input: String): String? {
    val trimmed = input.trim()
    val digits = trimmed.filter(Char::isDigit)
    return when {
        trimmed.startsWith("+") -> if (digits.length in 8..15) "+$digits" else null
        digits.length == 10 -> "+1$digits"
        digits.length == 11 && digits.startsWith("1") -> "+$digits"
        else -> null
    }
}

@Composable
private fun Centered(modifier: Modifier, content: @Composable () -> Unit) {
    Box(modifier = modifier.fillMaxSize().background(SetupPageWhite), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 16.dp),
        ) { content() }
    }
}

@Composable
private fun Title(text: String) = Text(text = text, style = SetupTitleStyle.copy(fontSize = 28.sp, lineHeight = 28.sp), textAlign = TextAlign.Center)

@Composable
private fun Body(text: String, align: TextAlign = TextAlign.Center) =
    Text(text = text, style = SetupBodyStyle, textAlign = align)
