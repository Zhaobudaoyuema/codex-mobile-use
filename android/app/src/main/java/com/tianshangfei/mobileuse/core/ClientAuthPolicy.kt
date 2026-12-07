package com.tianshangfei.mobileuse.core

import org.json.JSONObject
import java.security.SecureRandom

/**
 * 一机一钥多电脑授权策略（纯 Kotlin，可 JVM 单测）：
 * - 一次性配对码有效期：1 小时（用完即废）
 * - 默认云电脑策略：7 天闲置自动失效 + 30 天最长有效期（到期需重新在手机授权）
 * - 本机主力 Mac 可设为「长期信任」（免 7/30 天过期，仍可随时在手机一键吊销）
 * - 手机本地保存授权公钥表为最高真源：即使 Relay 被攻破，手机端也严格执行过期与吊销检查。
 */
object ClientAuthPolicy {
    const val PAIRING_CODE_TTL_MS = 60L * 60L * 1000L // 1 小时
    const val IDLE_TTL_MS = 7L * 24L * 3600L * 1000L // 7 天闲置自动过期
    const val MAX_TTL_MS = 30L * 24L * 3600L * 1000L // 30 天绝对上限

    const val ERR_REVOKED = "client_revoked"
    const val ERR_IDLE_EXPIRED = "client_idle_expired"
    const val ERR_EXPIRED = "client_expired"
    const val ERR_UNKNOWN_CLIENT = "unknown_client"

    private const val ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ"
    private val random = SecureRandom()

    data class ClientRecord(
        val clientId: String,
        val name: String,
        val slot: String,
        val pubkeyHex: String,
        val hostname: String = "",
        val os: String = "",
        val username: String = "",
        val machineFingerprint: String = "",
        val registeredIp: String = "",
        val lastIp: String = "",
        val createdAtMs: Long,
        val lastActiveAtMs: Long,
        val trusted: Boolean = false,
        val revoked: Boolean = false,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("clientId", clientId)
            .put("name", name)
            .put("slot", slot)
            .put("pubkeyHex", pubkeyHex)
            .put("hostname", hostname)
            .put("os", os)
            .put("username", username)
            .put("machineFingerprint", machineFingerprint)
            .put("registeredIp", registeredIp)
            .put("lastIp", lastIp)
            .put("createdAtMs", createdAtMs)
            .put("lastActiveAtMs", lastActiveAtMs)
            .put("trusted", trusted)
            .put("revoked", revoked)

        fun pubkeyShort(): String = pubkeyHex.take(12)

        companion object {
            fun fromJson(obj: JSONObject): ClientRecord? {
                val id = obj.optString("clientId", "").trim()
                val pub = obj.optString("pubkeyHex", "").trim()
                if (id.isEmpty() || pub.length != 64) return null
                return ClientRecord(
                    clientId = id,
                    name = obj.optString("name", id),
                    slot = obj.optString("slot", "default"),
                    pubkeyHex = pub,
                    hostname = obj.optString("hostname", ""),
                    os = obj.optString("os", ""),
                    username = obj.optString("username", ""),
                    machineFingerprint = obj.optString("machineFingerprint", ""),
                    registeredIp = obj.optString("registeredIp", ""),
                    lastIp = obj.optString("lastIp", ""),
                    createdAtMs = obj.optLong("createdAtMs", 0L),
                    lastActiveAtMs = obj.optLong("lastActiveAtMs", 0L),
                    trusted = obj.optBoolean("trusted", false),
                    revoked = obj.optBoolean("revoked", false),
                )
            }
        }
    }

    data class PendingAuthRequest(
        val requestId: String,
        val clientId: String,
        val name: String,
        val slot: String,
        val pubkeyHex: String,
        val hostname: String,
        val os: String,
        val username: String,
        val machineFingerprint: String,
        val sourceIp: String,
        val createdAtMs: Long,
    )

    sealed class CheckResult {
        object Allowed : CheckResult()
        data class Denied(val code: String, val message: String) : CheckResult()
    }

    fun checkAuthorization(
        record: ClientRecord?,
        nowMs: Long,
        idleTtlMs: Long = IDLE_TTL_MS,
        maxTtlMs: Long = MAX_TTL_MS,
    ): CheckResult {
        if (record == null) {
            return CheckResult.Denied(ERR_UNKNOWN_CLIENT, "client is not authorized on this phone")
        }
        if (record.revoked) {
            return CheckResult.Denied(ERR_REVOKED, "client authorization has been revoked")
        }
        if (!record.trusted) {
            if (nowMs - record.lastActiveAtMs > idleTtlMs) {
                return CheckResult.Denied(ERR_IDLE_EXPIRED, "client idle for over 7 days; re-authorization required")
            }
            if (nowMs - record.createdAtMs > maxTtlMs) {
                return CheckResult.Denied(ERR_EXPIRED, "client 30-day authorization expired; re-authorization required")
            }
        }
        return CheckResult.Allowed
    }

    /** 剩余有效天数（综合 7 天闲置与 30 天上限），长期信任返回 null。 */
    fun remainingDays(record: ClientRecord, nowMs: Long): Int? {
        if (record.trusted || record.revoked) return null
        val remMs = remainingMs(record, nowMs) ?: return null
        return ((remMs + 86_399_999L) / 86_400_000L).toInt()
    }

    fun remainingMs(record: ClientRecord, nowMs: Long): Long? {
        if (record.trusted || record.revoked) return null
        val idleRem = (record.lastActiveAtMs + IDLE_TTL_MS) - nowMs
        val maxRem = (record.createdAtMs + MAX_TTL_MS) - nowMs
        return minOf(idleRem, maxRem).coerceAtLeast(0L)
    }

    /** 精确到小时的实时剩余时长文案（如「剩 6天23时」「剩 12小时」「剩 35分」），让倒计时肉眼可见。 */
    fun formatRemaining(record: ClientRecord, nowMs: Long): String? {
        val remMs = remainingMs(record, nowMs) ?: return null
        val totalMin = remMs / 60_000L
        val days = totalMin / (24L * 60L)
        val hours = (totalMin % (24L * 60L)) / 60L
        val mins = totalMin % 60L
        return when {
            days > 0L && hours > 0L -> "剩 ${days}天${hours}时"
            days > 0L -> "剩 ${days}天"
            hours > 0L -> "剩 ${hours}小时"
            mins > 0L -> "剩 ${mins}分钟"
            else -> "即将到期"
        }
    }

    fun generatePairingCode(): String {
        fun chunk(len: Int): String = buildString(len) {
            repeat(len) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        }
        return "FLY-${chunk(4)}-${chunk(4)}"
    }
}
