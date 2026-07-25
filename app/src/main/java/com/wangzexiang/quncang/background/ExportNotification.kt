package com.wangzexiang.quncang.background

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import com.wangzexiang.quncang.MainActivity
import java.security.MessageDigest
import java.util.Base64

object ExportNotification {
    const val CHANNEL_ID = "archive_exports"
    const val RUNNING_NOTIFICATION_ID = 7301

    internal fun notificationId(jobId: String): Int = stablePositiveId("notification", jobId)

    fun running(context: Context, account: String, jobId: String, generation: Long): Notification =
        builder(context, "正在保存群聊内容", "锁屏或切换应用后仍会继续")
            .setOngoing(true)
            .setProgress(0, 0, true)
            .addAction(0, "暂停", action(context, account, jobId, generation, ACTION_PAUSE, 1))
            .addAction(0, "取消", action(context, account, jobId, generation, ACTION_CANCEL, 2))
            .build()

    fun paused(context: Context, account: String, jobId: String, generation: Long): Notification =
        builder(context, "保存已暂停", "条件允许后可继续")
            .setAutoCancel(false)
            .addAction(0, "继续", action(context, account, jobId, generation, ACTION_RESUME, 3))
            .addAction(0, "取消", action(context, account, jobId, generation, ACTION_CANCEL, 4))
            .build()

    fun postPaused(context: Context, account: String, jobId: String, generation: Long) {
        ensureChannel(context)
        context.getSystemService(NotificationManager::class.java)
            .notify(notificationId(jobId), paused(context, account, jobId, generation))
    }

    fun ensureChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "群藏任务", NotificationManager.IMPORTANCE_LOW).apply {
                description = "显示群藏任务的进度和控制按钮"
                setShowBadge(false)
            },
        )
    }

    private fun builder(context: Context, title: String, text: String): Notification.Builder {
        ensureChannel(context)
        val content = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title).setContentText(text).setContentIntent(content)
            .setCategory(Notification.CATEGORY_PROGRESS).setOnlyAlertOnce(true)
    }

    private fun action(
        context: Context,
        account: String,
        jobId: String,
        generation: Long,
        action: String,
        requestCode: Int,
    ): PendingIntent {
        val identity = actionIdentity(account, jobId, generation, action)
        return PendingIntent.getBroadcast(
            context,
            stablePositiveId("action-$requestCode", identity),
            Intent(context, ExportNotificationActionReceiver::class.java).apply {
                this.action = action
                // PendingIntent identity ignores extras but includes data. A full, stable data
                // identity prevents two jobs with equal low hash bits from updating each other's
                // pause/cancel token and generation.
                data = identity.toUri()
                putExtra(ExportScheduler.EXTRA_ACCOUNT, account)
                putExtra(ExportScheduler.EXTRA_JOB, jobId)
                putExtra(ExportScheduler.EXTRA_GENERATION, generation)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    internal fun actionIdentity(account: String, jobId: String, generation: Long, action: String): String {
        require(account.isNotBlank() && jobId.isNotBlank() && generation >= 0 && action.isNotBlank())
        fun encode(value: String): String = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(value.toByteArray(Charsets.UTF_8))
        return "telegram-archiver://export-action/${encode(jobId)}/${encode(account)}/$generation/${encode(action)}"
    }

    private fun stablePositiveId(namespace: String, identity: String): Int {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$namespace\u0000$identity".toByteArray(Charsets.UTF_8))
        val value = ((digest[0].toInt() and 0x7f) shl 24) or
            ((digest[1].toInt() and 0xff) shl 16) or
            ((digest[2].toInt() and 0xff) shl 8) or
            (digest[3].toInt() and 0xff)
        return value.takeUnless { it == 0 } ?: 1
    }

    const val ACTION_PAUSE = "com.wangzexiang.quncang.action.PAUSE"
    const val ACTION_RESUME = "com.wangzexiang.quncang.action.RESUME"
    const val ACTION_CANCEL = "com.wangzexiang.quncang.action.CANCEL"
}
