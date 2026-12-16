package com.offline.dpadmessenger.backend.gmessages

/**
 * Google's browser attestation for SignInGaia, minted on the device that signed in.
 *
 * WHY THIS EXISTS (matrix-app#49, Dec 2026). From Google's messages web build
 * `20261214.03` onward, SignInGaia can answer
 *
 *     403 [7,"The caller does not have permission",[["…TachyonError",[49]]]]
 *
 * — "attestation required". Google wants proof that the sign-in came from a real
 * browser: a token produced by Google's own BotGuard program, run inside a page on
 * messages.google.com, sent as `SignInGaiaRequest.Inner` field 39 together with the
 * User-Agent (and client hints) of the browser that produced it. The flip has no
 * browser, so it cannot make one. The browser the user signed in with can, so the
 * login helpers (the Dumb Down app's sign-in window, and the Firefox add-on) mint it
 * right after sign-in and send it along with the cookies.
 *
 * TRANSPORT. It rides INSIDE the encrypted `gmessages_cookies` map, under the
 * reserved key [COOKIE_KEY], so the launcher's relay code needs no change. That map
 * is otherwise "cookie name → value" and is sent verbatim as a Cookie header, so
 * [splitFromCookies] must run on every path that turns a relayed map into cookies
 * ([GoogleMessagesAccountStore.saveCookies] and the live-session adopt path).
 * The value is standard Base64 of a UTF-8 JSON array (see [parse]) so that, on an
 * OLDER flip that does not know about it, it is at worst one inert, cookie-safe
 * value (no spaces, commas or semicolons) rather than something that breaks the
 * Cookie header.
 *
 * Wire layout of the token (field 39), from observing what Google accepts:
 *     BotGuardToken { snapshot = 1 (string), salt = 2 (bytes), unknownInt3 = 3 (always 1),
 *                     isRetry = 4 (1 when re-asked after a 49) }
 */
