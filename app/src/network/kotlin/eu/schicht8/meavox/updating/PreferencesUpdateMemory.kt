// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.updating

import android.content.Context
import androidx.core.content.edit
import eu.schicht8.meavox.updates.AppRelease
import eu.schicht8.meavox.updates.AppVersion
import eu.schicht8.meavox.updates.UpdateMemory

/** [UpdateMemory] in preferences of its own, so that the settings both apps share know nothing of updates (ADR 25). */
internal class PreferencesUpdateMemory(context: Context) : UpdateMemory {
    private val preferences = context.getSharedPreferences("updates", Context.MODE_PRIVATE)

    override var automatic: Boolean
        get() = preferences.getBoolean(AUTOMATIC, false)
        set(value) = preferences.edit { putBoolean(AUTOMATIC, value) }

    override var offered: AppRelease?
        get() {
            return AppRelease(
                version = version(OFFERED) ?: return null,
                bytes = preferences.getLong(OFFERED_BYTES, 0),
                apkUrl = preferences.getString(OFFERED_APK, null) ?: return null,
                checksumUrl = preferences.getString(OFFERED_CHECKSUM, null) ?: return null,
                pageUrl = preferences.getString(OFFERED_PAGE, null) ?: return null,
            )
        }
        set(value) = preferences.edit {
            putString(OFFERED, value?.version?.toString())
            putLong(OFFERED_BYTES, value?.bytes ?: 0)
            putString(OFFERED_APK, value?.apkUrl)
            putString(OFFERED_CHECKSUM, value?.checksumUrl)
            putString(OFFERED_PAGE, value?.pageUrl)
        }

    override var declined: AppVersion?
        get() = version(DECLINED)
        set(value) = preferences.edit { putString(DECLINED, value?.toString()) }

    private fun version(key: String): AppVersion? = preferences.getString(key, null)?.let(AppVersion::parse)

    private companion object {
        const val AUTOMATIC = "automatic"
        const val OFFERED = "offered_version"
        const val OFFERED_BYTES = "offered_bytes"
        const val OFFERED_APK = "offered_apk"
        const val OFFERED_CHECKSUM = "offered_checksum"
        const val OFFERED_PAGE = "offered_page"
        const val DECLINED = "declined_version"
    }
}
