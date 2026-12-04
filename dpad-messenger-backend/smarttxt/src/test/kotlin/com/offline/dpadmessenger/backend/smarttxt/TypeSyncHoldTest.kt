package com.offline.dpadmessenger.backend.smarttxt

import com.offline.dpadmessenger.backend.smarttxt.ui.typeSyncBox
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Type Sync text that arrives while setup is on its way to Smart Txt's sign-in
 * form waits for the form instead of going to a blind paste with no box up
 * (29 Nov 2026).
 *
 * The live iPhone app shows "enter your Apple ID + password using type sync" in
 * the same tap that moves the flip on, and the flip needs a few seconds to get
 * its form up. An Apple ID sent in that gap was lost, the password then landed
 * in the empty Apple ID box in plain sight, and the Apple ID sent again went to
 * the password box, signing in with the two swapped. Found by reading the code,
 * not seen on a phone.
 *
 * Driven at [SmartTxtFieldBridge] with its main-thread hand-off either run in
 * place or queued by hand, and its clock set by the test. What only a phone
 * shows: the iPhone's texts really arriving before the form and landing right.
 *
 * No CI job runs these: run them by hand.
 */
class TypeSyncHoldTest {

    private val defaultClock = SmartTxtFieldBridge.nowMs
    private var clock = 1_000L
    private var pasted = mutableListOf<String>()
    private val queued = ArrayDeque<Runnable>()

    @Before
    fun freshBridge() {
        SmartTxtFieldBridge.resetTypeSyncForTest()
        SmartTxtFieldBridge.postToMain = { it.run() }
        SmartTxtFieldBridge.nowMs = { clock }
    }

    @After
    fun leaveNothingBehind() {
        SmartTxtFieldBridge.resetTypeSyncForTest()
        SmartTxtFieldBridge.postToMain = { it.run() }
        SmartTxtFieldBridge.nowMs = defaultClock
    }

    private fun send(text: String) = SmartTxtFieldBridge.offerTypeSyncText(text) { pasted += text }

    private fun recordingSink(into: MutableList<String>, takes: Boolean = true): (String) -> Boolean =
        { into += it; takes }

    @Test
    fun `before the form is up, setup's texts wait for it and reach it in order`() {
        SmartTxtFieldBridge.expectSetupForm(true)
        send("apple@example.com")
        send("pa55word")
        assertEquals("a text was pasted into nothing before the form was up", emptyList<String>(), pasted)

        val taken = mutableListOf<String>()
        SmartTxtFieldBridge.setTypeSyncSink(recordingSink(taken))
        assertEquals(listOf("apple@example.com", "pa55word"), taken)
        assertEquals(emptyList<String>(), pasted)
    }

    @Test
    fun `handed over one after the other, the password lands in the password box`() {
        // The form's own choice of box (typeSyncBox) over state each text
        // sets, as SmartTxtSetupScreen's sink does: the second text must see
        // the first one's Apple ID, or both go to the Apple ID box again.
        var appleId = ""
        var appleIdWhole = false
        var password = ""
        val form: (String) -> Boolean = { text ->
            when (typeSyncBox(appleId.isBlank(), appleIdWhole, password.isEmpty(), focused = null,
                sameAsAppleId = appleId.isNotBlank() && text.trim() == appleId.trim())) {
                SmartTxtTextField.APPLE_ID -> { appleId = text.trim(); appleIdWhole = true }
                SmartTxtTextField.PASSWORD -> password = text
            }
            true
        }
        SmartTxtFieldBridge.expectSetupForm(true)
        send("apple@example.com")
        send("pa55word")
        SmartTxtFieldBridge.setTypeSyncSink(form)
        assertEquals("apple@example.com", appleId)
        assertEquals("the password went to the Apple ID box, in plain sight", "pa55word", password)
    }

    @Test
    fun `outside setup's way to the form nothing waits, the paste runs as before`() {
        send("hello")
        assertEquals(listOf("hello"), pasted)
    }

    @Test
    fun `a third text while two wait is dropped, never pasted`() {
        SmartTxtFieldBridge.expectSetupForm(true)
        send("apple@example.com")
        send("pa55word")
        send("apple@example.com")
        val taken = mutableListOf<String>()
        SmartTxtFieldBridge.setTypeSyncSink(recordingSink(taken))
        assertEquals("the form got the texts out of order, or more than the first two",
            listOf("apple@example.com", "pa55word"), taken)
        assertEquals(emptyList<String>(), pasted)
    }

