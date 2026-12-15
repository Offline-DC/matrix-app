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

    @Test fun `only the captcha scheme yields a token`() {
        assertEquals("signal-hcaptcha.abc.registration.def", captchaTokenFrom("signalcaptcha://signal-hcaptcha.abc.registration.def"))
        assertNull(captchaTokenFrom("https://signalcaptchas.org/registration/generate.html"))
        assertNull(captchaTokenFrom("signalcaptcha://"))
    }
}
