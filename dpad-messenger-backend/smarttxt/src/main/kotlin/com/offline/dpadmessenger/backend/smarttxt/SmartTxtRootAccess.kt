package com.offline.dpadmessenger.backend.smarttxt

import java.io.InputStream

/**
 * Root operations Smart Txt needs, supplied by the host app.
 *
 * The launcher that hosts Smart Txt owns a root service (libsu RootService,
 * talked to over AIDL) and installs an implementation here at process start —
 * the same host-provided-hook pattern as [FsaChallengeSender]. Null (no host
 * root): every caller treats root as unavailable, which is exactly what a
 * failed `su` used to mean.
 *
 * Smart Txt itself does not run `su` or a shell, with ONE deliberate
 * exception: `OpenBubblesMigrator.decryptObKeystore` runs a single `su <uid>`
 * to execute the bundled keystore decrypter AS OpenBubbles' uid, because only
 * that uid can use OpenBubbles' AndroidKeyStore key and no root API can borrow
 * another app's keystore identity. Everything around that one call — staging
 * the tool and collecting its output — goes through this interface.
 *
 * All calls block; call off the main thread. Paths are in the global mount
 * namespace, so another app's /data/data is readable. Failures answer
 * false / null / -1 rather than throwing.
 */
interface SmartTxtRootAccess {
    /** True when root is actually reachable (the host's root service is connected). */
    fun available(): Boolean

    fun exists(path: String): Boolean

    /**
     * True when root can READ [path] — not merely see it. The OpenBubbles
     * probe used to `cat` each candidate file rather than `ls` the directory
     * because MagiskSU was denied readdir on another app's data dir while a
     * read of a known path worked; this keeps the probe a read.
     */
    fun canRead(path: String): Boolean

    /** Size in bytes, or -1 if missing. */
    fun size(path: String): Long

    /**
     * A stream over [path]'s bytes, opened by root, or null if it can't be
     * read. The caller copies it into its own files, so they end up owned by
     * Smart Txt's uid — what `su -c cat src > dst` did — and the size is not
     * bounded by a binder transaction (OpenBubbles' ObjectBox store is many
     * MB). Close it when done.
     */
    fun openRead(path: String): InputStream?

    /**
     * Root-side copy of [from] to [to] with permission bits [mode] (< 0 keeps
     * the source's). The copy is owned by root; use it for staging files that
     * another uid must read, not for files Smart Txt keeps (see [openRead]).
     */
    fun copy(from: String, to: String, mode: Int): Boolean

    /** mkdir -p, with [mode] applied to each directory it creates (< 0 = 0755). */
    fun mkdirs(path: String, mode: Int): Boolean

    fun delete(path: String, recursive: Boolean): Boolean

    fun forceStop(pkg: String): Boolean

    /** -1 when not installed. */
    fun versionCode(pkg: String): Long

    /** Uninstall for all users (falling back to user 0); true when gone. */
    fun uninstall(pkg: String): Boolean

    /** pm disable-user equivalent. */
    fun disable(pkg: String): Boolean
}
