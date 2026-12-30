package com.velora.multiclone.core

/** Search and filtering for the "pick an app" list. */
object AppSearch {
    /** Lowercase, Arabic ي/ك → Persian ی/ک, no ZWNJ/extra spaces, Latin digits. */
    fun normalize(text: String): String =
        PersianDigits.toLatin(text)
            .replace('ي', 'ی').replace('ى', 'ی').replace('ك', 'ک')
            .replace("\u200c", "").replace("\u200f", "").replace("\u200e", "")
            .lowercase()
            .replace(Regex("\\s+"), " ")
            .trim()

    fun matches(label: String, packageName: String, query: String): Boolean {
        val q = normalize(query)
        if (q.isEmpty()) return true
        return normalize(label).contains(q) || packageName.lowercase().contains(q)
    }

    /**
     * Hamzad's own applicationIds, old and new (0.2.37 moved com.velora.multiclone -> com.tiralta.hamzad).
     * During the move both apps are installed side by side; neither may be offered as a copy.
     */
    val HAMZAD_IDS = setOf("com.velora.multiclone", "com.tiralta.hamzad")

    /** Apps that may be cloned: not this app (nor Hamzad under its other id) and not engine-internal packages. */
    fun isCloneable(packageName: String, hostPackage: String): Boolean =
        packageName != hostPackage && !packageName.startsWith("$hostPackage.") &&
            HAMZAD_IDS.none { packageName == it || packageName.startsWith("$it.") } &&
            PackageNames.isValid(packageName)
}
