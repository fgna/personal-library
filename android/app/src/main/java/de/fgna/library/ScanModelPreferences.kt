package de.fgna.library

import android.content.SharedPreferences

internal class ScanModelPreferences(private val prefs: SharedPreferences) {
    fun read(): ScanModelSelection = ScanModelSelection(
        prefs.getString(ScanModelSelection.PREFERENCE_KEY, "").orEmpty(),
        prefs.getString(ScanModelSelection.PROFILE_KEY, ScanModelSelection.PROFILE) ?: ScanModelSelection.PROFILE,
        prefs.getString(ScanModelSelection.TEXT_PROFILE_KEY, "").orEmpty(),
    )

    fun save(id: String, profileId: String = ScanModelSelection.PROFILE): Boolean =
        prefs.edit().putString(ScanModelSelection.PREFERENCE_KEY, if (profileId == ScanModelSelection.PROFILE) id else "")
            .putString(ScanModelSelection.PROFILE_KEY, profileId).commit()

    fun saveText(profileId: String): Boolean =
        prefs.edit().putString(ScanModelSelection.TEXT_PROFILE_KEY, profileId).commit()
}
