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
package com.celzero.bravedns.service

import com.celzero.bravedns.data.SsidItem

/**
 * Single source of truth for network and SSID automation shared by:
 * - [com.celzero.bravedns.net.go.GoVpnAdapter] (native tunnel pause/resume)
 * - [WireguardManager] (flow/DNS proxy routing eligibility)
 * - [com.celzero.bravedns.rpnproxy.RpnProxyManager] (flow/DNS proxy routing eligibility)
 *
 * Implements Option A for `ssidBased`:
 * - Empty SSID list (`[]`) restricts to Wi-Fi only (active on any Wi-Fi; paused elsewhere).
 * - Pure exclusion list (ONLY `NOT_EQUAL` / "Pause" rules, no `EQUAL` / "Connect" rules) stays
 *   active whenever there is an active network, except on matching excluded Wi-Fi SSIDs (failing
 *   closed if Wi-Fi is active with an unknown/empty SSID).
 * - Lists containing any `EQUAL` ("Connect") rule restrict to matching Wi-Fi SSIDs only (mobile
 *   requires `mobileOnly = true`).
 */
object ProxyAutomationEvaluator {

    data class Decision(
        val isRestricted: Boolean,
        val canResume: Boolean,
        val pauseReason: String
    )

    fun evaluate(
        mobileOnly: Boolean,
        isMobileActive: Boolean,
        ssidBased: Boolean,
        isWifiActive: Boolean,
        hasActiveNetwork: Boolean = isMobileActive || isWifiActive,
        configuredSsids: String,
        ssid: String,
        matchesSsidList: (String, String) -> Boolean
    ): Decision {
        if (!mobileOnly && !ssidBased) {
            return Decision(isRestricted = false, canResume = true, pauseReason = "")
        }

        val canResumeMobile = mobileOnly && isMobileActive
        val canResumeSsid =
            if (!ssidBased) {
                false
            } else {
                val items = SsidItem.parseStorageList(configuredSsids)
                when {
                    items.isEmpty() -> isWifiActive
                    items.none { it.type.isEqual } -> {
                        if (isWifiActive) {
                            ssid.isNotEmpty() && matchesSsidList(configuredSsids, ssid)
                        } else {
                            hasActiveNetwork
                        }
                    }
                    else -> isWifiActive && ssid.isNotEmpty() && matchesSsidList(configuredSsids, ssid)
                }
            }

        val canResume = canResumeMobile || canResumeSsid
        val reason =
            when {
                mobileOnly && ssidBased -> "network/ssid mismatch"
                mobileOnly -> "mobile data"
                !isWifiActive -> "wifi inactive"
                else -> "ssid mismatch"
            }
        return Decision(isRestricted = true, canResume = canResume, pauseReason = reason)
    }
}
