package com.tianshangfei.mobileuse.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SnapshotStoreTest {
    @Test
    fun foregroundSnapshotCannotBeReusedOnBackgroundDisplay() {
        val store = SnapshotStore()
        val foreground = ExecutionTarget(DisplayMode.FOREGROUND)
        val background = ExecutionTarget(DisplayMode.BACKGROUND)
        store.put(foreground, "same-external-id", 0)
        assertEquals("same-external-id", store.currentId(foreground, 0))
        assertNull(store.currentId(background, 0))
        store.put(background, "background-snapshot", 9)
        assertNull(store.currentId(background, 10))
        assertEquals("background-snapshot", store.currentId(background, 9))
        store.clear(background)
        assertNull(store.currentId(background, 9))
        assertEquals("same-external-id", store.currentId(foreground, 0))
    }

    @Test
    fun absentDisplayFieldDefaultsToBackgroundTarget() {
        assertEquals(DisplayMode.BACKGROUND, ExecutionTarget.from(JSONObject()).mode)
        assertEquals(
            DisplayMode.FOREGROUND,
            ExecutionTarget.from(JSONObject().put("display", "foreground")).mode,
        )
        assertEquals(
            DisplayMode.BACKGROUND,
            ExecutionTarget.from(JSONObject().put("display", "background")).mode,
        )
    }
}
