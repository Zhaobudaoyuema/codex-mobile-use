package com.tianshangfei.mobileuse.core

import org.json.JSONObject

/**
 * actionId 有界幂等结果缓存(LRU)。
 * 设备端对每个 actionId 缓存终态结果,重复收到同一 actionId 直接返回旧结果、不重新执行,
 * 防止重连后 CLI/代理重试同一逻辑动作造成二次点击。纯 Kotlin,可 JVM 单测。
 */
class IdempotencyStore(private val capacity: Int = 256) {

    private val cache = LinkedHashMap<String, JSONObject>(capacity * 2, 0.75f, true)

    @Synchronized
    fun get(actionId: String): JSONObject? = cache[actionId]

    @Synchronized
    fun put(actionId: String, result: JSONObject) {
        cache[actionId] = result
        while (cache.size > capacity) {
            val it = cache.entries.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            }
        }
    }

    @Synchronized
    fun clear() = cache.clear()

    val size: Int get() = synchronized(this) { cache.size }
}