// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** MeaVox is updated by Google Play, which forbids apps to update themselves (#61, ADR 25): it contains none of it. */
class NoUpdatesInMeaVoxTest {
    @Test
    fun `its manifest has neither the permission to install apps nor a part of the updates`() {
        assertEquals("eu.schicht8.meavox", MergedManifest.applicationId)
        assertFalse("android.permission.REQUEST_INSTALL_PACKAGES" in MergedManifest.permissions)
        assertEquals(emptyList(), MergedManifest.components.filter { it.startsWith("eu.schicht8.meavox.updat") })
    }

    @Test
    fun `it doesn't contain the check`() {
        assertFailsWith<ClassNotFoundException> { Class.forName("eu.schicht8.meavox.updates.AppUpdates") }
    }
}
