package com.tianshangfei.mobileuse.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * 极低开销热/CPU 诊断遥测环形缓冲（纯 Kotlin/JVM 可测）：
 * - 运行时仅靠 AtomicLong 计数 + 每 30 秒 1 次轻量采样（不写盘、不拉起外部进程），自身 CPU 占用接近 0%。
 * - 仅在外部调用 device.diagnostics 时，才按需导出时间线 + 事件日志 + 进程内线程 CPU 排行。
 */
class ThermalDiagnostics(
    private val maxSamples: Int = 120, // 30s * 120 = 最近 60 分钟时间线
    private val maxEvents: Int = 80,
) {
    val frameCallbacks = AtomicLong(0)
    val frameDrains = AtomicLong(0)
    val frameCopies = AtomicLong(0)
    val previewFrames = AtomicLong(0)
    val captureCalls = AtomicLong(0)
    val actionsExecuted = AtomicLong(0)
    val relayReconnects = AtomicLong(0)
    val heartbeatAlarms = AtomicLong(0)
    val adbConnectAttempts = AtomicLong(0)
    val observeCalls = AtomicLong(0)
    val treePolls = AtomicLong(0)

    private val lock = Any()
    private val samples = ArrayDeque<JSONObject>(maxSamples + 1)
    private val events = ArrayDeque<JSONObject>(maxEvents + 1)

    private var lastSampleUptimeMs: Long = 0L
    private var lastAppCpuMs: Long = 0L
    private var lastFrameCallbacks: Long = 0L
    private var lastFrameDrains: Long = 0L
    private var lastFrameCopies: Long = 0L
    private var lastPreviewFrames: Long = 0L
    private var lastCaptureCalls: Long = 0L
    private var lastActionsExecuted: Long = 0L
    private var lastRelayReconnects: Long = 0L
    private var lastHeartbeatAlarms: Long = 0L
    private var lastAdbConnectAttempts: Long = 0L
    private var lastObserveCalls: Long = 0L
    private var lastTreePolls: Long = 0L

    data class SampleInput(
        val tsMs: Long,
        val uptimeMs: Long,
        val appCpuMs: Long,
        val batteryTempC: Double?,
        val batteryLevel: Int?,
        val batteryCharging: Boolean?,
        val thermalStatus: Int?,
        val screenOn: Boolean?,
        val activeDisplays: Int,
        val displayPackages: String,
        val wakeLockHeld: Boolean,
        val relayConnected: Boolean,
        val helperReady: Boolean,
        val heatMode: String = "normal",
    )

    fun recordEvent(tsMs: Long, kind: String, detail: String = "") {
        val obj = JSONObject()
            .put("ts", tsMs)
            .put("kind", kind)
        if (detail.isNotBlank()) obj.put("detail", detail.take(160))
        synchronized(lock) {
            if (events.size >= maxEvents) events.removeFirst()
            events.addLast(obj)
        }
    }

    fun recordSample(input: SampleInput): JSONObject {
        val fc = frameCallbacks.get()
        val fd = frameDrains.get()
        val fcp = frameCopies.get()
        val pf = previewFrames.get()
        val cc = captureCalls.get()
        val ae = actionsExecuted.get()
        val rr = relayReconnects.get()
        val ha = heartbeatAlarms.get()
        val aa = adbConnectAttempts.get()
        val oc = observeCalls.get()
        val polls = treePolls.get()

        synchronized(lock) {
            val hasPrev = lastSampleUptimeMs > 0L && input.uptimeMs > lastSampleUptimeMs
            val wallDeltaMs = if (hasPrev) (input.uptimeMs - lastSampleUptimeMs) else 0L
            val cpuDeltaMs = if (hasPrev && input.appCpuMs >= lastAppCpuMs) (input.appCpuMs - lastAppCpuMs) else 0L
            val cpuPct = if (wallDeltaMs > 0L) {
                ((cpuDeltaMs.toDouble() / wallDeltaMs.toDouble()) * 1000.0).toLong() / 10.0
            } else {
                0.0
            }

            val obj = JSONObject()
                .put("ts", input.tsMs)
                .put("wallDeltaMs", wallDeltaMs)
                .put("appCpuDeltaMs", cpuDeltaMs)
                .put("appCpuPct", cpuPct)
                .put("activeDisplays", input.activeDisplays)
                .put("heatMode", input.heatMode)
                .put("dTreePolls", if (hasPrev) polls - lastTreePolls else 0L)
                .put("wakeLock", input.wakeLockHeld)
                .put("relay", input.relayConnected)
                .put("helper", input.helperReady)
                .put("dFrameCb", if (hasPrev) (fc - lastFrameCallbacks) else 0L)
                .put("dFrameDrain", if (hasPrev) (fd - lastFrameDrains) else 0L)
                .put("dFrameCopy", if (hasPrev) (fcp - lastFrameCopies) else 0L)
                .put("dPreview", if (hasPrev) (pf - lastPreviewFrames) else 0L)
                .put("dCapture", if (hasPrev) (cc - lastCaptureCalls) else 0L)
                .put("dActions", if (hasPrev) (ae - lastActionsExecuted) else 0L)
                .put("dObserve", if (hasPrev) (oc - lastObserveCalls) else 0L)
                .put("dRelayReconn", if (hasPrev) (rr - lastRelayReconnects) else 0L)
                .put("dHeartbeat", if (hasPrev) (ha - lastHeartbeatAlarms) else 0L)
                .put("dAdbAttempt", if (hasPrev) (aa - lastAdbConnectAttempts) else 0L)

            if (input.batteryTempC != null) obj.put("tempC", input.batteryTempC)
            if (input.batteryLevel != null) obj.put("battPct", input.batteryLevel)
            if (input.batteryCharging != null) obj.put("charging", input.batteryCharging)
            if (input.thermalStatus != null) obj.put("thermal", input.thermalStatus)
            if (input.screenOn != null) obj.put("screenOn", input.screenOn)
            if (input.displayPackages.isNotBlank()) obj.put("pkgs", input.displayPackages)

            lastSampleUptimeMs = input.uptimeMs
            lastAppCpuMs = input.appCpuMs
            lastFrameCallbacks = fc
            lastFrameDrains = fd
            lastFrameCopies = fcp
            lastPreviewFrames = pf
            lastCaptureCalls = cc
            lastActionsExecuted = ae
            lastRelayReconnects = rr
            lastHeartbeatAlarms = ha
            lastAdbConnectAttempts = aa
            lastObserveCalls = oc
            lastTreePolls = polls

            if (samples.size >= maxSamples) samples.removeFirst()
            samples.addLast(obj)
            return obj
        }
    }

    fun totalsJson(): JSONObject = JSONObject()
        .put("frameCallbacks", frameCallbacks.get())
        .put("frameDrains", frameDrains.get())
        .put("frameCopies", frameCopies.get())
        .put("previewFrames", previewFrames.get())
        .put("captureCalls", captureCalls.get())
        .put("actionsExecuted", actionsExecuted.get())
        .put("observeCalls", observeCalls.get())
        .put("treePolls", treePolls.get())
        .put("relayReconnects", relayReconnects.get())
        .put("heartbeatAlarms", heartbeatAlarms.get())
        .put("adbConnectAttempts", adbConnectAttempts.get())

    fun exportSamples(limit: Int = maxSamples): JSONArray {
        val clamped = limit.coerceIn(1, maxSamples)
        val out = JSONArray()
        synchronized(lock) {
            val list = samples.toList()
            val start = (list.size - clamped).coerceAtLeast(0)
            for (i in start until list.size) {
                out.put(list[i])
            }
        }
        return out
    }

    fun exportEvents(limit: Int = maxEvents): JSONArray {
        val clamped = limit.coerceIn(1, maxEvents)
        val out = JSONArray()
        synchronized(lock) {
            val list = events.toList()
            val start = (list.size - clamped).coerceAtLeast(0)
            for (i in start until list.size) {
                out.put(list[i])
            }
        }
        return out
    }

    companion object {
        /**
         * 解析 Linux /proc/<pid>/stat 单行，提取 (comm, utimeTicks + stimeTicks)。
         * 正确处理 comm 内包含空格或右括号的情况（定位最后一个 ')'）。
         */
        fun parseProcStatTicks(statLine: String): Pair<String, Long>? {
            val lparen = statLine.indexOf('(')
            val rparen = statLine.lastIndexOf(')')
            if (lparen < 0 || rparen <= lparen) return null
            val comm = statLine.substring(lparen + 1, rparen)
            val rest = statLine.substring(rparen + 1).trim().split(Regex("\\s+"))
            // rest[0] = state (field 3), so utime (field 14) = index 11, stime (field 15) = index 12
            if (rest.size < 13) return null
            val utime = rest[11].toLongOrNull() ?: return null
            val stime = rest[12].toLongOrNull() ?: return null
            return comm to (utime + stime)
        }

        /** 读取当前进程各线程累计 CPU ticks（按降序返回前 topN 个），零外部进程开销。 */
        fun collectSelfTopThreads(topN: Int = 12): JSONArray {
            val out = JSONArray()
            val taskDir = File("/proc/self/task")
            val dirs = runCatching { taskDir.listFiles() }.getOrNull() ?: return out
            val rows = mutableListOf<Triple<String, String, Long>>()
            for (dir in dirs) {
                if (!dir.isDirectory) continue
                val tid = dir.name
                val statText = runCatching { File(dir, "stat").readText() }.getOrNull() ?: continue
                val parsed = parseProcStatTicks(statText) ?: continue
                rows.add(Triple(tid, parsed.first, parsed.second))
            }
            rows.sortByDescending { it.third }
            for ((tid, name, ticks) in rows.take(topN)) {
                out.put(
                    JSONObject()
                        .put("tid", tid)
                        .put("name", name)
                        .put("cpuTicks", ticks),
                )
            }
            return out
        }
    }
}
