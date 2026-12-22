package com.offline.dpadmessenger.backend.core.net

import android.net.TrafficStats
import java.net.InetSocketAddress
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

/**
 * Socket tags for the messaging backends, so Android's data accounting can
 * tell Google Messages, Signal and Smart Txt apart inside the launcher's one
 * UID. The launcher's "submit data usage" report (launcher repo,
 * `net/NetFeature.kt` and `diagnostics/DataUsageReport.kt`) reads them back
 * out of `dumpsys netstats` and prints one row per feature.
 *
 * Why it matters: dumb-phone customers on 1 GB plans run out of data, and
 * these backends hold the phone's longest-lived connections (the Google
 * Messages long-poll, Signal's chat WebSocket). Without a tag their bytes are
 * indistinguishable from every other part of the launcher.
 *
 * ## The values are a wire format
 *
 * Android persists them in /data/system/netstats for weeks, and the launcher
 * matches on them by value (it deliberately doesn't import this file, so the
 * two repos can ship independently — its `NetFeatureTest` pins the same
 * numbers). Never renumber; add new ones in the 0x0DB001xx block. The
 * launcher's own features use 0x0DB000xx.
 */
object TrafficTags {
    const val GOOGLE_MESSAGES = 0x0DB00101
    const val SIGNAL = 0x0DB00102

    /** The Kotlin side of Smart Txt: the relay socket, validation relay, log export. The Rust engine's sockets are native and can't be tagged from here. */
    const val SMART_TXT = 0x0DB00103

    /** A socket factory for OkHttp's `.socketFactory(...)`; see [TaggingSocketFactory]. */
    fun socketFactory(tag: Int): SocketFactory = TaggingSocketFactory(tag)
}

/**
 * Sockets charged to one traffic tag. The thread's stats tag is set around
 * connect() and the socket is retagged with TrafficStats.tagSocket once
 * connected. The retag is the part that counts for OkHttp: OkHttp 4 sets
 * soTimeout before connecting, which creates the descriptor early under the
 * thread's old tag, and Android 11's eBPF accounting honours the retag from
 * then on (the TCP handshake before it stays with the old tag). TLS wraps
 * the same descriptor, so the encrypted bytes are charged too. The thread's
 * previous tag is restored afterwards, failed connects included. (The
 * launcher has the same class, with a unit test, in
 * `net/TaggingSocketFactory.kt`.)
 */
class TaggingSocketFactory(private val tag: Int) : SocketFactory() {
    override fun createSocket(): Socket = TaggedSocket(tag)
    override fun createSocket(host: String, port: Int): Socket =
        TaggedSocket(tag).apply { connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        TaggedSocket(tag).apply { bind(InetSocketAddress(localHost, localPort)); connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: InetAddress, port: Int): Socket =
        TaggedSocket(tag).apply { connect(InetSocketAddress(host, port)) }
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        TaggedSocket(tag).apply { bind(InetSocketAddress(localAddress, localPort)); connect(InetSocketAddress(address, port)) }

    private companion object {
        val warned = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    private class TaggedSocket(private val tag: Int) : Socket() {
        override fun connect(endpoint: SocketAddress?) = connect(endpoint, 0)
        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val previous = TrafficStats.getThreadStatsTag()
            TrafficStats.setThreadStatsTag(tag)
            try {
                super.connect(endpoint, timeout)
                runCatching { TrafficStats.tagSocket(this) }.onFailure {
                    // Not fatal to the connection, but it would quietly file
                    // this backend under "untagged": say so, once.
                    if (warned.compareAndSet(false, true)) {
                        android.util.Log.w("TrafficTags", "tagSocket failed; bytes will count as untagged", it)
                    }
                }
            } finally {
                TrafficStats.setThreadStatsTag(previous)
            }
        }
    }
}
