package com.offline.dpadmessenger.backend.smarttxt.ui

/*
 * The decisions behind Smart Txt's sign-in screens, kept out of the Compose
 * code so they can be unit-tested without a device (SmartTxtSignInRulesTest).
 * The screens only map their state onto these inputs and act on the result.
 */

/** What the setup screen does with a login typed on the iPhone (smart_txt_login). */
internal enum class IphoneLoginAction {
    /** Fill in the Apple ID and password, start signing in, reply `signing_in`. */
    START,
    /** Already signed in: reply `already_signed_in`, start nothing. */
    REFUSE_SIGNED_IN,
    /** "login manually" was chosen on the flip: reply `manual`, start nothing. */
    REFUSE_MANUAL,
    /** The iPhone resending while its sign-in runs: reply `signing_in` again. */
    RESEND_SIGNING_IN,
    /** The iPhone resending while the flip waits for a 2FA code: reply `needs_2fa` again. */
    RESEND_NEEDS_2FA,
    /** On the security-key page: say nothing (fsa_challenge is already re-sent on reconnect). */
    IGNORE,
}

/**
 * Never starts a second native sign-in over a running one: a login that
 * arrives while one runs is the iPhone resending, and gets told where things
 * stand instead.
 */
internal fun iphoneLoginAction(
    signedIn: Boolean,
    manual: Boolean,
    signInRunning: Boolean,
    onTwoFactor: Boolean,
    onSecurityKey: Boolean,
): IphoneLoginAction = when {
    signedIn -> IphoneLoginAction.REFUSE_SIGNED_IN
    manual -> IphoneLoginAction.REFUSE_MANUAL
    signInRunning -> when {
        onTwoFactor -> IphoneLoginAction.RESEND_NEEDS_2FA
        onSecurityKey -> IphoneLoginAction.IGNORE
        else -> IphoneLoginAction.RESEND_SIGNING_IN
    }
    else -> IphoneLoginAction.START
}

/**
 * Whether a sign-in may go to Apple at all: only with both an Apple ID and a
 * password. A blank Apple ID used to be swapped for "demo@icloud.com" (a mock
 * leftover), so OK on setup's keyless page, or "sign in" with empty boxes,
 * sent a pointless failing sign-in to Apple (owner, 2026-11-06).
 */
internal fun canSignIn(appleId: String, password: String): Boolean =
    appleId.isNotBlank() && password.isNotEmpty()

/**
 * Which box a Type Sync text from the phone goes into on setup's form: the
 * Apple ID box while it is empty, or when the text IS the Apple ID already in
 * it ([sameAsAppleId] — the phone sending it again, which a person does when
 * nothing seems to have happened; in the password box it would have been
 * signed in as the password, review 24 Nov 2026); the password box right
 * after the phone sent the Apple ID (until a password is in) — by what is
 * filled rather than by focus, which the form reports 150 ms after it moves,
 * so a password sent straight after the Apple ID can't land in the Apple ID
 * box, in plain sight; otherwise the box that has focus, or the password box
 * when none has.
 */
internal fun typeSyncBox(
    appleIdBlank: Boolean,
    appleIdFromPhone: Boolean,
    passwordEmpty: Boolean,
    focused: com.offline.dpadmessenger.backend.smarttxt.SmartTxtTextField?,
    sameAsAppleId: Boolean = false,
): com.offline.dpadmessenger.backend.smarttxt.SmartTxtTextField = when {
    appleIdBlank || sameAsAppleId -> com.offline.dpadmessenger.backend.smarttxt.SmartTxtTextField.APPLE_ID
    appleIdFromPhone && passwordEmpty -> com.offline.dpadmessenger.backend.smarttxt.SmartTxtTextField.PASSWORD
    else -> focused ?: com.offline.dpadmessenger.backend.smarttxt.SmartTxtTextField.PASSWORD
}

/** What setup's form does by itself as the smartphone sends its values. */
internal enum class AutoSignInAction { NOTHING, FOCUS_PASSWORD, SIGN_IN }

/**
 * During setup the form moves to the password box and signs in by itself once
 * the smartphone has sent both values over Type Sync — the rule this form had
 * until 18 Nov 2026 (removed in b509829), back on 24 Nov for the phone apps
 * that still expect it: the live iPhone app's "sync ur messages" page, and the
 * new one with any launcher it doesn't know as signing in on its own page.
 *
 * [heldAfterFailure]: a sign-in with these exact values already failed, or was
 * backed out of on the 2FA page. Then it does NOT sign in again by itself
 * until the Apple ID or password changes: before this, "retry" (or Back) on
 * the error page sent the same wrong password to Apple again 0.8 s later,
 * every time, which is how an account gets locked (the "password loop",
 * 2026-11-06), and Back on the 2FA page did the same, with a new 2FA prompt
 * each time (10 Nov review). OK on the form still signs in on purpose.
 *
 * [appleIdWhole] / [passwordWhole]: the box's last change was a value the
 * smartphone sent over Type Sync, handed to the form by the launcher
 * (SmartTxtFieldBridge.offerTypeSyncText). Key presses never count. Until 18
 * Nov this was guessed from the edit (more than one character at once), which
 * a multi-letter T9 commit could fake — the reason the rule was taken out;
 * stray keypad presses under the launcher's page sent a junk sign-in to Apple
 * once (F35, 2026-11-06). A value the new iPhone app's prompt sets
 * (text_field_value) doesn't count either: that prompt has the person press
 * "sign in" on the flip.
 */
internal fun autoSignInAction(
    inSetup: Boolean,
    onForm: Boolean,
    signingIn: Boolean,
    showingError: Boolean,
    heldAfterFailure: Boolean,
    appleIdBlank: Boolean,
    passwordEmpty: Boolean,
    appleIdWhole: Boolean,
    passwordWhole: Boolean,
): AutoSignInAction = when {
    !inSetup || !onForm || signingIn || showingError -> AutoSignInAction.NOTHING
    appleIdBlank || !appleIdWhole -> AutoSignInAction.NOTHING
    passwordEmpty -> AutoSignInAction.FOCUS_PASSWORD
    heldAfterFailure || !passwordWhole -> AutoSignInAction.NOTHING
    else -> AutoSignInAction.SIGN_IN
}

/** What Back (the flip's delete key) does on a 2FA code page. */
internal enum class BackKeyAction { DELETE_DIGIT, LEAVE_PAGE, NOTHING }

/**
 * For a Back key-down on a 2FA page: delete the last digit while there is
 * one; on an empty box, leave the page, but only on a fresh press, so
 * holding Back to clear the box can't carry on and leave by accident.
 */
internal fun backKeyAction(codeLength: Int, repeatCount: Int): BackKeyAction = when {
    codeLength > 0 -> BackKeyAction.DELETE_DIGIT
    repeatCount == 0 -> BackKeyAction.LEAVE_PAGE
    else -> BackKeyAction.NOTHING
}
