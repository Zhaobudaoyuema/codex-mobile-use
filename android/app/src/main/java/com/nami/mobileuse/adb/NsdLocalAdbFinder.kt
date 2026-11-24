package com.nami.mobileuse.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.SystemClock
import com.nami.mobileuse.core.WirelessAdbPolicy
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Java executor 版 NSD 发现；只采用本机地址，调用方随后仍只连 127.0.0.1。 */
class NsdLocalAdbFinder(context: Context) {
    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
    private val active = ConcurrentHashMap<NsdManager.DiscoveryListener, LinkedBlockingQueue<Any>>()

    fun findPorts(serviceType: String, timeoutMs: Long): List<Int> {
        require(serviceType == AdbServiceTypes.PAIRING || serviceType == AdbServiceTypes.CONNECT)
        require(timeoutMs > 0)
        val events = LinkedBlockingQueue<Any>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { events.offer(info) }
            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { events.offer(FAILED) }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        active[listener] = events
        try {
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (error: RuntimeException) {
            active.remove(listener)
            throw error
        }
        val ports = LinkedHashSet<Int>()
        val own = ownAddresses()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var settleDeadline = Long.MAX_VALUE
        try {
            while (true) {
                val now = SystemClock.elapsedRealtime()
                val limit = minOf(deadline, settleDeadline)
                if (now >= limit) break
                when (val event = events.poll(limit - now, TimeUnit.MILLISECONDS)) {
                    null, FAILED, CANCELLED -> if (event != null) break
                    is NsdServiceInfo -> {
                        val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtMost(RESOLVE_MS)
                        if (remaining <= 0) break
                        val port = resolve(event, remaining, own)
                        if (port != null) {
                            ports += port
                            if (settleDeadline == Long.MAX_VALUE) {
                                settleDeadline = SystemClock.elapsedRealtime() + SETTLE_MS
                            }
                        }
                    }
                }
            }
        } finally {
            active.remove(listener)
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
        return ports.toList()
    }

    fun cancelAll() {
        active.values.forEach { it.offer(CANCELLED) }
        active.keys.forEach { listener -> runCatching { nsd.stopServiceDiscovery(listener) } }
        active.clear()
    }

    private fun resolve(info: NsdServiceInfo, timeoutMs: Long, own: Set<InetAddress>): Int? {
        // BlockingQueue rejects null: use an invalid port to signal a failed resolution.
        val result = LinkedBlockingQueue<Int>(1)
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) { result.offer(0) }
            override fun onServiceResolved(info: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                val host = info.host
                @Suppress("DEPRECATION")
                result.offer(info.port.takeIf { WirelessAdbPolicy.isLocalAddress(host, own) } ?: 0)
            }
        }
        return try {
            @Suppress("DEPRECATION")
            nsd.resolveService(info, listener)
            result.poll(timeoutMs, TimeUnit.MILLISECONDS)?.takeIf { it in 1..65535 }
        } catch (_: RuntimeException) {
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    private fun ownAddresses(): Set<InetAddress> = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .flatMap { it.inetAddresses.asSequence() }.toSet()
    }.getOrDefault(emptySet())

    private object FAILED
    private object CANCELLED

    private companion object {
        const val SETTLE_MS = 400L
        const val RESOLVE_MS = 1_500L
    }
}
