package com.offline.dpadmessenger.backend.smarttxt

import android.util.Base64
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.offline.dpadmessenger.backend.smarttxt.absinthe.AbsintheStub
import com.offline.dpadmessenger.backend.smarttxt.absinthe.AbsintheUnavailableException
import com.offline.dpadmessenger.backend.smarttxt.relay.RelayException
import com.offline.dpadmessenger.backend.smarttxt.relay.ValidationDataRelay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Kotlin surface over rustpush — the analogue of `ConduitBinaryLoader`
 * (SMARTTXT_NATIVE_BACKEND_PLAN.md §3/§4).
 *
 * Two modes, chosen automatically by [RustPushNative.loaded]:
 *  - **Native (Phase B done):** `libsmarttxt_ffi.so` is bundled, so registration
 *    and send go through [RustPushNative]'s JNI methods into the real rustpush.
 *    Validation data is still fetched from the [relay] and handed to
 *    `nativeRegister` (open-absinthe is closed, §2.5/§2.6).
 *  - **Stub (no `.so` yet):** runs the four-call sequence (§2.2) in shape with
 *    synthesized tokens + relay validation, so the account store, renewal, and
 *    setup UI all exercise real code paths.
 *
 * Either way it exposes an [inbound] event stream the native transport observes.
 */
