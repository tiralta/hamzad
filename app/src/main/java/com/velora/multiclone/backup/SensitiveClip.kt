package com.velora.multiclone.backup

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle

/**
 * 0.2.44: copies the «کلید پشتیبان» to the clipboard marked sensitive (Android 13+ hides it from
 * the clipboard preview and keyboards' suggestions) and clears it again after [CLEAR_MS] when the
 * clipboard still holds it.
 */
object SensitiveClip {
    const val CLEAR_MS = 60_000L
    private const val LABEL = "Hamzad backup key"

    fun copy(c: Context, text: String) {
        val cm = c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText(LABEL, text)
        clip.description.extras = PersistableBundle().apply {
            if (Build.VERSION.SDK_INT >= 33) putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
            else putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        cm.setPrimaryClip(clip)
        Handler(Looper.getMainLooper()).postDelayed({ clearIfOurs(c, text) }, CLEAR_MS)
    }

    fun clearIfOurs(c: Context, text: String) {
        runCatching {
            val cm = c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val now = cm.primaryClip
            val ours = now != null && now.description?.label == LABEL && now.itemCount > 0 && now.getItemAt(0).text?.toString() == text
            if (!ours) return
            if (Build.VERSION.SDK_INT >= 28) cm.clearPrimaryClip() else cm.setPrimaryClip(ClipData.newPlainText("", ""))
        }
    }
}
