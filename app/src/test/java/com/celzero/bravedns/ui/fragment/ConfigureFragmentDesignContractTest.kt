/*
 * Copyright 2026 RethinkDNS and its authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.celzero.bravedns.ui.fragment

import java.io.ByteArrayInputStream
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element

class ConfigureFragmentDesignContractTest {

    private fun resolveMainResDir(): File {
        val candidates = listOf(File("src/main/res"), File("app/src/main/res"))
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/res from working directory: ${File(".").absolutePath}")
    }

    private fun resolveMainJavaDir(): File {
        val candidates = listOf(File("src/main/java"), File("app/src/main/java"))
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/java from working directory: ${File(".").absolutePath}")
    }

    private fun readResFile(relativePath: String): String {
        val file = File(resolveMainResDir(), relativePath)
        assertTrue("Expected resource file to exist: ${file.path}", file.isFile)
        return file.readText()
    }

    private fun parseXml(content: String): Document {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(content.toByteArray()))
    }

    private fun findElementById(doc: Document, id: String): Element? {
        val nodes = doc.getElementsByTagName("*")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val attr = el.getAttributeNS("http://schemas.android.com/apk/res/android", "id")
            if (attr == "@+id/$id" || attr == "@id/$id") {
                return el
            }
        }
        return null
    }

    @Test
    fun `fragment_configure groups items into 3 ordered categories and preserves all 9 row ids`() {
        val xml = readResFile("layout/fragment_configure.xml")
        val doc = parseXml(xml)

        val headerIds = listOf(
            "fs_category_protection_tv",
            "fs_category_apps_activity_tv",
            "fs_category_system_tv"
        )
        val groupCardIds = listOf(
            "fs_protection_group_card",
            "fs_apps_activity_group_card",
            "fs_system_group_card"
        )

        for (id in headerIds + groupCardIds) {
            assertNotNull("Expected view @$id in fragment_configure.xml", findElementById(doc, id))
        }

        val orderedIds = listOf(
            "fs_category_protection_tv",
            "fs_protection_group_card",
            "fs_dns_card",
            "fs_firewall_card",
            "fs_proxy_card",
            "fs_anti_censorship_card",
            "fs_category_apps_activity_tv",
            "fs_apps_activity_group_card",
            "fs_apps_card",
            "fs_logs_card",
            "fs_category_system_tv",
            "fs_system_group_card",
            "fs_network_card",
            "fs_others_card",
            "fs_advanced_divider",
            "fs_advanced_card"
        )

        var previousIndex = -1
        for (id in orderedIds) {
            val token = "android:id=\"@+id/$id\""
            val currentIndex = xml.indexOf(token)
            assertTrue("Expected $token in fragment_configure.xml", currentIndex >= 0)
            assertTrue(
                "Expected $id (pos $currentIndex) after previous item (pos $previousIndex)",
                currentIndex > previousIndex
            )
            previousIndex = currentIndex
        }
    }

    @Test
    fun `category headers match MiscSettingsActivity primary style and grouped cards adhere to Material 3 and Frost contracts`() {
        val xml = readResFile("layout/fragment_configure.xml")
        val doc = parseXml(xml)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val appNs = "http://schemas.android.com/apk/res-auto"

        val headerIds = listOf(
            "fs_category_protection_tv",
            "fs_category_apps_activity_tv",
            "fs_category_system_tv"
        )
        for (id in headerIds) {
            val header = findElementById(doc, id)
            assertNotNull("Expected header @$id", header)
            assertEquals("?attr/textAppearanceTitleSmall", header?.getAttributeNS(androidNs, "textAppearance"))
            assertEquals("?attr/colorPrimary", header?.getAttributeNS(androidNs, "textColor"))
            assertEquals("true", header?.getAttributeNS(androidNs, "accessibilityHeading"))
            assertEquals("67dp", header?.getAttributeNS(androidNs, "layout_marginStart"))
            assertEquals("5dp", header?.getAttributeNS(androidNs, "padding"))
        }

        val groupCardIds = listOf(
            "fs_protection_group_card",
            "fs_apps_activity_group_card",
            "fs_system_group_card"
        )
        for (id in groupCardIds) {
            val card = findElementById(doc, id)
            assertNotNull("Expected card @$id", card)
            assertEquals("16dp", card?.getAttributeNS(appNs, "cardCornerRadius"))
            assertEquals("0dp", card?.getAttributeNS(appNs, "cardElevation"))
            assertFalse(
                "Card @$id must not hardcode app:cardBackgroundColor so Frost theme applies",
                card?.hasAttributeNS(appNs, "cardBackgroundColor") == true
            )
            var innerLayout: Element? = null
            val children = card?.childNodes
            if (children != null) {
                for (i in 0 until children.length) {
                    val child = children.item(i) as? Element ?: continue
                    if (child.tagName == "LinearLayout") {
                        innerLayout = child
                        break
                    }
                }
            }
            assertNotNull("Expected inner LinearLayout inside @$id", innerLayout)
            assertEquals("5dp", innerLayout?.getAttributeNS(androidNs, "paddingTop"))
            assertEquals("5dp", innerLayout?.getAttributeNS(androidNs, "paddingBottom"))
        }
        val dividers = doc.getElementsByTagName("com.google.android.material.divider.MaterialDivider")
        assertEquals(6, dividers.length)
        for (i in 0 until dividers.length) {
            val divider = dividers.item(i) as Element
            assertEquals("56dp", divider.getAttributeNS(androidNs, "layout_marginStart"))
            assertEquals("5dp", divider.getAttributeNS(androidNs, "layout_marginTop"))
            assertEquals("5dp", divider.getAttributeNS(androidNs, "layout_marginBottom"))
        }
        assertFalse("fragment_configure.xml must not override cardBackgroundColor", xml.contains("cardBackgroundColor"))
    }

    @Test
    fun `all 9 rows use unboxed 24dp icons tinted colorOnSurfaceVariant and trailing chevrons support RTL`() {
        val xml = readResFile("layout/fragment_configure.xml")
        val doc = parseXml(xml)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val appNs = "http://schemas.android.com/apk/res-auto"

        assertFalse("fragment_configure.xml must not use bg_configure_icon_container", xml.contains("bg_configure_icon_container"))

        val items = listOf(
            "dns",
            "firewall",
            "proxy",
            "anti_censorship",
            "apps",
            "logs",
            "network",
            "others",
            "advanced"
        )
        for (item in items) {
            assertNull("Expected fs_${item}_icon_container to be removed", findElementById(doc, "fs_${item}_icon_container"))
            val icon = findElementById(doc, "fs_${item}_icon")
            assertNotNull("Expected fs_${item}_icon", icon)
            assertEquals("24dp", icon?.getAttributeNS(androidNs, "layout_width"))
            assertEquals("24dp", icon?.getAttributeNS(androidNs, "layout_height"))
            assertEquals("?attr/colorOnSurfaceVariant", icon?.getAttributeNS(appNs, "tint"))
        }

        val arrowXml = readResFile("drawable/ic_right_arrow_white.xml")
        assertTrue(
            "ic_right_arrow_white.xml must declare android:autoMirrored=\"true\"",
            arrowXml.contains("android:autoMirrored=\"true\"")
        )
    }

    @Test
    fun `touched xml files contain no XML comments and category strings exist in strings xml`() {
        val xmlFiles = listOf(
            "layout/fragment_configure.xml",
            "drawable/bg_configure_icon_container.xml",
            "drawable/ic_right_arrow_white.xml"
        )
        for (path in xmlFiles) {
            val content = readResFile(path)
            assertFalse("$path must not contain XML comments", content.contains("<!--"))
        }

        val stringsXml = readResFile("values/strings.xml")
        val expectedStrings = listOf(
            "<string name=\"fs_configure_category_protection\" translatable=\"true\">",
            "<string name=\"fs_configure_category_apps_activity\" translatable=\"true\">",
            "<string name=\"fs_configure_category_system\" translatable=\"true\">"
        )
        for (entry in expectedStrings) {
            assertTrue("Expected translatable category string $entry in strings.xml", stringsXml.contains(entry))
        }
    }

    @Test
    fun `ConfigureFragment toggles fsAdvancedDivider with fsAdvancedCard and launches OTHERS via result launcher`() {
        val ktFile = File(resolveMainJavaDir(), "com/celzero/bravedns/ui/fragment/ConfigureFragment.kt")
        assertTrue("Expected ConfigureFragment.kt to exist", ktFile.isFile)
        val source = ktFile.readText()

        assertTrue("ConfigureFragment must show fsAdvancedDivider when DEBUG", source.contains("b.fsAdvancedDivider.visibility = View.VISIBLE"))
        assertTrue("ConfigureFragment must hide fsAdvancedDivider when !DEBUG", source.contains("b.fsAdvancedDivider.visibility = View.GONE"))
        assertTrue("ConfigureFragment must toggle fsAdvancedCard", source.contains("b.fsAdvancedCard.visibility"))
        assertTrue(
            "ConfigureFragment must launch OTHERS via miscSettingsResultLauncher",
            source.contains("type == ScreenType.OTHERS") && source.contains("miscSettingsResultLauncher.launch(intent)")
        )
    }
}
