package com.offline.dpadmessenger.backend.signal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.ecc.ECKeyPair

/**
 * Registers this phone as the PRIMARY device of a Signal account — the flow for
 * a phone with no smartphone to link to (Dumbest plan).
 *
 * The counterpart of [SignalProvisioningClient], which links this phone as a
 * secondary. Steps, each of which the user can see on screen:
 *
 *  1. open a verification session for the phone number;
 *  2. solve a captcha if Signal asks for one (it nearly always does for a
 *     client that cannot receive Signal's push — see [VerificationSession]);
 *  3. have a code sent by SMS (or a voice call) and type it in;
 *  4. create the account with freshly generated keys;
 *  5. upload one-time pre-keys and write a profile with the user's name.
 *
 * Step 4 is the one-way door: the moment `POST /v1/registration` succeeds, any
 * Signal app already registered to that number is signed out, its linked
 * devices are dropped, and everyone the user talks to is shown a safety-number
 * change. Nothing before it changes anything on Signal's side. The launcher
 * gets the user's explicit OK before this class is ever constructed
 * (`StandaloneWarningActivity`); this class does not ask again.
 *
 * Not resumable across a process death by design: the session id and the
 * not-yet-registered keys live only in memory. A phone that dies between the
 * SMS and typing the code starts over, which costs a second SMS and nothing
 * else. Persisting half a registration would mean persisting identity keys for
 * an account that may never exist.
 *
 * Suspending and single-flight: the UI calls one method at a time and renders
 * [state]. No internal scope, so a test drives it step by step.
 */
