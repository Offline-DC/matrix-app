@file:OptIn(ExperimentalSerializationApi::class)

package com.offline.dpadmessenger.backend.signal

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.Base64

/**
 * The HTTP calls a PRIMARY Signal device makes and a linked one never does:
 * proving control of a phone number, creating the account, writing its
 * profile, and managing the devices linked to it.
 *
 * Everything else in this module was written for a secondary device, where the
 * user's smartphone had already done all of this. This file exists for phones
 * on the Dumbest plan, which have no smartphone to link to (see
 * `STANDALONE_MESSAGING_PLAN.md`).
 *
 * **Where the wire format comes from.** Every path, verb, field name and status
 * code here was copied from Signal-Android at v8.39.2 —
 * `lib/network/.../api/RegistrationApiV2.kt`, `LinkDeviceApi.kt` and
 * `ProfileApi.kt` — not from memory and not from this repo's older notes. The
 * unit tests pin the shapes, so a drift between this file and what was read
 * upstream shows up as a red test. What no test here can show is that Signal's
 * production servers accept them from this client: nothing in this file has
 * been run against chat.signal.org.
 *
 * **Why not android.util.Base64 / Log like the rest of the module.** So this
 * class runs in a plain JVM unit test against a local server. `java.util.Base64`
 * is API 26+; the fleet is API 30 (TCL Flip 2) and API 27 (the HIT slider), and
 * the launcher desugars anyway.
 *
 * Callers get [RegResult] rather than exceptions because almost every non-200
 * here is a state the user has to be told about in a particular way (wrong
 * code, wait N seconds, registration lock) and not a failure to retry blindly.
 */
