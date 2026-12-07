package com.tianshangfei.mobileuse

import android.content.Context
import android.os.SystemClock
import com.tianshangfei.mobileuse.core.SafetyGatePolicy
import org.json.JSONObject

/**
 * 手机本地 SafetyGate 持久化配置与「本轮允许」临时授权表。
 */
class SafetyGateStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val customRules = LinkedHashMap<String, SafetyGatePolicy.AppRule>()
    // key = "$clientId|$slot|$scopeKey" -> expiresAtElapsedMs
    private val sessionAllows = HashMap<String, Long>()

    init {
        loadLocked()
    }

    fun protectSelf(): Boolean = prefs.getBoolean(KEY_PROTECT_SELF, true)
    fun setProtectSelf(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PROTECT_SELF, enabled).commit()
    }

    fun protectSystem(): Boolean = prefs.getBoolean(KEY_PROTECT_SYSTEM, true)
    fun setProtectSystem(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PROTECT_SYSTEM, enabled).commit()
    }

    fun confirmSensitive(): Boolean = prefs.getBoolean(KEY_CONFIRM_SENSITIVE, true)
    fun setConfirmSensitive(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CONFIRM_SENSITIVE, enabled).commit()
    }

    fun rulesSnapshot(): Map<String, SafetyGatePolicy.AppRule> = synchronized(lock) {
        LinkedHashMap(customRules)
    }

    fun setAppRule(packageName: String, rule: SafetyGatePolicy.AppRule) = synchronized(lock) {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return@synchronized
        val isDefaultBlocked = pkg in SafetyGatePolicy.DEFAULT_BLOCKED_PACKAGES
        if ((isDefaultBlocked && rule == SafetyGatePolicy.AppRule.BLOCK) ||
            (!isDefaultBlocked && rule == SafetyGatePolicy.AppRule.NORMAL)
        ) {
            customRules.remove(pkg)
        } else {
            customRules[pkg] = rule
        }
        saveLocked()
    }

    fun effectiveRule(packageName: String): SafetyGatePolicy.AppRule = synchronized(lock) {
        SafetyGatePolicy.effectiveAppRule(packageName, customRules)
    }

    fun isSessionAllowed(clientId: String, slot: String, scopeKey: String): Boolean = synchronized(lock) {
        val key = "$clientId|$slot|$scopeKey"
        val exp = sessionAllows[key] ?: return@synchronized false
        if (SystemClock.elapsedRealtime() <= exp) {
            true
        } else {
            sessionAllows.remove(key)
            false
        }
    }

    fun grantSessionAllow(clientId: String, slot: String, scopeKey: String) = synchronized(lock) {
        val key = "$clientId|$slot|$scopeKey"
        sessionAllows[key] = SystemClock.elapsedRealtime() + SafetyGatePolicy.SESSION_ALLOW_TTL_MS
    }

    fun clearSlotSessionAllows(slot: String) = synchronized(lock) {
        val marker = "|$slot|"
        sessionAllows.keys.removeAll { it.contains(marker) }
    }

    fun clearAllSessionAllows() = synchronized(lock) {
        sessionAllows.clear()
    }

    fun blockedAppCount(): Int = synchronized(lock) {
        val allPkgs = LinkedHashSet<String>()
        allPkgs.addAll(SafetyGatePolicy.DEFAULT_BLOCKED_PACKAGES.keys)
        allPkgs.addAll(customRules.keys)
        allPkgs.count { SafetyGatePolicy.effectiveAppRule(it, customRules) == SafetyGatePolicy.AppRule.BLOCK }
    }

    fun confirmAppCount(): Int = synchronized(lock) {
        customRules.values.count { it == SafetyGatePolicy.AppRule.CONFIRM_EVERY }
    }

    private fun loadLocked() {
        customRules.clear()
        val raw = prefs.getString(KEY_CUSTOM_RULES, "").orEmpty()
        if (raw.isBlank()) return
        runCatching {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val pkg = keys.next()
                val rule = SafetyGatePolicy.AppRule.fromWire(obj.optString(pkg)) ?: continue
                customRules[pkg] = rule
            }
        }
    }

    private fun saveLocked() {
        val obj = JSONObject()
        for ((pkg, rule) in customRules) {
            obj.put(pkg, rule.wire)
        }
        prefs.edit().putString(KEY_CUSTOM_RULES, obj.toString()).commit()
    }

    companion object {
        private const val PREFS_NAME = "tianshangfei_safety"
        private const val KEY_PROTECT_SELF = "protect_self"
        private const val KEY_PROTECT_SYSTEM = "protect_system"
        private const val KEY_CONFIRM_SENSITIVE = "confirm_sensitive"
        private const val KEY_CUSTOM_RULES = "custom_app_rules"
    }
}
