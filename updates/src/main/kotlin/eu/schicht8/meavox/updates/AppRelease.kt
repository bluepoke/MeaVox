// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.updates

import eu.schicht8.meavox.core.model.FailureReason

/** A version of the app as `versionName` writes it, e.g. `1.0.10`; compared number by number, so 1.0.10 is newer than 1.0.9. */
class AppVersion private constructor(private val name: String, private val numbers: List<Int>) : Comparable<AppVersion> {
    override fun compareTo(other: AppVersion): Int {
        for (i in 0 until maxOf(numbers.size, other.numbers.size)) {
            val difference = (numbers.getOrElse(i) { 0 }).compareTo(other.numbers.getOrElse(i) { 0 })
            if (difference != 0) return difference
        }
        return 0
    }

    override fun equals(other: Any?): Boolean = other is AppVersion && compareTo(other) == 0

    override fun hashCode(): Int = numbers.dropLastWhile { it == 0 }.hashCode()

    override fun toString(): String = name

    companion object {
        /** Null unless [name] is just numbers with dots between them. */
        fun parse(name: String): AppVersion? {
            val numbers = name.split('.').map { part -> part.takeIf { it.all { c -> c in '0'..'9' } }?.toIntOrNull() ?: return null }
            return AppVersion(name, numbers)
        }
    }
}

/** A published version of MeaVox Max. */
data class AppRelease(
    val version: AppVersion,
    /** Size of the APK. */
    val bytes: Long,
    val apkUrl: String,
    val checksumUrl: String,
    /** The release's page, for the user to read. */
    val pageUrl: String,
)

/** The releases can't be asked or downloaded now. */
class ReleasesUnavailable(val reason: FailureReason, cause: Throwable? = null) : Exception(reason.toString(), cause)
