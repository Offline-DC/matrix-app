package com.offline.dpadmessenger.backend.signal

import android.content.Context
import android.util.Log
import com.offline.dpadmessenger.data.InMemoryMessageRepository
import com.offline.dpadmessenger.data.MessageRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Factory + process-scoped holder for the [MessageRepository] backing the
 * in-app Signal experience. Mirrors `gmessages/GoogleMessagesRepository`.
 *
 * The real [SignalMessageRepository] and its inbound [SignalChatWebSocket] are
 * a SINGLETON: the messenger Activity and the app-startup hook share one
 * socket — a per-caller instance would open duplicate connections. The socket
 * keeps running when the Activity goes away because the host process is
 * long-lived, so incoming messages still arrive with the messenger UI closed.
 *
 * If there's no linked account (the UI gates on [SignalAccountStore.isPaired]
 * before calling here), [create] falls back to the in-memory mock so the chat
 * UI renders instead of crashing. The mock is never cached.
 */
object SignalRepository {

    @Volatile
    private var instance: MessageRepository? = null

    @Volatile
    private var socket: SignalChatWebSocket? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The shared repository, or null when not linked. Brings up the inbound
     *  chat socket (+ contact-sync request on each open) on first call. */
    @Synchronized
    fun createIfPaired(context: Context): MessageRepository? {
        instance?.let { return it }
        val appContext = context.applicationContext
        val account = SignalAccountStore(appContext).load() ?: return null
        val api = SignalApi(SignalTrust.buildOkHttp(appContext))
        val groups = SignalGroups(account, api)
        val sender = SignalSender(appContext, account, api, groups)
        val attachments = SignalAttachments(appContext, account, api)
        val store = SignalMessageStore(appContext)
        val profiles = SignalProfiles(account, api)
        val notifier = SignalNotifier(appContext)
        val discovery = SignalContactDiscovery(account, api)
        val repo = SignalMessageRepository(
            account, sender, attachments, groups, store, profiles, notifier, appContext,
            discovery = discovery,
        )
        // Let the sender echo each conversation's disappearing-messages timer.
        sender.conversationTimerLookup = repo::expireTimerFor
        val sock = SignalChatWebSocket(appContext, account, repo)
        // A message we couldn't decrypt → ask the sender to resend it
        // (Signal retry receipt). Network call, so off the socket thread.
        sock.onDecryptionError = { senderId, error ->
            scope.launch {
                runCatching { sender.sendRetryReceipt(senderId, error) }
                    .onFailure { Log.w("SignalRetryReceipt", "retry receipt to ${SigNames.sid(senderId)} failed", it) }
            }
        }
        // NOTE: we deliberately do NOT request contact sync here. Modern Signal
        // primaries don't answer SyncMessage.Request{CONTACTS}, so the request
        // only hammered the rate-limited /v2/keys/<own-aci> endpoint (HTTP 429),
        // burning budget and occasionally blocking legitimate own-key fetches.
        // Contact names now come from profile fetch (SignalProfiles) instead.
        sock.connect()
        socket = sock
        instance = repo

        // Storage Service contact/recipient sync (one-shot, best-effort). This
        // is how a linked device gets the account's unified recipient list +
        // your saved contact names — the modern replacement for the contact
        // sync that primaries no longer answer. Feeds ContactRecords into
        // repo.updateContact(), which merges split PNI/ACI threads and applies
        // your saved names. No-op (logs) if the device was linked before the
        // accountEntropyPool was captured — those must re-link once.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { SignalStorageService(account, api, repo).sync() }
                .onFailure { Log.w(TAG, "storage sync failed", it) }
        }

        // Keep the server stocked with one-time pre-keys. This runs once each
        // time the repository is built (process start, or after a re-link),
        // not on every socket reconnect — plenty, since 100 keys last a long
        // time, but a launcher process that lives for weeks checks only once. See SignalPreKeyMaintainer for why nothing did
        // this before and why it now runs for linked devices too.
        scope.launch {
            runCatching {
                val prefs = SignalProtocolPrefs(appContext)
                val topped = SignalPreKeyMaintainer(
                    SignalRegistrationApi(SignalTrust.buildOkHttp(appContext)),
                    object : SignalRegistrationClient.PreKeySink {
                        override fun putSignedPreKey(id: Int, bytes: ByteArray) = prefs.putSignedPreKey(id, bytes)
                        override fun putKyberPreKey(id: Int, bytes: ByteArray) = prefs.putKyberPreKey(id, bytes)
                        override fun putPreKey(id: Int, bytes: ByteArray) = prefs.putPreKey(id, bytes)
                    },
                ).topUpIfNeeded(account)
                Log.i(TAG, "pre-key top-up: ${topped ?: "check failed"}")

                // A primary whose profile write failed at registration has no
                // name and no profile-key commitment until one succeeds.
                val pendingName = SignalPendingProfile.get(appContext)
                if (account.isPrimary && pendingName != null) {
                    val written = SignalRegistrationApi(SignalTrust.buildOkHttp(appContext)).setProfile(
                        "${account.aci}.${account.deviceId}",
                        account.password,
                        SignalPrimary.profileWrite(
                            account.aci,
                            java.util.Base64.getDecoder().decode(account.profileKeyBase64),
                            pendingName,
                        ),
                    ) is RegResult.Ok
                    if (written) SignalPendingProfile.clear(appContext)
                    Log.i(TAG, "pending profile write: ${if (written) "done" else "still pending"}")
                }
            }.onFailure { Log.w(TAG, "pre-key top-up failed", it) }
        }
        return repo
    }

    /** Live "device was unlinked" signal (HTTP 401 on send), or null when not
     *  linked. The Signal app gate observes this to show the re-link prompt. */
    fun authExpiredFlow(): StateFlow<Boolean>? =
        (instance as? SignalMessageRepository)?.authExpired

    fun create(context: Context): MessageRepository {
        val repo = createIfPaired(context)
        if (repo == null) {
            Log.w(TAG, "create() called without a linked Signal account — using mock repo")
            return InMemoryMessageRepository.fake()
        }
        return repo
    }

    /** Drop the cached session (e.g. after unlinking) so the next [create]
     *  builds a fresh one. */
    @Synchronized
    fun reset() {
        instance = null
    }

    /** Full logout teardown: close the socket and forget the repo. */
    @Synchronized
    fun shutdown() {
        runCatching { socket?.disconnect() }
        socket = null
        instance = null
    }

    private const val TAG = "SignalRepo"
}
