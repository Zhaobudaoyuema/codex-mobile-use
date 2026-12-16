package com.tianshangfei.mobileuse.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MultiDisplaySlotTest {
    @Test
    fun isolatesSnapshotsAcrossConcurrentAiSlots() {
        val store = SnapshotStore()
        val codex = ExecutionTarget.from(JSONObject().put("display", "background").put("displaySlot", "codex"))
        val muse = ExecutionTarget.from(JSONObject().put("display", "background").put("displaySlot", "muse"))
        assertEquals("codex", codex.slot)
        assertEquals("muse", muse.slot)

        store.put(codex, "snap-codex-1", 401)
        store.put(muse, "snap-muse-1", 402)

        assertEquals("snap-codex-1", store.currentId(codex, 401))
        assertEquals("snap-muse-1", store.currentId(muse, 402))
        // Cross-display mismatch must be rejected
        assertNull(store.currentId(codex, 402))
        // Clearing codex must not affect muse
        store.clear(codex)
        assertNull(store.currentId(codex, 401))
        assertEquals("snap-muse-1", store.currentId(muse, 402))
    }

    @Test
    fun slotIdentityBindsVerifiedClientAndTaskAcrossActions() {
        val a = JSONObject().put("taskKey", "a".repeat(32)).put("displaySlot", "shop")
        val owner = TaskOwner.from("vm", a)
        assertEquals(TaskOwner("vm", "a".repeat(32)), owner)
        assertEquals(owner, TaskOwner.from("vm", a.put("sessionId", "next-command")))
        org.junit.Assert.assertNotEquals(owner, TaskOwner.from("mac", a))
        org.junit.Assert.assertNotEquals(owner, TaskOwner.from("vm", a.put("taskKey", "b".repeat(32))))
        org.junit.Assert.assertNotEquals(owner, TaskOwner.from("vm", JSONObject()))
        assertNull(TaskOwner.from("vm", a.put("taskKey", "")))
        assertNull(TaskOwner.from("vm", JSONObject().put("displaySlot", "bad/slot")))
    }

    @Test
    fun normalizesInvalidOrBlankSlotToDefault() {
        assertEquals(ExecutionTarget.DEFAULT_SLOT, ExecutionTarget.normalizeSlot(""))
        assertEquals(ExecutionTarget.DEFAULT_SLOT, ExecutionTarget.normalizeSlot("bad slot/name"))
        assertEquals("codex-1", ExecutionTarget.normalizeSlot("codex-1"))
    }
}