class SignalRegistrationApi(
    private val okHttp: OkHttpClient,
    private val baseUrl: String = "https://chat.signal.org",
) {

    // ── Phone-number verification session ───────────────────────────────

    /** `POST /v1/verification/session`. We never have a push token (see [VerificationSession]). */
    suspend fun createSession(e164: String): RegResult<VerificationSession> =
        sessionCall("POST", "/v1/verification/session", JSON.encodeToString(CreateSessionBody.serializer(), CreateSessionBody(e164)))

    /** `GET /v1/verification/session/{id}` */
    suspend fun getSession(sessionId: String): RegResult<VerificationSession> =
        sessionCall("GET", "/v1/verification/session/${enc(sessionId)}", null)

    /** `PATCH /v1/verification/session/{id}` with a solved captcha token. 403 = token not accepted. */
    suspend fun submitCaptcha(sessionId: String, captchaToken: String): RegResult<VerificationSession> =
        sessionCall("PATCH", "/v1/verification/session/${enc(sessionId)}", JSON.encodeToString(UpdateSessionBody.serializer(), UpdateSessionBody(captcha = captchaToken)))

    /**
     * `POST /v1/verification/session/{id}/code` — ask for the code by SMS or a
     * voice call. `client` is "android" and not "android-2021-03": the latter
     * tells Signal to format the text for Google's SMS Retriever, which these
     * phones do not have, and would only add a hash line the user has to read
     * past.
     */
    suspend fun requestCode(sessionId: String, transport: CodeTransport): RegResult<VerificationSession> =
        sessionCall(
            "POST",
            "/v1/verification/session/${enc(sessionId)}/code",
            JSON.encodeToString(RequestCodeBody.serializer(), RequestCodeBody(transport.wire, "android")),
        )

    /** `PUT /v1/verification/session/{id}/code`. A wrong code is a 200 with `verified=false`. */
    suspend fun submitCode(sessionId: String, code: String): RegResult<VerificationSession> =
        sessionCall("PUT", "/v1/verification/session/${enc(sessionId)}/code", JSON.encodeToString(SubmitCodeBody.serializer(), SubmitCodeBody(code)))

    // ── Account creation ────────────────────────────────────────────────

    /**
     * `POST /v1/registration`, authenticated as `e164:password` where the
     * password is one we just made up — it becomes the account's password.
     *
     * Status codes that matter to the caller: 423 registration lock (the old
     * phone set a PIN lock; [RegResult.Http.registrationLock] carries the wait),
     * 401 the session was never verified, 429 slow down, 499 the server wants a
     * capability we did not claim.
     */
    suspend fun registerAccount(e164: String, password: String, body: RegisterAccountBody): RegResult<RegisterAccountResponse> =
        call(
            method = "POST",
            path = "/v1/registration",
            json = JSON.encodeToString(RegisterAccountBody.serializer(), body),
            auth = basic(e164, password),
        ) { JSON.decodeFromString(RegisterAccountResponse.serializer(), it) }

    /** `PUT /v1/profile` — the versioned profile write. Without one, other people see a bare number. */
    suspend fun setProfile(login: String, password: String, body: ProfileWriteBody): RegResult<Unit> =
        call("PUT", "/v1/profile", JSON.encodeToString(ProfileWriteBody.serializer(), body), basic(login, password)) { }

    // ── Pre-keys ────────────────────────────────────────────────────────

    /** `GET /v2/keys?identity=aci|pni` — how many one-time pre-keys the server still holds for us. */
    suspend fun getPreKeyCounts(login: String, password: String, identity: String): RegResult<PreKeyCounts> =
        call("GET", "/v2/keys?identity=$identity", null, basic(login, password)) {
            JSON.decodeFromString(PreKeyCounts.serializer(), it)
        }

    /** `PUT /v2/keys?identity=…` with only one-time keys — the top-up upload. */
    suspend fun uploadOneTimePreKeys(login: String, password: String, identity: String, preKeys: List<OneTimePreKeyJson>): RegResult<Unit> =
        call(
            "PUT",
            "/v2/keys?identity=$identity",
            JSON.encodeToString(OneTimePreKeysBody.serializer(), OneTimePreKeysBody(preKeys)),
            basic(login, password),
        ) { }

    // ── Linked devices (only the primary may call these) ────────────────

    /** `GET /v1/devices` */
    suspend fun getDevices(login: String, password: String): RegResult<List<LinkedDevice>> =
        call("GET", "/v1/devices", null, basic(login, password)) {
            JSON.decodeFromString(DeviceList.serializer(), it).devices
        }

    /** `DELETE /v1/devices/{id}` — unlink. */
    suspend fun removeDevice(login: String, password: String, deviceId: Int): RegResult<Unit> =
        call("DELETE", "/v1/devices/$deviceId", null, basic(login, password)) { }

    /** `GET /v1/devices/provisioning/code` — the one-time code the new device presents to the server. 411 = already at the device limit. */
    suspend fun getProvisioningCode(login: String, password: String): RegResult<ProvisioningCode> =
        call("GET", "/v1/devices/provisioning/code", null, basic(login, password)) {
            JSON.decodeFromString(ProvisioningCode.serializer(), it)
        }

    /**
     * `PUT /v1/provisioning/{address}` — hand the encrypted [ProvisionMessage]
     * envelope to whichever device is listening on the provisioning socket
     * whose address was in the QR. 404 = nobody is listening any more (the QR
     * went stale; the other device regenerates them every minute or two).
     */
    suspend fun sendProvisioningMessage(login: String, password: String, address: String, envelope: ByteArray): RegResult<Unit> =
        call(
            "PUT",
            "/v1/provisioning/${enc(address)}",
            JSON.encodeToString(ProvisioningBody.serializer(), ProvisioningBody(Base64.getEncoder().encodeToString(envelope))),
            basic(login, password),
        ) { }

    // ── plumbing ────────────────────────────────────────────────────────

    private suspend fun sessionCall(method: String, path: String, json: String?): RegResult<VerificationSession> =
        call(method, path, json, auth = null) { JSON.decodeFromString(VerificationSession.serializer(), it) }

    private suspend fun <T> call(
        method: String,
        path: String,
        json: String?,
        auth: String?,
        parse: (String) -> T,
    ): RegResult<T> = withContext(Dispatchers.IO) {
        val body: RequestBody? = when {
            json != null -> json.toRequestBody(JSON_TYPE)
            // OkHttp refuses a body-less POST/PUT/PATCH.
            method == "POST" || method == "PUT" || method == "PATCH" -> ByteArray(0).toRequestBody(null)
            else -> null
        }
        val request = Request.Builder()
            .url(baseUrl + path)
            .method(method, body)
            .header("X-Signal-Agent", "DPADMSG")
            .header("User-Agent", "DPADMessenger/0.1")
            .apply { if (auth != null) header("Authorization", auth) }
            .build()
        try {
            okHttp.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    RegResult.Ok(parse(text))
                } else {
                    RegResult.Http(
                        code = response.code,
                        body = text,
                        retryAfterSeconds = response.header("Retry-After")?.toLongOrNull(),
                    )
                }
            }
        } catch (t: Exception) {
            // IOException (no network) and SerializationException (a 200 we
            // could not read) both land here: either way the caller has no
            // value and nothing it can safely assume about server state.
            RegResult.Failed(t)
        }
    }

    private fun basic(user: String, password: String): String =
        "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray(Charsets.UTF_8))

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    companion object {
        private val JSON_TYPE = "application/json".toMediaType()

        /**
         * `explicitNulls = false`: an absent field and a JSON null mean the same
         * to Signal's server, and omitting keeps `pushToken: null` and friends
         * out of every request. `encodeDefaults = true` so `skipDeviceTransfer`,
         * `requireAtomic` and the capability flags are always on the wire.
         */
        internal val JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
}

