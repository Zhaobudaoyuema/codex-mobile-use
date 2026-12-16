package com.tianshangfei.mobileuse.background

import android.content.Context
import com.tianshangfei.mobileuse.core.TaskOwner
import com.tianshangfei.mobileuse.core.HeatMode
import android.os.SystemClock
import com.tianshangfei.mobileuse.core.ThermalDiagnostics
import java.util.concurrent.locks.ReentrantLock

/**
 * 多后台虚拟屏并发池（最多 MAX_DISPLAYS=3 块独立虚拟屏，按 displaySlot 隔离）。
 *
 * 并发保证：
 * - 不同 AI（如 Codex 用 slot="codex"、Muse 用 slot="muse"）各自持有独立 VirtualDisplay、独立 ImageReader 与独立 ReentrantLock，可真正并行操作不同 App。
 * - 同一 slot 的并发请求经 slot.lock 串行化，避免状态竞争。
 * - 槽位创建时即绑定任务，只有同一任务可以复用；同包多屏由 shell 启动锁内校验。
 * - 悬浮小窗只订阅当前 focusedSlotKey 的帧，其余屏零预览开销。
 */
class BackgroundDisplayPool(
    context: Context,
    private val hub: BackgroundHelperHub,
    val maxDisplays: Int = MAX_DISPLAYS,
    private val diagnostics: ThermalDiagnostics? = null,
) {
    class Slot(
        val key: String,
        val owner: TaskOwner,
        val display: BackgroundDisplayController,
    ) {
        val lock = ReentrantLock()
        @Volatile var handedOff = false
        @Volatile var routeUncertain = false
        @Volatile
        var lastActivityMs: Long = SystemClock.elapsedRealtime()
        @Volatile
        var lastPackage: String? = null
    }

    private val app = context.applicationContext
    private val poolLock = Any()
    private val slots = LinkedHashMap<String, Slot>()

    @Volatile
    var previewSink: BackgroundDisplayController.PreviewSink? = null
        set(value) {
            field = value
            synchronized(poolLock) { syncPreviewSinkLocked() }
        }

    @Volatile
    var focusedSlotKey: String? = null
        private set

    /** 兼容单屏调用：返回当前聚焦（或首个活跃）虚拟屏的 displayId。 */
    val displayId: Int?
        get() = synchronized(poolLock) {
            val focused = focusedSlotKey?.let { slots[it]?.display?.displayId }
            focused ?: slots.values.firstNotNullOfOrNull { it.display.displayId }
        }

    fun activeCount(): Int = synchronized(poolLock) {
        slots.values.count { it.display.displayId != null }
    }

    fun activeSlots(): List<Slot> = synchronized(poolLock) {
        slots.values.filter { it.display.displayId != null }.toList()
    }

    fun getSlot(slotKey: String): Slot? = synchronized(poolLock) { slots[slotKey] }

    /**
     * 获取或分配指定 slot 的虚拟屏槽位；若已达并发上限（默认 3 块）返回 null。
     */
    fun getOrCreateSlot(slotKey: String, owner: TaskOwner, heat: HeatMode): Slot? = synchronized(poolLock) {
        slots[slotKey]?.let {
            if (focusedSlotKey == null) {
                focusedSlotKey = slotKey
                syncPreviewSinkLocked()
            }
            return@synchronized it
        }
        if (heat.pauseNewTasks || slots.size >= maxDisplays) return@synchronized null
        // Count reservations too: two simultaneous launches must not both choose full resolution.
        val controller = BackgroundDisplayController(app, hub, diagnostics, heat.compactDisplay(slots.isNotEmpty()))
        val slot = Slot(slotKey, owner, controller)
        slots[slotKey] = slot
        focusedSlotKey = slotKey
        syncPreviewSinkLocked()
        slot
    }

    fun focusSlot(slotKey: String) = synchronized(poolLock) {
        if (slots.containsKey(slotKey)) {
            focusedSlotKey = slotKey
            syncPreviewSinkLocked()
        }
    }

    /** 当前聚焦槽位信息：(1-based 序号, 活跃总数, slotKey, lastPackage)，无活跃屏返回 null。 */
    data class FocusedSlotInfo(
        val index: Int,
        val activeCount: Int,
        val slotKey: String,
        val displayId: Int,
        val lastPackage: String?,
    )

    fun focusedSlotInfo(): FocusedSlotInfo? = synchronized(poolLock) {
        val active = slots.values.filter { it.display.displayId != null }
        if (active.isEmpty()) return@synchronized null
        val idx = active.indexOfFirst { it.key == focusedSlotKey }.let { if (it >= 0) it else 0 }
        val chosen = active[idx]
        if (focusedSlotKey != chosen.key) {
            focusedSlotKey = chosen.key
            syncPreviewSinkLocked()
        }
        FocusedSlotInfo(
            index = idx + 1,
            activeCount = active.size,
            slotKey = chosen.key,
            displayId = chosen.display.displayId ?: return@synchronized null,
            lastPackage = chosen.lastPackage,
        )
    }

    fun requestFocusedPreviewRefresh() {
        val display = synchronized(poolLock) {
            val focused = focusedSlotKey?.let { slots[it] }
            (focused ?: slots.values.firstOrNull { it.display.displayId != null })?.display
        }
        display?.requestPreviewRefresh()
    }

    /** 切换到下一块活跃虚拟屏预览，返回 (当前序号1-based, 活跃总数, slotKey)。 */
    fun cycleFocusedSlot(): Triple<Int, Int, String>? = synchronized(poolLock) {
        val active = slots.values.filter { it.display.displayId != null }
        if (active.isEmpty()) return@synchronized null
        val curIdx = active.indexOfFirst { it.key == focusedSlotKey }
        val nextIdx = (curIdx + 1) % active.size
        focusedSlotKey = active[nextIdx].key
        syncPreviewSinkLocked()
        active[nextIdx].display.requestPreviewRefresh()
        Triple(nextIdx + 1, active.size, active[nextIdx].key)
    }

    fun findConflictingSlot(
        packageName: String,
        excludeSlotKey: String,
        packageLookup: (Int) -> String?,
    ): Slot? {
        val others = synchronized(poolLock) {
            slots.values.filter { it.key != excludeSlotKey && it.display.displayId != null }.toList()
        }
        for (slot in others) {
            val id = slot.display.displayId ?: continue
            val livePkg = packageLookup(id) ?: slot.lastPackage
            if (livePkg == packageName) return slot
        }
        return null
    }

    fun releaseSlot(slot: Slot): Boolean {
        val slotKey = slot.key
        val removed = synchronized(poolLock) {
            if (slots[slotKey] !== slot) return false
            val s = slots.remove(slotKey)
            if (focusedSlotKey == slotKey) {
                focusedSlotKey = slots.values.firstOrNull { it.display.displayId != null }?.key
            }
            syncPreviewSinkLocked()
            s
        } ?: return false
        removed.display.release()
        return true
    }

    fun releaseIdleSlots(nowMs: Long, idleTimeoutMs: Long): List<String> {
        val released = mutableListOf<String>()
        for (slot in activeSlots()) {
            if (!slot.lock.tryLock()) continue
            try {
                if (!slot.handedOff && !slot.routeUncertain && nowMs - slot.lastActivityMs >= idleTimeoutMs && releaseSlot(slot)) {
                    released.add(slot.key)
                }
            } finally {
                slot.lock.unlock()
            }
        }
        return released
    }

    fun release() {
        val all = synchronized(poolLock) {
            val copy = slots.values.toList()
            slots.clear()
            focusedSlotKey = null
            copy
        }
        for (slot in all) {
            runCatching { slot.display.release() }
        }
    }

    fun onHelperLost() {
        val all = synchronized(poolLock) {
            val copy = slots.values.toList()
            slots.clear()
            focusedSlotKey = null
            copy
        }
        for (slot in all) {
            runCatching { slot.display.onHelperLost() }
        }
    }

    private fun syncPreviewSinkLocked() {
        val sink = previewSink
        val targetKey = focusedSlotKey
        for ((key, slot) in slots) {
            val nextSink = if (key == targetKey) sink else null
            val switchedOn = slot.display.previewSink !== nextSink && nextSink != null
            slot.display.previewSink = nextSink
            if (switchedOn) {
                slot.display.requestPreviewRefresh()
            }
        }
    }

    companion object {
        const val MAX_DISPLAYS = 3
    }
}
