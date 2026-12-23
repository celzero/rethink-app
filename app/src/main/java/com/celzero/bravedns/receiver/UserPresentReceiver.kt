/*
 * Copyright 2025 RethinkDNS and its authors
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
package com.celzero.bravedns.receiver

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.celzero.bravedns.service.VpnController

/**
 * BroadcastReceiver to handle user presence events.
 * Informs the VpnController about screen unlock events.
 */
class UserPresentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_USER_PRESENT -> {
                VpnController.screenUnlock()
                Logger.v(LOG_TAG_UI, "user-present: action user present, inform vpn service")
            }
            Intent.ACTION_SCREEN_ON -> {
                val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                if (km?.isKeyguardLocked != true) {
                    VpnController.screenUnlock()
                    Logger.v(LOG_TAG_UI, "user-present: action screen on (unlocked), inform vpn service")
                }
            }
            Intent.ACTION_SCREEN_OFF -> {
                VpnController.screenLock()
                Logger.v(LOG_TAG_UI, "user-present: action screen off, inform vpn service")
            }
            else -> {
                Logger.v(LOG_TAG_UI, "user-present: unknown action ${intent.action}, skipping")
            }
        }
    }
}
