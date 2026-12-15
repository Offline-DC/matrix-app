package com.offline.dpadmessenger.backend.signal

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.signal.libsignal.protocol.IdentityKey
import java.util.Base64

/**
 * Registration as a PRIMARY device, driven against a local HTTP server.
 *
 * **Level:** [SignalRegistrationClient] and [SignalRegistrationApi] for real,
 * with libsignal doing real key generation; the only stand-in is the server.
 * So these tests prove two things — the client moves between screens correctly
 * for each answer Signal can give, and the requests have the paths, verbs and
 * JSON field names read out of Signal-Android v8.39.2.
 *
 * **Blind spot, stated plainly:** the canned responses are this file's idea of
 * what Signal sends. Nothing here talks to chat.signal.org, so a server that
 * behaves differently from Signal-Android's client code implies would not turn
 * anything red.
 */
class SignalRegistrationTest {

    private lateinit var server: MockWebServer
    private lateinit var api: SignalRegistrationApi
    private val saved = RecordingSink()

    @Before fun up() {
        server = MockWebServer().apply { start() }
        api = SignalRegistrationApi(OkHttpClient(), server.url("/").toString().trimEnd('/'))
    }

    @After fun down() = server.shutdown()

    private fun session(
        verified: Boolean = false,
        allowed: Boolean = false,
        info: List<String> = emptyList(),
    ) = """{"id":"sess-1","nextSms":0,"nextCall":0,"nextVerificationAttempt":0,"allowedToRequestCode":$allowed,""" +
        """"requestedInformation":[${info.joinToString(",") { "\"$it\"" }}],"verified":$verified}"""

    private fun enqueue(code: Int, body: String = "", headers: Map<String, String> = emptyMap()) =
        server.enqueue(MockResponse().setResponseCode(code).setBody(body).apply { headers.forEach { (k, v) -> addHeader(k, v) } })

    private fun next(): RecordedRequest = server.takeRequest()
    /** Reads the body, which can only be done once per request — bind the result. */
    private fun RecordedRequest.json(): JsonObject = Json.parseToJsonElement(body.readUtf8()).jsonObject
    private val created = ArrayList<SignalAccount>()
    private fun newClient() = SignalRegistrationClient(api, saved, onAccountCreated = { created += it })

