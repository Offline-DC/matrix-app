package com.offline.dpadmessenger.backend.signal

import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Keeps the server stocked with one-time pre-keys for this device.
 *
 * Every first message from a new contact consumes one of the 100 one-time
 * pre-keys uploaded at link/registration time. Nothing in this module ever
 * uploaded a second batch: `SignalChatWebSocket`'s own header lists "prekey
 * top-up" among the things it does not do. A linked device gets away with that
 * for a long while, because senders fall back to the signed pre-key when the
 * one-time ones run out and most conversations start on the smartphone anyway.
 * A primary is the only device a new contact can reach, so it should not run
 * dry — and the fix is the same call for both, so this runs for every account,
 * once each time [SignalRepository] builds (not on every reconnect).
 *
 * Threshold and batch are Signal-Android's (`PreKeysSyncJob.ONE_TIME_PREKEY_MINIMUM`
 * = 10, `PreKeyUtil.BATCH_SIZE` = 100).
 *
 * What this does NOT do: rotate the signed pre-key or the Kyber last-resort key
 * (upstream does both every two days). Rotation needs the old keys kept for a
 * grace period and marked by age, which the flat id→bytes pre-key store here
 * cannot express yet. Not rotating costs forward secrecy on the first message
 * of a session, not deliverability; it is listed as open work in the plan.
 */
class SignalPreKeyMaintainer(
    private val api: SignalRegistrationApi,
    private val sink: SignalRegistrationClient.PreKeySink,
) {
    /** @return how many keys were uploaded (0 = stock was fine), or null if the check or upload failed. */
    suspend fun topUpIfNeeded(account: SignalAccount): Int? {
        val login = "${account.aci}.${account.deviceId}"
        val counts = (api.getPreKeyCounts(login, account.password, "aci") as? RegResult.Ok)?.value ?: return null
        if (counts.count >= MINIMUM) return 0
        val fresh = SignalRegistrationClient.newOneTimePreKeys(SignalRegistrationClient.ONE_TIME_BATCH)
        // Store BEFORE uploading. The other order has a window where the server
        // is handing out a key whose private half was never written down, and a
        // message encrypted to it can never be read.
        fresh.forEach { sink.putPreKey(it.id, it.serialize()) }
        val uploaded = api.uploadOneTimePreKeys(login, account.password, "aci", fresh.map { it.json() })
        return if (uploaded is RegResult.Ok) fresh.size else null
    }

    companion object {
        const val MINIMUM = 10
    }
}

/** A row for the "linked devices" screen. */
data class NamedDevice(val id: Int, val name: String, val lastSeenMs: Long)

/** What happened when the user scanned a QR to link another device. */
enum class LinkOutcome {
    /** The new device has the account keys and is finishing on its own. */
    SENT,
    /** The QR was not a Signal link code. */
    NOT_A_LINK_CODE,
    /** Nobody is listening for that code any more — it changes every minute or so. Scan the fresh one. */
    CODE_EXPIRED,
    /** The account already has as many linked devices as Signal allows. */
    TOO_MANY_DEVICES,
    FAILED,
}

/**
 * The primary's side of "linked devices": list them, unlink one, link a new one.
 *
 * Only meaningful when [account] is the primary — Signal refuses all three to a
 * linked device, and [link] would have nothing truthful to send.
 */