data class GMAttestation(
    /** The string the BotGuard program hands back. Opaque; never logged. */
    val snapshot: String?,
    /** The salt the token was bound with (a random uppercase UUID string). */
    val salt: String?,
    /** `navigator.userAgent` of the browser that minted it. Must be sent with it. */
    val userAgent: String?,
    /** Client hints, when the browser has them (Chromium). Firefox/Gecko has none. */
    val secChUa: String?,
    val secChUaMobile: String?,
    val secChUaPlatform: String?,
    /** When the helper minted it (helper's clock, ms since epoch); 0 if unknown. */
    val mintedAtMs: Long,
    /** Which helper made it ("android-app", "firefox"), for support logs. */
    val source: String?,
    /** Set when the helper TRIED and failed; carried so the flip's log says why. */
    val error: String?,
) {
    /** True when this carries a token that can be sent. */
    val usable: Boolean get() = error == null && !snapshot.isNullOrEmpty() && !salt.isNullOrEmpty()

    /**
     * Field 39 as a pblite array: `[snapshot, salt(base64 bytes), 1, isRetry?]`.
     * `salt` is a `bytes` field holding the salt string's UTF-8 bytes.
     */
    fun toPbLite(isRetry: Boolean): String {
        check(usable) { "no usable attestation token" }
        val saltB64 = B64.encode(salt!!.toByteArray(Charsets.UTF_8))
        return "[${PbLite.jsonString(snapshot!!)},${PbLite.jsonString(saltB64)},1," +
            "${if (isRetry) "1" else "null"}]"
    }

    /**
     * Headers that must match the minting browser on the SignInGaia request.
     * A null value means "do not send this header at all": Gecko has no client
     * hints, and sending our Chrome-flavoured defaults next to a Firefox
     * User-Agent would contradict the token.
     */
    fun requestHeaders(): List<Pair<String, String?>> = listOf(
        "user-agent" to userAgent?.takeIf { it.isNotBlank() },
        "sec-ch-ua" to secChUa?.takeIf { it.isNotBlank() },
        "sec-ch-ua-mobile" to secChUaMobile?.takeIf { it.isNotBlank() },
        "sec-ch-ua-platform" to secChUaPlatform?.takeIf { it.isNotBlank() },
    )

    /** Secret-free summary for logs: never the snapshot or salt. */
    fun describe(nowMs: Long = System.currentTimeMillis()): String = buildString {
        append("source=").append(source ?: "?")
        append(" usable=").append(usable)
        if (error != null) append(" error=\"").append(error.take(160)).append('"')
        append(" snapshotLen=").append(snapshot?.length ?: 0)
        append(" age=").append(if (mintedAtMs > 0) "${(nowMs - mintedAtMs) / 1000}s" else "unknown")
        append(" ua=").append(userAgent?.let { uaFamily(it) } ?: "none")
        append(" clientHints=").append(!secChUa.isNullOrBlank())
    }

    companion object {
        /** Reserved key in the relayed cookie map. Never a real Google cookie name. */
        const val COOKIE_KEY = "dumb_attestation"

        /** First element of the payload array; bump if the layout changes. */
        const val FORMAT = "dumb-attest/1"

        /**
         * Decode the relayed value: Base64 (standard alphabet) of the UTF-8 JSON array
         *
         *     ["dumb-attest/1", snapshot, salt, userAgent, secChUa, secChUaMobile,
         *      secChUaPlatform, mintedAtMs, source, error]
         *
         * Returns null for anything that isn't that shape (logged by the caller).
         */
        fun parse(encoded: String?): GMAttestation? {
            if (encoded.isNullOrBlank()) return null
            return runCatching {
                val json = String(B64.decode(encoded.trim()), Charsets.UTF_8)
                val arr = PbLite.parse(json) as? PbLite.Node.Arr ?: return null
                if (arr[0].asStringOrNull() != FORMAT) return null
                GMAttestation(
                    snapshot = arr[1].asStringOrNull(),
                    salt = arr[2].asStringOrNull(),
                    userAgent = arr[3].asStringOrNull(),
                    secChUa = arr[4].asStringOrNull(),
                    secChUaMobile = arr[5].asStringOrNull(),
                    secChUaPlatform = arr[6].asStringOrNull(),
                    mintedAtMs = arr[7].asLongOrNull() ?: 0L,
                    source = arr[8].asStringOrNull(),
                    error = arr[9].asStringOrNull(),
                )
            }.getOrNull()
        }

        /** Inverse of [parse]; used by tests and kept beside it so they cannot drift. */
        fun encode(a: GMAttestation): String {
            fun s(v: String?) = if (v == null) "null" else PbLite.jsonString(v)
            val json = "[${s(FORMAT)},${s(a.snapshot)},${s(a.salt)},${s(a.userAgent)}," +
                "${s(a.secChUa)},${s(a.secChUaMobile)},${s(a.secChUaPlatform)},${a.mintedAtMs}," +
                "${s(a.source)},${s(a.error)}]"
            return B64.encode(json.toByteArray(Charsets.UTF_8))
        }

        /**
         * Separate a relayed map into (real cookies, attestation). The attestation key
         * is ALWAYS removed from the cookie side, even when it doesn't parse, so it can
         * never be sent to Google as a cookie.
         */
        fun splitFromCookies(raw: Map<String, String>): Pair<Map<String, String>, GMAttestation?> {
            if (!raw.containsKey(COOKIE_KEY)) return raw to null
            val cookies = raw.filterKeys { it != COOKIE_KEY }
            return cookies to parse(raw[COOKIE_KEY])
        }

        /** Browser family + major version only ("Firefox/146"), for logs. */
        internal fun uaFamily(ua: String): String =
            Regex("(Firefox|Chrome|Safari)/(\\d+)").find(ua)?.let { "${it.groupValues[1]}/${it.groupValues[2]}" }
                ?: ua.take(24)

        /**
         * True when a failed SignInGaia body is Google's "attestation required":
         * a TachyonError with code 49 in the error details.
         */
        fun isAttestationRequired(code: Int, body: String): Boolean {
            if (code != 403) return false
            val marker = body.indexOf("TachyonError")
            if (marker < 0) return false
            return Regex("TachyonError\"\\s*,\\s*\\[\\s*49\\s*[,\\]]").containsMatchIn(body.substring(marker))
        }
    }
}
