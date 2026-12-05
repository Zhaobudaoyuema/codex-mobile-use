package com.tianshangfei.mobileuse.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class IdempotencyStoreTest {

    @Test
    fun putThenGetReturnsSame() {
        val store = IdempotencyStore()
        val result = JSONObject().put("status", "ok").put("result", JSONObject().put("n", 1))
        store.put("act-1", result)
        assertSame(result, store.get("act-1"))
    }

    @Test
    fun missingKeyReturnsNull() {
        assertNull(IdempotencyStore().get("act-x"))
    }

    @Test
    fun evictsOldestBeyondCapacity() {
        val store = IdempotencyStore(capacity = 3)
        for (i in 0 until 3) {
            store.put("act-$i", JSONObject().put("i", i))
        }
        // 超过容量,最旧的 act-0 被淘汰
        store.put("act-3", JSONObject().put("i", 3))
        assertNull(store.get("act-0"))
        assertEquals(3, store.size)
        // 访问后重排:act-1 更新为最近使用
        store.get("act-1")
        store.put("act-4", JSONObject().put("i", 4))
        assertNull(store.get("act-2"))
    }

    @Test
    fun overwriteSameKey() {
        val store = IdempotencyStore()
        val first = JSONObject().put("v", 1)
        val second = JSONObject().put("v", 2)
        store.put("act-1", first)
        store.put("act-1", second)
        assertSame(second, store.get("act-1"))
        assertEquals(1, store.size)
    }
}