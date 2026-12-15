package com.offline.dpadmessenger.backend.smarttxt

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A logd reader-socket client — what `logcat` is — so [SmartTxtLogRing] can
 * read Smart Txt's own log lines without spawning a `logcat` process.
 *
 * Why not just keep `logcat`: the launcher that hosts this module no longer
 * execs any binary at all (every root and diagnostic path moved to framework
 * APIs or sockets), and a `logcat` child per ring respawn was the last exec in
 * Smart Txt's always-on path. `logcat` itself is nothing more than a client of
 * this socket, so speaking the protocol directly gives the ring the same
 * records with no process, no stdout pipe and no stderr to drain.
 *
 * Ported from the launcher's root-side reader (`root/RootDiag.kt`,
 * `LogdReader`). Copied rather than shared: that class lives in a different
 * repo and runs as root, while this one runs as the app itself — which is
 * exactly what plain `logcat` did. logd lets any app read the reader socket and
 * limits an unprivileged reader to its own uid's records, so the ring sees
 * the same lines it always saw (every tag it allow-lists is emitted from this
 * process).
 *
 * Protocol (system/logging/logd): connect a SEQPACKET socket to the reserved
 * name "logdr", write one ASCII command — `stream` (keep reading) plus
 * `lids=<buffers>` and optionally `start=<sec>.<nsec>` — then read one record
 * per packet. Each record is a little-endian `logger_entry` header (len u16,
 * hdr_size u16, pid i32, tid u32, sec u32, nsec u32, lid u32, uid u32 — older
 * headers stop earlier, which hdr_size says), followed by the payload: one
 * priority byte, the tag NUL-terminated, the message NUL-terminated.
 *
 * Output is `logcat -v threadtime` lines ("MM-dd HH:mm:ss.SSS  pid  tid L
 * tag: msg", device-local time), one per message line, so everything
 * downstream of the ring — its noise filter, the export bundle, the people
 * reading it — sees the format it always did.
 */
internal class SmartTxtLogdReader(
    /** Tags to keep, at every priority. Everything else is dropped — `<tag>:V … *:S`. */
    private val tags: Set<String>,
) {
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Volatile private var socket: LocalSocket? = null

    /**
     * Stream records until logd closes the connection (it drops a reader that
     * can't keep up, exactly as it dropped a slow `logcat`), [close] is called,
     * or [onLine] returns false.
     *
     * [startEpochMs] > 0 resumes from that wall-clock time (`logcat -T`; logd
     * includes a record stamped exactly at the start, so the boundary record
     * may repeat once). 0 takes logd's whole buffer, as `logcat` with no `-T`.
     *
     * [onLine] receives each formatted threadtime line WITHOUT a trailing
     * newline, plus the record's timestamp in epoch ms — which the ring keeps
     * as its next anchor rather than re-parsing it out of the text.
     */
    fun run(startEpochMs: Long, onLine: (line: String, epochMs: Long) -> Boolean) {
        LocalSocket(LocalSocket.SOCKET_SEQPACKET).use { s ->
            socket = s
            try {
                s.connect(LocalSocketAddress("logdr", LocalSocketAddress.Namespace.RESERVED))
                // main, system, crash: `logcat`'s default buffers. Not radio (1),
                // which Smart Txt never writes to, nor events (2), whose payloads
                // are binary.
                val cmd = StringBuilder("stream lids=0,3,4")
                if (startEpochMs > 0) {
                    cmd.append(" start=").append(startEpochMs / 1000).append('.')
                        .append(String.format(Locale.US, "%09d", (startEpochMs % 1000) * 1_000_000))
                }
                s.outputStream.write(cmd.toString().toByteArray())
                s.outputStream.flush()
                val input = s.inputStream
                // LOGGER_ENTRY_MAX_LEN (5 KiB) plus header slack; one read = one packet.
                val buf = ByteArray(5 * 1024 + 64)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    if (!emit(buf, n, onLine)) break
                }
            } finally {
                socket = null
            }
        }
    }

    /** Disconnect a running [run] from another thread. Safe to call at any time. */
    fun close() {
        try { socket?.shutdownInput() } catch (_: IOException) {}
        try { socket?.close() } catch (_: IOException) {}
    }

    /** Decode one record and hand its line(s) to [onLine]; false = stop reading. */
    private fun emit(buf: ByteArray, n: Int, onLine: (String, Long) -> Boolean): Boolean {
        if (n < 20) return true
        val bb = ByteBuffer.wrap(buf, 0, n).order(ByteOrder.LITTLE_ENDIAN)
        val len = bb.getShort(0).toInt() and 0xFFFF
        val hdr = (bb.getShort(2).toInt() and 0xFFFF).let { if (it < 20) 20 else it }
        val pid = bb.getInt(4)
        val tid = bb.getInt(8)
        val sec = bb.getInt(12).toLong() and 0xFFFFFFFFL
        val nsec = bb.getInt(16).toLong() and 0xFFFFFFFFL
        val end = minOf(n, hdr + len)
        if (end <= hdr + 1) return true
        val prio = buf[hdr].toInt()
        var p = hdr + 1
        val tagEnd = (p until end).firstOrNull { buf[it] == 0.toByte() } ?: end
        val tag = String(buf, p, tagEnd - p, Charsets.UTF_8)
        // The tag filter, applied before any formatting work: the ring's whole
        // filterspec is "these tags at V, *:S".
        if (tag !in tags) return true
        p = tagEnd + 1
        val msgEnd = (p until end).firstOrNull { buf[it] == 0.toByte() } ?: end
        val msg = if (p < msgEnd) String(buf, p, msgEnd - p, Charsets.UTF_8) else ""
        val epochMs = sec * 1000 + nsec / 1_000_000
        val ts = fmt.format(Date(epochMs))
        val level = "??VDIWEFS".getOrElse(prio) { '?' }
        // logcat prints a multi-line message as one prefixed line per line.
        for (line in msg.trimEnd('\n').split('\n')) {
            val text = String.format(Locale.US, "%s %5d %5d %c %-8s: %s", ts, pid, tid, level, tag, line)
            if (!onLine(text, epochMs)) return false
        }
        return true
    }
}
