package com.offline.dpadmessenger.backend.smarttxt.ui

import com.offline.dpadmessenger.backend.smarttxt.SmartTxtFieldBridge
import com.offline.dpadmessenger.backend.smarttxt.SmartTxtTextField
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Setup's sign-in form and the phone's Type Sync texts (24 Nov 2026, backwards
 * compatibility with the live phone apps; launcher and Smart Txt only).
 *
 * The live iPhone app's "sync ur messages" page sends the Apple ID, then the
 * password, as two Type Sync texts, and waits for the flip to sign in. Until
 * 18 Nov (b509829) this form moved to the password box after a whole Apple ID
 * and signed in after a whole password; since then it did neither, so both
 * texts landed in the Apple ID box, the password in plain sight, and nothing
 * signed in. The rule is back (the owner: "It should be as per what is already
 * build"), keyed on text the launcher hands over from Type Sync rather than on
 * guessing from the edit, so a multi-letter T9 commit can't trigger it.
 *
 * Pinned here: the rule ([autoSignInAction]), where a text lands
 * ([typeSyncBox]), the bridge's hand-over, and the form's wiring (read from
 * source, comments removed: running it needs Compose and the native sign-in).
 * What only a phone shows: a live iPhone app signing the flip in end to end.
 *
 * No CI job runs these: run them by hand.
 */
class TypeSyncSignInTest {

    private fun rule(
        inSetup: Boolean = true,
        onForm: Boolean = true,
        signingIn: Boolean = false,
        showingError: Boolean = false,
        held: Boolean = false,
        appleIdBlank: Boolean = false,
        passwordEmpty: Boolean = false,
        appleIdWhole: Boolean = true,
        passwordWhole: Boolean = true,
    ) = autoSignInAction(inSetup, onForm, signingIn, showingError, held, appleIdBlank, passwordEmpty, appleIdWhole, passwordWhole)

    @Test fun `the phone's Apple ID moves the form to the password box`() {
        assertEquals(AutoSignInAction.FOCUS_PASSWORD, rule(passwordEmpty = true, passwordWhole = false))
    }

    @Test fun `the phone's password after its Apple ID signs in`() {
        assertEquals(AutoSignInAction.SIGN_IN, rule())
    }

    @Test fun `key presses never move or sign in`() {
        assertEquals("a keyed Apple ID moved focus", AutoSignInAction.NOTHING,
            rule(appleIdWhole = false, passwordEmpty = true, passwordWhole = false))
        assertEquals("a keyed password signed in", AutoSignInAction.NOTHING, rule(passwordWhole = false))
    }

    @Test fun `nothing happens outside setup, off the form, mid sign-in, on an error or held`() {
        assertEquals(AutoSignInAction.NOTHING, rule(inSetup = false))
        assertEquals(AutoSignInAction.NOTHING, rule(onForm = false))
        assertEquals(AutoSignInAction.NOTHING, rule(signingIn = true))
        assertEquals(AutoSignInAction.NOTHING, rule(showingError = true))
        assertEquals("a failed pair was sent to Apple again (the password loop)", AutoSignInAction.NOTHING, rule(held = true))
        assertEquals("held, the Apple ID still moves to the password box", AutoSignInAction.FOCUS_PASSWORD,
            rule(held = true, passwordEmpty = true, passwordWhole = false))
    }

    @Test fun `the first text goes in the empty Apple ID box, the next in the password box`() {
        assertEquals(SmartTxtTextField.APPLE_ID, typeSyncBox(appleIdBlank = true, appleIdFromPhone = false, passwordEmpty = true, focused = null))
        assertEquals(
            "the password went to the Apple ID box, in plain sight, while focus was still settling",
            SmartTxtTextField.PASSWORD,
            typeSyncBox(appleIdBlank = false, appleIdFromPhone = true, passwordEmpty = true, focused = SmartTxtTextField.APPLE_ID),
        )
        assertEquals("a resend goes where the person put the cursor", SmartTxtTextField.APPLE_ID,
            typeSyncBox(appleIdBlank = false, appleIdFromPhone = true, passwordEmpty = false, focused = SmartTxtTextField.APPLE_ID))
        assertEquals(SmartTxtTextField.PASSWORD,
            typeSyncBox(appleIdBlank = false, appleIdFromPhone = false, passwordEmpty = true, focused = null))
    }

    @Test fun `the Apple ID sent again goes back to its own box, never into the password`() {
        // Empty password: the phone's second send would otherwise be taken
        // for the password and signed in as one (review, 24 Nov 2026).
        assertEquals(SmartTxtTextField.APPLE_ID, typeSyncBox(
            appleIdBlank = false, appleIdFromPhone = true, passwordEmpty = true,
            focused = SmartTxtTextField.PASSWORD, sameAsAppleId = true))
        // After a failure, focus sits in the password box.
        assertEquals(SmartTxtTextField.APPLE_ID, typeSyncBox(
            appleIdBlank = false, appleIdFromPhone = true, passwordEmpty = false,
            focused = SmartTxtTextField.PASSWORD, sameAsAppleId = true))
    }

    @Test fun `the form compares a text with the Apple ID before choosing the box`() {
        assertTrue("sameAsAppleId = appleId.isNotBlank() && text.trim() == appleId.trim()," in screen)
    }

    // ---- the bridge's hand-over ----------------------------------------------

    @Before fun runHandOverInPlace() {
        SmartTxtFieldBridge.postToMain = { it.run() }
    }

    @After fun noSinkLeftBehind() {
        SmartTxtFieldBridge.setTypeSyncSink(null)
    }

    @Test fun `with no form up the launcher pastes the text as before`() {
        var pasted = 0
        SmartTxtFieldBridge.offerTypeSyncText("anything") { pasted++ }
        assertEquals(1, pasted)
    }

    @Test fun `a form that takes the text stops the paste, one that declines lets it through`() {
        var pasted = 0
        val taking: (String) -> Boolean = { true }
        SmartTxtFieldBridge.setTypeSyncSink(taking)
        SmartTxtFieldBridge.offerTypeSyncText("apple@example.com") { pasted++ }
        assertEquals("the form took it and the launcher pasted it as well", 0, pasted)

        SmartTxtFieldBridge.setTypeSyncSink { false }
        SmartTxtFieldBridge.offerTypeSyncText("hello") { pasted++ }
        assertEquals(1, pasted)
    }

    @Test fun `a form going away only clears its own hand-over`() {
        var pasted = 0
        val older: (String) -> Boolean = { true }
        val newer: (String) -> Boolean = { true }
        SmartTxtFieldBridge.setTypeSyncSink(newer)
        SmartTxtFieldBridge.clearTypeSyncSink(older)
        SmartTxtFieldBridge.offerTypeSyncText("x") { pasted++ }
        assertEquals("an older form leaving took the newer one's hand-over with it", 0, pasted)
        SmartTxtFieldBridge.clearTypeSyncSink(newer)
        SmartTxtFieldBridge.offerTypeSyncText("x") { pasted++ }
        assertEquals(1, pasted)
    }

    // ---- the form's wiring -----------------------------------------------------

    private val screen = listOf(
        File("src/main/kotlin/com/offline/dpadmessenger/backend/smarttxt/ui/SmartTxtSetupScreen.kt"),
        File("smarttxt/src/main/kotlin/com/offline/dpadmessenger/backend/smarttxt/ui/SmartTxtSetupScreen.kt"),
    ).first { it.isFile }.readText()
        .replace(Regex("(?s)/\\*.*?\\*/"), " ")
        .replace(Regex("(?m)(^|\\s)//[^\\n]*"), " ")
        .replace(Regex("\\s+"), " ")

    @Test fun `the form takes Type Sync only while it is in front`() {
        assertTrue("the hand-over is no longer set on resume",
            "androidx.lifecycle.Lifecycle.Event.ON_RESUME -> com.offline.dpadmessenger.backend.smarttxt.SmartTxtFieldBridge.setTypeSyncSink(sink)" in screen)
        assertTrue("a form behind HOME keeps taking the text meant for the app in front",
            "androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> com.offline.dpadmessenger.backend.smarttxt.SmartTxtFieldBridge.clearTypeSyncSink(sink)" in screen)
    }

    @Test fun `the form takes Type Sync only in setup, on the form, with nothing running`() {
        assertTrue("the form takes text outside setup, on an error or mid sign-in",
            "val onForm = inOnboarding && step == SignInStep.CREDENTIALS && error == null && !signingIn && registration?.isActive != true" in screen)
    }

    @Test fun `key edits never count as the phone's, and only a real change lifts the hold`() {
        assertTrue("onAppleIdChange = { if (it != appleId) autoSignInHeld = false; appleIdWhole = false; appleId = it; error = null }," in screen)
        assertTrue("onPasswordChange = { if (it != password) autoSignInHeld = false; passwordWhole = false; password = it; error = null }," in screen)
    }

    @Test fun `a failure and a 2FA back-out hold the auto sign-in`() {
        assertTrue("a failed sign-in no longer holds it",
            "error = result.message autoSignInHeld = true step = SignInStep.CREDENTIALS" in screen)
        assertEquals("a 2FA or security-key back-out no longer holds it",
            2, Regex("""cancelledByUser = true autoSignInHeld = true""").findAll(screen).count())
    }

    @Test fun `the form says when it can take text held for it`() {
        // 29 Nov: a form brought back from the background refuses held text
        // until it recomposes into setup's mode; this is what retries it.
        assertTrue("the form no longer tells the bridge it is ready for held text",
            "val readyForTypeSync = inOnboarding && step == SignInStep.CREDENTIALS && error == null && !signingIn " +
                "LaunchedEffect(readyForTypeSync) { if (readyForTypeSync) " +
                "com.offline.dpadmessenger.backend.smarttxt.SmartTxtFieldBridge.typeSyncFormReady() }" in screen)
    }

    @Test fun `the auto sign-in never starts a second login`() {
        assertTrue("if (registration?.isActive != true) startRegistration()" in screen)
        assertFalse("SmartTxtSetupScreen logs the Type Sync text", Regex("""Log\.\w\([^)]*\btext\b""").containsMatchIn(screen))
    }
}
