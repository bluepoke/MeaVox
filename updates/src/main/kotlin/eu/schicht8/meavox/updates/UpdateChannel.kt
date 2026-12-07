// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.updates

/** SHA-256 of the certificate the project signs MeaVox Max's releases with (ADR 24). */
private const val RELEASE_CERTIFICATE = "dc959e2b0dcbd7017465b187539946aabc0e9f10543692ffa9a749c03ad76aa5"

/** F-Droid's own client, its Basic version, and the other common ones. */
private val fDroidClients = setOf(
    "org.fdroid.fdroid",
    "org.fdroid.basic",
    "org.fdroid.fdroid.privileged",
    "com.looker.droidify",
    "com.machiav3lli.fdroid",
)

/**
 * Whether this installation is updated from GitHub Releases (#61). An F-Droid client updates what it
 * installed, and an APK from GitHub can't be installed over one signed by anyone else: F-Droid's key, or
 * the debug key. [installer] is the package that installed the app, if known; [certificates] are the
 * SHA-256 of the app's own.
 */
fun updatesFromGitHub(installer: String?, certificates: Set<String>): Boolean =
    certificates == setOf(RELEASE_CERTIFICATE) && installer !in fDroidClients
