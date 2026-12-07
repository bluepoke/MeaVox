// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** MeaVox Max contains its updates (#61), which also shows that `NoUpdatesInMeaVoxTest` looks for the right things. */
class UpdatesInMeaVoxMaxTest {
    @Test
    fun `its manifest has the permission to install apps and the parts of the updates`() {
        assertEquals("eu.schicht8.meavox.max", MergedManifest.applicationId)
        assertTrue("android.permission.REQUEST_INSTALL_PACKAGES" in MergedManifest.permissions)
        assertTrue(MergedManifest.components.any { it.startsWith("eu.schicht8.meavox.updat") })
    }

    @Test
    fun `it contains the check, and its version can be compared`() {
        assertNotNull(Class.forName("eu.schicht8.meavox.updates.AppUpdates"))
        assertNotNull(eu.schicht8.meavox.updates.AppVersion.parse(BuildConfig.VERSION_NAME))
    }
}
