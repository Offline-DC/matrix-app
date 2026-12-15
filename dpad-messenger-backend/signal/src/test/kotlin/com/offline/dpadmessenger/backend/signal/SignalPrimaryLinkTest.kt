package com.offline.dpadmessenger.backend.signal

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.whispersystems.signalservice.internal.push.ProvisioningProtos
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Linking another device to an account this phone is the PRIMARY of.
 *
 * **Level:** real crypto, real protobufs, local HTTP server.
 *
 * The test that carries the most weight is the round trip: what
 * [SignalPrimary.provisionEnvelope] seals is opened with [ProvisioningCipher.decrypt],
 * which is the code this module already uses — against real Signal primaries,
 * on a phone — when IT is the device being linked. So "our own link screen
 * could be linked by this" is checked for real. Signal Desktop reading it is
 * inferred from that, not tested.
 */
class SignalPrimaryLinkTest {

    private lateinit var server: MockWebServer
    private lateinit var api: SignalRegistrationApi

    @Before fun up() {
        server = MockWebServer().apply { start() }
        api = SignalRegistrationApi(OkHttpClient(), server.url("/").toString().trimEnd('/'))
    }

    @After fun down() = server.shutdown()

    private val keys = PrimaryKeyMaterial.generate()
    private val account = keys.toAccount(
        RegisterAccountResponse(aci = "11111111-2222-3333-4444-555555555555", pni = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
        "+15555550123",
    )

    private fun qrFor(newDevice: ECKeyPair, address: String = "prov-address-1") =
        "sgnl://linkdevice?uuid=${URLEncoder.encode(address, "UTF-8")}&pub_key=" +
            URLEncoder.encode(Base64.getEncoder().encodeToString(newDevice.publicKey.serialize()), "UTF-8") +
            "&capabilities=backup5"

    @Test fun `the device being linked can open what the primary sends and finds the whole account in it`() {
        val newDevice = ECKeyPair.generate()
        val target = SignalPrimary.parseLinkUri(qrFor(newDevice))!!
        assertEquals("prov-address-1", target.address)

        val envelopeBytes = SignalPrimary.provisionEnvelope(target, SignalPrimary.provisionMessage(account, "code-42"))
        val envelope = ProvisioningProtos.ProvisionEnvelope.parseFrom(envelopeBytes)
        val plaintext = ProvisioningCipher(newDevice.privateKey).decrypt(envelope.publicKey.toByteArray(), envelope.body.toByteArray())
        val msg = ProvisioningProtos.ProvisionMessage.parseFrom(plaintext)

        assertEquals("code-42", msg.provisioningCode)
        assertEquals(account.aci, msg.aci)
        assertEquals(16, msg.aciBinary.size())
        assertEquals("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", msg.pni)
        assertEquals("+15555550123", msg.number)
        assertEquals(account.accountEntropyPool, msg.accountEntropyPool)
        assertArrayEquals(keys.profileKey, msg.profileKey.toByteArray())
        assertArrayEquals(keys.mediaRootBackupKey, msg.mediaRootBackupKey.toByteArray())
        assertArrayEquals(keys.aciIdentity.privateKey.serialize(), msg.aciIdentityKeyPrivate.toByteArray())
        assertArrayEquals(keys.pniIdentity.publicKey.serialize(), msg.pniIdentityKeyPublic.toByteArray())
        assertFalse("no history transfer is offered, so no backup key may be promised", msg.hasEphemeralBackupKey())
    }

    @Test fun `a different device cannot open it`() {
        val target = SignalPrimary.parseLinkUri(qrFor(ECKeyPair.generate()))!!
        val envelope = ProvisioningProtos.ProvisionEnvelope.parseFrom(
            SignalPrimary.provisionEnvelope(target, SignalPrimary.provisionMessage(account, "c")),
        )
        val opened = runCatching {
            ProvisioningCipher(ECKeyPair.generate().privateKey).decrypt(envelope.publicKey.toByteArray(), envelope.body.toByteArray())
        }
        assertTrue(opened.isFailure)
    }

    @Test fun `only a linkdevice QR is a link code`() {
        val key = URLEncoder.encode(Base64.getEncoder().encodeToString(ECKeyPair.generate().publicKey.serialize()), "UTF-8")
        assertNotNull(SignalPrimary.parseLinkUri("sgnl://linkdevice?uuid=a&pub_key=$key"))
        assertNotNull("leading/trailing whitespace from a scanner", SignalPrimary.parseLinkUri("  sgnl://linkdevice?uuid=a&pub_key=$key\n"))
        // Same shape, different purpose: must not be answered with account keys.
        assertNull(SignalPrimary.parseLinkUri("sgnl://rereg?uuid=a&pub_key=$key"))
        assertNull(SignalPrimary.parseLinkUri("https://signal.org/linkdevice?uuid=a&pub_key=$key"))
        assertNull(SignalPrimary.parseLinkUri("sgnl://linkdevice?uuid=a"))
        assertNull(SignalPrimary.parseLinkUri("sgnl://linkdevice?uuid=a&pub_key=not-a-key"))
        assertNull(SignalPrimary.parseLinkUri("otpauth://totp/x?secret=ABC"))
    }

    @Test fun `a linked device has nothing to give and refuses to try`() {
        val linked = account.copy(deviceId = 2)
        assertFalse(linked.isPrimary)
        assertTrue(runCatching { SignalPrimary.provisionMessage(linked, "c") }.isFailure)
    }

    @Test fun `linking fetches a code, then posts the envelope to the address from the QR`() = runBlocking {
        val newDevice = ECKeyPair.generate()
        server.enqueue(MockResponse().setBody("""{"verificationCode":"vc-9","tokenIdentifier":"tok"}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        assertEquals(LinkOutcome.SENT, SignalDeviceLinker(api, account).link(qrFor(newDevice, "addr/with slash")))

        val code = server.takeRequest()
        assertEquals("GET", code.method)
        assertEquals("/v1/devices/provisioning/code", code.path)
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/v1/provisioning/addr%2Fwith+slash", put.path)
        val envelope = ProvisioningProtos.ProvisionEnvelope.parseFrom(
            Base64.getDecoder().decode(Json.parseToJsonElement(put.body.readUtf8()).jsonObject["body"]!!.jsonPrimitive.content),
        )
        val msg = ProvisioningProtos.ProvisionMessage.parseFrom(
            ProvisioningCipher(newDevice.privateKey).decrypt(envelope.publicKey.toByteArray(), envelope.body.toByteArray()),
        )
        assertEquals("the code the server just issued is the one sent", "vc-9", msg.provisioningCode)
    }

    @Test fun `each way linking can fail gets its own outcome, and a non-link QR never touches the network`() = runBlocking {
        val linker = SignalDeviceLinker(api, account)
        assertEquals(LinkOutcome.NOT_A_LINK_CODE, linker.link("otpauth://totp/x"))
        assertEquals(0, server.requestCount)

        server.enqueue(MockResponse().setResponseCode(411))
        assertEquals(LinkOutcome.TOO_MANY_DEVICES, linker.link(qrFor(ECKeyPair.generate())))

        server.enqueue(MockResponse().setBody("""{"verificationCode":"v"}"""))
        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals(LinkOutcome.CODE_EXPIRED, linker.link(qrFor(ECKeyPair.generate())))
    }

    @Test fun `the device list leaves this phone out, opens names it can, and survives ones it cannot`() = runBlocking {
        val identity = keys.aciIdentity
        val good = encryptDeviceName("sam's laptop", identity)
        server.enqueue(
            MockResponse().setBody(
                """{"devices":[{"id":1,"name":null,"lastSeen":1,"created":1},""" +
                    """{"id":2,"name":"$good","lastSeen":5,"created":2,"registrationId":3},""" +
                    """{"id":3,"name":"AAAA","lastSeen":6,"created":3}]}""",
            ),
        )
        val list = SignalDeviceLinker(api, account).list()!!
        assertEquals(listOf(NamedDevice(2, "sam's laptop", 5), NamedDevice(3, "device 3", 6)), list)
        assertEquals("/v1/devices", server.takeRequest().path)
    }

    @Test fun `unlink deletes that device and will not target this phone`() = runBlocking {
        val linker = SignalDeviceLinker(api, account)
        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(linker.unlink(2))
        server.takeRequest().let {
            assertEquals("DELETE", it.method)
            assertEquals("/v1/devices/2", it.path)
        }
        assertTrue(runCatching { linker.unlink(1) }.isFailure)
        assertEquals(1, server.requestCount)
    }

    @Test fun `a profile name written here can be read back by the module's own profile reader`() {
        val write = SignalPrimary.profileWrite(account.aci, keys.profileKey, "sam b")
        val name = SignalProfileCipher.decryptName(Base64.getDecoder().decode(write.name), keys.profileKey)
        assertEquals("sam b", name)
        // Long names move to the larger bucket instead of failing or truncating.
        val long = "x".repeat(60)
        val longWrite = SignalPrimary.profileWrite(account.aci, keys.profileKey, long)
        assertEquals(257 + 28, Base64.getDecoder().decode(longWrite.name).size)
        assertEquals(write.version, longWrite.version)
        assertEquals("the commitment depends only on key and account", write.commitment, longWrite.commitment)
    }

    /**
     * Test-side copy of the DeviceName construction (what [SignalDeviceName.encrypt]
     * and the official clients produce), built with java.util.Base64 because the
     * production encryptor goes through android.util.Base64. Independent of
     * [SignalDeviceLinker.decryptDeviceName] in direction, though not in author.
     */
    private fun encryptDeviceName(name: String, identity: IdentityKeyPair): String {
        fun hmac(k: ByteArray, d: ByteArray) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(k, "HmacSHA256")) }.doFinal(d)
        val plaintext = name.toByteArray()
        val ephemeral = ECKeyPair.generate()
        val master = ephemeral.privateKey.calculateAgreement(identity.publicKey.publicKey)
        val iv = hmac(hmac(master, "auth".toByteArray()), plaintext).copyOfRange(0, 16)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(hmac(hmac(master, "cipher".toByteArray()), iv), "AES"), IvParameterSpec(ByteArray(16)))
        val out = ByteArrayOutputStream()
        for ((field, bytes) in listOf(1 to ephemeral.publicKey.serialize(), 2 to iv, 3 to cipher.doFinal(plaintext))) {
            out.write((field shl 3) or 2); out.write(bytes.size); out.write(bytes)
        }
        return Base64.getEncoder().withoutPadding().encodeToString(out.toByteArray())
    }
}