class SignalRegistrationClient(
    private val api: SignalRegistrationApi,
    /** Where private pre-key halves are kept so the receive loop can decrypt. Null only in tests that do not care. */
    private val savePreKeys: PreKeySink? = null,
    private val generateKeys: () -> PrimaryKeyMaterial = { PrimaryKeyMaterial.generate() },
    /**
     * Called the instant Signal has created the account, before anything else
     * is attempted, and expected to PERSIST it. From that moment the user's old
     * phone is signed out; if this phone then lost the account — the user
     * pressing Back during "setting up", a crash in a later step — they would
     * have Signal nowhere. So the save is not left to the UI collecting a state
     * flow, and the follow-up work below it runs non-cancellably.
     */
    private val onAccountCreated: (SignalAccount) -> Unit = {},
) {
    /** The slice of [SignalProtocolPrefs] registration writes to — an interface so a JVM test needs no Context. */
    interface PreKeySink {
        fun putSignedPreKey(id: Int, bytes: ByteArray)
        fun putKyberPreKey(id: Int, bytes: ByteArray)
        fun putPreKey(id: Int, bytes: ByteArray)
    }

    private val _state = MutableStateFlow<SignalRegistrationState>(SignalRegistrationState.Idle)
    val state: StateFlow<SignalRegistrationState> = _state.asStateFlow()

    private var e164: String = ""
    private var name: String = ""
    private var sessionId: String? = null

    /**
     * Back to the start (the number screen). Safe at any point before
     * registration succeeds: an abandoned verification session changes nothing
     * on Signal's side and simply expires.
     */
    fun reset() {
        sessionId = null
        _state.value = SignalRegistrationState.Idle
    }

    /** Step 1. [number] must be E.164 (`+15551234567`); [profileName] is what other people will see. */
    suspend fun start(number: String, profileName: String) {
        e164 = number
        name = profileName
        sessionId = null
        _state.value = SignalRegistrationState.Working("connecting to signal")
        when (val r = api.createSession(number)) {
            is RegResult.Ok -> advance(r.value)
            is RegResult.Http -> _state.value = when (r.code) {
                422 -> SignalRegistrationState.Failed(FailReason.BAD_NUMBER, "signal didn't accept $number")
                429 -> rateLimited(r)
                else -> httpFailure("starting", r)
            }
            is RegResult.Failed -> _state.value = networkFailure()
        }
    }

    /** Step 2. [token] is everything after `signalcaptcha://` in the page's final redirect. */
    suspend fun submitCaptcha(token: String) {
        val id = sessionId ?: return
        _state.value = SignalRegistrationState.Working("checking")
        when (val r = api.submitCaptcha(id, token)) {
            is RegResult.Ok -> advance(r.value)
            is RegResult.Http -> when (r.code) {
                // Not accepted (expired, or solved for a different session):
                // the fix is another go at the puzzle, not an error screen.
                403 -> _state.value = SignalRegistrationState.NeedCaptcha(retry = true)
                429 -> _state.value = rateLimited(r)
                else -> _state.value = httpFailure("the puzzle", r)
            }
            is RegResult.Failed -> _state.value = networkFailure()
        }
    }

    /** Ask for the code again, by text or by a phone call. Only meaningful while waiting for a code. */
    suspend fun requestCode(transport: CodeTransport) {
        val id = sessionId ?: return
        val wasWaiting = _state.value as? SignalRegistrationState.WaitingForCode
        _state.value = SignalRegistrationState.Working(if (transport == CodeTransport.VOICE) "calling u" else "sending code")
        when (val r = api.requestCode(id, transport)) {
            is RegResult.Ok -> _state.value = SignalRegistrationState.WaitingForCode(e164, transport, wrongCode = false)
            is RegResult.Http -> {
                val session = r.session
                _state.value = when {
                    // 409: either already verified, or Signal wants a captcha first.
                    r.code == 409 && session != null -> return advance(session)
                    // Asked again too soon while a code is already on its way:
                    // that code is still good, so stay on the entry screen
                    // instead of throwing the session away on an error page.
                    r.code == 429 && wasWaiting != null -> wasWaiting.copy(wrongCode = false, tooSoon = true)
                    r.code == 429 -> rateLimited(r)
                    // 418: this transport is not possible for this number (no
                    // SMS to a landline, say). 440: Signal's SMS provider failed.
                    r.code == 418 || r.code == 440 -> SignalRegistrationState.Failed(
                        FailReason.CODE_NOT_SENT,
                        if (transport == CodeTransport.SMS) "signal couldn't text $e164. try a call instead." else "signal couldn't call $e164.",
                    )
                    else -> httpFailure("sending the code", r)
                }
            }
            is RegResult.Failed -> _state.value = networkFailure()
        }
    }

    /** Step 3 → 4 → 5. */
    suspend fun submitCode(code: String) {
        val id = sessionId ?: return
        val waiting = _state.value as? SignalRegistrationState.WaitingForCode
        val transport = waiting?.transport ?: CodeTransport.SMS
        _state.value = SignalRegistrationState.Working("checking code")
        when (val r = api.submitCode(id, code)) {
            is RegResult.Ok ->
                if (r.value.verified) register(id)
                else _state.value = SignalRegistrationState.WaitingForCode(e164, transport, wrongCode = true)
            is RegResult.Http -> {
                val session = r.session
                _state.value = when {
                    // 409 with verified=true: a retry of a code that had in fact landed.
                    r.code == 409 && session?.verified == true -> return register(id)
                    r.code == 400 -> SignalRegistrationState.WaitingForCode(e164, transport, wrongCode = true)
                    r.code == 429 -> rateLimited(r)
                    r.code == 404 -> SignalRegistrationState.Failed(FailReason.SESSION_EXPIRED, "that took too long. start again.")
                    else -> httpFailure("checking the code", r)
                }
            }
            is RegResult.Failed -> _state.value = networkFailure()
        }
    }

    private suspend fun register(id: String) {
        _state.value = SignalRegistrationState.Working("setting up signal")
        val keys = generateKeys()
        val account = when (val r = api.registerAccount(e164, keys.password, keys.registerBody(id))) {
            is RegResult.Ok -> keys.toAccount(r.value, e164)
            is RegResult.Http -> {
                _state.value = when (r.code) {
                    423 -> SignalRegistrationState.RegistrationLocked(
                        // Round up: "0 days" on day one would read as "go ahead".
                        daysRemaining = (((r.registrationLock?.timeRemaining ?: 0L) + DAY_MS - 1) / DAY_MS).toInt().coerceAtLeast(1),
                    )
                    401 -> SignalRegistrationState.Failed(FailReason.SESSION_EXPIRED, "that took too long. start again.")
                    429 -> rateLimited(r)
                    else -> httpFailure("creating the account", r)
                }
                return
            }
            is RegResult.Failed -> {
                // The one ambiguous failure in the flow: the request may have
                // reached Signal. Starting over is still right — a second
                // registration simply replaces the first.
                _state.value = networkFailure()
                return
            }
        }

        // The account exists from here on, and the old phone is signed out.
        // Persist first; then everything else is best effort and must not be
        // interruptible: a failure or a cancelled coroutine below leaves a
        // working account that is merely short of pre-keys or nameless (the
        // next launch repairs both — SignalPreKeyMaintainer, and the pending
        // profile name the caller keeps when profileWritten is false). None of
        // it may turn a successful registration into a "didn't work" screen
        // that invites the user to register a second time.
        onAccountCreated(account)
        val (preKeysUploaded, profileWritten) = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            val login = "${account.aci}.${account.deviceId}"
            val oneTime = newOneTimePreKeys(ONE_TIME_BATCH)
            // runCatching: the store is Keystore-backed and can throw.
            val stored = runCatching {
                savePreKeys?.apply {
                    putSignedPreKey(keys.aciSignedPreKey.id, keys.aciSignedPreKey.serialize())
                    putSignedPreKey(keys.pniSignedPreKey.id, keys.pniSignedPreKey.serialize())
                    putKyberPreKey(keys.aciKyberPreKey.id, keys.aciKyberPreKey.serialize())
                    putKyberPreKey(keys.pniKyberPreKey.id, keys.pniKyberPreKey.serialize())
                }
                savePreKeys?.let { sink -> oneTime.forEach { sink.putPreKey(it.id, it.serialize()) } }
            }.isSuccess
            // Never upload one-time keys whose private halves were not stored.
            val uploaded = stored &&
                api.uploadOneTimePreKeys(login, account.password, "aci", oneTime.map { it.json() }) is RegResult.Ok
            val profile = name.isNotBlank() && runCatching {
                api.setProfile(login, account.password, SignalPrimary.profileWrite(account.aci, keys.profileKey, name.trim())) is RegResult.Ok
            }.getOrDefault(false)
            uploaded to profile
        }

        _state.value = SignalRegistrationState.Registered(account, preKeysUploaded = preKeysUploaded, profileWritten = profileWritten)
    }

    /** Decide the next screen from what the server says the session still needs. */
    private suspend fun advance(session: VerificationSession) {
        sessionId = session.id
        when {
            // Already proven (a retry after the code was accepted): there is no
            // code to wait for, so go straight on rather than show an entry
            // field for a text that will never come.
            session.verified -> register(session.id)
            session.allowedToRequestCode -> requestCode(CodeTransport.SMS)
            "captcha" in session.requestedInformation -> _state.value = SignalRegistrationState.NeedCaptcha(retry = false)
            // Only a push challenge left, which this client can never answer.
            else -> _state.value = SignalRegistrationState.Failed(
                FailReason.UNSUPPORTED_CHALLENGE,
                "signal asked for a check this phone can't do. try again later.",
            )
        }
    }

    private fun rateLimited(r: RegResult.Http): SignalRegistrationState {
        val minutes = ((r.retryAfterSeconds ?: 0L) + 59) / 60
        return SignalRegistrationState.Failed(
            FailReason.RATE_LIMITED,
            if (minutes > 0) "too many tries. wait $minutes min." else "too many tries. wait a bit.",
        )
    }

    private fun httpFailure(doing: String, r: RegResult.Http) =
        SignalRegistrationState.Failed(FailReason.SERVER, "signal said no while $doing (${r.code}).")

    private fun networkFailure() =
        SignalRegistrationState.Failed(FailReason.NETWORK, "couldn't reach signal. check ur connection.")

    companion object {
        private const val DAY_MS = 24L * 60 * 60 * 1000

        /** Signal-Android's `PreKeyUtil.BATCH_SIZE`. */
        const val ONE_TIME_BATCH = 100

        /**
         * A batch of one-time EC pre-keys with consecutive ids from a random
         * start, wrapped to Signal's 24-bit id space (ids are Medium ints
         * upstream; 0 is not a valid id).
         */
        fun newOneTimePreKeys(count: Int, startId: Int = 1 + java.security.SecureRandom().nextInt(0xFFFFFE)): List<PreKeyRecord> =
            (0 until count).map { offset ->
                val id = ((startId - 1 + offset) % 0xFFFFFE) + 1
                PreKeyRecord(id, ECKeyPair.generate())
            }
    }
}

