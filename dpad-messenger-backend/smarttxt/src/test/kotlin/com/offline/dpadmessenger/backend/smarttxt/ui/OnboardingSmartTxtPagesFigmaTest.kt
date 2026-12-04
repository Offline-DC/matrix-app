package com.offline.dpadmessenger.backend.smarttxt.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Three of the owner's "Match Figma on all" (30 Nov) on this library's setup
 * pages, read from the source because composing them needs the soft-key host
 * and Smart Txt's account store:
 *  - "onboarding - 6.2" (2913:3425) draws only "skip" on the right; the
 *    soft-left "resend" this page had from 12 Nov is gone. The "skip" is Tae's
 *    (b509829) and must stay as it is.
 *  - 6.4 / 6.5 (2913:3488, 2951:4896) fill their unfocused cards with the
 *    file's variable fixed/fill, #14140C26, not #14140C at 10 % (#E3DE86).
 *  - 6.4 / 6.5 draw the bar with the fill the launcher hands over for them
 *    (136 px), while 6.2 keeps the step's (188 px).
 *
 * What it cannot see: how the cards and keys look on the phone.
 *
 * No CI job runs these: run them by hand.
 */
class OnboardingSmartTxtPagesFigmaTest {

    private val source = listOf(
        File("src/main/kotlin/com/offline/dpadmessenger/backend/smarttxt/ui/OnboardingSmartTxtPages.kt"),
        File("smarttxt/src/main/kotlin/com/offline/dpadmessenger/backend/smarttxt/ui/OnboardingSmartTxtPages.kt"),
    ).first { it.isFile }.readText()
        .replace(Regex("(?s)/\\*.*?\\*/"), " ")
        .replace(Regex("(?m)(^|\\s)//[^\\n]*"), " ")
        .replace(Regex("\\s+"), " ")

    @Test
    fun `the 2-factor page draws Tae's skip and no resend`() {
        val page = source.substringAfter("internal fun OnboardingTwoFactorPage(").substringBefore("internal fun ")
        assertTrue("precondition: OnboardingTwoFactorPage not found", page.contains("SoftKeys("))
        assertTrue(
            "the 2-factor page's \"skip\" changed or went (it is Tae's)",
            "SoftKeys( right = if (backDispatcher == null) null else SoftKey(\"skip\") { backDispatcher.onBackPressed() }, )" in page,
        )
        assertFalse("the 2-factor page draws a left key again (\"resend\"?)", "left =" in page)
        assertFalse("the 2-factor page offers \"resend\" again", "\"resend\"" in page)
    }

    @Test
    fun `the send-from cards use the file's fixed-fill variable`() {
        assertTrue(
            "the unfocused card fill is no longer fixed/fill #14140C26",
            "private val ObCardFill = Color(0x2614140C)" in source,
        )
        assertTrue(
            "the unfocused cards no longer use ObCardFill",
            ".background(if (focused) ObDark else ObCardFill, RoundedCornerShape(8.dp))" in source,
        )
    }

    @Test
    fun `the send-from cards draw their own fill, the 2-factor page the step's`() {
        assertTrue(
            "the bar no longer falls back to the step's fill",
            "internal fun ObProgressBar( modifier: Modifier = Modifier, fraction: Float? = LocalOnboardingProgress.current, ) { fraction ?: return" in source,
        )
        val picker = source.substringAfter("internal fun OnboardingHandlePicker(").substringBefore("private fun HandleCard(")
        assertTrue(
            "6.4 / 6.5 no longer draw the fill handed over for them",
            "ObProgressBar( Modifier.align(Alignment.TopStart), fraction = LocalOnboardingHandlesProgress.current ?: LocalOnboardingProgress.current, )" in picker,
        )
        val twoFactor = source.substringAfter("internal fun OnboardingTwoFactorPage(").substringBefore("internal fun ")
        assertTrue("6.2 no longer draws the step's fill", "ObProgressBar(Modifier.align(Alignment.TopStart))" in twoFactor)
    }
}
