package com.tianshangfei.mobileuse

import android.content.Context
import com.tianshangfei.mobileuse.core.ClientAuthPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 手机端本地授权电脑公钥仓库（零信任真源）：
 * 仅在手机端审批后写入，Relay 无法篡改或注入新公钥。
 */
class AuthorizedClientsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val clients = LinkedHashMap<String, ClientAuthPolicy.ClientRecord>()
    private val pending = LinkedHashMap<String, ClientAuthPolicy.PendingAuthRequest>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    var activePairingCode: String? = null
        private set

    @Volatile
    var activePairingExpiresAtMs: Long = 0L
        private set

    init {
        loadLocked()
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        listeners.forEach { runCatching { it() } }
    }

    fun allowLegacySharedKey(): Boolean = prefs.getBoolean(KEY_ALLOW_LEGACY, true)

    fun setAllowLegacySharedKey(allow: Boolean) {
        prefs.edit().putBoolean(KEY_ALLOW_LEGACY, allow).apply()
        notifyListeners()
    }

    fun createPairingCode(): Pair<String, Long> = synchronized(lock) {
        val code = ClientAuthPolicy.generatePairingCode()
        val exp = System.currentTimeMillis() + ClientAuthPolicy.PAIRING_CODE_TTL_MS
        activePairingCode = code
        activePairingExpiresAtMs = exp
        notifyListeners()
        code to exp
    }

    fun clearPairingCode() = synchronized(lock) {
        activePairingCode = null
        activePairingExpiresAtMs = 0L
        notifyListeners()
    }

    fun addPendingRequest(req: ClientAuthPolicy.PendingAuthRequest) = synchronized(lock) {
        pending[req.requestId] = req
        notifyListeners()
    }

    fun listPendingRequests(): List<ClientAuthPolicy.PendingAuthRequest> = synchronized(lock) {
        val now = System.currentTimeMillis()
        pending.entries.removeIf { now - it.value.createdAtMs > 5 * 60 * 1000L }
        pending.values.sortedByDescending { it.createdAtMs }
    }

    fun approveRequest(requestId: String, trusted: Boolean): ClientAuthPolicy.ClientRecord? = synchronized(lock) {
        val req = pending.remove(requestId) ?: return@synchronized null
        val now = System.currentTimeMillis()
        val rec = ClientAuthPolicy.ClientRecord(
            clientId = req.clientId,
            name = req.name,
            slot = req.slot,
            pubkeyHex = req.pubkeyHex,
            hostname = req.hostname,
            os = req.os,
            username = req.username,
            machineFingerprint = req.machineFingerprint,
            registeredIp = req.sourceIp,
            lastIp = req.sourceIp,
            createdAtMs = now,
            lastActiveAtMs = now,
            trusted = trusted,
            revoked = false,
        )
        clients[rec.clientId] = rec
        activePairingCode = null
        activePairingExpiresAtMs = 0L
        saveLocked()
        notifyListeners()
        rec
    }

    fun rejectRequest(requestId: String): Boolean = synchronized(lock) {
        val removed = pending.remove(requestId) != null
        if (removed) notifyListeners()
        removed
    }

    fun getClient(clientId: String): ClientAuthPolicy.ClientRecord? = synchronized(lock) {
        clients[clientId]
    }

    fun listClients(): List<ClientAuthPolicy.ClientRecord> = synchronized(lock) {
        clients.values.sortedWith(
            compareBy<ClientAuthPolicy.ClientRecord> { it.revoked }
                .thenByDescending { it.lastActiveAtMs },
        )
    }

    fun activeClientCount(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        clients.values.count { ClientAuthPolicy.checkAuthorization(it, nowMs) is ClientAuthPolicy.CheckResult.Allowed }
    }

    fun touchActivity(clientId: String, lastIp: String = "", nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        val cur = clients[clientId] ?: return@synchronized
        val updated = cur.copy(
            lastActiveAtMs = nowMs,
            lastIp = lastIp.ifBlank { cur.lastIp },
        )
        clients[clientId] = updated
        saveLocked()
    }

    fun revokeClient(clientId: String): Boolean = synchronized(lock) {
        val cur = clients[clientId] ?: return@synchronized false
        clients[clientId] = cur.copy(revoked = true)
        saveLocked()
        notifyListeners()
        true
    }

    fun deleteClient(clientId: String): Boolean = synchronized(lock) {
        val removed = clients.remove(clientId) != null
        if (removed) {
            saveLocked()
            notifyListeners()
        }
        removed
    }

    fun setTrusted(clientId: String, trusted: Boolean): Boolean = synchronized(lock) {
        val cur = clients[clientId] ?: return@synchronized false
        clients[clientId] = cur.copy(trusted = trusted)
        saveLocked()
        notifyListeners()
        true
    }

    private fun loadLocked() {
        clients.clear()
        val raw = prefs.getString(KEY_CLIENTS_JSON, null) ?: return
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rec = ClientAuthPolicy.ClientRecord.fromJson(obj) ?: continue
                clients[rec.clientId] = rec
            }
        }
    }

    private fun saveLocked() {
        val arr = JSONArray()
        clients.values.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_CLIENTS_JSON, arr.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "tianshangfei_clients"
        private const val KEY_CLIENTS_JSON = "clients_json"
        private const val KEY_ALLOW_LEGACY = "allow_legacy_shared_key"
    }
}
