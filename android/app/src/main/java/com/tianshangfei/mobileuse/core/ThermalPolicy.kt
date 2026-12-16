package com.tianshangfei.mobileuse.core

/** Workload controls, independent of the Android system's own thermal safeguards. */
enum class HeatMode(
    val wire: String, val previewMs: Long, val previewWidth: Int, val pollMs: Long, val minWatchMs: Long,
) {
    NORMAL("normal", 150L, 540, 120L, 0L),
    WARM("warm", 400L, 360, 200L, 700L),
    HOT("hot", 1000L, 240, 320L, 1200L);

    val pauseNewTasks get() = this == HOT

    fun pollDelay(unchanged: Int): Long = when {
        unchanged < 2 -> pollMs
        unchanged < 4 -> pollMs * 2
        else -> minOf(pollMs * 4, 800L)
    }

    fun compactDisplay(otherSlots: Boolean) = otherSlots || this != NORMAL
}

class ThermalPolicy {
    // Keep each input independent. A missing sample must not clear an earlier high reading.
    private var battery = HeatMode.NORMAL
    private var system = HeatMode.NORMAL

    @Volatile var mode = HeatMode.NORMAL
        private set

    @Synchronized
    fun update(tempC: Double?, thermalStatus: Int?): HeatMode {
        if (tempC != null && tempC.isFinite()) {
            battery = when {
                tempC >= 41.0 || (battery == HeatMode.HOT && tempC > 39.5) -> HeatMode.HOT
                tempC >= 38.0 || (battery != HeatMode.NORMAL && tempC > 37.0) -> HeatMode.WARM
                else -> HeatMode.NORMAL
            }
        }
        // PowerManager thermal status: NONE=0, LIGHT=1, MODERATE=2, SEVERE=3.
        if (thermalStatus != null && thermalStatus >= 0) {
            system = when {
                thermalStatus >= 3 || (system == HeatMode.HOT && thermalStatus >= 2) -> HeatMode.HOT
                thermalStatus >= 1 -> HeatMode.WARM
                else -> HeatMode.NORMAL
            }
        }
        mode = maxOf(battery, system)
        return mode
    }
}