class SignalDeviceLinker(
    private val api: SignalRegistrationApi,
    private val account: SignalAccount,
) {
    private val login = "${account.aci}.${account.deviceId}"

    /** Other devices on the account (this phone is left out), or null if the list could not be fetched. */
    suspend fun list(): List<NamedDevice>? {
        val devices = (api.getDevices(login, account.password) as? RegResult.Ok)?.value ?: return null
        val identity = runCatching { IdentityKeyPair(Base64.getDecoder().decode(account.identityKeyPairBase64)) }.getOrNull()
        return devices
            .filter { it.id != account.deviceId }
            .map { d ->
                val name = d.name?.let { enc -> identity?.let { decryptDeviceName(enc, it) } }
                NamedDevice(d.id, name?.takeIf { it.isNotBlank() } ?: "device ${d.id}", d.lastSeen)
            }
    }

    suspend fun unlink(deviceId: Int): Boolean {
        require(deviceId != account.deviceId) { "a device cannot unlink itself this way" }
        return api.removeDevice(login, account.password, deviceId) is RegResult.Ok
    }

    /** [qrText] is whatever the camera read off the other device's screen. */
    suspend fun link(qrText: String): LinkOutcome {
        val target = SignalPrimary.parseLinkUri(qrText) ?: return LinkOutcome.NOT_A_LINK_CODE
        val code = when (val r = api.getProvisioningCode(login, account.password)) {
            is RegResult.Ok -> r.value.verificationCode
            is RegResult.Http -> return if (r.code == 411) LinkOutcome.TOO_MANY_DEVICES else LinkOutcome.FAILED
            is RegResult.Failed -> return LinkOutcome.FAILED
        }
        val envelope = SignalPrimary.provisionEnvelope(target, SignalPrimary.provisionMessage(account, code))
        return when (val r = api.sendProvisioningMessage(login, account.password, target.address, envelope)) {
            is RegResult.Ok -> LinkOutcome.SENT
            is RegResult.Http -> if (r.code == 404) LinkOutcome.CODE_EXPIRED else LinkOutcome.FAILED
            is RegResult.Failed -> LinkOutcome.FAILED
        }
    }

    companion object {
        /**
         * Open a device name as written by [SignalDeviceName.encrypt] (and by
         * every official client): a three-field protobuf — ephemeral public
         * key, synthetic IV, ciphertext — sealed to the account identity key.
         * Null on anything unexpected; the caller falls back to "device N",
         * because a name is decoration and must never stop the list showing.
         */
        internal fun decryptDeviceName(base64Name: String, identity: IdentityKeyPair): String? = runCatching {
            val raw = runCatching { Base64.getDecoder().decode(base64Name) }.getOrElse { Base64.getUrlDecoder().decode(base64Name) }
            val fields = parseBytesFields(raw)
            val ephemeral = ECPublicKey(fields[1] ?: return null)
            val syntheticIv = fields[2] ?: return null
            val ciphertext = fields[3] ?: return null
            val master = identity.privateKey.calculateAgreement(ephemeral)
            val cipherKey = hmac(hmac(master, "cipher".toByteArray()), syntheticIv)
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(cipherKey, "AES"), IvParameterSpec(ByteArray(16)))
            val plaintext = cipher.doFinal(ciphertext)
            // The synthetic IV doubles as the MAC: recompute and compare.
            val expectedIv = hmac(hmac(master, "auth".toByteArray()), plaintext).copyOfRange(0, 16)
            if (!java.security.MessageDigest.isEqual(expectedIv, syntheticIv)) return null
            String(plaintext, Charsets.UTF_8)
        }.getOrNull()

        private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

        /** Length-delimited fields of a flat protobuf, by field number. Enough for DeviceName; not a general parser. */
        private fun parseBytesFields(raw: ByteArray): Map<Int, ByteArray> {
            val out = HashMap<Int, ByteArray>()
            var i = 0
            fun varint(): Int {
                var shift = 0
                var result = 0
                while (true) {
                    val b = raw[i++].toInt() and 0xFF
                    result = result or ((b and 0x7F) shl shift)
                    if (b and 0x80 == 0) return result
                    shift += 7
                }
            }
            while (i < raw.size) {
                val tag = varint()
                check(tag and 7 == 2) { "unexpected wire type" }
                val len = varint()
                out[tag ushr 3] = raw.copyOfRange(i, i + len)
                i += len
            }
            return out
        }
    }
}

/**
 * The profile name of a freshly registered account whose first profile write
 * did not reach Signal. Kept so a later launch can write it
 * ([SignalRepository]); cleared once one succeeds. Plain preferences: it is a
 * display name the user typed, not a secret.
 */
object SignalPendingProfile {
    private const val FILE = "dpad_signal_pending_profile"
    private const val KEY = "name"
    fun set(context: android.content.Context, name: String) {
        context.getSharedPreferences(FILE, android.content.Context.MODE_PRIVATE).edit().putString(KEY, name).apply()
    }
    fun get(context: android.content.Context): String? =
        context.getSharedPreferences(FILE, android.content.Context.MODE_PRIVATE).getString(KEY, null)?.takeIf { it.isNotBlank() }
    fun clear(context: android.content.Context) {
        context.getSharedPreferences(FILE, android.content.Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }
}
