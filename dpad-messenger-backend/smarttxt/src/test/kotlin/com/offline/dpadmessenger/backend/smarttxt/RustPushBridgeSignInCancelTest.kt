package com.offline.dpadmessenger.backend.smarttxt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Offline-DC/matrix-app#27: leaving the sign-in screen mid sign-in cancelled the
 * coroutine, and the CancellationException was shown and logged as
 * "Sign-in failed. (Technical detail: rememberCoroutineScope left the composition)".
 * It is now rolled back and rethrown; see also RustPushBridgeRegisterWithLoginTest,
 * which drives registerWithLogin itself.
 */
class RustPushBridgeSignInCancelTest {

    @Test
    fun `leaving the screen mid sign-in is recognised as left part-way, a timeout is not`() {
        assertTrue(RustPushBridge.isLeftPartWay(CancellationException("rememberCoroutineScope left the composition")))
        val timeout = runCatching { runBlocking { withTimeout(1) { CompletableDeferred<Unit>().await() } } }
            .exceptionOrNull()!!
        assertFalse(RustPushBridge.isLeftPartWay(timeout))
        assertFalse(RustPushBridge.isLeftPartWay(IOException("x")))
    }

    @Test
    fun `other sign-in errors still go through the humanizer`() {
        val failure = RustPushBridge.signInFailureFor(IOException("register: APS not ready! token"))
        assertEquals(RustPushBridge.humanizeLoginError("register: APS not ready! token"), failure.message)
    }

    // ── The wrapper registerWithLogin runs its whole body in (reviewer, 2026-11-24:
    //    the tests above pin the helper only; these drive the call site's wrapper). ──

    @Test
    fun `sign-in body cancelled while waiting for 2FA rolls back and rethrows`() = runBlocking {
        val screenScope = CoroutineScope(Dispatchers.Default)
        val waitingFor2fa = CompletableDeferred<String?>()
        val started = CompletableDeferred<Unit>()
        val outcome = CompletableDeferred<Any?>()
        var rolledBack = false
        screenScope.launch {
            try {
                outcome.complete(RustPushBridge.guardSignIn(onLeftPartWay = { rolledBack = true }) {
                    started.complete(Unit)
                    waitingFor2fa.await() // the 2FA prompt; never answered
                    RegistrationResult.Failure("unreachable")
                })
            } catch (t: Throwable) {
                outcome.complete(t)
                throw t
            }
        }
        started.await()
        screenScope.cancel("rememberCoroutineScope left the composition")
        assertTrue(outcome.await() is CancellationException)
        assertTrue(rolledBack)
    }

    @Test
    fun `sign-in body that throws a real error is humanized`() {
        val failure = RustPushBridge.guardSignIn {
            throw IOException("register: APS not ready! token")
        } as RegistrationResult.Failure
        assertEquals(RustPushBridge.humanizeLoginError("register: APS not ready! token"), failure.message)
    }

    @Test
    fun `sign-in body that returns is passed through untouched`() {
        val ok = RegistrationResult.Failure("Wrong code.")
        assertSame(ok, RustPushBridge.guardSignIn { ok })
    }

    @Test
    fun `a withTimeout firing inside sign-in is not reported as the user cancelling`() = runBlocking {
        val failure = RustPushBridge.guardSignIn(onLeftPartWay = { error("not a cancel") }) {
            runBlocking { withTimeout(10) { CompletableDeferred<Unit>().await() } }
            RegistrationResult.Failure("unreachable")
        } as RegistrationResult.Failure
        assertNotEquals("Sign-in cancelled.", failure.message)
    }
}