    @Test fun `a number that needs a captcha goes captcha, then text, then code, then account`() = runBlocking {
        val client = newClient()

        enqueue(200, session(info = listOf("pushChallenge", "captcha")))
        client.start("+15555550123", "sam")
        assertEquals(SignalRegistrationState.NeedCaptcha(retry = false), client.state.value)
        next().let {
            assertEquals("POST", it.method)
            assertEquals("/v1/verification/session", it.path)
            val sent = it.json()
            assertEquals("+15555550123", sent["number"]!!.jsonPrimitive.content)
            // No push token: with explicitNulls off the key must be absent, not null.
            assertFalse(sent.containsKey("pushToken"))
            assertNull("session endpoints are unauthenticated", it.getHeader("Authorization"))
        }

        enqueue(200, session(allowed = true))   // captcha accepted
        enqueue(200, session(allowed = true))   // code requested
        client.submitCaptcha("signal-hcaptcha.abc.registration.xyz")
        assertEquals(SignalRegistrationState.WaitingForCode("+15555550123", CodeTransport.SMS, wrongCode = false), client.state.value)
        next().let {
            assertEquals("PATCH", it.method)
            assertEquals("/v1/verification/session/sess-1", it.path)
            assertEquals("signal-hcaptcha.abc.registration.xyz", it.json()["captcha"]!!.jsonPrimitive.content)
        }
        next().let {
            assertEquals("POST", it.method)
            assertEquals("/v1/verification/session/sess-1/code", it.path)
            val sent = it.json()
            assertEquals("sms", sent["transport"]!!.jsonPrimitive.content)
            assertEquals("android", sent["client"]!!.jsonPrimitive.content)
        }

        enqueue(200, session(verified = false))  // wrong code is a 200
        client.submitCode("000000")
        assertEquals(SignalRegistrationState.WaitingForCode("+15555550123", CodeTransport.SMS, wrongCode = true), client.state.value)
        next()

        enqueue(200, session(verified = true))
        enqueue(200, """{"uuid":"11111111-2222-3333-4444-555555555555","pni":"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee","number":"+15555550123","storageCapable":false,"reregistration":true}""")
        enqueue(200)  // pre-keys
        enqueue(200)  // profile
        client.submitCode("123456")

        val done = client.state.value as SignalRegistrationState.Registered
        assertTrue(done.preKeysUploaded)
        assertTrue(done.profileWritten)
        assertEquals("the account is handed over for saving exactly once", listOf(done.account), created)
        assertEquals("11111111-2222-3333-4444-555555555555", done.account.aci)
        assertEquals("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", done.account.pni)
        assertEquals("+15555550123", done.account.phoneNumber)
        assertTrue("a phone that registered itself is the primary", done.account.isPrimary)
        assertEquals(64, done.account.accountEntropyPool.length)
        assertEquals(32, Base64.getDecoder().decode(done.account.mediaRootBackupKeyBase64).size)

        next().let {
            assertEquals("PUT", it.method)
            assertEquals("/v1/verification/session/sess-1/code", it.path)
            assertEquals("123456", it.json()["code"]!!.jsonPrimitive.content)
        }
        val register = next()
        assertEquals("POST", register.method)
        assertEquals("/v1/registration", register.path)
        // Basic auth is number:password, and that password is the one stored.
        val auth = String(Base64.getDecoder().decode(register.getHeader("Authorization")!!.removePrefix("Basic ")))
        assertEquals("+15555550123:${done.account.password}", auth)
        val body = register.json()
        assertEquals("sess-1", body["sessionId"]!!.jsonPrimitive.content)
        assertTrue(body["skipDeviceTransfer"]!!.jsonPrimitive.boolean)
        assertTrue(body["requireAtomic"]!!.jsonPrimitive.boolean)
        val attrs = body["accountAttributes"]!!.jsonObject
        assertTrue(attrs["fetchesMessages"]!!.jsonPrimitive.boolean)
        assertEquals(done.account.registrationId, attrs["registrationId"]!!.jsonPrimitive.int)
        assertEquals(done.account.pniRegistrationId, attrs["pniRegistrationId"]!!.jsonPrimitive.int)
        assertEquals(16, Base64.getDecoder().decode(attrs["unidentifiedAccessKey"]!!.jsonPrimitive.content).size)
        assertEquals(SignalPrimary.recoveryPassword(done.account.accountEntropyPool), attrs["recoveryPassword"]!!.jsonPrimitive.content)
        assertTrue(attrs["capabilities"]!!.jsonObject["spqr"]!!.jsonPrimitive.boolean)
        assertFalse(attrs["capabilities"]!!.jsonObject["storage"]!!.jsonPrimitive.boolean)

        // The signed pre-keys really are signed by the identity key sent beside
        // them — the server checks exactly this and answers 422 otherwise.
        for (kind in listOf("aci", "pni")) {
            val identity = IdentityKey(Base64.getDecoder().decode(body["${kind}IdentityKey"]!!.jsonPrimitive.content))
            for (field in listOf("${kind}SignedPreKey", "${kind}PqLastResortPreKey")) {
                val key = body[field]!!.jsonObject
                assertTrue(
                    "$field signature",
                    identity.publicKey.verifySignature(
                        Base64.getDecoder().decode(key["publicKey"]!!.jsonPrimitive.content),
                        Base64.getDecoder().decode(key["signature"]!!.jsonPrimitive.content),
                    ),
                )
                val store = if (field.endsWith("SignedPreKey")) saved.signed else saved.kyber
                assertTrue("$field private half was stored, in the right store", key["keyId"]!!.jsonPrimitive.int in store.keys)
            }
        }

        val preKeys = next()
        assertEquals("/v2/keys?identity=aci", preKeys.path)
        val login = "${done.account.aci}.1:${done.account.password}"
        assertEquals(login, String(Base64.getDecoder().decode(preKeys.getHeader("Authorization")!!.removePrefix("Basic "))))
        val uploaded = preKeys.json()["preKeys"]!!.jsonArray.map { it.jsonObject["keyId"]!!.jsonPrimitive.int }
        assertEquals(100, uploaded.size)
        assertEquals("every uploaded one-time key has its private half stored", uploaded.toSet(), saved.oneTime.keys)

        val profile = next()
        assertEquals("PUT", profile.method)
        assertEquals("/v1/profile", profile.path)
        val profileBody = profile.json()
        // 53-byte name bucket + 12 nonce + 16 tag.
        assertEquals(81, Base64.getDecoder().decode(profileBody["name"]!!.jsonPrimitive.content).size)
        assertNotNull(profileBody["commitment"])
    }

