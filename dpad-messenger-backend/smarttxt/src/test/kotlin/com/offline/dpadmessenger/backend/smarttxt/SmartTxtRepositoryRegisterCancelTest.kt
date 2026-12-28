package com.offline.dpadmessenger.backend.smarttxt

import com.offline.dpadmessenger.backend.smarttxt.transport.RegisterRequest
import com.offline.dpadmessenger.backend.smarttxt.transport.RegisterResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline-DC/matrix-app#27, repository side: when the sign-in is left part-way the
 * repository must roll [SmartTxtRepository.status] back, record one REGISTER_FAIL
 * event, and let the cancellation through (not report a failure). Drives
 * [SmartTxtRepository.registerOrRollBack], the call the rich `register` makes.
 */
class SmartTxtRepositoryRegisterCancelTest {

    private val request = RegisterRequest(config = MacOSConfig.placeholder(), appleId = "test@example.com")

    @Test
    fun `leaving sign-in part-way rolls status back, records it and rethrows`() = runBlocking {
        val waitingFor2fa = CompletableDeferred<Unit>()
        val recorded = mutableListOf<String>()
        var statusWhileWaiting: SmartTxtStatus? = null
        val job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            SmartTxtRepository.registerOrRollBack(
                request = request,
                send = {
                    statusWhileWaiting = SmartTxtRepository.status.value
                    CompletableDeferred<RegisterResult>().also { waitingFor2fa.complete(Unit) }.await()
                },
                recordEvent = { recorded += it },
            )
        }
        waitingFor2fa.await()
        job.cancel(CancellationException("rememberCoroutineScope left the composition"))
        job.join()

        assertEquals(SmartTxtStatus.REGISTERING, statusWhileWaiting)
        assertEquals(SmartTxtStatus.UNREGISTERED, SmartTxtRepository.status.value)
        assertEquals(listOf(RustPushBridge.SIGN_IN_CANCELLED), recorded)
        assertTrue("the cancellation must not be swallowed", job.isCancelled)
    }

    @Test
    fun `the cancellation is rethrown to the caller, not turned into a result`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val call = async(Dispatchers.Default) {
            SmartTxtRepository.registerOrRollBack(
                request = request,
                send = { started.complete(Unit); CompletableDeferred<RegisterResult>().await() },
                recordEvent = {},
            )
        }
        started.await()
        call.cancelAndJoin()
        val thrown = runCatching { call.await() }.exceptionOrNull()
        assertTrue("expected a CancellationException, got $thrown", thrown is CancellationException)
    }

    @Test
    fun `a withTimeout firing rolls status back but is not recorded as the user cancelling`() = runBlocking {
        val recorded = mutableListOf<String>()
        val thrown = runCatching {
            withTimeout(50) {
                SmartTxtRepository.registerOrRollBack(
                    request = request,
                    send = { CompletableDeferred<RegisterResult>().await() },
                    recordEvent = { recorded += it },
                )
            }
        }.exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertEquals(SmartTxtStatus.UNREGISTERED, SmartTxtRepository.status.value)
        assertEquals(listOf(SmartTxtRepository.SIGN_IN_TIMED_OUT), recorded)
    }

    @Test
    fun `a normal result passes straight through with nothing recorded`() = runBlocking {
        val recorded = mutableListOf<String>()
        val result = SmartTxtRepository.registerOrRollBack(
            request = request,
            send = { RegisterResult.Failure("Sign-in failed.") },
            recordEvent = { recorded += it },
        )
        assertEquals(RegisterResult.Failure("Sign-in failed."), result)
        assertTrue(recorded.isEmpty())
    }
}
