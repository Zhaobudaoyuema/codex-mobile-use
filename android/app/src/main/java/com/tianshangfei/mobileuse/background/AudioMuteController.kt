package com.tianshangfei.mobileuse.background

import android.content.Context
import com.tianshangfei.mobileuse.core.AudioMutePolicy
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 后台虚拟屏应用静音控制器（运行在 uid 2000 shell 进程内）。
 *
 * 静音前把原 PLAY_AUDIO 模式持久化到 /data/local/tmp 账本；
 * 助手启动先恢复崩溃遗留记录，任务结束 / 释放屏 / 交回主屏 / 主屏打开同包时立即还原。
 */
internal class AudioMuteController(
    private val context: Context,
    private val userId: Int,
) {
    private val lock = Any()
    private val ledgerFile = File("/data/local/tmp/tianshangfei_audio_ledger.json")
    private val muted = linkedMapOf<String, String>()

    @Volatile
    var enabled: Boolean = true

    /** 助手启动时先还原上次崩溃或意外退出未还原的静音记录。 */
    fun restoreStaleOnStartup() = synchronized(lock) {
        val stale = readLedgerLocked()
        if (stale.isEmpty()) return
        for ((pkg, original) in stale) {
            setPlayAudioMode(pkg, AudioMutePolicy.restoreModeFor(original))
        }
        muted.clear()
        deleteLedgerLocked()
    }

    fun muteIfEligible(packageName: String, mainVisibility: Int) = synchronized(lock) {
        val hasLauncher = runCatching {
            context.packageManager.getLaunchIntentForPackage(packageName) != null
        }.getOrDefault(false)
        if (!AudioMutePolicy.shouldMute(packageName, enabled, mainVisibility, hasLauncher)) return
        if (packageName in muted) return
        val original = queryPlayAudioMode(packageName)
        if (setPlayAudioMode(packageName, "ignore")) {
            muted[packageName] = original
            saveLedgerLocked()
        }
    }

    fun unmutePackage(packageName: String) = synchronized(lock) {
        val original = muted.remove(packageName) ?: return
        setPlayAudioMode(packageName, AudioMutePolicy.restoreModeFor(original))
        if (muted.isEmpty()) deleteLedgerLocked() else saveLedgerLocked()
    }

    /** 检查已静音的包是否出现在用户主屏；一旦用户自己打开，立即还原声音。 */
    fun releaseAnyVisibleOnMain(visibleCheck: (String) -> Boolean) = synchronized(lock) {
        val toRestore = muted.keys.filter { visibleCheck(it) }
        for (pkg in toRestore) {
            val original = muted.remove(pkg) ?: continue
            setPlayAudioMode(pkg, AudioMutePolicy.restoreModeFor(original))
        }
        if (toRestore.isNotEmpty()) {
            if (muted.isEmpty()) deleteLedgerLocked() else saveLedgerLocked()
        }
    }

    fun restoreAll() = synchronized(lock) {
        val snapshot = linkedMapOf<String, String>()
        snapshot.putAll(readLedgerLocked())
        snapshot.putAll(muted)
        for ((pkg, original) in snapshot) {
            setPlayAudioMode(pkg, AudioMutePolicy.restoreModeFor(original))
        }
        muted.clear()
        deleteLedgerLocked()
    }

    private fun queryPlayAudioMode(packageName: String): String {
        val output = runCmd("cmd", "appops", "get", "--user", userId.toString(), packageName, "PLAY_AUDIO")
        return AudioMutePolicy.parseAppOpsMode(output)
    }

    private fun setPlayAudioMode(packageName: String, mode: String): Boolean {
        return runCmdSuccess("cmd", "appops", "set", "--user", userId.toString(), packageName, "PLAY_AUDIO", mode)
    }

    private fun readLedgerLocked(): Map<String, String> = runCatching {
        if (!ledgerFile.isFile) emptyMap() else AudioMutePolicy.parseLedger(ledgerFile.readText())
    }.getOrDefault(emptyMap())

    private fun saveLedgerLocked() {
        runCatching { ledgerFile.writeText(AudioMutePolicy.serializeLedger(muted)) }
    }

    private fun deleteLedgerLocked() {
        runCatching { if (ledgerFile.exists()) ledgerFile.delete() }
    }

    private fun runCmd(vararg args: String): String = runCatching {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(CMD_TIMEOUT_SEC, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return ""
        }
        out
    }.getOrDefault("")

    private fun runCmdSuccess(vararg args: String): Boolean = runCatching {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        if (process.waitFor(CMD_TIMEOUT_SEC, TimeUnit.SECONDS)) {
            process.exitValue() == 0
        } else {
            process.destroyForcibly()
            false
        }
    }.getOrDefault(false)

    companion object {
        private const val CMD_TIMEOUT_SEC = 5L
    }
}