    @Test fun `a registration lock is reported as days to wait, rounded up, and creates no account`() = runBlocking {
        val client = verifiedClient()
        // 6 days and one hour left.
        enqueue(423, """{"timeRemaining":${6L * 86_400_000 + 3_600_000},"svr2Credentials":{"username":"u","password":"p"}}""")
        client.submitCode("123456")
        assertEquals(SignalRegistrationState.RegistrationLocked(daysRemaining = 7), client.state.value)
        assertTrue("no account was created, so none may be saved", created.isEmpty())
        assertTrue("nothing may be stored for an account that was not created", saved.oneTime.isEmpty() && saved.signed.isEmpty())
    }

    @Test fun `a failed profile write after the account exists is still a successful registration`() = runBlocking {
        val client = verifiedClient()
        enqueue(200, """{"uuid":"11111111-2222-3333-4444-555555555555","pni":"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"}""")
        enqueue(500)  // pre-key upload fails
        enqueue(500)  // profile fails
        client.submitCode("123456")
        val done = client.state.value as SignalRegistrationState.Registered
        assertFalse(done.preKeysUploaded)
        assertFalse(done.profileWritten)
        assertEquals("the number typed is kept when the server does not echo one", "+15555550123", done.account.phoneNumber)
        assertEquals("saved even though everything after it failed", listOf(done.account), created)
    }

