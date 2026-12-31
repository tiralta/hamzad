package com.velora.multiclone.backup

import android.app.Activity
import android.content.Intent
import com.velora.multiclone.BuildConfig
import com.velora.multiclone.CrashLog
import com.velora.multiclone.R
import com.velora.multiclone.core.backup.SafeBackup
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/** Small Drive helper for «اتصال Google Drive» when Google did not say which account was picked. */
object SafeDrive {
    /** The Drive user's email (about.get works with the drive.appdata scope), or null. */
    fun emailOf(token: String): String? = runCatching {
        val c = URL("https://www.googleapis.com/drive/v3/about?fields=user(emailAddress)").openConnection() as HttpURLConnection
        c.connectTimeout = 20_000; c.readTimeout = 30_000
        c.setRequestProperty("Authorization", "Bearer $token")
        try {
            if (c.responseCode != 200) return null
            JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optJSONObject("user")?.optString("emailAddress")?.ifEmpty { null }
        } finally {
            c.disconnect()
        }
    }.getOrNull()
}

/**
 * 0.2.22: the one-time offer on the first start after (re)installing Hamzad when a «پشتیبان رمزدار»
 * is found ([SafeBackup.offerRestore]): the phone has no copies and nothing was set up here.
 * Where it looks without asking anything: the Google Drive of an already-approved account (silent
 * authorization only; no picker, no consent screen) and, in debug builds, the smoke's test folder.
 * A phone folder cannot be read after a reinstall until the user picks it again (Android rule),
 * so local-only users find «بازیابی از پشتیبان» in ⚙ تنظیمات → «پشتیبان‌گیری و بازیابی».
 */
object SafeRestoreOffer {
    private const val PREFS = "multiclone_safe_backup"

    /** 0.2.39: the Google account whose Drive had the backups [probe] counted (the offer opens its list). */
    @Volatile var driveEmail: String? = null
        private set

    /** 0.2.44: Documents/Hamzad exists but this install cannot list it (reinstall / new phone). */
    @Volatile var phoneFolderHidden: Boolean = false
        private set

    /**
     * Counts the backups found without any screen (blocking; background thread). 0.2.39: in Drive
     * every Hamzad backup counts (password backups and the older automatic account backups,
     * [com.velora.multiclone.core.backup.DriveRestore.listAll]); the old app (other package id) wrote
     * them to the same appDataFolder.
     */
    fun probe(activity: Activity): Int {
        val c = activity.applicationContext
        var found = 0
        driveEmail = null
        phoneFolderHidden = false
        runCatching { SafeBackupService.folderPlace(c)?.list()?.size ?: 0 }.onSuccess { found += it }
        // 0.2.44: Hamzad's own folder is there but Android hides another install's files from this
        // one: offer it anyway; the restore opens the system prompt right at that folder
        if (found == 0 && SafePrefs.folder(c) == null && AutoFolderPlace.folderExists()) { phoneFolderHidden = true; found = 1 }
        if (found == 0) {
            val email = SafePrefs.driveAccount(c) ?: BackupPrefs.account(c)
            GoogleAuth.silentDriveTokenBlocking(c, email)?.let { (token, who) ->
                val n = runCatching { com.velora.multiclone.core.backup.DriveRestore.listAll(DriveClient(token).restoreApi()).size }.getOrDefault(0)
                if (n > 0) driveEmail = who ?: email ?: SafeDrive.emailOf(token)
                found += n
            }
        }
        return found
    }

    fun maybeOffer(activity: Activity) {
        val c = activity.applicationContext
        val p = c.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        if (SafePrefs.offerAnswered(c) || SafePrefs.setUpHere(c) || p.getBoolean("offer_probed", false)) return
        if (SafeRestoreRunner.job(c) != null) return // 0.2.38: a restore is prepared or going on
        // debug (emulator smoke) builds: not on top of the screens other smokes read, unless asked
        if (BuildConfig.DEBUG && !activity.intent.getBooleanExtra("safe_offer", false)) return
        p.edit().putBoolean("offer_probed", true).apply()
        Thread({
            val hasCopies = runCatching { BackupService.listClones(c).isNotEmpty() }.getOrDefault(true)
            val found = if (hasCopies) 0 else runCatching { probe(activity) }.onFailure { CrashLog.record("safe offer probe", it) }.getOrDefault(0)
            if (!SafeBackup.offerRestore(found, hasCopies, false, SafePrefs.offerAnswered(c))) return@Thread
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                androidx.appcompat.app.AlertDialog.Builder(activity)
                    .setTitle(R.string.safe_offer_title)
                    .setMessage(R.string.safe_offer_text)
                    .setPositiveButton(R.string.restore_btn) { _, _ ->
                        SafePrefs.setOfferAnswered(c)
                        // 0.2.39: found in Drive → its list straight away (newest chosen)
                        val drive = driveEmail
                        if (drive != null && !phoneFolderHidden) DriveRestoreActivity.open(activity, drive)
                        else if (phoneFolderHidden) activity.startActivity(Intent(activity, SafeBackupActivity::class.java).putExtra(SafeBackupActivity.EXTRA_RESTORE_PHONE, true))
                        else activity.startActivity(Intent(activity, SafeBackupActivity::class.java).putExtra(SafeBackupActivity.EXTRA_RESTORE, true))
                    }
                    .setNegativeButton(R.string.safe_offer_later) { _, _ -> SafePrefs.setOfferAnswered(c) }
                    .show()
            }
        }, "hamzad-safe-offer").start()
    }
}
