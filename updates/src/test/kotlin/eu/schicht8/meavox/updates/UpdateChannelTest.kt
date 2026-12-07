// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.updates

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which installations update themselves from GitHub Releases (#61): not those from F-Droid. */
class UpdateChannelTest {
    /** The certificate of the published MeaVox-Max-1.0.0.apk, as `apksigner verify --print-certs` prints it. */
    private val release = setOf("dc959e2b0dcbd7017465b187539946aabc0e9f10543692ffa9a749c03ad76aa5")

    @Test
    fun `an APK from GitHub updates itself, however it was installed`() {
        // By hand (Android's installer), over adb, and by its own update before.
        for (installer in listOf("com.google.android.packageinstaller", null, "eu.schicht8.meavox.max")) {
            assertTrue(updatesFromGitHub(installer, release), "$installer")
        }
    }

    @Test
    fun `one that F-Droid signed can't take an APK from GitHub`() {
        assertFalse(updatesFromGitHub("com.google.android.packageinstaller", setOf("0".repeat(64))))
        assertFalse(updatesFromGitHub(null, emptySet()))
    }

    @Test
    fun `one that an F-Droid client installed is updated there, also with the project's signature`() {
        for (client in listOf("org.fdroid.fdroid", "org.fdroid.basic", "com.looker.droidify", "com.machiav3lli.fdroid")) {
            assertFalse(updatesFromGitHub(client, release), client)
        }
    }
}