    @Test fun `the account is saved before the follow-up requests are even sent`() = runBlocking {
        val seenAtFollowUp = ArrayList<Int>()
        val client = SignalRegistrationClient(api, saved, onAccountCreated = { created += it })
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/v1/verification/session" -> MockResponse().setBody(session(allowed = true))
                request.path!!.endsWith("/code") && request.method == "POST" -> MockResponse().setBody(session(allowed = true))
                request.path!!.endsWith("/code") -> MockResponse().setBody(session(verified = true))
                request.path == "/v1/registration" ->
                    MockResponse().setBody("""{"uuid":"11111111-2222-3333-4444-555555555555","pni":"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"}""")
                else -> MockResponse().also { seenAtFollowUp += created.size }
            }
        }
        client.start("+15555550123", "sam")
        client.submitCode("123456")
        assertEquals("pre-key upload and profile write both ran after the save", listOf(1, 1), seenAtFollowUp)
    }

    @Test fun `a session that is already verified goes straight to creating the account`() = runBlocking {
        val client = newClient()
        enqueue(200, session(verified = true))
        enqueue(200, """{"uuid":"11111111-2222-3333-4444-555555555555","pni":"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"}""")
        enqueue(200); enqueue(200)
        client.start("+15555550123", "sam")
        assertTrue(client.state.value is SignalRegistrationState.Registered)
    }

    @Test fun `asking for another code too soon keeps the code screen and the session`() = runBlocking {
        val client = newClient()
        enqueue(200, session(allowed = true))
        enqueue(200, session(allowed = true))
        client.start("+15555550123", "sam")
        enqueue(429, session(allowed = false), mapOf("Retry-After" to "40"))
        client.requestCode(CodeTransport.VOICE)
        assertEquals(
            SignalRegistrationState.WaitingForCode("+15555550123", CodeTransport.SMS, wrongCode = false, tooSoon = true),
            client.state.value,
        )
        // …and the first code still completes the flow.
        enqueue(200, session(verified = true))
        enqueue(200, """{"uuid":"11111111-2222-3333-4444-555555555555","pni":"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"}""")
        enqueue(200); enqueue(200)
        client.submitCode("123456")
        assertTrue(client.state.value is SignalRegistrationState.Registered)
    }

    @Test fun `a push-only challenge is a clear dead end, not a captcha screen`() = runBlocking {
        val client = newClient()
        enqueue(200, session(info = listOf("pushChallenge")))
        client.start("+15555550123", "sam")
        assertEquals(FailReason.UNSUPPORTED_CHALLENGE, (client.state.value as SignalRegistrationState.Failed).reason)
    }

    @Test fun `a rejected captcha asks for the puzzle again and rate limits say how long`() = runBlocking {
        val client = newClient()
        enqueue(200, session(info = listOf("captcha")))
        client.start("+15555550123", "sam")
        enqueue(403, "nope")
        client.submitCaptcha("stale")
        assertEquals(SignalRegistrationState.NeedCaptcha(retry = true), client.state.value)

        enqueue(429, session(), mapOf("Retry-After" to "150"))
        client.submitCaptcha("again")
        val failed = client.state.value as SignalRegistrationState.Failed
        assertEquals(FailReason.RATE_LIMITED, failed.reason)
        assertTrue(failed.message, failed.message.contains("3 min"))
    }

    @Test fun `no network is a retryable failure and reset returns to the start`() = runBlocking {
        server.shutdown()
        val client = newClient()
        client.start("+15555550123", "sam")
        assertEquals(FailReason.NETWORK, (client.state.value as SignalRegistrationState.Failed).reason)
        client.reset()
        assertEquals(SignalRegistrationState.Idle, client.state.value)
    }

    /** A client that has got as far as holding a session the server will verify on the next code. */
    private suspend fun verifiedClient(): SignalRegistrationClient {
        val client = newClient()
        enqueue(200, session(allowed = true))
        enqueue(200, session(allowed = true))
        client.start("+15555550123", "sam")
        next(); next()
        enqueue(200, session(verified = true))
        return client
    }

    // ── pre-key top-up ──────────────────────────────────────────────────

    private val account = SignalAccount(
        aci = "11111111-2222-3333-4444-555555555555", pni = null, phoneNumber = "+15555550123", deviceId = 1,
        password = "pw", identityKeyPairBase64 = "", profileKeyBase64 = "", registrationId = 7,
    )

    @Test fun `nine keys left triggers a batch of a hundred, stored before it is uploaded`() = runBlocking {
        enqueue(200, """{"count":9,"pqCount":0}""")
        enqueue(200)
        val storedAtUploadTime = intArrayOf(-1)
        server.dispatcher = queueThenCount(storedAtUploadTime)
        assertEquals(100, SignalPreKeyMaintainer(api, saved).topUpIfNeeded(account))
        assertEquals(100, saved.oneTime.size)
        assertEquals("keys must already be stored when the upload reaches the server", 100, storedAtUploadTime[0])
    }

    @Test fun `ten keys left uploads nothing`() = runBlocking {
        enqueue(200, """{"count":10,"pqCount":0}""")
        assertEquals(0, SignalPreKeyMaintainer(api, saved).topUpIfNeeded(account))
        assertEquals(1, server.requestCount)
        assertTrue(saved.oneTime.isEmpty())
    }

    @Test fun `a failed count check changes nothing`() = runBlocking {
        enqueue(401)
        assertNull(SignalPreKeyMaintainer(api, saved).topUpIfNeeded(account))
        assertTrue(saved.oneTime.isEmpty())
    }

    private fun queueThenCount(out: IntArray) = object : okhttp3.mockwebserver.Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse =
            if (request.method == "GET") MockResponse().setBody("""{"count":9,"pqCount":0}""")
            else MockResponse().also { out[0] = saved.oneTime.size }
    }

    class RecordingSink : SignalRegistrationClient.PreKeySink {
        val signed = HashMap<Int, ByteArray>()
        val kyber = HashMap<Int, ByteArray>()
        val oneTime = HashMap<Int, ByteArray>()
        override fun putSignedPreKey(id: Int, bytes: ByteArray) { signed[id] = bytes }
        override fun putKyberPreKey(id: Int, bytes: ByteArray) { kyber[id] = bytes }
        override fun putPreKey(id: Int, bytes: ByteArray) { oneTime[id] = bytes }
    }
}
