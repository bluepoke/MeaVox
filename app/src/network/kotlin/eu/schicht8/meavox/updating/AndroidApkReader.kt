// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.updating

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import eu.schicht8.meavox.updates.ApkIdentity
import eu.schicht8.meavox.updates.ApkReader
import java.io.File
import java.security.MessageDigest

/** [ApkReader] on Android's package manager. */
// Some Android versions leave signingInfo out when they read a file, but not the older signatures. Android's
// installer checks the signature itself again, so reading them this way can't let another key through.
@Suppress("DEPRECATION")
@SuppressLint("PackageManagerGetSignatures")
internal class AndroidApkReader(private val context: Context) : ApkReader {
    private val packages = context.packageManager

    override fun installed(): ApkIdentity = identity(packages.getPackageInfo(context.packageName, SIGNATURES))

    override fun read(apk: File): ApkIdentity? = packages.getPackageArchiveInfo(apk.path, SIGNATURES)?.let(::identity)

    /** The package that installed this app, e.g. an F-Droid client; null if Android doesn't know (adb). */
    fun installer(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            packages.getInstallSourceInfo(context.packageName).installingPackageName
        } else {
            packages.getInstallerPackageName(context.packageName)
        }

    private fun identity(info: PackageInfo): ApkIdentity {
        val signatures = info.signingInfo?.apkContentsSigners ?: info.signatures ?: emptyArray()
        val certificates = signatures.map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
        }
        return ApkIdentity(info.packageName, info.longVersionCode, certificates.toSet())
    }

    private companion object {
        const val SIGNATURES = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
    }
}
