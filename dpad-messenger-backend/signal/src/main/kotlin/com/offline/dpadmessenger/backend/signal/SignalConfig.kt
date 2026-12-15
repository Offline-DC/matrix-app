package com.offline.dpadmessenger.backend.signal

/**
 * Host-supplied configuration for the Signal backend, mirroring
 * `gmessages/GoogleMessagesConfig`.
 *
 * The host app sets [messengerActivityClassName] (its messenger Activity's
 * fully-qualified name) so a future Signal notifier can open it on tap without
 * this module needing a compile dependency on the host. Left null in the demo
 * app (no notifications there).
 */
object SignalConfig {
    @Volatile
    var messengerActivityClassName: String? = null

    /**
     * Asked each time the unlinked Signal screen opens: is this phone
     * STANDALONE — on a plan with no smartphone to link to? True sends
     * [com.offline.dpadmessenger.backend.signal.ui.SignalApp] to primary
     * registration (phone number + SMS code) instead of the "scan this from
     * your main phone" QR, which such a user could never complete.
     *
     * A function and not a flag because the plan can change between launches
     * (the launcher re-reads it on every boot), and null — the demo app, or a
     * host that has not set it — keeps today's behaviour exactly.
     *
     * The host owns one more thing this module cannot: telling the user what
     * registering does to their existing Signal, and getting a yes, BEFORE it
     * returns true here for the first time. Registration starts without asking
     * again.
     */
    @Volatile
    var standalone: (() -> Boolean)? = null

    /** The SIM's own number, in any format, to prefill registration. Null/blank = the user types it. */
    @Volatile
    var phoneNumber: (() -> String?)? = null

    /**
     * Called with true when the captcha page appears and false when it goes.
     * The captcha is a web puzzle that needs a pointer; on a D-pad phone the
     * host is what can provide one (the launcher turns its mouse cursor on).
     */
    @Volatile
    var onCaptchaShown: ((Boolean) -> Unit)? = null

    /**
     * Opens the host's "linked devices" page (list, link by scanning the other
     * device's QR, unlink). The page's contents are this module's
     * `SignalDevicesScreen`; the host supplies the camera around it. When set,
     * and this phone is the account's main device, Settings shows a
     * "Linked devices" row that calls this.
     */
    @Volatile
    var onOpenLinkedDevices: (() -> Unit)? = null
}
