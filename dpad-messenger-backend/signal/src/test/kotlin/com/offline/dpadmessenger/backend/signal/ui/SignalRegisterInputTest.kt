package com.offline.dpadmessenger.backend.signal.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The two pure decisions on the registration screens. Plain JVM, no Compose. */
class SignalRegisterInputTest {

    @Test fun `US numbers typed without a plus become E164`() {
        assertEquals("+15555550123", normalizeE164("5555550123"))
        assertEquals("+15555550123", normalizeE164("(555) 555-0123"))
        assertEquals("+15555550123", normalizeE164("1 555 555 0123"))
        assertEquals("+15555550123", normalizeE164("+1 (555) 555-0123"))
        assertEquals("+447700900123", normalizeE164("+44 7700 900123"))
    }

    @Test fun `anything that cannot be a number keeps send disabled`() {
        assertNull(normalizeE164(""))
        assertNull(normalizeE164("555-0123"))
        assertNull("11 digits not starting with 1 is not a US number", normalizeE164("25555550123"))
        assertNull(normalizeE164("+123"))
    }

    @Test fun `what is logged about a finished registration leaves out the password and the number`() {
        val account = com.offline.dpadmessenger.backend.signal.SignalAccount(
            aci = "11111111-2222-3333-4444-555555555555", pni = null, phoneNumber = "+15555550123", deviceId = 1,
            password = "s3cret-pass", identityKeyPairBase64 = "IDENTITY", profileKeyBase64 = "PROFILE", registrationId = 7,
        )
        val done = describeForLog(com.offline.dpadmessenger.backend.signal.SignalRegistrationState.Registered(account, true, false))
        for (secret in listOf("s3cret-pass", "IDENTITY", "PROFILE", "5555550123", "11111111")) {
            org.junit.Assert.assertFalse("leaked $secret in: $done", done.contains(secret))
        }
        val waiting = describeForLog(
            com.offline.dpadmessenger.backend.signal.SignalRegistrationState.WaitingForCode(
                "+15555550123", com.offline.dpadmessenger.backend.signal.CodeTransport.SMS, wrongCode = false,
            ),
        )
        org.junit.Assert.assertFalse(waiting.contains("555555"))
        org.junit.Assert.assertTrue(waiting.contains("0123"))
    }

    @Test fun `only the captcha scheme yields a token`() {
        assertEquals("signal-hcaptcha.abc.registration.def", captchaTokenFrom("signalcaptcha://signal-hcaptcha.abc.registration.def"))
        assertNull(captchaTokenFrom("https://signalcaptchas.org/registration/generate.html"))
        assertNull(captchaTokenFrom("signalcaptcha://"))
    }
}
