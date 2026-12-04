package com.offline.dpadmessenger.backend.smarttxt.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Setup's 6.1, "logging into iMessage" (Figma 2904:3334), built 2 Dec 2026 at
 * the owner's word, flip only: the flip sends the iPhone exactly what it sent
 * before, and the v7 iPhone stays on "continue on dumbphone" while the flip
 * signs in.
 *
 * Pinned: the page as the frame draws it; where it shows (signing in from the
 * form, and after a 2-factor code, in setup only); its "skip" waiting for a
 * running sign-in to end rather than closing Smart Txt under it; and the
 * sign-in stage the launcher reads (SmartTxtOnboardingPage) staying as it was.
 * Read from source with comments removed: the pages need Compose and the
 * native sign-in. What only a phone shows: the page itself, and a skip pressed
 * while Apple is signing in.
 */
class OnboardingSigningInPageTest {

    private fun code(name: String): String = listOf(
        File("src/main/kotlin/com/offline/dpadmessenger/backend/smarttxt/ui/$name"),
        File("smarttxt/src/main/kotlin/com/offline/dpadmessenger/backend/smarttxt/ui/$name"),
    ).first { it.isFile }.readText()
        .replace(Regex("(?s)/\\*.*?\\*/"), " ")
        .replace(Regex("(?m)(^|\\s)//[^\\n]*"), " ")
        .replace(Regex("\\s+"), " ")

    private val pages = code("OnboardingSmartTxtPages.kt")
    private val screen = code("SmartTxtSetupScreen.kt")

    private val page = pages.substringAfter("internal fun OnboardingSigningInPage(").substringBefore("internal fun ")

    @Test
    fun `6-1 draws the frame - heading, bubble, bar, sunscreen page`() {
        assertTrue("the heading is not the frame's, or not on the kit's heading box",
            "BasicText(\"logging into\\niMessage\", style = ObHeadingStyle, modifier = ObHeadingBox)" in page)
        assertTrue("the bubble is not the frame's 102×96 at (69, 112)",
            "com.offline.dpadmessenger.R.drawable.ic_smart_txt_bubble" in page &&
                "Modifier.offset(x = 69.dp, y = 112.dp).size(width = 102.dp, height = 96.dp)" in page)
        assertTrue("the page has no progress bar", "ObProgressBar(Modifier.align(Alignment.TopStart))" in page)
        assertTrue("the page is not the setup sunscreen", ".background(ObPage)" in page)
        assertTrue("the page draws a body, which the frame has none of", "ObBodyStyle" !in page)
    }

    @Test
    fun `6-1 has only skip, which goes once pressed, and swallows Back`() {
        assertTrue("6.1's keys are not the frame's single soft-right skip",
            "SoftKeys(right = if (skipPending) null else SoftKey(\"skip\") { onSkip() })" in page)
        assertTrue("Back is no longer swallowed: unhandled, it closes Smart Txt and the sign-in with it",
            ".onPreviewKeyEvent { it.key == Key.Back }" in page)
    }

    @Test
    fun `setup shows 6-1 while signing in and after the code, and only in setup`() {
        assertTrue("signing in from the form in setup no longer shows 6.1",
            "} else if (inOnboarding && signingIn) { OnboardingSigningInPage(skipPending = skipAfterSignIn, onSkip = { skipFromSigningIn() }) } else {" in screen)
        assertTrue("after the code, setup no longer shows 6.1, or outside setup lost the old page",
            "SignInStep.REGISTERING -> if (inOnboarding) { OnboardingSigningInPage(skipPending = skipAfterSignIn, onSkip = { skipFromSigningIn() }) } else { RegisteringPage() }" in screen)
    }

    @Test
    fun `skip during a running sign-in waits for it to end, then skips only if it did not sign in`() {
        val skip = screen.substringAfter("fun skipFromSigningIn() {").substringBefore("fun startRegistration")
        assertTrue("a skip during a running sign-in no longer waits for it",
            Regex("""if \(registration\?\.isActive == true\) \{ if \(!skipAfterSignIn\) \{ [^}]*skipAfterSignIn = true \} \} else \{ backDispatcher\?\.onBackPressed\(\) \}""")
                .containsMatchIn(skip))
        assertTrue("the end of the sign-in no longer makes the pending skip, or makes it after a success",
            Regex("""if \(skipAfterSignIn\) \{ skipAfterSignIn = false if \(result is RegistrationResult\.Failure\) \{ .*?kotlinx\.coroutines\.withContext\(Dispatchers\.Main\) \{ backDispatcher\?\.onBackPressed\(\) \} \} else \{""")
                .containsMatchIn(screen))
        assertEquals("a 2-factor code or a security key asked for after skip is no longer declined", 2,
            Regex("""if \(skipAfterSignIn\) \{ cancelledByUser = true null \} else \{""").findAll(screen).count())
    }

    @Test
    fun `the stage the launcher reads is unchanged, so the iPhone gets the same messages`() {
        assertTrue("the form, not signing in, no longer reads as CREDENTIALS",
            "(step == SignInStep.WAITING || step == SignInStep.CREDENTIALS) && !signingIn -> SmartTxtOnboardingPage.CREDENTIALS" in screen)
        assertTrue("signing in and after the code no longer read as SIGNING_IN",
            "step == SignInStep.FSA -> SmartTxtOnboardingPage.SECURITY_KEY else -> SmartTxtOnboardingPage.SIGNING_IN" in screen)
    }
}