/** How the verification code reaches the user. */
enum class CodeTransport(val wire: String) { SMS("sms"), VOICE("voice") }

/** Outcome of one registration-side HTTP call. */
sealed class RegResult<out T> {
    data class Ok<T>(val value: T) : RegResult<T>()

    /** The server answered, and the answer was not a 2xx. */
    data class Http(val code: Int, val body: String, val retryAfterSeconds: Long? = null) : RegResult<Nothing>() {
        /** Several session endpoints put the current session in the body of a 409/429. */
        val session: VerificationSession?
            get() = runCatching { SignalRegistrationApi.JSON.decodeFromString(VerificationSession.serializer(), body) }.getOrNull()

        /** Body of a 423 from `/v1/registration`. */
        val registrationLock: RegistrationLockInfo?
            get() = if (code != 423) null else runCatching {
                SignalRegistrationApi.JSON.decodeFromString(RegistrationLockInfo.serializer(), body)
            }.getOrNull()
    }

    /** No usable answer: no network, TLS failure, or a body we could not parse. */
    data class Failed(val cause: Throwable) : RegResult<Nothing>()
}

/**
 * Server's view of a verification session.
 *
 * `requestedInformation` lists what Signal still wants before it will send a
 * code: `"captcha"` and/or `"pushChallenge"`. The official apps can answer a
 * push challenge silently because the push goes through Signal's own Firebase
 * project; this client is not in that project and can never receive one, so
 * for us the only way forward is the captcha.
 */
@Serializable
data class VerificationSession(
    val id: String,
    val nextSms: Long? = null,
    val nextCall: Long? = null,
    val nextVerificationAttempt: Long? = null,
    val allowedToRequestCode: Boolean = false,
    val requestedInformation: List<String> = emptyList(),
    val verified: Boolean = false,
)

@Serializable
data class RegistrationLockInfo(
    /** Milliseconds until the lock lapses and the number can be registered without the PIN. */
    val timeRemaining: Long = 0,
)

@Serializable
internal data class CreateSessionBody(val number: String, val pushToken: String? = null, val pushTokenType: String? = null)

@Serializable
internal data class UpdateSessionBody(val captcha: String? = null, val pushChallenge: String? = null)

@Serializable
internal data class RequestCodeBody(val transport: String, val client: String)

@Serializable
internal data class SubmitCodeBody(val code: String)

