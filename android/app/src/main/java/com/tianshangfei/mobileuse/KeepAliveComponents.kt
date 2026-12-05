package com.tianshangfei.mobileuse

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * 周期性后台保活兜底检查（15 分钟周期）：
 * 仅当用户未主动「暂停让开」且开启了「后台保活」时，尝试重新拉起前台服务。
 */
class KeepAliveJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val prefs = getSharedPreferences(MobileUseForegroundService.PREFS_NAME, MODE_PRIVATE)
        val paused = prefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false)
        val keepAlive = prefs.getBoolean(MobileUseForegroundService.KEY_KEEP_ALIVE, true)
        val relayEnabled = prefs.getBoolean(MobileUseForegroundService.KEY_RELAY_ENABLED, true)
        if (!paused && keepAlive && relayEnabled && MobileUseForegroundService.instance == null) {
            MobileUseForegroundService.startService(this, MobileUseForegroundService.ACTION_REVIVE)
        }
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val JOB_ID = 9100
        private const val PERIODIC_INTERVAL_MS = 15 * 60 * 1000L

        fun schedule(context: Context) {
            runCatching {
                val scheduler = context.getSystemService(JobScheduler::class.java)
                val job = JobInfo.Builder(JOB_ID, ComponentName(context, KeepAliveJobService::class.java))
                    .setPeriodic(PERIODIC_INTERVAL_MS)
                    .setPersisted(true)
                    .build()
                scheduler.schedule(job)
            }
        }

        fun cancel(context: Context) {
            runCatching {
                context.getSystemService(JobScheduler::class.java).cancel(JOB_ID)
            }
        }
    }
}

/** 处理通知栏快捷操作（暂停让开 / 一键恢复 / 销毁后台屏）以及开机后恢复计划。 */
class KeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            MobileUseForegroundService.ACTION_STEP_ASIDE -> {
                val svc = MobileUseForegroundService.instance
                if (svc != null) {
                    svc.stepAside()
                } else {
                    context.getSharedPreferences(MobileUseForegroundService.PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().putBoolean(MobileUseForegroundService.KEY_PAUSED, true).commit()
                    KeepAliveJobService.cancel(context)
                }
            }
            MobileUseForegroundService.ACTION_RESUME -> {
                context.getSharedPreferences(MobileUseForegroundService.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean(MobileUseForegroundService.KEY_PAUSED, false).commit()
                MobileUseForegroundService.startService(context, MobileUseForegroundService.ACTION_RESUME)
            }
            MobileUseForegroundService.ACTION_RELEASE_DISPLAY -> {
                MobileUseForegroundService.instance?.releaseVirtualDisplay("用户已销毁后台屏")
            }
            MobileUseForegroundService.ACTION_ACCEPT_TAKEOVER -> {
                val slot = intent.getStringExtra(MobileUseForegroundService.EXTRA_SLOT_KEY)
                Thread { runCatching { MobileUseForegroundService.instance?.acceptTakeoverToMain(slot) } }.start()
            }
            MobileUseForegroundService.ACTION_RETURN_TAKEOVER -> {
                Thread { runCatching { MobileUseForegroundService.instance?.returnTakeoverFromNotification() } }.start()
            }
            MobileUseForegroundService.ACTION_HEARTBEAT -> {
                val svc = MobileUseForegroundService.instance
                if (svc != null) {
                    svc.onHeartbeatAlarm()
                } else {
                    val prefs = context.getSharedPreferences(MobileUseForegroundService.PREFS_NAME, Context.MODE_PRIVATE)
                    if (!prefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false) &&
                        prefs.getBoolean(MobileUseForegroundService.KEY_RELAY_ENABLED, true)
                    ) {
                        MobileUseForegroundService.startService(context, MobileUseForegroundService.ACTION_REVIVE)
                    }
                }
            }
            Intent.ACTION_BOOT_COMPLETED -> {
                val prefs = context.getSharedPreferences(MobileUseForegroundService.PREFS_NAME, Context.MODE_PRIVATE)
                val paused = prefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false)
                val keepAlive = prefs.getBoolean(MobileUseForegroundService.KEY_KEEP_ALIVE, true)
                if (!paused && keepAlive) {
                    KeepAliveJobService.schedule(context)
                }
            }
        }
    }
}
