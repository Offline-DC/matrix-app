package com.offline.dpadmessenger.backend.gmessages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class GMAttestationTest {

    private val firefoxUa = "Mozilla/5.0 (Android 14; Mobile; rv:146.0) Gecko/146.0 Firefox/146.0"

    private fun token(
        error: String? = null,
        ua: String? = firefoxUa,
        mintedAtMs: Long = 1_797_420_000_000L,
    ) = GMAttestation(
        snapshot = if (error == null) "SNAPSHOT-abc" else null,
        salt = if (error == null) "0F1E2D3C-AAAA-BBBB-CCCC-112233445566" else null,
        userAgent = ua,
        secChUa = null, secChUaMobile = null, secChUaPlatform = null,
        mintedAtMs = mintedAtMs,
        source = "android-app",
        error = error,
    )

    /** What the JS helpers send: base64(UTF-8 JSON array). Built here the way they build it. */
    private fun helperValue(json: String) = Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))

    @Test fun parsesWhatTheHelpersSend() {
        val v = helperValue(
            """["dumb-attest/1","SNAPé","SALT-1","$firefoxUa",null,null,null,1797420000000,"firefox",null]""",
        )
        val a = GMAttestation.parse(v)!!
        assertEquals("SNAPé", a.snapshot)
        assertEquals("SALT-1", a.salt)
        assertEquals(firefoxUa, a.userAgent)
        assertNull(a.secChUa)
        assertEquals(1_797_420_000_000L, a.mintedAtMs)
        assertEquals("firefox", a.source)
        assertTrue(a.usable)
    }

    @Test fun helperFailureIsCarriedButNotUsable() {
        val v = helperValue("""["dumb-attest/1",null,null,"$firefoxUa",null,null,null,1,"android-app","Waa/Create 403"]""")
        val a = GMAttestation.parse(v)!!
        assertFalse(a.usable)
        assertEquals("Waa/Create 403", a.error)
    }

    @Test fun rejectsOtherShapes() {
        assertNull(GMAttestation.parse(null))
        assertNull(GMAttestation.parse(""))
        assertNull(GMAttestation.parse("not base64 at all !!!"))
        assertNull(GMAttestation.parse(helperValue("""["something-else",1,2]""")))
        assertNull(GMAttestation.parse(helperValue("""{"token":"x"}""")))
    }

    @Test fun encodeParseRoundTrip() {
        val a = token()
        assertEquals(a, GMAttestation.parse(GMAttestation.encode(a)))
    }

    @Test fun splitAlwaysRemovesTheKeyFromCookies() {
        val good = mapOf("SID" to "s", "OSID" to "o", GMAttestation.COOKIE_KEY to GMAttestation.encode(token()))
        val (cookies, att) = GMAttestation.splitFromCookies(good)
        assertEquals(setOf("SID", "OSID"), cookies.keys)
        assertTrue(att!!.usable)

        // Even an unreadable value must never be sent to Google as a cookie.
        val bad = mapOf("SID" to "s", GMAttestation.COOKIE_KEY to "garbage")
        val (cookies2, att2) = GMAttestation.splitFromCookies(bad)
        assertEquals(setOf("SID"), cookies2.keys)
        assertNull(att2)

        val none = mapOf("SID" to "s")
        assertEquals(none to null, GMAttestation.splitFromCookies(none))
    }

    @Test fun encodedValueIsCookieSafe() {
        // On an OLDER flip the value lands in a Cookie header; it must not break it.
        val v = GMAttestation.encode(token())
        assertFalse(v.any { it == ';' || it == ',' || it == ' ' || it == '"' || it == '\n' })
    }

    @Test fun field39Layout() {
        // BotGuardToken { snapshot=1, salt=2 (bytes, base64 in pblite), unknownInt3=3 (=1), isRetry=4 }
        val pb = token().toPbLite(isRetry = false)
        val arr = PbLite.parse(pb) as PbLite.Node.Arr
        assertEquals("SNAPSHOT-abc", arr[0].asStringOrNull())
        assertEquals(
            "0F1E2D3C-AAAA-BBBB-CCCC-112233445566",
            String(Base64.getDecoder().decode(arr[1].asStringOrNull()), Charsets.UTF_8),
        )
        assertEquals(1, arr[2].asIntOrNull())
        assertEquals(PbLite.Node.Null, arr[3])
        assertEquals(1, (PbLite.parse(token().toPbLite(isRetry = true)) as PbLite.Node.Arr)[3].asIntOrNull())
    }

    @Test fun signInGaiaRequestCarriesField39OnlyWithAUsableToken() {
        val with = GMGaiaClient.buildSignInGaiaRequest("req-1", "messages-web-abc", "REFRESHKEY", token())
        val root = PbLite.parse(with) as PbLite.Node.Arr
        val inner = root[1] as PbLite.Node.Arr
        assertEquals(39, inner.items.size)
        assertEquals("messages-web-abc", inner[0][1].asStringOrNull())
        assertEquals("REFRESHKEY", inner[35].asStringOrNull())
        assertEquals("SNAPSHOT-abc", inner[38][0].asStringOrNull())
        assertEquals("GDitto", root[3].asStringOrNull())

        // No token, or a failed one: byte-for-byte the request we sent before this change.
        for (a in listOf(null, token(error = "timed out"))) {
            val without = GMGaiaClient.buildSignInGaiaRequest("req-1", "messages-web-abc", "REFRESHKEY", a)
            val inner2 = (PbLite.parse(without) as PbLite.Node.Arr)[1] as PbLite.Node.Arr
            assertEquals(36, inner2.items.size)
            assertFalse(without.contains("SNAPSHOT"))
        }
    }

    @Test fun headersFollowTheMintingBrowser() {
        val h = token().requestHeaders().toMap()
        assertEquals(firefoxUa, h["user-agent"])
        // Firefox has no client hints: they must be REMOVED, not left at our Chrome defaults.
        assertTrue(h.containsKey("sec-ch-ua") && h["sec-ch-ua"] == null)
        assertTrue(h.containsKey("sec-ch-ua-platform") && h["sec-ch-ua-platform"] == null)
    }

    @Test fun recognisesError49FromTheCustomerLogs() {
        // Verbatim 136-byte body from both 2026-12-15 customer bundles.
        val body = """[7,"The caller does not have permission",[["type.googleapis.com/google.internal.communications.instantmessaging.v1.TachyonError",[49]]]]"""
        assertEquals(136, body.length)
        assertTrue(GMAttestation.isAttestationRequired(403, body))
        assertFalse(GMAttestation.isAttestationRequired(401, body))
        assertFalse(GMAttestation.isAttestationRequired(403, body.replace("[49]", "[4]")))
        assertFalse(GMAttestation.isAttestationRequired(403, body.replace("[49]", "[490]")))
        assertFalse(GMAttestation.isAttestationRequired(403, """[7,"The caller does not have permission"]"""))
    }

    @Test fun describeNeverLeaksTheToken() {
        val d = token().describe(nowMs = 1_797_420_030_000L)
        assertFalse(d.contains("SNAPSHOT"))
        assertFalse(d.contains("0F1E2D3C"))
        assertTrue(d.contains("age=30s"))
        assertTrue(d.contains("ua=Firefox/146"))
    }
}
