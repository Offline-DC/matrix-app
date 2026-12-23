package com.offline.dpadmessenger.backend.smarttxt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins [RustPushBridge.humanizeLoginError], the one function that turns a raw rustpush /
 * FFI error into the sentence the customer reads on the red "couldn't sign in" card.
 *
 * The branch this file exists for: in Oct 2026 four customers could not sign in to Smart
 * Txt because their handset clock was off by hours to a day. Apple refuses the APS
 * connect when the clock is wrong, rustpush reports it as `register: APS not ready!
 * token`, and that string matched no branch — so the card showed "Sign-in failed.
 * (Technical detail: register: APS not ready! token)" and every one of them emailed
 * support. The mapping now names the likely cause (the clock) and where in Settings to
 * fix it.
 *
 * The remaining tests pin the branches around it, so a future edit that re-orders the
 * `when` (the order is load-bearing, see the comment in the function) shows up here
 * rather than on a customer's handset. None of this needs the native library: the
 * function is pure string matching on the companion object.
 */
class RustPushBridgeLoginErrorTest {

    private val clockMessage =
        "This is usually because the phone's date or time is wrong. In Settings, " +
            "set the date & time to be correct, then restart your phone and try again."

    private fun clockMessageFor(raw: String) = "$clockMessage (Technical detail: $raw)"

    @Test
    fun `APS not ready maps to the clock message, with the raw detail kept`() {
        assertEquals(
            clockMessageFor("register: APS not ready! token"),
            RustPushBridge.humanizeLoginError("register: APS not ready! token"),
        )
    }

    @Test
    fun `APSConnectError maps to the clock message`() {
        assertEquals(clockMessageFor("APSConnectError(2)"), RustPushBridge.humanizeLoginError("APSConnectError(2)"))
    }

    @Test
    fun `the Display form of APSConnectError maps to the clock message too`() {
        // What the FFI's `{e}` formatting actually emits (rustpush error.rs:40) —
        // the Debug form above is what shows up in logs and exception messages.
        val raw = "register: Aps connection failed. You need to re-setup your device. " +
            "Go to Settings -> Change Apple Hardware. For self-hosted users, have " +
            "your hardware code ready. (2)"
        // The detail is capped at 120 characters, like the generic fallback's.
        assertEquals(clockMessageFor(raw.take(120)), RustPushBridge.humanizeLoginError(raw))
    }

    @Test
    fun `the clock message leads with the advice and keeps the raw text for support`() {
        // The complaint on the card is that the customer saw ONLY the raw rustpush text.
        // Jack's call (2026-10-21): say what to do first, handset-agnostic, and keep the raw
        // text after it so support can still recognise the refusal.
        val shown = RustPushBridge.humanizeLoginError("register: APS not ready! token")
        assertTrue(shown, shown.startsWith("This is usually because the phone's date or time is wrong."))
        assertTrue(shown, !shown.contains("Phone settings"))
        assertTrue(shown, shown.endsWith("(Technical detail: register: APS not ready! token)"))
    }

    @Test
    fun `a wrong 2fa code still maps to the code message`() {
        assertEquals(
            "That verification code didn't work. Request a new code and try again.",
            RustPushBridge.humanizeLoginError("bad 2fa code"),
        )
    }

    // matrix-app#42 (Dec 2026 log triage): the FFI prefixes every error from the
    // verification-code step with `verify_2fa:`, so the generic "2fa" branch used to
    // swallow all of them. A customer whose Apple Account Apple had LOCKED, and the same
    // customer a moment earlier with no internet, were both told the code was wrong.
    // These two strings are copied from that log.

    private val lockedAt2fa =
        "verify_2fa: This Apple Account has been locked for security reasons. Visit iForgot " +
            "to reset your account (https://iforgot.apple.com). (-20209)"

    private val dnsAt2fa =
        "verify_2fa: Request failed error sending request for url " +
            "(https://gsa.apple.com/grandslam/GsService2/validate): error trying to connect: " +
            "dns error: failed to lookup address information: No address associated with hostname"

    @Test
    fun `a locked Apple Account at the code step is not reported as a wrong code`() {
        val shown = RustPushBridge.humanizeLoginError(lockedAt2fa)
        assertTrue(shown, !shown.contains("verification code"))
        assertTrue(shown, shown.contains("locked"))
        assertTrue(shown, shown.contains("iforgot.apple.com"))
    }

    @Test
    fun `a network failure at the code step is not reported as a wrong code`() {
        assertEquals(
            "Couldn't connect to Apple's servers. Check your internet connection and try again.",
            RustPushBridge.humanizeLoginError(dnsAt2fa),
        )
    }

    @Test
    fun `a genuine wrong code from the code step still maps to the code message`() {
        assertEquals(
            "That verification code didn't work. Request a new code and try again.",
            RustPushBridge.humanizeLoginError("verify_2fa: Bad 2fa code"),
        )
        // And an unrecognised code-step error still reaches the generic 2fa branch
        // (this input skips the `bad 2fa code` branch, so it guards the new branches
        // against being too broad).
        assertEquals(
            "That verification code didn't work. Request a new code and try again.",
            RustPushBridge.humanizeLoginError("verify_2fa: unexpected response from Apple"),
        )
    }

    @Test
    fun `a TLS certificate failure is not reported as no internet`() {
        // reqwest says "error trying to connect" for TLS failures too; a wrong clock
        // shows up as an invalid peer certificate and must keep its technical detail.
        val shown = RustPushBridge.humanizeLoginError(
            "login_email_pass: error sending request for url (https://gsa.apple.com/): " +
                "error trying to connect: invalid peer certificate: Expired")
        assertTrue(shown, !shown.contains("internet connection"))
        assertTrue(shown, shown.contains("Technical detail"))
    }

