package com.offline.dpadmessenger.backend.core.analytics

import android.content.Context
import android.widget.Toast
import androidx.annotation.StringRes

/**
 * Drop-in for [Toast.makeText] that also reports the toast to [Analytics].
 *
 * WHY. Toasts are how most of the launcher and the messenger backends tell the
 * user something went wrong ("App not found", "couldn't save contact", "smart
 * txt isn't included in ur plan" …), and there is no central error helper:
 * ~100 `Toast.makeText` call sites across ~35 files. Wrapping the one factory
 * every one of them already calls catches them all with a mechanical rename,
 * and catches the next one too as long as it copies its neighbours. The
 * alternative — a hand-written `Analytics.trackError` beside each call — would
 * have to be remembered at every new site, and wouldn't be.
 *
 * ERROR OR NOT. Not every toast is an error ("saved", "torch on"). A toast
 * whose text reads like a failure (see [looksLikeError]) is sent as the shared
 * [Events.ERROR] event with `source = "toast"`, so it ranks alongside error
 * screens in one report; every other toast is sent as "Toast Shown". The test
 * is a word list, not a flag at the call site, so the rename stays mechanical;
 * a toast it misfiles is still in Mixpanel, only under the other name.
 *
 * Recorded when the toast is MADE, not shown. Every call site in both repos
 * chains `.show()` straight onto it, so the two are the same moment.
 */
object TrackedToast {
    @JvmStatic
    fun makeText(context: Context, text: CharSequence?, duration: Int): Toast {
        record(context, text?.toString())
        return Toast.makeText(context, text, duration)
    }

    @JvmStatic
    fun makeText(context: Context, @StringRes resId: Int, duration: Int): Toast {
        record(context, runCatching { context.getString(resId) }.getOrNull())
        return Toast.makeText(context, resId, duration)
    }

    // The context is nearly always the Activity (or Service) that raised the
    // toast, which is the "where" we want; an application context reports as
    // the Application class, which is still better than nothing.
    private fun record(context: Context, message: String?) = report(context.javaClass.simpleName, message)

    /**
     * Report a toast-like message drawn by something other than [Toast] — the
     * gallery's in-Compose pill, for one — with the same error/not-error split.
     */
    @JvmStatic
    fun report(screen: String, message: String?) {
        if (message.isNullOrBlank()) return
        if (looksLikeError(message)) {
            Analytics.trackError(source = "toast", message = message, props = mapOf("screen" to screen))
        } else {
            Analytics.track("Toast Shown", mapOf("message" to message.take(500), "screen" to screen))
        }
    }

    private val ERROR_WORDS = Regex(
        "\\b(fail|failed|failure|error|couldn['’]?t|can['’]?t|cannot|unable|not found|" +
            "not available|unavailable|invalid|denied|sorry|no internet|no connection|" +
            "timed out|timeout|isn['’]?t|wasn['’]?t|missing|try again|required|no sim)\\b",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Also any message that opens with "no " — the launcher's house phrasing
     * for a missing capability: "no dialer on this phone", "no contacts app",
     * "no number to text".
     */
    fun looksLikeError(message: String): Boolean =
        ERROR_WORDS.containsMatchIn(message) || message.trimStart().startsWith("no ", ignoreCase = true)
}
