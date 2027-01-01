package com.velora.multiclone.backup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.velora.multiclone.CrashLog
import com.velora.multiclone.R
import com.velora.multiclone.core.PersianDigits
import com.velora.multiclone.core.backup.RestoreJob
import com.velora.multiclone.core.backup.TransferText

/**
 * 0.2.38: keeps Hamzad alive (foreground, «dataSync») while [SafeRestoreRunner] restores or backs
 * up, with a progress notification («در حال بازیابی… ۳ از ۵», percent of bytes, size, time left)
 * and a done / failed notification at the end. The work itself is the runner's thread; Android
 * restarting this service (START_STICKY) resumes a restore the system ended.
 */
class SafeJobService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val c = applicationContext
        try {
            val n = progressNotification(c)
            if (Build.VERSION.SDK_INT >= 29) startForeground(PROGRESS_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(PROGRESS_ID, n)
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground failed: $t")
            CrashLog.note("پشتیبان/بازیابی در پس‌زمینه: ${t.javaClass.simpleName}: ${t.message}")
        }
        SafeRestoreRunner.resumeIfNeededFromService(c)
        if (!SafeRestoreRunner.busy(c)) { stopNow(); return START_NOT_STICKY }
        return START_STICKY
    }

    /**
     * 0.2.48 (audit): Android 15+ gives «dataSync» foreground services 6 hours per day; at the limit it
     * calls this and crashes the app (ForegroundServiceDidNotStopInTimeException) unless the service
     * stops within seconds. A very large restore / Drive download could reach it. The service stops
     * (the runner's thread goes on while the process lives; a killed restore resumes at the next start).
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        CrashLog.note("پشتیبان/بازیابی: سقف زمان سرویس پیش‌زمینه‌ی اندروید رسید؛ کار در پس‌زمینه ادامه دارد")
        stopNow()
    }

    private fun stopNow() {
        runCatching { if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true) }
        stopSelf()
    }

    companion object {
        private const val TAG = "HamzadSafeJob"
        const val CHANNEL_ID = "hamzad_backup_restore"
        const val PROGRESS_ID = 4301
        const val DONE_ID = 4302

        fun start(c: Context) {
            runCatching {
                val i = Intent(c, SafeJobService::class.java)
                if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
            }.onFailure {
                // the runner keeps working while the app is alive; only the notification is missing
                Log.w(TAG, "start failed: $it")
                CrashLog.note("پشتیبان/بازیابی در پس‌زمینه شروع نشد: ${it.javaClass.simpleName}")
            }
        }

        /** The progress notification, refreshed by the runner (about once a second). */
        fun update(c: Context) {
            if (!SafeRestoreRunner.busy(c)) return
            runCatching { nm(c).notify(PROGRESS_ID, progressNotification(c)) }
        }

        /** The runner's work ended: the result notification, and the service stops. */
        fun finished(c: Context) {
            if (SafeRestoreRunner.busy(c)) return
            runCatching { nm(c).cancel(PROGRESS_ID) }
            runCatching { doneNotification(c)?.let { nm(c).notify(DONE_ID, it) } }
            runCatching { c.stopService(Intent(c, SafeJobService::class.java)) }
        }

        private fun nm(c: Context) = c.getSystemService(NotificationManager::class.java)

        private fun channel(c: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            if (nm(c).getNotificationChannel(CHANNEL_ID) != null) return
            val ch = NotificationChannel(CHANNEL_ID, c.getString(R.string.job_channel), NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            nm(c).createNotificationChannel(ch)
        }

        private fun open(c: Context, restore: Boolean): PendingIntent = PendingIntent.getActivity(
            c, if (restore) 1 else 2,
            Intent(c, if (restore) SafeRestoreActivity::class.java else SafeBackupActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private fun builder(c: Context): Notification.Builder {
            channel(c)
            return if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, CHANNEL_ID) else @Suppress("DEPRECATION") Notification.Builder(c)
        }

        private fun progressNotification(c: Context): Notification {
            val b = builder(c).setSmallIcon(R.drawable.hz_ic_db).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            val j = SafeRestoreRunner.job(c)
            val run = SafeRestoreRunner.backup
            if (j != null && j.phase == RestoreJob.Phase.RUNNING) {
                val p = SafeRestoreRunner.rate.permille(j.doneBytes, j.totalBytes)
                b.setContentTitle(c.getString(R.string.job_restoring, TransferText.copies(j.doneCopies, j.totalCopies)))
                b.setContentText(restoreLine(c, j, p))
                b.setProgress(1000, p, j.totalBytes <= 0)
                b.setContentIntent(open(c, true))
            } else if (run != null && !run.finished) {
                val p = run.rate.permille(run.done, run.total)
                b.setContentTitle(c.getString(R.string.safe_backing_up))
                b.setContentText(backupLine(c, run, p))
                b.setProgress(1000, p, run.total <= 0 || run.stage == BackupService.Stage.UPLOADING)
                b.setContentIntent(open(c, false))
            } else {
                b.setContentTitle(c.getString(R.string.safe_title))
            }
            if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            return b.build()
        }

        /** "تلگرام ۲ · ۴۵٪ · ۱٫۲ از ۳٫۴ گیگابایت · حدود ۳ دقیقه مانده" */
        fun restoreLine(c: Context, j: RestoreJob, permille: Int): String = listOfNotNull(
            // 0.2.39: Drive download still going
            SafeRestoreRunner.driveProgress(c)?.let { (d, t) ->
                c.getString(R.string.job_downloading, if (t > 0) TransferText.percent((d * 1000 / t).toInt()) else TransferText.size(d))
            },
            j.current?.name,
            TransferText.percent(permille),
            if (j.totalBytes > 0) TransferText.ofTotal(j.doneBytes, j.totalBytes) else null,
            TransferText.timeLeft(SafeRestoreRunner.rate.etaSeconds()),
        ).joinToString(" · ")

        fun backupLine(c: Context, run: SafeRestoreRunner.BackupRun, permille: Int): String =
            if (run.stage == BackupService.Stage.UPLOADING) c.getString(R.string.job_backup_saving)
            else listOfNotNull(
                TransferText.percent(permille),
                if (run.total > 0) TransferText.ofTotal(run.done, run.total) else null,
                TransferText.timeLeft(run.rate.etaSeconds()),
            ).joinToString(" · ")

        private fun doneNotification(c: Context): Notification? {
            val b = builder(c).setSmallIcon(R.drawable.hz_ic_db).setAutoCancel(true)
            val j = SafeRestoreRunner.job(c)
            val run = SafeRestoreRunner.backup
            if (j != null && j.phase == RestoreJob.Phase.FINISHED && System.currentTimeMillis() - j.finishedAt < 60_000) {
                val failed = j.count(RestoreJob.State.FAILED)
                b.setContentTitle(c.getString(if (failed == 0) R.string.job_restore_done else R.string.job_restore_done_errors))
                b.setContentText(c.getString(R.string.job_restore_done_text, PersianDigits.toPersian(j.doneCopies), PersianDigits.toPersian(failed)))
                b.setContentIntent(open(c, true))
                return b.build()
            }
            if (run != null && run.finished && !run.seen) {
                b.setContentTitle(c.getString(if (run.error == null) R.string.job_backup_done else R.string.job_backup_failed))
                run.outcome?.let { b.setContentText(c.getString(R.string.job_backup_done_text, PersianDigits.toPersian(it.manifest.clones.size), TransferText.size(it.manifest.totalBytes))) }
                b.setContentIntent(open(c, false))
                return b.build()
            }
            return null
        }
    }
}
