package com.tianshangfei.mobileuse.wireless

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.tianshangfei.mobileuse.R

/** 配对通知停留在系统配对窗口上方；停止按钮只取消本次配对。 */
object WirelessPairingNotifier {
    const val KEY_CODE = "wireless_pairing_code"
    const val EXTRA_PORT = "wireless_pairing_port"
    const val EXTRA_GENERATION = "wireless_pairing_generation"
    const val ACTION_SUBMIT = "com.tianshangfei.mobileuse.wireless.SUBMIT_CODE"
    const val ACTION_STOP = "com.tianshangfei.mobileuse.wireless.STOP_PAIRING"
    private const val CHANNEL = "wireless_pairing"
    private const val ID = 4801

    fun ensureChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "无线调试配对", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "在系统配对窗口上输入六位配对码"
                setShowBadge(false)
            },
        )
    }

    fun canPost(context: Context): Boolean {
        ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun searching(
        context: Context,
        message: String = "请点击系统“使用配对码配对”；发现端口后直接点下方填写 6 位码，无需切回天上飞",
    ) = show(
        context,
        "正在监听无线调试配对",
        message,
        null,
        true,
    )

    fun input(context: Context, port: Int?, error: String? = null) = show(
        context,
        if (port != null) "已发现配对端口 $port · 点下方填 6 位码" else "输入配对码（无需切回天上飞）",
        error ?: if (port == null) "未自动发现端口时，可直接填“端口 6位码”（如 39876 123456）" else "不要关闭系统弹窗，直接在通知栏回复 6 位配对码即可自动配对",
        port,
        true,
    )

    fun working(context: Context) = show(context, "正在配对", "配对码不会写入日志或持久化", null, false)

    fun done(context: Context) {
        ensureChannel(context)
        val builder = base(context, "无线调试配对成功", "正在按后台设置自动连接")
            .setAutoCancel(true).setTimeoutAfter(8_000L)
        notify(context, builder)
    }

    fun failure(context: Context, message: String) {
        ensureChannel(context)
        notify(context, base(context, "无线调试需要处理", message).setAutoCancel(true))
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(ID)
    }

    private fun show(context: Context, title: String, text: String, port: Int?, input: Boolean) {
        ensureChannel(context)
        val builder = base(context, title, text).setOngoing(true).setOnlyAlertOnce(false)
            .addAction(stopAction(context))
        if (input) builder.addAction(replyAction(context, port))
        notify(context, builder)
    }

    private fun base(context: Context, title: String, text: String): Notification.Builder {
        val open = PendingIntent.getActivity(
            context,
            20,
            Intent(context, WirelessDebugActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_cloud)
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
    }

    private fun replyAction(context: Context, port: Int?): Notification.Action {
        val remote = RemoteInput.Builder(KEY_CODE).setLabel("6位配对码（或 端口 6位码）").setAllowFreeFormInput(true).build()
        val intent = Intent(context, WirelessPairingReceiver::class.java).setAction(ACTION_SUBMIT)
            .putExtra(EXTRA_GENERATION, WirelessAdbManager.get(context).pairingGeneration())
        port?.let { intent.putExtra(EXTRA_PORT, it) }
        val reply = PendingIntent.getBroadcast(
            context,
            21,
            intent,
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(null, "填写配对码", reply)
            .addRemoteInput(remote)
            .setAllowGeneratedReplies(false)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .apply { if (Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(false) }
            .build()
    }

    private fun stopAction(context: Context): Notification.Action {
        val stop = PendingIntent.getBroadcast(
            context,
            22,
            Intent(context, WirelessPairingReceiver::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(null, "停止配对", stop).build()
    }

    private fun notify(context: Context, builder: Notification.Builder) {
        runCatching { context.getSystemService(NotificationManager::class.java).notify(ID, builder.build()) }
    }
}

/** 配对码只从 RemoteInput 取出并直接交给内存中的管理器，不写日志或首选项。 */
class WirelessPairingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val manager = WirelessAdbManager.get(context)
        when (intent.action) {
            WirelessPairingNotifier.ACTION_STOP -> manager.cancelPairing()
            WirelessPairingNotifier.ACTION_SUBMIT -> {
                val code = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(WirelessPairingNotifier.KEY_CODE)?.toString() ?: return
                val port = intent.getIntExtra(WirelessPairingNotifier.EXTRA_PORT, 0).takeIf { it in 1..65535 }
                val generation = intent.getLongExtra(WirelessPairingNotifier.EXTRA_GENERATION, Long.MIN_VALUE)
                manager.submitNotificationPairingCode(code, port, generation)
            }
        }
    }
}
