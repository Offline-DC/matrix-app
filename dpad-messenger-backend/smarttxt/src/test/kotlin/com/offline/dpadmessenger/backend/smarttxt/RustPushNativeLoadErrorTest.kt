package com.offline.dpadmessenger.backend.smarttxt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins that a failed `System.loadLibrary("smarttxt_ffi")` leaves its reason somewhere a
 * Smart Txt export can show it (matrix-app#52).
 *
 * The case this file exists for: in Dec 2026 a phone that had been signed in and receiving
 * messages updated the launcher and Smart Txt then said "iMessage engine isn't available
 * on this device". The bundle had `native.loaded=false` and nothing else: the load error
 * was only ever logged once, at class init, before the diagnostics ring was capturing.
 *
 * On the JVM the `.so` can never load, so [RustPushNative] is a real failed load here.
 */
class RustPushNativeLoadErrorTest {

    @Test
    fun `a failed load keeps the exception class and the library name`() {
        assertFalse("the .so cannot load on the JVM", RustPushNative.loaded)
        val reason = RustPushNative.loadError
        assertNotNull("loadError must be set when loaded=false", reason)
        assertTrue("names the exception: $reason", reason!!.startsWith("UnsatisfiedLinkError: "))
        assertTrue("names the library: $reason", reason.contains("smarttxt_ffi"))
    }

    @Test
    fun `describeLoadError is class plus message, one line, capped`() {
        assertEquals(
            "UnsatisfiedLinkError: dlopen failed: library \"libc++_shared.so\" not found",
            RustPushNative.describeLoadError(
                UnsatisfiedLinkError("dlopen failed: library \"libc++_shared.so\" not found"),
            ),
        )
        assertEquals("SecurityException: (no message)", RustPushNative.describeLoadError(SecurityException()))
        val long = RustPushNative.describeLoadError(UnsatisfiedLinkError("x".repeat(1000) + "\nsecond line"))
        assertTrue("capped: ${long.length}", long.length <= RustPushNative.LOAD_ERROR_MAX_CHARS)
        assertFalse("one line", long.contains('\n'))
    }

    @Test
    fun `snapshot lines add loadError only when the load failed`() {
        assertEquals("native.loaded=true\n", SmartTxtDiagSnapshot.nativeLoadLines(true, null))
        assertEquals(
            "native.loaded=false\nnative.loadError=UnsatisfiedLinkError: boom\n",
            SmartTxtDiagSnapshot.nativeLoadLines(false, "UnsatisfiedLinkError: boom"),
        )
        assertEquals(
            "native.loaded=false\nnative.loadError=unknown\n",
            SmartTxtDiagSnapshot.nativeLoadLines(false, null),
        )
    }

    @Test
    fun `the create log line carries the reason`() {
        assertEquals(
            "create: native library not available — UnsatisfiedLinkError: boom",
            SmartTxtRepository.nativeMissingLogLine("UnsatisfiedLinkError: boom"),
        )
        assertEquals("create: native library not available", SmartTxtRepository.nativeMissingLogLine(null))
    }

    @Test
    fun `a long Android class-loader message keeps the verdict at the end`() {
        // Shape of Android 8-11's UnsatisfiedLinkError when the .so is missing after an
        // update: the class-loader dump comes first, the reason last.
        val msg = "dalvik.system.PathClassLoader[DexPathList[[zip file \"/data/app/~~Zk3x9Qf1aB2cD3eF4gH5iJ==/" +
            "com.offlineinc.dumbdownlauncher-AbCdEfGhIjKlMnOpQrStUv==/base.apk\"],nativeLibraryDirectories=[" +
            "/data/app/~~Zk3x9Qf1aB2cD3eF4gH5iJ==/com.offlineinc.dumbdownlauncher-AbCdEfGhIjKlMnOpQrStUv==/lib/arm, " +
            "/data/app/~~Zk3x9Qf1aB2cD3eF4gH5iJ==/com.offlineinc.dumbdownlauncher-AbCdEfGhIjKlMnOpQrStUv==/base.apk!/lib/armeabi-v7a, " +
            "/system/lib, /system_ext/lib, /product/lib, /vendor/lib]]] couldn't find \"libsmarttxt_ffi.so\""
        val reason = RustPushNative.describeLoadError(UnsatisfiedLinkError(msg))
        assertTrue("message is longer than the cap", msg.length > RustPushNative.LOAD_ERROR_MAX_CHARS)
        assertTrue("capped: ${reason.length}", reason.length <= RustPushNative.LOAD_ERROR_MAX_CHARS)
        assertTrue("keeps the start: $reason", reason.startsWith("UnsatisfiedLinkError: dalvik.system.PathClassLoader"))
        assertTrue("keeps the verdict: $reason", reason.endsWith("couldn't find \"libsmarttxt_ffi.so\""))
        assertTrue("marks the cut: $reason", reason.contains(" … "))
    }
}