    @Test
    fun `a text that waited over a minute is dropped, not handed over or pasted`() {
        SmartTxtFieldBridge.expectSetupForm(true)
        send("old@example.com")
        clock += 30_000
        send("pa55word")
        clock += 31_000 // the first has waited 61 s, the second 31 s
        val taken = mutableListOf<String>()
        SmartTxtFieldBridge.setTypeSyncSink(recordingSink(taken))
        assertEquals("a text over a minute old reached the form", listOf("pa55word"), taken)
        assertEquals(emptyList<String>(), pasted)
    }

    @Test
    fun `setup leaving the step drops what waits, and later text is pasted again`() {
        SmartTxtFieldBridge.expectSetupForm(true)
        send("apple@example.com")
        SmartTxtFieldBridge.expectSetupForm(false)
        val taken = mutableListOf<String>()
        SmartTxtFieldBridge.setTypeSyncSink(recordingSink(taken))
        assertEquals("a text for a form that never came reached a later one", emptyList<String>(), taken)
        assertEquals("a dropped text was pasted late", emptyList<String>(), pasted)

        SmartTxtFieldBridge.setTypeSyncSink(null)
        send("hello")
        assertEquals(listOf("hello"), pasted)
    }

    @Test
    fun `a text arriving as the form comes up still goes after the ones waiting`() {
        // Hand-offs queued, as on the main thread: the live text's delivery is
        // queued BEFORE the form's hand-over of the waiting ones.
        SmartTxtFieldBridge.postToMain = { queued.addLast(it) }
        SmartTxtFieldBridge.expectSetupForm(true)
        send("apple@example.com")
        send("pa55word")
        runQueued()
        send("again")
        val taken = mutableListOf<String>()
        SmartTxtFieldBridge.setTypeSyncSink(recordingSink(taken))
        runQueued()
        assertEquals(listOf("apple@example.com", "pa55word", "again"), taken)
    }

    @Test
    fun `a form not ready yet keeps the waiting text, and takes it once it says it is ready`() {
        // The review's case: Smart Txt brought back from the background sets
        // its sink a frame before it recomposes into setup's mode, and its
        // sink refuses until then.
        var ready = false
        val taken = mutableListOf<String>()
        SmartTxtFieldBridge.expectSetupForm(true)
        send("apple@example.com")
        SmartTxtFieldBridge.setTypeSyncSink { if (ready) { taken += it; true } else false }
        assertEquals("a refused waiting text was pasted blind", emptyList<String>(), pasted)
        assertEquals(emptyList<String>(), taken)

        ready = true
        SmartTxtFieldBridge.typeSyncFormReady()
        assertEquals(listOf("apple@example.com"), taken)
        assertEquals(emptyList<String>(), pasted)
    }

    @Test
    fun `a live text waits behind a held one the form isn't ready for`() {
        var ready = false
        val taken = mutableListOf<String>()
        SmartTxtFieldBridge.expectSetupForm(true)
        send("apple@example.com")
        SmartTxtFieldBridge.setTypeSyncSink { if (ready) { taken += it; true } else false }
        send("pa55word")
        assertEquals("the password went in ahead of the Apple ID, or was pasted",
            emptyList<String>(), taken + pasted)
        ready = true
        SmartTxtFieldBridge.typeSyncFormReady()
        assertEquals(listOf("apple@example.com", "pa55word"), taken)
    }

    @Test
    fun `with nothing waiting, a text the form declines is pasted as before`() {
        SmartTxtFieldBridge.expectSetupForm(true)
        val seen = mutableListOf<String>()
        SmartTxtFieldBridge.setTypeSyncSink(recordingSink(seen, takes = false))
        send("123456")
        assertEquals(listOf("123456"), seen)
        assertEquals(listOf("123456"), pasted)
    }

    @Test
    fun `the bridge never logs a text`() {
        val src = listOf(
            File("src/main/kotlin/com/offline/dpadmessenger/backend/smarttxt/SmartTxtFieldBridge.kt"),
            File("smarttxt/src/main/kotlin/com/offline/dpadmessenger/backend/smarttxt/SmartTxtFieldBridge.kt"),
        ).first { it.isFile }.readText()
        val logLines = src.lines().filter { Regex("""\bLog\.\w\(""").containsMatchIn(it) }
        assertFalse("no Log calls found: the check reads the wrong file", logLines.isEmpty())
        // A plain string: in a raw one, "$text" would be read as a template.
        val leaking = logLines.filter { Regex("\\\$text\\b|\\\$\\{[^}]*\\btext\\b[^}]*\\}|\\.text\\b|\\\$value\\b").containsMatchIn(it) }
        assertEquals("a log line prints a Type Sync text", emptyList<String>(), leaking)
    }

    private fun runQueued() {
        while (queued.isNotEmpty()) queued.removeFirst().run()
    }
}
