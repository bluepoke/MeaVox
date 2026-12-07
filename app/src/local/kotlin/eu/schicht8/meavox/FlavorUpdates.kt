// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable

/** MeaVox doesn't update itself: Google Play does (ADR 25). */
@Suppress("UNUSED_PARAMETER")
internal class FlavorUpdates(context: Context, takeInProgress: () -> Boolean) {
    fun start() = Unit

    fun isAskedFor(intent: Intent): Boolean = false

    @Composable
    fun Settings() = Unit
}
