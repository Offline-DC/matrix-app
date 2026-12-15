package com.offline.dpadmessenger.backend.signal

import com.google.protobuf.ByteString
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.ServiceId
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.signal.libsignal.zkgroup.profiles.ProfileKey
import org.whispersystems.signalservice.internal.push.ProvisioningProtos
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Everything a brand-new PRIMARY device has to invent for itself.
 *
 * A linked device is handed its identity keys, profile key and account entropy
 * pool by the smartphone that links it ([SignalProvisioningClient.registerDevice]).
 * A primary has nobody to ask, so it generates all of them, and from then on it
 * is the only place they exist: there is no Signal PIN / SVR backup in this
 * client yet, so wiping the phone loses the account's identity for good and the
 * user re-registers as a stranger with a new safety number. The warning screen
 * the launcher shows before registration says so.
 *
 * Kept free of `android.*` so the whole thing runs in a JVM unit test — which
 * is why it does not reuse [SignalKeys], whose base64 goes through
 * `android.util.Base64`.
 */
class PrimaryKeyMaterial(
    val aciIdentity: IdentityKeyPair,
    val pniIdentity: IdentityKeyPair,
    val registrationId: Int,
    val pniRegistrationId: Int,
    val aciSignedPreKey: SignedPreKeyRecord,
    val pniSignedPreKey: SignedPreKeyRecord,
    val aciKyberPreKey: KyberPreKeyRecord,
    val pniKyberPreKey: KyberPreKeyRecord,
    val profileKey: ByteArray,
    val accountEntropyPool: String,
    val mediaRootBackupKey: ByteArray,
    val password: String,
) {
    companion object {
        fun generate(random: SecureRandom = SecureRandom()): PrimaryKeyMaterial {
            val aci = IdentityKeyPair.generate()
            val pni = IdentityKeyPair.generate()
            return PrimaryKeyMaterial(
                aciIdentity = aci,
                pniIdentity = pni,
                // Signal's registration ids are 14-bit and non-zero; ACI and PNI
                // each get their own (the server rejects a zero).
                registrationId = 1 + random.nextInt(16379),
                pniRegistrationId = 1 + random.nextInt(16379),
                aciSignedPreKey = signedPreKey(aci, keyId(random)),
                pniSignedPreKey = signedPreKey(pni, keyId(random)),
                aciKyberPreKey = kyberPreKey(aci, keyId(random)),
                pniKyberPreKey = kyberPreKey(pni, keyId(random)),
                profileKey = ByteArray(32).also(random::nextBytes),
                accountEntropyPool = org.signal.libsignal.messagebackup.AccountEntropyPool.generate(),
                mediaRootBackupKey = ByteArray(32).also(random::nextBytes),
                // 18 random bytes, like the linked-device path; this string is
                // the account's login password from now on.
                password = Base64.getEncoder().withoutPadding().encodeToString(ByteArray(18).also(random::nextBytes)),
            )
        }

        private fun keyId(random: SecureRandom): Int = 1 + random.nextInt(0xFFFFFE)

        private fun signedPreKey(identity: IdentityKeyPair, id: Int): SignedPreKeyRecord {
            val pair = ECKeyPair.generate()
            val signature = identity.privateKey.calculateSignature(pair.publicKey.serialize())
            return SignedPreKeyRecord(id, System.currentTimeMillis(), pair, signature)
        }

        private fun kyberPreKey(identity: IdentityKeyPair, id: Int): KyberPreKeyRecord {
            val pair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
            val signature = identity.privateKey.calculateSignature(pair.publicKey.serialize())
            return KyberPreKeyRecord(id, System.currentTimeMillis(), pair, signature)
        }
    }

    /** The `POST /v1/registration` body for these keys, once [sessionId] is verified. */
    fun registerBody(sessionId: String): RegisterAccountBody = RegisterAccountBody(
        sessionId = sessionId,
        accountAttributes = PrimaryAccountAttributes(
            registrationId = registrationId,
            pniRegistrationId = pniRegistrationId,
            unidentifiedAccessKey = b64(ProfileKey(profileKey).deriveAccessKey()),
            recoveryPassword = SignalPrimary.recoveryPassword(accountEntropyPool),
        ),
        // Signal-Android sends the two identity keys unpadded and everything
        // else padded. The server reads both; matching it byte for byte just
        // removes a variable if a registration is ever refused.
        aciIdentityKey = Base64.getEncoder().withoutPadding().encodeToString(aciIdentity.publicKey.serialize()),
        pniIdentityKey = Base64.getEncoder().withoutPadding().encodeToString(pniIdentity.publicKey.serialize()),
        aciSignedPreKey = aciSignedPreKey.json(),
        pniSignedPreKey = pniSignedPreKey.json(),
        aciPqLastResortPreKey = aciKyberPreKey.json(),
        pniPqLastResortPreKey = pniKyberPreKey.json(),
    )

    /** The account as it is stored once the server has answered with its ACI and PNI. */
    fun toAccount(response: RegisterAccountResponse, e164: String): SignalAccount = SignalAccount(
        aci = response.aci,
        pni = response.pni,
        phoneNumber = response.number ?: e164,
        deviceId = SignalAccount.PRIMARY_DEVICE_ID,
        password = password,
        identityKeyPairBase64 = b64(aciIdentity.serialize()),
        profileKeyBase64 = b64(profileKey),
        registrationId = registrationId,
        pniRegistrationId = pniRegistrationId,
        pniIdentityKeyPairBase64 = b64(pniIdentity.serialize()),
        accountEntropyPool = accountEntropyPool,
        mediaRootBackupKeyBase64 = b64(mediaRootBackupKey),
    )
}

