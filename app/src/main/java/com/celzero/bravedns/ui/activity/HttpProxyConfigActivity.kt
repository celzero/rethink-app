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
package com.celzero.bravedns.ui.activity

import android.content.Context
import android.content.Intent
import com.celzero.bravedns.database.ProxyEndpoint
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.util.CustomProxyHelper

/**
 * WireGuard-style list screen for custom HTTP proxy profiles (single active profile at a time).
 */
class HttpProxyConfigActivity : BaseCustomProxyListActivity() {

    override val proxyMode: ProxyManager.ProxyMode = ProxyManager.ProxyMode.HTTP

    companion object {
        fun newIntent(context: Context): Intent =
            Intent(context, HttpProxyConfigActivity::class.java)

        fun redactEndpointDisplay(ep: ProxyEndpoint): String =
            CustomProxyHelper.redactHttpEndpointDisplay(ep)
    }
}
