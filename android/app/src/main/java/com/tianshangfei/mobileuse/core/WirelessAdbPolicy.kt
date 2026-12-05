package com.tianshangfei.mobileuse.core

import java.net.InetAddress

/** 手机内无线调试的纯判定逻辑；socket 始终只连本机回环地址。 */
object WirelessAdbPolicy {
    const val LOOPBACK = "127.0.0.1"
    const val MAX_CONNECT_ATTEMPTS = 3

    data class Gates(
        val backgroundEnabled: Boolean,
        val autoConnectEnabled: Boolean,
        val paired: Boolean,
        val relayEnabled: Boolean,
        val serviceReady: Boolean,
        val paused: Boolean = false,
    ) {
        val allowed: Boolean
            get() = !paused && backgroundEnabled && autoConnectEnabled && paired && relayEnabled && serviceReady
    }

    fun port(raw: String): Int? = raw.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    fun pairingCode(raw: String): String? = raw.trim().takeIf { Regex("[0-9]{6}").matches(it) }

    /**
     * 解析通知栏快捷回复：
     * - 仅 6 位数字（如 "123456"）→ (null, "123456")，使用自动发现的端口
     * - "端口 6位码" 或 "端口:6位码"（如 "39876 123456"）→ (39876, "123456")，免切后台手填端口兜底
     */
    fun parsePairingReply(raw: String): Pair<Int?, String>? {
        val trimmed = raw.trim()
        pairingCode(trimmed)?.let { return null to it }
        val parts = trimmed.split(Regex("[\\s:,：/]+")).filter { it.isNotBlank() }
        if (parts.size == 2) {
            val p0 = port(parts[0])
            val c1 = pairingCode(parts[1])
            if (p0 != null && c1 != null) return p0 to c1
            val c0 = pairingCode(parts[0])
            val p1 = port(parts[1])
            if (c0 != null && p1 != null) return p1 to c0
        }
        return null
    }

    /** 配对端口只来自配对发现或本次手填，绝不复用连接端口缓存。 */
    fun pairingCandidates(manualPort: Int?, discovered: Collection<Int> = emptyList()): List<Int> =
        if (manualPort != null) listOf(manualPort).filter { it in 1..65535 }
        else discovered.filter { it in 1..65535 }.distinct()

    /** 手填连接端口只用于本次显式重试，不与配对端口混用。 */
    fun connectCandidates(
        manualPort: Int? = null,
        cachedPort: Int? = null,
        systemPort: Int? = null,
        discovered: Collection<Int> = emptyList(),
    ): List<Int> {
        if (manualPort != null) return listOf(manualPort).filter { it in 1..65535 }
        return (listOfNotNull(cachedPort, systemPort) + discovered)
            .filter { it in 1..65535 }.distinct()
    }

    /** mDNS 同名服务可能来自局域网其它手机，只有回环或本机网卡地址可接受。 */
    fun isLocalAddress(host: InetAddress?, ownAddresses: Set<InetAddress>): Boolean =
        host != null && (host.isLoopbackAddress || host in ownAddresses)

    /** failedAttempts 是已经失败的次数；三次失败后返回 null，不无限重试。 */
    fun retryDelayMs(failedAttempts: Int): Long? = when (failedAttempts) {
        1 -> 2_000L
        2 -> 5_000L
        else -> null
    }
}

/** app_process 启动参数与 nonce 传输分离，避免口令出现在进程命令行。 */
object HelperLaunch {
    data class Info(
        val apkPath: String,
        val packageName: String,
        val appUid: Int,
        val certPin: String,
        val helperClass: String,
    ) {
        init {
            require(packageName == "com.tianshangfei.mobileuse") { "unexpected package" }
            require(helperClass == "com.tianshangfei.mobileuse.background.FlyHelperMain") { "unexpected helper" }
            require(apkPath.startsWith("/") && apkPath.endsWith(".apk") && '\n' !in apkPath && '\r' !in apkPath) {
                "invalid APK path"
            }
            require(appUid > 0) { "invalid app UID" }
            require(Regex("[0-9a-f]{64}").matches(certPin)) { "invalid certificate pin" }
        }
    }

    /**
     * adbd 关闭 exec 流时会结束其进程组，因此用 setsid 独立会话。
     * sh 先读 nonce，再经管道交给 helper；第二次 read 让流保持到 App 收到 Binder 交接。
     */
    const val HELPER_LOG_PATH = "/data/local/tmp/tianshangfei_helper.log"

    fun command(info: Info): String =
        "read n; (echo \"\$n\" | CLASSPATH=${quote(info.apkPath)} setsid app_process /system/bin " +
            "--nice-name=${quote(info.packageName + ":helper")} ${quote(info.helperClass)} " +
            "${quote(info.packageName)} ${info.appUid} ${quote(info.certPin)} >$HELPER_LOG_PATH 2>&1 &); read _"

    fun stdinLine(nonce: String): ByteArray {
        require(Regex("[A-Za-z0-9_-]{32,64}").matches(nonce)) { "invalid one-time nonce" }
        return "$nonce\n".toByteArray(Charsets.UTF_8)
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
