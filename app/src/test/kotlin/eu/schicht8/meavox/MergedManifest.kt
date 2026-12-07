// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** The manifest of the variant under test as it ships, merged with those of every library. */
object MergedManifest {
    private val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File(checkNotNull(System.getProperty("meavox.mergedManifest")) { "run through Gradle" })).documentElement

    val applicationId: String = root.getAttribute("package")
    val permissions: List<String> = names("uses-permission")
    val components: List<String> = listOf("activity", "service", "receiver", "provider").flatMap(::names)

    private fun names(tag: String): List<String> {
        val nodes = root.getElementsByTagName(tag)
        return (0 until nodes.length).map { (nodes.item(it) as Element).getAttribute("android:name") }
    }
}
