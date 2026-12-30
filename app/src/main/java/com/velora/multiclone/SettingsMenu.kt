package com.velora.multiclone

import android.app.Activity
import android.content.Intent
import android.widget.Toast

/**
 * Helpers of the settings screen (AdvancedSettingsActivity). 0.2.40: the old popup menu of app-wide
 * items (copy detail «تنظیمات») is gone; that button opens the settings screen itself.
 */
object SettingsMenu {
    /**
     * 0.2.21: the Google account entry of the settings. [preview] (debug builds only): «guest» or
     * «signed_in» drawn as in a build with Google sign-in, for the smoke's screenshots.
     */
    fun accountEntry(context: android.content.Context, preview: String?): com.velora.multiclone.core.SignInScreen.Entry {
        val p = if (BuildConfig.DEBUG) preview else null
        val prefs = com.velora.multiclone.backup.BackupPrefs
        val configured = prefs.googleConfigured || p != null
        val signedIn = if (p != null) p == "signed_in" else prefs.account(context) != null
        return com.velora.multiclone.core.SignInScreen.entry(configured, signedIn)
    }

    /** Same switch and message as 0.2.3 (applies to every copy from its next start). */
    fun toggleGoogle(activity: Activity): Boolean {
        val on = !Settings.googleServices(activity)
        Settings.setGoogleServices(activity, on)
        Toast.makeText(
            activity, if (on) R.string.google_services_on else R.string.google_services_off, Toast.LENGTH_LONG
        ).show()
        return on
    }
}