class RustPushBridge(
    private val relay: ValidationDataRelay,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _inbound = MutableSharedFlow<BridgeEvent>(replay = 0, extraBufferCapacity = 64)
    val inbound: SharedFlow<BridgeEvent> = _inbound.asSharedFlow()

    @Volatile private var apnsConnected = false

    /**
     * The native calls [registerWithLogin] makes, behind one seam so a JVM test can drive
     * the real sign-in function — its cancel handling included — without the `.so`
     * (Offline-DC/matrix-app#27). Production always uses [NativeSignIn].
     */
    internal interface SignInNative {
        val available: Boolean
        fun isConnected(): Boolean
        fun logout()
        fun connectApns(): Boolean
        fun authenticate(appleId: String, password: String): String
        fun submitFsa(
            challenge: String, clientData: String, signatureData: String, authenticatorData: String,
            credentialId: String, userHandle: String, rpId: String,
        ): String
        fun submit2fa(code: String): String
        fun register(appleId: String): String
    }

    private inner class NativeSignIn : SignInNative {
        override val available: Boolean get() = NATIVE_AVAILABLE
        override fun isConnected() = RustPushNative.nativeIsConnected()
        override fun logout() = RustPushNative.runCatchingNativeLogout()
        override fun connectApns() = this@RustPushBridge.connectApns()
        override fun authenticate(appleId: String, password: String) =
            RustPushNative.nativeAuthenticate(appleId, password)
        override fun submitFsa(
            challenge: String, clientData: String, signatureData: String, authenticatorData: String,
            credentialId: String, userHandle: String, rpId: String,
        ) = RustPushNative.nativeSubmitFsa(
            challenge, clientData, signatureData, authenticatorData, credentialId, userHandle, rpId,
        )
        override fun submit2fa(code: String) = RustPushNative.nativeSubmit2fa(code)
        override fun register(appleId: String) = RustPushNative.nativeRegister(appleId)
    }

    @VisibleForTesting
    internal var signInNative: SignInNative = NativeSignIn()

    // ---- lifecycle ----------------------------------------------------------

    /**
     * **THE ONLY CALLER OF [RustPushNative.nativeConnect] IN THE CODEBASE.** Keep it
     * that way — `grep -rn nativeConnect --include=*.kt` must return exactly one hit
     * outside [RustPushNative]'s own declaration.
     *
     * Opening a SECOND APNs connection on one push token makes Apple evict both, which
     * is the `early eof` → `Send timed out, forcing reload!` storm that left handsets
     * unable to send or receive until a restart. The native side has its own lock, but
     * a lock is a property of the *implementation*; a single call site is a property of
     * the *shape*, and it is the shape OpenBubbles gets for free by only ever calling
     * `setup_push` from `SharedPushState::restore`.
     *
     * Smart Txt cannot literally have one caller — it has a boot retry ladder, a
     * network-recovery callback and a launch health check that OpenBubbles has no
     * equivalent of, each of which exists for a field failure. What it can have is one
     * *funnel*: those callers ask for a connection, they do not perform one.
     *
     * [rebuild] is for the failure a plain retry cannot fix — socket up, `IMClient`
     * never built. `nativeConnect` short-circuits on `connected && connection.is_some()`
     * and returns true without rebuilding, so the connection has to be dropped first to
     * force the full path. Dropping and reconnecting happen under the same lock, so no
     * other caller can slip a connect in between.
     */
    fun connectApns(rebuild: Boolean = false): Boolean = synchronized(CONNECT_LOCK) {
        when {
            !NATIVE_AVAILABLE -> {
                apnsConnected = true
                Log.i(TAG, "STUB APNs 'connected' (no real socket — Phase B not built)")
                true
            }
            // Re-checked INSIDE the lock, which is the whole point of the funnel: a
            // caller that queued behind an in-flight connect must ADOPT its result.
            // Without this a rebuild request would demolish the connection the winner
            // had just finished building.
            hasClient() -> {
                apnsConnected = true
                Log.i(TAG, "native APNs connect: client already up — reusing")
                true
            }
            else -> {
                if (rebuild) {
                    Log.i(TAG, "native APNs connect: client down — tearing down first")
                    runCatching { RustPushNative.nativeDisconnect() }
                }
                apnsConnected = runCatching { RustPushNative.nativeConnect() }.getOrElse {
                    Log.w(TAG, "native APNs connect threw: ${it.message}")
                    false
                }
                Log.i(TAG, "native APNs connect = $apnsConnected (rebuild=$rebuild)")
                apnsConnected
            }
        }
    }

    /** Under [CONNECT_LOCK] too, so a teardown can never land between another caller's
     *  readiness check and its connect. */
    fun disconnectApns() = synchronized(CONNECT_LOCK) {
        if (NATIVE_AVAILABLE) RustPushNative.nativeDisconnect()
        apnsConnected = false
    }

    fun isApnsConnected(): Boolean =
        if (NATIVE_AVAILABLE) RustPushNative.nativeIsConnected() else apnsConnected

    /**
     * True when the iMessage CLIENT is built, not merely when a socket is open.
     *
     * Falls back to [RustPushNative.nativeIsConnected] if the bundled `.so` predates
     * `nativeHasClient` — the JNI call throws UnsatisfiedLinkError on version skew, and
     * degrading to the old, weaker signal beats crashing or looping forever.
     *
     * `SmartTxtRepository.nativeClientReady` is the same check plus the rule that the
     * stub path is never "ready"; keep the two in step.
     */
    fun hasClient(): Boolean {
        if (!NATIVE_AVAILABLE) return apnsConnected
        return runCatching { RustPushNative.nativeHasClient() }.getOrElse {
            Log.w(TAG, "nativeHasClient unavailable (old .so?) — falling back to nativeIsConnected")
            runCatching { RustPushNative.nativeIsConnected() }.getOrDefault(false)
        }
    }

    /** Hand rustpush the guids we already have stored, so the backlog Apple replays
     *  on connect is dropped instead of re-delivered. Must run BEFORE [connectApns].
     *  No-op on the stub path (nothing replays there). */
    fun seedSeenGuids(guids: Collection<String>) {
        if (!NATIVE_AVAILABLE || guids.isEmpty()) return
        val payload = kotlinx.serialization.json.JsonArray(
            guids.map { kotlinx.serialization.json.JsonPrimitive(it) },
        ).toString()
        RustPushNative.runCatchingNativeSeedSeen(payload)
        Log.i(TAG, "seeded ${guids.size} already-stored guid(s) — replay will be dropped")
    }

    /** Hand rustpush the service (green MMS vs blue iMessage) of every GROUP we hold
     *  history for, so a reply into a thread that hasn't received anything since the
     *  app updated still goes out on the transport the thread actually runs on. Must
     *  run BEFORE [connectApns]. No-op on the stub path (it does not route). */
    fun seedGroupServices(services: Map<String, Boolean>) {
        if (!NATIVE_AVAILABLE || services.isEmpty()) return
        val payload = kotlinx.serialization.json.JsonObject(
            services.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) },
        ).toString()
        RustPushNative.runCatchingNativeSeedGroupServices(payload)
        Log.i(TAG, "seeded the service of ${services.size} group(s) from stored history")
    }

    // ---- registration (§2.2) -----------------------------------------------

    suspend fun register(config: MacOSConfig, appleId: String): RegistrationResult {
        if (NATIVE_AVAILABLE) return nativeRegisterFlow(appleId)
        return try {
            val pushToken = activate(config)
            val identityToken = authenticateApple(config, appleId)
            val validationData = generateValidationData(config)
            RegistrationResult.Success(idsRegister(appleId, identityToken, pushToken, validationData))
        } catch (e: AbsintheUnavailableException) {
            RegistrationResult.Failure("Validation data unavailable and no relay fallback: ${e.message}", e)
        } catch (e: RelayException) {
            RegistrationResult.Failure("Validation relay error: ${e.message}", e)
        } catch (e: Throwable) {
            RegistrationResult.Failure("Registration failed: ${e.message}", e)
        }
    }

    /**
     * Native registration for an already-authenticated Apple ID (or a warm-start
     * resume). Device identity AND validation data come from the OpenBubbles relay
     * configured in `nativeInit` (rustpush RelayConfig) — no dumb file, no local
     * absinthe. For a fresh interactive sign-in use [registerWithLogin].
     */
    private suspend fun nativeRegisterFlow(appleId: String): RegistrationResult {
        return try {
            parseRegisterResult(appleId, RustPushNative.nativeRegister(appleId))
        } catch (e: Throwable) {
            Log.w(TAG, "native registration threw", e)
            RegistrationResult.Failure(humanizeLoginError(e.message), e)
        }
    }

    /**
     * Full native sign-in: (connect) → authenticate → interactive 2FA → register,
     * with [twoFactorProvider] supplying the code Apple pushes to trusted devices.
     * The OpenBubbles relay (configured in `nativeInit`) provides the device
     * identity + validation data. This is the path the setup screen drives.
     */
    suspend fun registerWithLogin(
        appleId: String,
        password: String,
        twoFactorProvider: (suspend () -> String?)?,
        fsaProvider: (suspend (FsaChallenge) -> FsaResponse?)? = null,
    ): RegistrationResult {
        val native = signInNative
        if (!native.available) return RegistrationResult.Failure("native library not loaded")
        // True once this call has wiped native login state to start from scratch.
        var startedFresh = false
        return guardSignIn(onLeftPartWay = {
            // Left part-way (the screen went away on the 2FA / security-key step): a
            // sign-in this call started from scratch leaves a half-open native login
            // behind (APNs up, a pending Apple login, no registration), and a retry,
            // seeing "connected", would skip the fresh-start logout and run on top of
            // it. Put native back where this call found it — logged out. A session that
            // was already live when we started is left alone (Offline-DC/matrix-app#27).
            if (startedFresh) native.logout()
        }) {
            // Fresh sign-in: wipe any stale/migrated login state FIRST so nativeConnect
            // activates a brand-new push key instead of resuming OpenBubbles' dangling
            // keystore refs (which fail APNs connect with KeyNotFound). Device identity is
            // kept. Skip only if we're already connected on a live (non-stale) session.
            if (!native.isConnected()) {
                native.logout()
                startedFresh = true
            }
            // Through the funnel, not straight to the FFI — sign-in can overlap the
            // background-sync connect on a handset that was already registered.
            if (!native.isConnected() && !native.connectApns()) {
                Log.w(TAG, "sign-in: nativeConnect failed (APNs)")
                return RegistrationResult.Failure(
                    "Couldn't connect to Apple's servers. Check your internet connection and try again.")
            }
            // Login. The remote anisette server (v3) can transiently fail
            // provisioning (e.g. EndProvisioningError → ErrorGettingAnisette). Retry
            // the login once — which re-provisions, the same thing a manual re-tap
            // does — so it succeeds on the first Sign in.
            var auth = json.parseToJsonElement(native.authenticate(appleId, password)).jsonObject
            var authErr = auth["error"]?.jsonPrimitive?.content
            if (authErr != null && (authErr.contains("anisette", true) || authErr.contains("provision", true))) {
                Log.w(TAG, "anisette provisioning failed; retrying login once: $authErr")
                auth = json.parseToJsonElement(native.authenticate(appleId, password)).jsonObject
                authErr = auth["error"]?.jsonPrimitive?.content
            }
            if (authErr != null) {
                Log.w(TAG, "sign-in: authenticate failed: $authErr")
                return RegistrationResult.Failure(humanizeLoginError(authErr))
            }
            if (auth["status"]?.jsonPrimitive?.content == "needs_fsa") {
                // Apple wants a security-key (FSA) verification, which is answered on
                // the paired companion phone. Surface the challenge to the UI (which
                // shows the "look at the dumb down app" screen and relays every field
                // to the companion over typesync). We have no code to submit and the
                // response path isn't wired yet, so this suspends until the user backs
                // out; treat that as a cancel.
                val challenge = FsaChallenge(
                    challenge = auth["challenge"]?.jsonPrimitive?.content.orEmpty(),
                    keyHandles = auth["keyHandles"]?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.content }
                        .orEmpty(),
                    rpId = auth["rpId"]?.jsonPrimitive?.content.orEmpty(),
                    allowedCredentials = auth["allowedCredentials"]?.jsonPrimitive?.content.orEmpty(),
                )
                if (fsaProvider == null) {
                    return RegistrationResult.Failure(
                        "This account needs a security key to sign in, which isn't supported here.")
                }
                // Show the screen, relay the challenge to the companion, and wait for
                // the companion's CTAP2 assertion (or null if the user backs out).
                val response = fsaProvider.invoke(challenge)
                    ?: return RegistrationResult.Failure(SIGN_IN_CANCELLED)
                // Submit the assertion to Apple; on success we fall through to register.
                val verify = json.parseToJsonElement(
                    native.submitFsa(
                        response.challenge,
                        response.clientData,
                        response.signatureData,
                        response.authenticatorData,
                        response.credentialId,
                        response.userHandle,
                        response.rpId,
                    )
                ).jsonObject
                verify["error"]?.jsonPrimitive?.content?.let {
                    Log.w(TAG, "sign-in: FSA verify failed: $it")
                    return RegistrationResult.Failure(humanizeLoginError(it))
                }
            }
            if (auth["status"]?.jsonPrimitive?.content == "needs_2fa") {
                val code = twoFactorProvider?.invoke()
                    ?: return RegistrationResult.Failure("A verification code is required to sign in.")
                val verify = json.parseToJsonElement(native.submit2fa(code)).jsonObject
                verify["error"]?.jsonPrimitive?.content?.let {
                    Log.w(TAG, "sign-in: 2FA verify failed: $it")
                    // Classify rather than assume a wrong code: a genuine bad code
                    // ("Bad 2fa code.") maps to the retry message, but a 2FA-time
                    // timeout or network drop should say so instead of misblaming
                    // the digits the user typed.
                    return RegistrationResult.Failure(humanizeLoginError(it))
                }
            }
            parseRegisterResult(appleId, native.register(appleId))
        }
    }

    /** Parse the `{"handles":[…]}` / `{"error":…}` JSON from `nativeRegister`. */
    private fun parseRegisterResult(appleId: String, resultJson: String): RegistrationResult {
        val obj = json.parseToJsonElement(resultJson).jsonObject
        obj["error"]?.jsonPrimitive?.content?.let {
            Log.w(TAG, "register failed: $it")
            return RegistrationResult.Failure(humanizeLoginError(it))
        }
        val handles = obj["handles"]?.jsonArray?.map { it.jsonPrimitive.content } ?: listOf("mailto:$appleId")
        return RegistrationResult.Success(
            SmartTxtAccount(
                appleId = appleId,
                identityTokenB64 = "",
                pushTokenB64 = "",
                lastRegisteredMs = System.currentTimeMillis(),
                handles = handles,
            ),
        )
    }

    private fun activate(config: MacOSConfig): ByteArray =
        "STUB-PUSH-TOKEN::${config.inner.platformSerialNumber}".toByteArray(Charsets.UTF_8)

    private fun authenticateApple(config: MacOSConfig, appleId: String): ByteArray =
        "STUB-IDENTITY-TOKEN::$appleId::${config.deviceId}".toByteArray(Charsets.UTF_8)

    /**
     * Validation data — THE closed step (§2.5). Try the (stubbed, throwing)
     * local absinthe to document intent, then fall back to the relay which
     * returns Apple-valid bytes. Used by both stub and native register.
     */
    suspend fun generateValidationData(config: MacOSConfig): ByteArray {
        return try {
            AbsintheStub.ValidationCtx.new(config.inner)
        } catch (_: AbsintheUnavailableException) {
            Log.i(TAG, "local absinthe unavailable → fetching validation data from relay")
            relay.fetchValidationData(config.inner).bytes
        }
    }

    private fun idsRegister(
        appleId: String, identityToken: ByteArray, pushToken: ByteArray, validationData: ByteArray,
    ): SmartTxtAccount {
        Log.i(TAG, "STUB IDS register ok (validation=${validationData.size}B)")
        return SmartTxtAccount(
            appleId = appleId,
            identityTokenB64 = Base64.encodeToString(identityToken, Base64.NO_WRAP) ?: "",
            pushTokenB64 = Base64.encodeToString(pushToken, Base64.NO_WRAP) ?: "",
            lastRegisteredMs = System.currentTimeMillis(),
            handles = listOf("mailto:$appleId"),
        )
    }

    // ---- outbound -----------------------------------------------------------

    /** Send a text. Native: rustpush send; returns the server guid (echoed back
     *  to the optimistic bubble). Stub: echo a delivered status. */
    suspend fun sendText(roomId: String, body: String, localId: String, replyToGuid: String = ""): String {
        if (NATIVE_AVAILABLE) {
            return RustPushNative.nativeSendText(roomId, body, localId, replyToGuid)
        }
        _inbound.emit(BridgeEvent.MessageStatusChanged(roomId, localId, delivered = true))
        return localId
    }

    /** Force an IDS re-registration now, reusing the current identity — the
     *  periodic-renewal path, on demand (Settings "Re-register now"). No login/2FA.
     *  Needs a live/connected client; the native side returns an error otherwise. */
    suspend fun reregister(): ReregisterResult {
        // No withContext wrapper — like registerWithLogin/sendText, this runs on the
        // caller's dispatcher (SmartTxtRepository.reregisterOnce runs on IO). The
        // native call blocks until rustpush finishes (bounded ~30s) or errors.
        if (!NATIVE_AVAILABLE) return ReregisterResult.Failure("Native backend isn't loaded.")
        return try {
            val obj = json.parseToJsonElement(RustPushNative.nativeReregister()).jsonObject
            obj["error"]?.jsonPrimitive?.content?.let {
                Log.w(TAG, "reregister failed: $it")
                return ReregisterResult.Failure(humanizeLoginError(it), raw = it)
            }
            val handles = obj["handles"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
            Log.i(TAG, "reregister ok (${handles.size} handles)")
            ReregisterResult.Success(handles)
        } catch (e: Throwable) {
            Log.w(TAG, "reregister threw", e)
            ReregisterResult.Failure(humanizeLoginError(e.message))
        }
    }

    /** Drain queued native inbound events as raw JSON (relay-wire shaped). The
     *  [NativeRustPushTransport] poll loop calls this and parses to events. */
    fun pollNativeEvents(): String = if (NATIVE_AVAILABLE) RustPushNative.nativePollEvents() else "[]"

    /** Native receive-path activity, for the sync signal. `"{}"` on a build with no
     *  native library — the transport then degrades to batch fullness alone. */
    fun ingestActivity(): String =
        if (NATIVE_AVAILABLE) RustPushNative.runCatchingNativeIngestActivity() else "{}"

    suspend fun emitStubInbound(roomId: String, senderHandle: String, body: String) {
        _inbound.emit(BridgeEvent.IncomingMessage(roomId, senderHandle, body))
    }

    /** Outcome of a manual [reregister] trigger. */
    sealed class ReregisterResult {
        data class Success(val handles: List<String>) : ReregisterResult()
        /** [message] is humanised for the user. [raw] is rustpush's untouched
         *  Display text, which is what [SmartTxtRepository.isTerminalFailure]
         *  pattern-matches on ("temporarily disabled", "do not retry", …).
         *  Keeping only the humanised string silently broke that check: a 6009
         *  was classified TRANSIENT and retried, which is the one response that
         *  makes a 6009 worse. Defaulted so existing call sites still compile. */
        data class Failure(val message: String, val raw: String = message) : ReregisterResult()
    }

    companion object {
        private const val TAG = "RustPushBridge"

        /** Guards [connectApns]/[disconnectApns]. On the companion, not the instance,
         *  because what it protects is a PROCESS-global native resource — one APNs
         *  socket on one push token — and that must hold even if a second bridge is
         *  ever constructed. */
        private val CONNECT_LOCK = Any()

        /** True once `libsmarttxt_ffi.so` is bundled and loads. Auto-detected —
         *  no manual flag to flip. */
        val NATIVE_AVAILABLE: Boolean get() = RustPushNative.loaded

        /** Shown when the user backs out of the security-key step, and recorded as the
         *  REGISTER_FAIL detail when sign-in is left part-way (Offline-DC/matrix-app#27). */
        internal const val SIGN_IN_CANCELLED = "Sign-in cancelled."

        /**
         * The try/catch around the whole of [registerWithLogin] (Offline-DC/matrix-app#27).
         *
         * Leaving sign-in part-way is not a sign-in error: the sign-in coroutine runs in
         * the setup screen's `rememberCoroutineScope()`, so backing out, closing the lid
         * or navigating away while it waits on the 2FA or security-key step cancels it.
         * That used to be caught and shown/logged as "Sign-in failed. (Technical detail:
         * rememberCoroutineScope left the composition)". Now [onLeftPartWay] rolls back
         * what the sign-in started and the [CancellationException] is rethrown, so the
         * cancellation reaches the caller (the repository rolls its status back) and
         * nothing reports a failure to a screen that is gone.
         *
         * Any other throw becomes the [RegistrationResult.Failure] from [signInFailureFor];
         * so does a `withTimeout` firing, which is a CancellationException too but a real
         * failure that the user didn't cause. Inline so the body keeps its early `return`s
         * from [registerWithLogin].
         */
        internal inline fun guardSignIn(
            onLeftPartWay: () -> Unit = {},
            body: () -> RegistrationResult,
        ): RegistrationResult =
            try {
                body()
            } catch (e: Throwable) {
                if (isLeftPartWay(e)) {
                    onLeftPartWay()
                    throw e
                }
                signInFailureFor(e)
            }

        /** A cancellation of the sign-in itself, not a `withTimeout` inside it. Logs it. */
        internal fun isLeftPartWay(e: Throwable): Boolean =
            (e is CancellationException && e !is TimeoutCancellationException).also {
                if (it) Log.i(TAG, "sign-in left part-way (cancelled): ${e.message}")
            }

        internal fun signInFailureFor(e: Throwable): RegistrationResult.Failure {
            Log.w(TAG, "sign-in threw", e)
            return RegistrationResult.Failure(humanizeLoginError(e.message), e)
        }

        /**
         * Convert a raw native error — often deeply-nested Rust Debug output like
         * `ErrorGettingAnisette(WsError(Http(Response { status: 400, … })))` — into a short,
         * human-readable message that still names the failing stage and any HTTP status, so
         * it stays useful for debugging without dumping raw Rust at the user. Callers log the
         * raw string separately, so nothing is lost for deep debugging.
         *
         * Lives on the companion (it reads no instance state) so the mapping can be pinned
         * by a plain JVM test — [RustPushBridgeLoginErrorTest] — without constructing a
         * bridge, which would need the native library.
         */
        @VisibleForTesting
        internal fun humanizeLoginError(raw: String?): String {
            val r = raw?.trim().orEmpty()
            if (r.isEmpty()) return "Sign-in failed. Please try again."
            val lower = r.lowercase()
            val status = Regex("""status:\s*(\d{3})""").find(r)?.groupValues?.getOrNull(1)
            val httpHint = if (status != null) " (server returned HTTP $status)" else ""
            // Order matters: most specific first. In particular the timeout and
            // network checks sit ABOVE the generic "2fa" check, because a 2FA-time
            // timeout ("2FA verification timed out …") also contains "2fa" and would
            // otherwise be mislabeled as a wrong code. The IDS-code checks below rely
            // on the FFI now formatting rustpush errors with Display (not Debug), so
            // the "(6001)"/"(6004)"/"(6005)"/"(6009)" suffixes are actually present.
            return when {
                // A genuinely wrong 2FA code — distinct from a 2FA-time timeout/network
                // drop, which fall through to the timeout/connection branches below.
                lower.contains("bad 2fa code") ->
                    "That verification code didn't work. Request a new code and try again."
                lower.contains("anisette") || lower.contains("provision") ->
                    "Couldn't reach the activation server$httpHint. This is usually a temporary " +
                        "server-side problem — wait a moment and try again."
                // matrix-app#55 (Dec 2026): Apple's sign-in endpoint (gsa.apple.com) sometimes
                // answers with an HTML error page (a 500) instead of a plist. That surfaced as
                // the raw serde error "Failed to parse a plist Serde(\"invalid type: string
                // \\\"<html>\\\", expected a map\")". Checked with Tae (Dec 20): it's a brief
                // blip on Apple's side, and tapping sign in again a few seconds later goes
                // through. Jack hit it on Dec 20 (v7.19.0-beta.1): HTTP 503 "Service Temporarily
                // Unavailable" twice, then signed in on the third try. So the copy says to retry a
                // few times, and if it persists, points at the screen's "report" soft key (sends
                // the logs to support). No "(Technical detail: …)" on this card: the raw error is
                // already logged by the sign-in path ("sign-in: authenticate failed: …") and goes
                // out with "report", so it only cluttered a message we now fully understand.
                // Newer rustpush (apple-private-apis#3)
                // words the detail as "Failed to parse a plist: Apple's sign-in server answered
                // HTTP 503 with a web page (<html> …)", and it still matches here. Matched only
                // together with the plist failure, so "<html" anywhere else can't trigger it.
                // Sits above the timeout branch so a page that mentions "timeout" still gets
                // this copy.
                lower.contains("failed to parse a plist") &&
                    (lower.contains("<html") || lower.contains("doctype html")) ->
                    "Apple's sign-in server is busy right now. Wait a few seconds and try " +
                        "again. It can take a few tries. If it still won't sign in, press report " +
                        "and reach out to us."
                lower.contains("timed out") || lower.contains("timeout") ->
                    "The server took too long to respond$httpHint. Check your connection and try again."
                // Oct 2026: four customers (Connor and three others) could not sign in, and
                // every one of them had a handset clock that was off by hours to a day. Apple
                // refuses the APS connect when the clock is wrong, which surfaces from
                // rustpush as `register: APS not ready! token` (or an APSConnectError), and
                // until now that fell through to the "Technical detail" fallback below —
                // meaningless to the customer, so each one emailed support. Jack reproduced
                // it by setting his own clock wrong. This branch sits ABOVE the generic
                // "apns"/"connect failed" branch on purpose: "aps" is not a substring of
                // "apns", but the reverse ordering would be a trap for anyone adding an
                // "aps" check later. Copy is from Jack's Oct 19 support reply, shortened.
                // (Claudette card: "Smart Txt sign-in error should say the phone clock may
                // be wrong (APS not ready)".)
                //
                // Three spellings of the same refusal: `APS not ready! token` is
                // rustpush's APSNotReady Display text (error.rs:155); `Aps connection
                // failed. You need to re-setup your device…` is APSConnectError's
                // Display text (error.rs:40), which is what the FFI's `{e}` formatting
                // actually emits; `APSConnectError(2)` is its Debug form, seen in logs
                // and in exception messages that were built with `{e:?}`. Note the
                // Display form says "connection failed", not "connect failed", so the
                // branch below would NOT have caught it.
                // Jack, 2026-10-21: keep the copy handset-agnostic (no Settings path — the
                // TCL and the HIT label it differently) and keep the raw detail on the
                // card, the way the fallback does, so support can still tell this refusal
                // apart from the others when a customer reads the screen back.
                lower.contains("aps not ready") || lower.contains("aps connection failed") ||
                    lower.contains("apsconnecterror") ->
                    "This is usually because the phone's date or time is wrong. In Settings, " +
                        "set the date & time to be correct, then restart your phone and try " +
                        "again. (Technical detail: ${technicalTail(r)})"
                lower.contains("apns") || lower.contains("connect failed") ||
                    lower.contains("connection refused") || lower.contains("os error 111") ->
                    "Couldn't connect to Apple's servers. Check your internet connection and try again."
                // IDS registration errors. rustpush embeds the numeric code in its
                // Display text, e.g. "Registration Error … (6005)".
                lower.contains("rate-limit") || lower.contains("rate limit") ||
                    lower.contains("temporarily disabled") || lower.contains("(6009)") ->
                    // Says DEVICE because that is what Apple rejects here — but do NOT
                    // promise the customer that their other devices are fine. That claim
                    // was in this string until Aug 2026 and it is not reliably true: a
                    // customer in 6009 lost iMessage on his iPhone and Mac as well, so
                    // the copy was reassuring him about something he could see was false
                    // while he sat in a total outage. State what we know, promise nothing
                    // about blast radius.
                    //
                    // Deliberately does NOT say "try again". rustpush's own text for this
                    // condition (error.rs:38) warns that "trying to reconfigure or
                    // re-install to 'fix' the rate limit will result in being temporarily
                    // blocked" — retrying is the one action that makes it worse, so the
                    // copy steers away from it rather than inviting it.
                    //
                    // Deliberately omits Apple's apple.co/IMFT-mac escalation. rustpush
                    // pairs that link with "Do not mention you are using OpenBubbles";
                    // routing paying customers to Apple support with an instruction to
                    // conceal what they are running is not something we should build into
                    // a product flow, and at fleet scale it draws attention to every
                    // handset rather than resolving one. Keep it as an internal support
                    // option, not app copy: support@dumb.co walks the customer through
                    // filing with Apple person-to-person, so we can judge each case
                    // instead of shipping one blanket instruction to the whole fleet.
                    //
                    // The "wait and try again" wording this replaced was actively
                    // harmful and contradicted the paragraph above it. Observed in the
                    // field (Aug 2026): a customer in 6009 read "try again", tapped
                    // Settings -> Re-register now three times in 77s, and every tap
                    // preempted rustpush's backoff and re-hit an already-flagged
                    // account. Copy here must steer AWAY from retrying.
                    "Apple has paused iMessage registration for this device. Re-registering " +
                        "again makes the pause last longer, so please don't retry. Email " +
                        "support@dumb.co and we'll help you get it lifted with Apple."
                lower.contains("(6001)") ->
                    "iMessage can't register while Advanced Data Protection or Contact Key Verification " +
                        "is on. Turn both off in your Apple Account settings, then try again."
                lower.contains("(6005)") ->
                    "Apple couldn't verify your account (6005). Wait a moment and sign in again; if it " +
                        "keeps happening, re-run device setup."
                lower.contains("(6004)") ->
                    "Apple asked us to try again (6004). Wait a moment and sign in again."
                lower.contains("bad credentials") || lower.contains("needslogin") ||
                    lower.contains("-20101") || lower.contains("authentication failed") ->
                    "Your Apple ID or password is incorrect. Check them and try again."
                lower.contains("2fa") || lower.contains("two-factor") || lower.contains("two factor") ||
                    lower.contains("verification code") ->
                    "That verification code didn't work. Request a new code and try again."
                lower.contains("nac") || lower.contains("validation") ->
                    "Couldn't verify this device with Apple$httpHint. Try again in a moment."
                lower.contains("dumb") || lower.contains("os_config") || lower.contains("device identity") ->
                    "This device isn't fully set up for iMessage yet. Reopen the app to finish device " +
                        "setup, then try again."
                lower.contains("locked") ->
                    "This Apple ID appears to be locked. Unlock it at appleid.apple.com, then try again."
                status != null ->
                    "The server returned an error (HTTP $status). This is usually server-side — try again shortly."
                else -> "Sign-in failed. (Technical detail: ${technicalTail(r)})"
            }
        }

        /** The raw error, shortened and single-line, for a "(Technical detail: …)" suffix. */
        private fun technicalTail(raw: String): String =
            raw.take(120).replace(Regex("""\s+"""), " ")
    }
}

/** Events surfaced from the bridge. */
sealed class BridgeEvent {
    data class IncomingMessage(val roomId: String, val senderHandle: String, val body: String) : BridgeEvent()
    data class MessageStatusChanged(val roomId: String, val localId: String, val delivered: Boolean) : BridgeEvent()
    data class TapbackReceived(
        val roomId: String, val messageId: String, val emoji: String, val senderHandle: String,
    ) : BridgeEvent()
}

sealed class RegistrationResult {
    data class Success(val account: SmartTxtAccount) : RegistrationResult()
    data class Failure(val message: String, val cause: Throwable? = null) : RegistrationResult()
}
