package com.offline.dpadmessenger.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.offline.dpadmessenger.data.AttachmentSender
import com.offline.dpadmessenger.data.InMemoryMessageRepository
import com.offline.dpadmessenger.data.MessageRepository
import com.offline.dpadmessenger.data.User
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

/**
 * matrix-app#63: a customer sent a 5.6 MB video, left the conversation while it
 * was finishing, and the send was cancelled ("Job was cancelled") and marked
 * failed, because the send ran in the chat screen's viewModelScope, which is
 * cancelled when the screen's ViewModel is cleared.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelAttachmentTest {

    /** Delegates everything to an in-memory repo; its attachment send waits on [gate]. */
    private class GatedRepo(
        inner: MessageRepository,
        val gate: CompletableDeferred<Unit>,
    ) : MessageRepository by inner, AttachmentSender {
        val started = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Boolean>()
        @Volatile var cancelled = false
        val sent = mutableListOf<String>()

        override suspend fun sendAttachment(
            roomId: String, contentUri: String, caption: String?, replyToId: String?,
        ): Boolean {
            started.complete(Unit)
            try {
                gate.await() // the upload / final iMessage send is still in flight
            } catch (e: CancellationException) {
                cancelled = true
                finished.complete(false)
                throw e
            }
            synchronized(sent) { sent += contentUri }
            finished.complete(true)
            return true
        }

        override suspend fun resendMessage(roomId: String, messageId: String) {
            sendAttachment(roomId, "resend:$messageId", null, null)
        }
    }

    @Before fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun repo(gate: CompletableDeferred<Unit>): GatedRepo {
        val me = User("me", "Me")
        return GatedRepo(InMemoryMessageRepository(me, listOf(me), emptyList(), emptyList()), gate)
    }

    private fun openChat(repo: MessageRepository): Pair<ViewModelStore, ChatViewModel> {
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = ChatViewModel(repo, "room") as T
        }
        return store to ViewModelProvider(store, factory)[ChatViewModel::class.java]
    }

    @Test
    fun sendAttachment_survives_leaving_the_chat() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val repo = repo(gate)
        val (store, vm) = openChat(repo)

        vm.sendAttachment("content://media/video/1")
        withTimeoutOrNull(5_000) { repo.started.await() } ?: error("send never started")

        store.clear() // the customer presses back: the chat screen's ViewModel is cleared
        gate.complete(Unit) // ...and then the upload finishes

        val ok = withTimeoutOrNull(5_000) { repo.finished.await() }
        assertFalse("leaving the chat cancelled the attachment send", repo.cancelled)
        assertEquals(true, ok)
        assertEquals(listOf("content://media/video/1"), synchronized(repo.sent) { repo.sent.toList() })
    }

    @Test
    fun retry_survives_leaving_the_chat() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val repo = repo(gate)
        val (store, vm) = openChat(repo)

        vm.resend("m1") // Smart Txt re-uploads a failed photo inline in this call
        withTimeoutOrNull(5_000) { repo.started.await() } ?: error("retry never started")
        store.clear()
        gate.complete(Unit)

        withTimeoutOrNull(5_000) { repo.finished.await() }
        assertFalse("leaving the chat cancelled the retry", repo.cancelled)
        assertEquals(listOf("resend:m1"), synchronized(repo.sent) { repo.sent.toList() })
    }
}
