package com.offline.dpadmessenger.backend.signal

import kotlinx.serialization.Serializable

/**
 * Credentials + state required to act as a Signal device after linking.
 *
 * Mirrors the fields Signal-Android's [TextSecurePreferences] persists
 * after linking, and the fields mautrix-signal's `pkg/signalmeow/types`
 * carries per-account.
 *
 * @param aci the Account UUID — Signal's primary account identifier.
 * @param pni the Phone Number Identity UUID — Signal's number-rotation
 *            companion to ACI introduced in late 2022.
 * @param pni null for an account with no phone number (linked via `nopni2`).
 * @param phoneNumber E.164 phone number bound to this account, or "" for an
 *                 account with no phone number. Use `ifBlank { null }` where
 *                 a real number is required (sealed-sender localE164).
 * @param deviceId integer assigned by the primary device during linking
 *                 (1 = primary, 2+ = secondary devices).
 * @param password random password chosen by us during provisioning;
 *                 used to authenticate to chat.signal.org with HTTP Basic.
 * @param identityKeyPairBase64 the long-term identity key (PRIVATE half
 *                 included). Encrypt-at-rest is mandatory.
 * @param profileKeyBase64 the user's Signal profile key (32 bytes).
 * @param registrationId per-device registration id used in prekey ops.
 */
@Serializable
data class SignalAccount(
    val aci: String,
    val pni: String?,
    val phoneNumber: String,
    val deviceId: Int,
    val password: String,
    val identityKeyPairBase64: String,
    val profileKeyBase64: String,
    val registrationId: Int,
    /** Separate registration id for the PNI (Phone Number Identity) keys.
     *  Signal's server requires both to be non-zero and unique. */
    val pniRegistrationId: Int = 0,
    /** Base64-encoded serialized [IdentityKeyPair] for the PNI side. */
    val pniIdentityKeyPairBase64: String = "",
    /**
     * The account's Account Entropy Pool, delivered in the ProvisionMessage at
     * link time. This is the root secret from which the **master key** and, in
     * turn, the **Storage Service key** are derived — the prerequisite for
     * Storage Service contact sync (fetching the account's unified recipient
     * list: ACI ∪ PNI ∪ E.164 ∪ your saved contact name, for every contact).
     *
     * Empty for accounts linked before this field was captured — those must
     * re-link to populate it. Never leaves the device.
     */
    val accountEntropyPool: String = "",
    /**
     * Base64 of the ProvisionMessage `authCredentialSalt` (16 bytes). Only sent
     * for accounts with no PNI; needed to build group auth credentials for
     * them (`receiveAuthCredentialWithoutPni`, which libsignal-android 0.86.5
     * doesn't have yet). Captured now so those users won't need to re-link
     * once groups are wired up for numberless accounts. Empty otherwise.
     */
    val authCredentialSaltBase64: String = "",
    /**
     * Base64 of the 32-byte media-root backup key. Only a PRIMARY has one to
     * give: it is a field of the ProvisionMessage sent to a device being linked
     * (Signal-Android's `LinkDeviceApi.linkDevice` always sends it), and it has
     * to be the same value for every device linked, so it is made once at
     * registration and kept. Empty on an account that was itself linked, which
     * never needs it.
     */
    val mediaRootBackupKeyBase64: String = "",
) {
    /**
     * True when this phone is the account's primary device — it registered the
     * phone number itself instead of being linked from a smartphone. Signal
     * numbers the primary 1 and every linked device 2 and up, so this is not a
     * second flag that could disagree with [deviceId].
     *
     * What changes when it is true: nobody else will replenish pre-keys or
     * unlink a lost device for this account, a rejected login means the number
     * was registered somewhere else (not "re-link me"), and this phone may link
     * and unlink other devices.
     */
    val isPrimary: Boolean get() = deviceId == PRIMARY_DEVICE_ID

    companion object {
        const val PRIMARY_DEVICE_ID = 1
    }
}
