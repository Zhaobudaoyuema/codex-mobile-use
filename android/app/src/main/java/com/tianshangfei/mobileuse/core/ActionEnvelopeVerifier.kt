package com.tianshangfei.mobileuse.core

import com.tianshangfei.mobileuse.adb.EdPoint
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.math.abs

/**
 * 端到端动作验签与防重放校验器（零信任 Relay）：
 * 操作端（Mac CLI）使用 Ed25519 私钥对动作载荷、目标设备 ID、时间戳与随机 nonce 签名；
 * 手机端只内置 Ed25519 公钥。即便中转服务器被完全攻破，攻击者也无法伪造、篡改或重放任何手机操作指令。
 */
class ActionEnvelopeVerifier(
    private val maxSkewSeconds: Long = 90L,
    private val maxTrackedNonces: Int = 512,
) {
    private val seenNonces = LinkedHashMap<String, Long>(64, 0.75f, false)

    /**
     * 校验并解包端到端签名载荷。
     * - 当 [expectedPubKeyHex] 为空时（开源自编译未启用 E2E 公钥），原样透传。
     * - 当 [expectedPubKeyHex] 非空时，严格要求 `_e2e` 签名合法、未过期、未重放，且只返回签名保护内的 JSON 载荷，
     *   完全忽略外层可能被中转服务器篡改的字段。
     */
    @Synchronized
    fun verifyAndUnwrap(
        targetId: String,
        rawAction: JSONObject,
        expectedPubKeyHex: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): JSONObject? {
        val pubHex = expectedPubKeyHex.trim()
        if (pubHex.isEmpty()) return rawAction
        val pubBytes = decodeHex(pubHex) ?: return null
        if (pubBytes.size != 32) return null

        val env = rawAction.optJSONObject("_e2e") ?: return null
        if (env.optInt("v", -1) != 1) return null
        val ts = env.optLong("ts", Long.MIN_VALUE)
        if (ts == Long.MIN_VALUE || abs(nowSec - ts) > maxSkewSeconds) return null
        val nonce = env.optString("nonce", "")
        if (nonce.length !in 16..64) return null
        val payload = env.optString("payload", "")
        if (payload.isBlank()) return null
        val sigBytes = decodeHex(env.optString("sig", "")) ?: return null
        if (sigBytes.size != 64) return null

        pruneExpiredNonces(nowSec)
        if (seenNonces.containsKey(nonce)) return null

        val signingInput = "v1|$targetId|$ts|$nonce|$payload".toByteArray(Charsets.UTF_8)
        if (!verifyEd25519(pubBytes, signingInput, sigBytes)) return null

        val verifiedPayload = runCatching { JSONObject(payload) }.getOrNull() ?: return null
        seenNonces[nonce] = nowSec
        while (seenNonces.size > maxTrackedNonces) {
            val first = seenNonces.entries.iterator().next().key
            seenNonces.remove(first)
        }
        return verifiedPayload
    }

    private fun pruneExpiredNonces(nowSec: Long) {
        val cutoff = nowSec - (maxSkewSeconds * 2)
        val it = seenNonces.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value < cutoff) it.remove()
        }
    }

    companion object {
        /** RFC 8032 §5.1.7 Ed25519 验签（复用现有 EdPoint，零外部依赖）。 */
        fun verifyEd25519(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
            if (publicKey.size != 32 || signature.size != 64) return false
            val aPoint = EdPoint.decode(publicKey) ?: return false
            val rBytes = signature.copyOfRange(0, 32)
            val rPoint = EdPoint.decode(rBytes) ?: return false
            val s = EdPoint.fromLe(signature.copyOfRange(32, 64))
            if (s >= EdPoint.L) return false
            val digest = MessageDigest.getInstance("SHA-512").apply {
                update(rBytes)
                update(publicKey)
                update(message)
            }.digest()
            val k = EdPoint.fromLe(digest).mod(EdPoint.L)
            return EdPoint.BASE.times(s) == (rPoint + aPoint.times(k))
        }

        fun decodeHex(hex: String): ByteArray? {
            val clean = hex.trim()
            if (clean.isEmpty() || clean.length % 2 != 0) return null
            val out = ByteArray(clean.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(clean[i * 2], 16)
                val lo = Character.digit(clean[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }
    }
}