enum class FailReason { BAD_NUMBER, RATE_LIMITED, NETWORK, SERVER, SESSION_EXPIRED, CODE_NOT_SENT, UNSUPPORTED_CHALLENGE }

/** What the registration screen should be showing. */
sealed class SignalRegistrationState {
    data object Idle : SignalRegistrationState()

    /** A request is in flight; [what] is the line under the spinner. */
    data class Working(val what: String) : SignalRegistrationState()

    /** Show the captcha page. [retry] = the last token was not accepted. */
    data class NeedCaptcha(val retry: Boolean) : SignalRegistrationState()

    /**
     * A code is on its way to [e164]; show the entry field. [tooSoon]: the
     * user asked for another code before Signal allows one — the first is
     * still valid.
     */
    data class WaitingForCode(
        val e164: String,
        val transport: CodeTransport,
        val wrongCode: Boolean,
        val tooSoon: Boolean = false,
    ) : SignalRegistrationState()

    /**
     * The number's previous Signal account had a PIN registration lock. This
     * client cannot enter a Signal PIN (that needs Signal's secure-value
     * recovery service, not implemented here), so the two ways forward are the
     * ones the screen offers: turn the lock off on the old phone, or wait it
     * out — it lapses once the old phone has been offline for a week.
     */
    data class RegistrationLocked(val daysRemaining: Int) : SignalRegistrationState()

    /**
     * Done; [account] must be saved by the caller. The two flags say which of
     * the follow-up calls landed — both are repaired later if false, and
     * neither means registration failed.
     */
    data class Registered(val account: SignalAccount, val preKeysUploaded: Boolean, val profileWritten: Boolean) : SignalRegistrationState()

    data class Failed(val reason: FailReason, val message: String) : SignalRegistrationState()
}
