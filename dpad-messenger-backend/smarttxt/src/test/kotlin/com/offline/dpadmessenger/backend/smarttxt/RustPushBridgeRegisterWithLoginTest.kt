package com.offline.dpadmessenger.backend.smarttxt

import com.offline.dpadmessenger.backend.smarttxt.relay.StubValidationDataRelay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Offline-DC/matrix-app#27, driving the real [RustPushBridge.registerWithLogin] (not a
 * copy of its wrapper) through a fake [RustPushBridge.SignInNative]:
 *  - a throw inside sign-in still becomes a humanized Failure (it runs in guardSignIn);
 *  - leaving the screen mid sign-in rethrows the cancellation instead of reporting a
 *    "Sign-in failed" for a screen that is gone;
 *  - a cancelled fresh sign-in rolls the half-open native login back, so the retry
 *    starts clean — but never logs out a session that was already live.
 */
class RustPushBridgeRegisterWithLoginTest {

    /** Native state as registerWithLogin sees it: connected after connectApns, wiped by logout. */
    private class FakeNative(
        var connected: Boolean = false,
        var authenticateThrows: Throwable? = null,
    ) : RustPushBridge.SignInNative {
        var logouts = 0
        var connects = 0
        var authenticates = 0
        override val available = true
        override fun isConnected() = connected
        override fun logout() { logouts++; connected = false }
        override fun connectApns(): Boolean { connects++; connected = true; return true }
        override fun authenticate(appleId: String, password: String): String {
            authenticates++
            authenticateThrows?.let { throw it }
            return """{"status":"needs_2fa"}"""
        }
        override fun submitFsa(
            challenge: String, clientData: String, signatureData: String, authenticatorData: String,
            credentialId: String, userHandle: String, rpId: String,
        ) = "{}"
        override fun submit2fa(code: String) = "{}"
        override fun register(appleId: String) = """{"handles":["mailto:$appleId"]}"""
    }

    private fun bridgeWith(native: FakeNative) =
        RustPushBridge(StubValidationDataRelay()).also { it.signInNative = native }

    /** Starts sign-in in a scope the "screen" owns, waits until it sits on the 2FA prompt,
     *  then leaves the screen. Returns what registerWithLogin returned or threw. */
    private fun leaveScreenOn2fa(bridge: RustPushBridge): Any? = runBlocking {
        val screenScope = CoroutineScope(Dispatchers.Default)
        val on2fa = CompletableDeferred<Unit>()
        val outcome = CompletableDeferred<Any?>()
        screenScope.launch {
            try {
                outcome.complete(bridge.registerWithLogin("a@b.c", "pw", twoFactorProvider = {
                    on2fa.complete(Unit)
                    awaitCancellation() // the 2FA page; never answered
                }))
            } catch (t: Throwable) {
                outcome.complete(t)
                throw t
            }
        }
        on2fa.await()
        screenScope.cancel("rememberCoroutineScope left the composition")
        outcome.await()
    }

    @Test
    fun `registerWithLogin runs in guardSignIn - a native throw becomes a humanized failure`() = runBlocking {
        val native = FakeNative(authenticateThrows = IOException("register: APS not ready! token"))
        val result = bridgeWith(native).registerWithLogin("a@b.c", "pw", twoFactorProvider = null)
        assertEquals(
            RustPushBridge.humanizeLoginError("register: APS not ready! token"),
            (result as RegistrationResult.Failure).message,
        )
    }

    @Test
    fun `leaving the screen on the 2FA page rethrows the cancellation, no Failure`() {
        val outcome = leaveScreenOn2fa(bridgeWith(FakeNative()))
        assertTrue("expected a rethrown CancellationException, got $outcome", outcome is CancellationException)
    }

    @Test
    fun `a cancelled fresh sign-in clears the half-open native login, and the retry starts clean`() = runBlocking {
        val native = FakeNative(connected = false)
        val bridge = bridgeWith(native)
        leaveScreenOn2fa(bridge)
        // One logout at the start of the fresh sign-in, one rolling it back on cancel.
        assertEquals(2, native.logouts)
        assertFalse("the abandoned login must not look connected", native.connected)

        // The retry goes through the same fresh path (connect again) and completes.
        val retry = bridge.registerWithLogin("a@b.c", "pw", twoFactorProvider = { "123456" })
        assertTrue(retry is RegistrationResult.Success)
        assertEquals(2, native.connects)
    }

    @Test
    fun `a cancelled sign-in on an already-live session does not log it out`() {
        val native = FakeNative(connected = true)
        leaveScreenOn2fa(bridgeWith(native))
        assertEquals(0, native.logouts)
        assertTrue(native.connected)
    }

    @Test
    fun `a timeout inside sign-in is still a failure, not a rethrown cancel`() = runBlocking {
        val native = FakeNative()
        val result = bridgeWith(native).registerWithLogin("a@b.c", "pw", twoFactorProvider = {
            withTimeout(10) { awaitCancellation() }
        })
        val failure = result as RegistrationResult.Failure
        assertNotEquals(RustPushBridge.SIGN_IN_CANCELLED, failure.message)
        // A timeout is a real failure, handled by the screen's retry; no rollback.
        assertEquals(1, native.logouts)
    }

    @Test
    fun `backing out of the 2FA page is still a plain failure with no rollback`() = runBlocking {
        val native = FakeNative()
        val result = bridgeWith(native).registerWithLogin("a@b.c", "pw", twoFactorProvider = { null })
        assertTrue(result is RegistrationResult.Failure)
        assertEquals(1, native.logouts)
    }
}
