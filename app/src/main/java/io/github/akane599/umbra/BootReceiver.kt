package io.github.akane599.umbra

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import java.io.File

/**
 * After a reboot no session is running:
 * 1) Restore any screen timeout left raised ([ScreenTimeout]).
 * 2) If a Stealth Mode backup file survived a dead battery or force-reboot, auto-recover via
 *    Shizuku/root if ready, or post a high-priority notification to restore settings with one tap.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        ScreenTimeout.recover(context)
        val pending = goAsync()
        val appCtx = context.applicationContext
        val priv = AppSettings(appCtx).privilegeMode
        Thread {
            try {
                val backupExists = File(STEALTH_BACKUP_PATH).exists()
                val recovered = runCatching {
                    PrivilegedBridge(appCtx).oneShot(priv, "stealth recover")
                }.isSuccess
                if (!recovered && backupExists) {
                    postRecoveryNotification(appCtx)
                }
            } finally {
                pending.finish()
            }
        }.start()
    }

    private fun postRecoveryNotification(context: Context) {
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(RECOVERY_CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        RECOVERY_CHANNEL,
                        context.getString(R.string.stealth_recover_channel),
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                )
            }
            val openApp = PendingIntent.getActivity(
                context, 99,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = NotificationCompat.Builder(context, RECOVERY_CHANNEL)
                .setSmallIcon(R.drawable.ic_shield)
                .setContentTitle(context.getString(R.string.stealth_recover_title))
                .setContentText(context.getString(R.string.stealth_recover_text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(openApp)
                .build()
            nm.notify(RECOVERY_NOTIF_ID, n)
        }
    }

    companion object {
        private const val STEALTH_BACKUP_PATH = "/data/local/tmp/umbra_stealth_backup.txt"
        private const val RECOVERY_CHANNEL = "stealth_recovery"
        private const val RECOVERY_NOTIF_ID = 99
    }
}
