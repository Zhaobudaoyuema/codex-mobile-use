package com.tianshangfei.mobileuse.core

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** shell 助手交接的应用层鉴权；Provider 的系统权限是另一道独立门禁。 */
object HandoffPolicy {
    const val SHELL_UID = 2000

    data class Facts(
        val callingUid: Int,
        val callingPid: Int,
        val reportedUid: Int,
        val reportedPid: Int,
        val helperApk: String?,
        val appApk: String,
        val hasBinder: Boolean,
        val backgroundEnabled: Boolean,
        val relayEnabled: Boolean = true,
        val paused: Boolean = false,
    )

    fun rejection(f: Facts): String? = when {
        f.paused -> "paused"
        !f.backgroundEnabled -> "background_disabled"
        !f.relayEnabled -> "relay_disabled"
        f.callingUid != SHELL_UID -> "caller_not_shell"
        f.reportedUid != f.callingUid || f.reportedPid != f.callingPid || f.callingPid <= 0 -> "identity_mismatch"
        f.helperApk.isNullOrBlank() || f.helperApk != f.appApk -> "apk_mismatch"
        !f.hasBinder -> "binder_missing"
        else -> null
    }
}

/** 单次、短时效的 ADB 启动口令。只有完整校验通过后才消费。 */
class NonceGate(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val lifetimeMs: Long = 5 * 60 * 1000,
) {
    private data class Issued(val value: String, val issuedAt: Long)
    private var issued: Issued? = null

    @Synchronized
    fun issue(): String {
        val bytes = ByteArray(32).also(SecureRandom()::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).also {
            issued = Issued(it, nowMs())
        }
    }

    @Synchronized
    fun isValid(candidate: String?): Boolean {
        val current = issued ?: return false
        if (candidate == null || nowMs() - current.issuedAt !in 0..lifetimeMs) return false
        return MessageDigest.isEqual(current.value.toByteArray(Charsets.UTF_8), candidate.toByteArray(Charsets.UTF_8))
    }

    @Synchronized
    fun invalidate() {
        issued = null
    }

    @Synchronized
    fun consume(candidate: String?): Boolean {
        if (!isValid(candidate)) return false
        issued = null
        return true
    }
}
