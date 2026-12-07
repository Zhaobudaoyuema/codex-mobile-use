package com.tianshangfei.mobileuse

import android.content.Context
import com.tianshangfei.mobileuse.core.AuditLogPolicy
import java.io.File
import java.util.concurrent.Executors

/**
 * 手机本地私有操作审计日志存储（filesDir/audit/actions.jsonl）：
 * - 绝不上云，仅本人可在手机上查看完整详细记录（保留完整输入与点击目标）。
 * - 异步单线程写入，有界滚动裁剪（最多 500 条 / 7 天，满载 <100 KB）。
 */
class AuditLogStore(context: Context) {
    private val auditDir = File(context.applicationContext.filesDir, "audit")
    private val logFile = File(auditDir, "actions.jsonl")
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tianshangfei-audit-io").apply { isDaemon = true }
    }
    private val lock = Any()
    private val memory = ArrayList<AuditLogPolicy.Entry>()
    private var writesSincePrune = 0

    init {
        loadFromDisk()
    }

    private fun loadFromDisk() {
        runCatching {
            if (!logFile.isFile) return
            val parsed = logFile.readLines(Charsets.UTF_8)
                .mapNotNull { line -> line.takeIf { it.isNotBlank() }?.let { AuditLogPolicy.Entry.fromJsonLine(it) } }
            val pruned = AuditLogPolicy.prune(parsed, System.currentTimeMillis())
            synchronized(lock) {
                memory.clear()
                memory.addAll(pruned)
            }
            if (pruned.size != parsed.size) {
                io.execute { rewriteDiskLockedCopy(pruned) }
            }
        }
    }

    fun append(entry: AuditLogPolicy.Entry) {
        val snapshotToRewrite: List<AuditLogPolicy.Entry>?
        synchronized(lock) {
            memory.add(entry)
            writesSincePrune += 1
            if (memory.size > AuditLogPolicy.MAX_ENTRIES + 40 || writesSincePrune >= 50) {
                val pruned = AuditLogPolicy.prune(memory, System.currentTimeMillis())
                memory.clear()
                memory.addAll(pruned)
                writesSincePrune = 0
                snapshotToRewrite = pruned.toList()
            } else {
                snapshotToRewrite = null
            }
        }
        if (snapshotToRewrite != null) {
            io.execute { rewriteDiskLockedCopy(snapshotToRewrite) }
        } else {
            val line = entry.toJsonLine()
            io.execute {
                runCatching {
                    auditDir.mkdirs()
                    logFile.appendText(line + "\n", Charsets.UTF_8)
                }
            }
        }
    }

    fun listEntries(clientIdFilter: String? = null, limit: Int = 200): List<AuditLogPolicy.Entry> {
        val filter = clientIdFilter?.trim().orEmpty()
        return synchronized(lock) {
            val seq = if (filter.isEmpty()) memory.asReversed() else memory.asReversed().filter { it.clientId == filter }
            seq.take(limit)
        }
    }

    fun totalCount(clientIdFilter: String? = null): Int {
        val filter = clientIdFilter?.trim().orEmpty()
        return synchronized(lock) {
            if (filter.isEmpty()) memory.size else memory.count { it.clientId == filter }
        }
    }

    fun clear() {
        synchronized(lock) {
            memory.clear()
            writesSincePrune = 0
        }
        io.execute {
            runCatching { if (logFile.exists()) logFile.delete() }
        }
    }

    private fun rewriteDiskLockedCopy(entries: List<AuditLogPolicy.Entry>) {
        runCatching {
            auditDir.mkdirs()
            val tmp = File(auditDir, "actions.jsonl.tmp")
            tmp.bufferedWriter(Charsets.UTF_8).use { w ->
                for (e in entries) {
                    w.write(e.toJsonLine())
                    w.newLine()
                }
            }
            if (!tmp.renameTo(logFile)) {
                tmp.copyTo(logFile, overwrite = true)
                tmp.delete()
            }
        }
    }
}