    @Test
    fun `a wrong Apple password is not mistaken for a locked account`() {
        val shown = RustPushBridge.humanizeLoginError(
            "login_email_pass: Enter the correct password for this Apple Account. (-22406)")
        assertTrue(shown, !shown.contains("iforgot"))
    }

    @Test
    fun `6009 still maps to the registration-paused message and does not say try again`() {
        val shown = RustPushBridge.humanizeLoginError("Registration Error: account temporarily disabled (6009)")
        assertTrue(shown, shown.startsWith("Apple has paused iMessage registration for this device."))
        assertTrue(shown, !shown.lowercase().contains("try again"))
    }

    @Test
    fun `apns connect failed still maps to the connection message`() {
        assertEquals(
            "Couldn't connect to Apple's servers. Check your internet connection and try again.",
            RustPushBridge.humanizeLoginError("apns connect failed"),
        )
    }

    // matrix-app#55: Apple's sign-in server (or a Wi-Fi standing in for it) answered with
    // an HTML page, rustpush failed to parse it as a plist, and the card showed that serde
    // error verbatim. The exact string is copied from a Dec 18 smart txt export.
    private val htmlReply =
        "login_email_pass: Failed to parse a plist Serde(\"invalid type: string \\\"<html>\\\", expected a map\")"

    @Test
    fun `an html reply from Apple's sign-in server maps to the web-page message`() {
        val shown = RustPushBridge.humanizeLoginError(htmlReply)
        // A brief Apple-side blip (Tae, Dec 20; Jack hit a 503 twice, then signed in on the 3rd try).
        assertEquals("Apple's sign-in server is busy right now. Wait a few seconds and try again. It can take a few tries. If it still won't sign in, press report and reach out to us.", shown)
        // No raw technical text on this card: it's logged and goes out with "report".
        assertFalse(shown, shown.contains("Technical detail") || shown.contains("plist") || shown.contains("<html"))
        assertFalse(shown, shown.contains("15 minutes"))
        // Short enough for the 240x320 card.
        assertTrue(shown, shown.length <= 200)
    }

    @Test
    fun `an html reply is matched case-insensitively and only together with the plist parse failure`() {
        val upper = RustPushBridge.humanizeLoginError("login_email_pass: Failed to parse a plist Serde(\"<HTML><HEAD>\")")
        assertTrue(upper, upper.startsWith("Apple's sign-in server is busy right now."))
        val doctype = RustPushBridge.humanizeLoginError("login_email_pass: Failed to parse a plist Serde(\"<!DOCTYPE html>\")")
        assertTrue(doctype, doctype.startsWith("Apple's sign-in server is busy right now."))
        // A plist parse failure that is NOT an html page keeps the generic fallback.
        assertEquals(
            "Sign-in failed. (Technical detail: login_email_pass: Failed to parse a plist Serde(\"unexpected eof\"))",
            RustPushBridge.humanizeLoginError("login_email_pass: Failed to parse a plist Serde(\"unexpected eof\")"),
        )
    }

    @Test
    fun `the newer rustpush wording with the HTTP status gets the same message`() {
        // apple-private-apis#3 wording, exactly as logged on Jack's phone on Dec 20.
        val newer = "login_email_pass: Failed to parse a plist: Apple's sign-in server answered HTTP 503 " +
            "with a web page (<html> \"503 Service Temporarily Unavailable\") instead of a plist"
        assertEquals(RustPushBridge.humanizeLoginError(htmlReply), RustPushBridge.humanizeLoginError(newer))
    }

    @Test
    fun `an html reply is not a terminal failure`() {
        assertFalse(SmartTxtRepository.isTerminalFailure(htmlReply))
    }

    @Test
    fun `wrong-password errors are unchanged by the html branch`() {
        assertEquals(
            "Sign-in failed. (Technical detail: login_email_pass: Enter the correct password for this Apple Account. (-22406))",
            RustPushBridge.humanizeLoginError("login_email_pass: Enter the correct password for this Apple Account. (-22406)"),
        )
    }

    @Test
    fun `an empty error maps to the plain retry message`() {
        assertEquals("Sign-in failed. Please try again.", RustPushBridge.humanizeLoginError(""))
        assertEquals("Sign-in failed. Please try again.", RustPushBridge.humanizeLoginError(null))
    }

    @Test
    fun `an unknown error still falls through to the technical-detail fallback`() {
        assertEquals(
            "Sign-in failed. (Technical detail: SomethingNobodyHasSeenBefore(42))",
            RustPushBridge.humanizeLoginError("SomethingNobodyHasSeenBefore(42)"),
        )
    }
}

/**
 * The second half of the same card: Settings -> Re-register only shows the humanised
 * message when [SmartTxtRepository.isTerminalFailure] says the failure needs the user;
 * everything else is toasted as "still reconnecting in the background". A wrong clock
 * needs the user, so the APS refusals must classify as terminal or the clock message
 * never reaches the Re-register path at all.
 */
class SmartTxtRepositoryTerminalFailureTest {

    @Test
    fun `APS not ready is a terminal failure`() {
        assertTrue(SmartTxtRepository.isTerminalFailure("register: APS not ready! token"))
    }

    @Test
    fun `Aps connection failed is a terminal failure`() {
        assertTrue(
            SmartTxtRepository.isTerminalFailure(
                "register: Aps connection failed. You need to re-setup your device. (2)",
            ),
        )
    }

    @Test
    fun `a 6009 is still terminal`() {
        assertTrue(SmartTxtRepository.isTerminalFailure("Registration Error: temporarily disabled (6009)"))
    }

    @Test
    fun `a timeout is still not terminal`() {
        assertTrue(!SmartTxtRepository.isTerminalFailure("register: request timed out"))
    }
}
