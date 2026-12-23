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
package com.celzero.bravedns.ui.bottomsheet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FirewallAssistDesignContractTest {

    private fun resolveMainResDir(): File {
        val candidates = listOf(
            File("src/main/res"),
            File("app/src/main/res")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/res from working directory: ${File(".").absolutePath}")
    }

    private fun resolveMainJavaDir(): File {
        val candidates = listOf(
            File("src/main/java"),
            File("app/src/main/java")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/java from working directory: ${File(".").absolutePath}")
    }

    private fun readResFile(relativePath: String): String {
        val file = File(resolveMainResDir(), relativePath)
        assertTrue("Expected resource file to exist: ${file.path}", file.isFile)
        return file.readText()
    }

    @Test
    fun `neutral tonal drawables use colorSurfaceVariant and avoid amber chipBgColorNeutral`() {
        val drawables = listOf(
            "drawable/bg_tonal_tile.xml",
            "drawable/bg_assist_icon_tile.xml",
            "drawable/bg_assist_pill_count.xml"
        )
        for (path in drawables) {
            val content = readResFile(path)
            assertTrue("$path must reference ?attr/colorSurfaceVariant", content.contains("?attr/colorSurfaceVariant"))
            assertFalse("$path must not reference chipBgColorNeutral", content.contains("chipBgColorNeutral"))
            assertFalse("$path must not contain XML comments", content.contains("<!--"))
        }
    }

    @Test
    fun `bottomsheet_firewall_assist uses grouped universal card, domain search and overflow, and calm typography`() {
        val xml = readResFile("layout/bottomsheet_firewall_assist.xml")

        val requiredIds = listOf(
            "assist_bs_fixes_card",
            "assist_bs_fixes_expand_row",
            "assist_bs_domain_search_container",
            "assist_bs_domain_search_et",
            "assist_bs_domain_search_clear",
            "assist_bs_domains_expand_row",
            "assist_bs_domains_logs_row"
        )
        for (id in requiredIds) {
            assertTrue("Expected id @$id in bottomsheet_firewall_assist.xml", xml.contains("id=\"@+id/$id\""))
        }

        assertFalse("bottomsheet_firewall_assist.xml must not use monospace font", xml.contains("fontFamily=\"monospace\""))
        assertFalse("bottomsheet_firewall_assist.xml must not use RethinkPlus.SectionLabel", xml.contains("style=\"@style/RethinkPlus.SectionLabel\""))
        assertFalse("bottomsheet_firewall_assist.xml must not contain XML comments", xml.contains("<!--"))
    }

    @Test
    fun `universal firewall rule cell uses compact neutral cell with switch and no card or icon box`() {
        val resDir = resolveMainResDir()
        val oldTile = File(resDir, "layout/item_assist_quick_fix_tile.xml")
        assertFalse("Legacy 2-column bento tile item_assist_quick_fix_tile.xml must be removed", oldTile.exists())

        val xml = readResFile("layout/item_assist_quick_fix_row.xml")
        assertFalse("Cell layout must not wrap each rule in a MaterialCardView", xml.contains("MaterialCardView"))
        assertTrue("Cell layout must include MaterialSwitch", xml.contains("com.google.android.material.materialswitch.MaterialSwitch"))
        assertTrue("Cell layout must include assist_fix_switch", xml.contains("id=\"@+id/assist_fix_switch\""))
        assertTrue("Cell layout must include assist_fix_title", xml.contains("id=\"@+id/assist_fix_title\""))
        assertFalse("Cell layout must not include trailing assist_fix_value", xml.contains("assist_fix_value"))
        assertTrue("Cell layout must include leading assist_fix_icon", xml.contains("id=\"@+id/assist_fix_icon\""))
        assertFalse("Cell layout must not wrap icon in assist_fix_icon_bg box", xml.contains("assist_fix_icon_bg"))
        assertFalse("item_assist_quick_fix_row.xml must not contain XML comments", xml.contains("<!--"))
    }

    @Test
    fun `universal firewall rules in FirewallAssistBottomSheet match UniversalFirewallSettingsActivity options only`() {
        val sheetFile = File(resolveMainJavaDir(), "com/celzero/bravedns/ui/bottomsheet/FirewallAssistBottomSheet.kt")
        assertTrue("Expected FirewallAssistBottomSheet.kt to exist", sheetFile.isFile)
        val source = sheetFile.readText()

        val expectedRules = listOf(
            "R.string.univ_firewall_rule_1",
            "R.string.univ_firewall_rule_2",
            "R.string.univ_firewall_rule_3",
            "R.string.univ_firewall_rule_4",
            "R.string.univ_firewall_rule_5",
            "R.string.univ_firewall_rule_6",
            "R.string.univ_firewall_rule_9",
            "R.string.univ_firewall_rule_8",
            "R.string.univ_firewall_rule_10"
        )
        for (rule in expectedRules) {
            assertTrue("Expected UniversalFirewallSettingsActivity rule $rule", source.contains(rule))
        }
        assertTrue(
            "Background app rule must verify BackgroundAccessibilityService before enabling",
            source.contains("BackgroundAccessibilityService") && source.contains("setBlockAppWhenBackground")
        )

        val forbiddenNonUniversalOptions = listOf(
            "bubble_fix_ip_version",
            "bubble_fix_proxy_lockdown",
            "bubble_fix_adv_dns",
            "bubble_fix_loopback",
            "bubble_fix_loopback_proxy",
            "bubble_fix_custom_ips",
            "bubble_fix_unknown_dns",
            "nextInternetProtocolId"
        )
        for (forbidden in forbiddenNonUniversalOptions) {
            assertFalse("FirewallAssistBottomSheet must not expose non-universal option $forbidden", source.contains(forbidden))
        }
    }

    @Test
    fun `domain trust undo keeps rows in place and deletes via executeDomainTrustUndo without noRule`() {
        val sheetFile = File(resolveMainJavaDir(), "com/celzero/bravedns/ui/bottomsheet/FirewallAssistBottomSheet.kt")
        assertTrue("Expected FirewallAssistBottomSheet.kt to exist", sheetFile.isFile)
        val source = sheetFile.readText()

        assertTrue("FirewallAssistBottomSheet must use executeDomainTrustUndo for domain Undo", source.contains("executeDomainTrustUndo"))
        assertTrue("FirewallAssistBottomSheet must track sessionTrustedDomains for in-place Undo", source.contains("sessionTrustedDomains"))
        assertFalse("Domain Undo must delete rules cleanly instead of writing Status.NONE via noRule", source.contains("DomainRulesManager.noRule"))
    }
}