/** `POST /v1/registration` body. Field names are Signal-Android's `RegisterAccountRequestBody`. */
@Serializable
data class RegisterAccountBody(
    val sessionId: String,
    val accountAttributes: PrimaryAccountAttributes,
    val aciIdentityKey: String,
    val pniIdentityKey: String,
    val aciSignedPreKey: SignedPreKeyJson,
    val pniSignedPreKey: SignedPreKeyJson,
    val aciPqLastResortPreKey: SignedPreKeyJson,
    val pniPqLastResortPreKey: SignedPreKeyJson,
    /**
     * True: do not answer 409 "a device transfer is possible". That answer
     * exists so the official app can offer to move message history across from
     * the old phone over a local connection; this client cannot receive one,
     * and a Dumbest user may no longer have the old phone at all.
     */
    val skipDeviceTransfer: Boolean = true,
    val requireAtomic: Boolean = true,
)

/** The primary's account attributes — a superset of the linked-device [AccountAttributes]. */
@Serializable
data class PrimaryAccountAttributes(
    val registrationId: Int,
    val pniRegistrationId: Int,
    val voice: Boolean = true,
    val video: Boolean = true,
    /** True = "I keep a websocket open, do not rely on push". The only mode this client has. */
    val fetchesMessages: Boolean = true,
    /** Base64 of the 16-byte key derived from the profile key; lets others send us sealed-sender messages. */
    val unidentifiedAccessKey: String,
    val unrestrictedUnidentifiedAccess: Boolean = false,
    val discoverableByPhoneNumber: Boolean = true,
    val capabilities: PrimaryCapabilities = PrimaryCapabilities(),
    /**
     * Lets this same phone re-register later without a new SMS, and is what a
     * future Signal PIN would protect. Derived from the account entropy pool.
     */
    val recoveryPassword: String,
)

/**
 * What this client tells Signal it can do, as the account's only device.
 *
 * The three `true`s are the same claims the linked-device path already makes
 * ([Capabilities]). `storage` is deliberately false: it means "this account
 * keeps its contact list in Storage Service", and this client reads Storage
 * Service but never writes it. Claiming it would have a later-linked Signal
 * Desktop wait on a manifest that is never going to appear.
 */
@Serializable
data class PrimaryCapabilities(
    val storage: Boolean = false,
    val versionedExpirationTimer: Boolean = false,
    val attachmentBackfill: Boolean = true,
    val spqr: Boolean = true,
    val usernameChangeSyncMessage: Boolean = true,
    val optionalPhoneNumber: Boolean = false,
    val replyPrivately: Boolean = false,
    val adminRemoveAndDelete: Boolean = false,
)

@Serializable
data class RegisterAccountResponse(
    @SerialName("uuid") val aci: String,
    val pni: String? = null,
    val number: String? = null,
    val storageCapable: Boolean = false,
    /** True when the number already had a Signal account, which this registration has just taken over. */
    val reregistration: Boolean = false,
)

/** `PUT /v1/profile` body — Signal-Android's `SignalServiceProfileWrite`. Byte fields are standard base64. */
@Serializable
data class ProfileWriteBody(
    val version: String,
    val name: String,
    val about: String,
    val aboutEmoji: String,
    val phoneNumberSharing: String,
    val avatar: Boolean = false,
    val sameAvatar: Boolean = false,
    val commitment: String,
    val badgeIds: List<String> = emptyList(),
)

@Serializable
data class PreKeyCounts(val count: Int = 0, val pqCount: Int = 0)

@Serializable
internal data class OneTimePreKeysBody(val preKeys: List<OneTimePreKeyJson>)

@Serializable
internal data class DeviceList(val devices: List<LinkedDevice> = emptyList())

/**
 * One row of `GET /v1/devices`. `name` is ciphertext only the account's
 * identity key opens ([SignalDeviceName]); `lastSeen` is rounded to the day by
 * the server.
 */
@Serializable
data class LinkedDevice(
    val id: Int,
    val name: String? = null,
    val lastSeen: Long = 0,
    val created: Long = 0,
)

@Serializable
data class ProvisioningCode(val verificationCode: String, val tokenIdentifier: String? = null)

@Serializable
internal data class ProvisioningBody(val body: String)