internal fun SignedPreKeyRecord.json() = SignedPreKeyJson(id, b64(keyPair.publicKey.serialize()), b64(signature))
internal fun KyberPreKeyRecord.json() = SignedPreKeyJson(id, b64(keyPair.publicKey.serialize()), b64(signature))
internal fun PreKeyRecord.json() = OneTimePreKeyJson(id, b64(keyPair.publicKey.serialize()))

private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

/** Derivations and message-building that only a primary device does. */
object SignalPrimary {

    /**
     * The registration recovery password: `HMAC-SHA256(masterKey, "Registration
     * Recovery")`, base64 — Signal-Android's `MasterKey.deriveRegistrationRecoveryPassword`.
     * The master key itself comes from the account entropy pool through
     * libsignal, the same call [SignalStorageCrypto.masterKeyFromAep] makes.
     */
    fun recoveryPassword(accountEntropyPool: String): String {
        val masterKey = org.signal.libsignal.messagebackup.AccountEntropyPool.deriveSvrKey(accountEntropyPool.lowercase())
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(masterKey, "HmacSHA256"))
        return b64(mac.doFinal("Registration Recovery".toByteArray(Charsets.UTF_8)))
    }

    // ── Profile ─────────────────────────────────────────────────────────

    /**
     * Build the versioned profile write for [name].
     *
     * A profile is not optional for a primary. The `commitment` is what lets
     * anyone hold a profile-key credential for this account, and group
     * membership is built on those; and without a name everyone this user
     * messages sees a bare phone number. A linked device never does this — the
     * smartphone already has.
     *
     * Layout is Signal-Android's `ProfileApi.setVersionedProfile` +
     * `ProfileCipher`: each field is AES-256-GCM under the profile key with a
     * random 12-byte nonce in front, and the plaintext is zero-padded to a
     * fixed bucket so the ciphertext length says nothing about the name.
     */
    fun profileWrite(aci: String, profileKey: ByteArray, name: String, random: SecureRandom = SecureRandom()): ProfileWriteBody {
        val key = ProfileKey(profileKey)
        val serviceId = ServiceId.Aci(UUID.fromString(aci))
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        require(nameBytes.size <= NAME_BUCKET_LARGE) { "profile name too long" }
        val nameBucket = if (nameBytes.size <= NAME_BUCKET_SMALL) NAME_BUCKET_SMALL else NAME_BUCKET_LARGE
        return ProfileWriteBody(
            version = key.getProfileKeyVersion(serviceId).serialize(),
            name = b64(profileEncrypt(profileKey, nameBytes, nameBucket, random)),
            about = b64(profileEncrypt(profileKey, ByteArray(0), ABOUT_BUCKET, random)),
            aboutEmoji = b64(profileEncrypt(profileKey, ByteArray(0), EMOJI_BUCKET, random)),
            // "Share my number": false, Signal's own default. One padded byte.
            phoneNumberSharing = b64(profileEncrypt(profileKey, byteArrayOf(0), 1, random)),
            commitment = b64(key.getCommitment(serviceId).serialize()),
        )
    }

    internal fun profileEncrypt(profileKey: ByteArray, input: ByteArray, paddedLength: Int, random: SecureRandom): ByteArray {
        val padded = input.copyOf(paddedLength)
        val nonce = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(profileKey, "AES"), GCMParameterSpec(128, nonce))
        return nonce + cipher.doFinal(padded)
    }

    private const val NAME_BUCKET_SMALL = 53
    private const val NAME_BUCKET_LARGE = 257
    private const val ABOUT_BUCKET = 128
    private const val EMOJI_BUCKET = 32

    // ── Linking another device to this account ──────────────────────────

    /** What a device that wants to be linked shows in its QR. */
    class LinkTarget(val address: String, val publicKey: ECPublicKey)

    /**
     * Parse the QR a new device shows — `sgnl://linkdevice?uuid=…&pub_key=…`
     * (Signal Desktop and the iPad app; this module's own link screen makes the
     * same thing). Null for anything else. Being strict about the host matters:
     * Signal has other `sgnl://` QR codes that also carry a public key (a phone
     * asking to have a whole account moved to it shows one), and answering one
     * of those with this account's identity keys would be handing them to the
     * wrong protocol.
     */
    fun parseLinkUri(text: String): LinkTarget? = runCatching {
        val uri = URI(text.trim())
        if (!uri.scheme.equals("sgnl", ignoreCase = true) || !uri.host.equals("linkdevice", ignoreCase = true)) return null
        val query = (uri.rawQuery ?: return null).split('&').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) null else part.substring(0, eq) to URLDecoder.decode(part.substring(eq + 1), "UTF-8")
        }.toMap()
        val address = query["uuid"]?.takeIf { it.isNotBlank() } ?: return null
        // URLDecoder turns a literal '+' into a space; base64 has '+', and some
        // clients do not percent-encode it. Undo that before decoding.
        val keyText = (query["pub_key"] ?: return null).replace(' ', '+')
        val keyBytes = runCatching { Base64.getDecoder().decode(keyText) }
            .getOrElse { Base64.getUrlDecoder().decode(keyText) }
        LinkTarget(address, ECPublicKey(keyBytes))
    }.getOrNull()

    /**
     * The message that turns a new device into a member of this account: both
     * identity key pairs, the profile key, the account entropy pool, and the
     * one-time [provisioningCode] the server issued for this link.
     *
     * Field for field what Signal-Android's `LinkDeviceApi.linkDevice` sends,
     * minus `ephemeralBackupKey` — that one tells the new device a copy of the
     * message history is being uploaded for it, and this client has no history
     * transfer, so the new device starts empty.
     */
    fun provisionMessage(account: SignalAccount, provisioningCode: String): ByteArray {
        require(account.isPrimary) { "only the primary device can link another" }
        val aci = IdentityKeyPair(Base64.getDecoder().decode(account.identityKeyPairBase64))
        val builder = ProvisioningProtos.ProvisionMessage.newBuilder()
            .setAciIdentityKeyPublic(ByteString.copyFrom(aci.publicKey.serialize()))
            .setAciIdentityKeyPrivate(ByteString.copyFrom(aci.privateKey.serialize()))
            .setAci(account.aci)
            .setAciBinary(ByteString.copyFrom(uuidBytes(account.aci)))
            .setProvisioningCode(provisioningCode)
            .setProfileKey(ByteString.copyFrom(Base64.getDecoder().decode(account.profileKeyBase64)))
            .setProvisioningVersion(ProvisioningProtos.ProvisioningVersion.CURRENT_VALUE)
            .setAccountEntropyPool(account.accountEntropyPool)
        if (account.mediaRootBackupKeyBase64.isNotEmpty()) {
            builder.setMediaRootBackupKey(ByteString.copyFrom(Base64.getDecoder().decode(account.mediaRootBackupKeyBase64)))
        }
        // Phone-number data goes all together or not at all, as upstream does:
        // a device given a PNI but no PNI key (or the reverse) cannot use either.
        val pni = account.pni?.removePrefix("PNI:")
        if (pni != null && account.phoneNumber.isNotBlank() && account.pniIdentityKeyPairBase64.isNotEmpty()) {
            val pniKeys = IdentityKeyPair(Base64.getDecoder().decode(account.pniIdentityKeyPairBase64))
            builder
                .setPniIdentityKeyPublic(ByteString.copyFrom(pniKeys.publicKey.serialize()))
                .setPniIdentityKeyPrivate(ByteString.copyFrom(pniKeys.privateKey.serialize()))
                .setPni(pni)
                .setPniBinary(ByteString.copyFrom(uuidBytes(pni)))
                .setNumber(account.phoneNumber)
        }
        return builder.build().toByteArray()
    }

    /** Seal [provisionMessage] to [target] and wrap it as the `ProvisionEnvelope` the server relays. */
    fun provisionEnvelope(target: LinkTarget, provisionMessage: ByteArray): ByteArray {
        val sealed = ProvisioningCipher.encrypt(target.publicKey, provisionMessage)
        return ProvisioningProtos.ProvisionEnvelope.newBuilder()
            .setPublicKey(ByteString.copyFrom(sealed.ephemeralPublicKey))
            .setBody(ByteString.copyFrom(sealed.body))
            .build()
            .toByteArray()
    }

    private fun uuidBytes(uuid: String): ByteArray {
        val u = UUID.fromString(uuid)
        return ByteBuffer.allocate(16).putLong(u.mostSignificantBits).putLong(u.leastSignificantBits).array()
    }
}
