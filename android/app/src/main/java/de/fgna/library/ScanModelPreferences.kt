package de.fgna.library

import android.content.SharedPreferences

internal class ScanModelPreferences(private val prefs: SharedPreferences) {
    fun read(): ScanModelSelection =
        ScanModelSelection(prefs.getString(ScanModelSelection.PREFERENCE_KEY, "").orEmpty())

    fun save(id: String): Boolean =
        prefs.edit().putString(ScanModelSelection.PREFERENCE_KEY, id).commit()
}
