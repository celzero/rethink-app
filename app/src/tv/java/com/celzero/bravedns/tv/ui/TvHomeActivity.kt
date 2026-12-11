/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.celzero.bravedns.BuildConfig
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.RethinkRemoteFileTagDao
import com.celzero.bravedns.database.SmartDnsEndpoint
import com.celzero.bravedns.database.SmartDnsEndpointRepository
import com.celzero.bravedns.iab.InAppBillingHandler
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.service.InAppMessageProvider
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.RethinkBlocklistManager
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.tv.ui.nav.TvNavScaffold
import com.celzero.bravedns.tv.ui.nav.TvPaidRoutes
import com.celzero.bravedns.ui.NotificationHandlerActivity
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.RemoteFileTagUtil
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

/**
 * Entry-point Activity for the `tv` flavor. Declared with the
 * LEANBACK_LAUNCHER intent filter in `app/src/tv/AndroidManifest.xml`,
 * which is what surfaces the Rethink TV icon in the Android TV launcher
 * row.
 *
 * The Activity is intentionally a thin shell — all UI logic lives in
 * [TvNavScaffold] and its child Composables under
 * `com.celzero.bravedns.tv.ui.*`. Keeping the Activity small means the
 * `tv` flavor reuses the upstream [com.celzero.bravedns.RethinkDnsApplication]
 * Application class (registered in this flavor's manifest as
 * `android:name=".RethinkDnsApplication"`), which in turn brings up
 * Koin with the same module graph the phone build uses. So by the
 * time `setContent` runs, every singleton our Composables pull via
 * Koin (`PersistentState`, repositories, etc.) is already wired up.
 *
 * Navigation inside the TV UI is handled by Navigation-Compose
 * inside [TvNavScaffold]; this Activity hosts the top-level NavHost
 * rather than the TV flavor needing a separate Activity per
 * destination. That keeps the TV-flavor manifest diff against
 * upstream's `full/AndroidManifest.xml` minimal — see
 * [`app/src/tv/AndroidManifest.xml`](../../../../../../AndroidManifest.xml)
 * for the drift policy.
 *
 * Route deep-links arrive via [NotificationHandlerActivity.EXTRA_RPN_ROUTE]
 * (billing-error trampolines); the manifest declares this Activity
 * `singleTask`, so re-launches are delivered to [onNewIntent].
 */
class TvHomeActivity : ComponentActivity() {

    private val persistentState by inject<PersistentState>()
    private val inAppMessageProvider by inject<InAppMessageProvider>()
    private val appConfig by inject<AppConfig>()
    private val smartDnsEndpointRepository by inject<SmartDnsEndpointRepository>()
    private val remoteFileTagDao by inject<RethinkRemoteFileTagDao>()

    private var pendingRoute by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        applyOverlayWindowGuard()
        initAppVersion()
        if (TvPaidRoutes.isInstalled && !Utilities.isFdroidFlavour()) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { InAppBillingHandler.initiate(applicationContext) }
            }
        }
        pendingRoute = intent.getStringExtra(NotificationHandlerActivity.EXTRA_RPN_ROUTE)
        setContent {
            TvNavScaffold(
                pendingRoute = pendingRoute,
                onRouteConsumed = {
                    pendingRoute = null
                    // drop the extra so recreation does not re-load the consumed route
                    intent.removeExtra(NotificationHandlerActivity.EXTRA_RPN_ROUTE)
                },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        inAppMessageProvider.showMessages(this)
    }

    private fun applyOverlayWindowGuard() {
        if (!Utilities.isAtleastS()) return
        try {
            window.setHideOverlayWindows(true)
        } catch (e: SecurityException) {
            Logger.e(Logger.LOG_TAG_UI, "tv launcher: err hiding overlay windows: ${e.message}", e)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingRoute = intent.getStringExtra(NotificationHandlerActivity.EXTRA_RPN_ROUTE)
    }

    /**
     * Persists the app version code, mirroring what
     * `HomeScreenActivity` does on phone variants — the TV launcher
     * replaces that activity, so without this the stored version stays
     * at the 0 default forever. Version-gated server endpoints key off
     * this value (e.g. the RPN availability probe compares it against
     * the server's `minvcode` and rejects the app as "unsupported
     * version" when it is 0).
     */
    private fun initAppVersion() {
        val prevVersion = persistentState.appVersion

        // Version-gated server endpoints (e.g. the RPN availability probe)
        // key off this value; persist it unconditionally so a slow or failed
        // app scan can never leave it at the 0 default.
        if (prevVersion != BuildConfig.BASE_VERSION_CODE) {
            persistentState.appVersion = BuildConfig.BASE_VERSION_CODE
            Logger.i(
                Logger.LOG_TAG_VPN,
                "tv launcher: app version set to ${BuildConfig.BASE_VERSION_CODE} (prev: $prevVersion)"
            )
        }

        // Same firewall exemption HomeScreenActivity applies to installs at
        // or below v53 (fresh installs included); retried on every launch
        // until it succeeds, since exemptRethinkApp returns false on DB
        // failure or when the app has not been scanned yet.
        if (!persistentState.tvSelfExemptionDone) {
            val rethinkUid = android.os.Process.myUid()
            lifecycleScope.launch(Dispatchers.IO) {
                val ok = runCatching { FirewallManager.exemptRethinkApp(rethinkUid) }.getOrDefault(false)
                if (ok) {
                    persistentState.tvSelfExemptionDone = true
                } else {
                    Logger.w(Logger.LOG_TAG_VPN, "tv launcher: self-exemption failed, will retry next launch")
                }
            }
        }

        // Parity with HomeScreenActivity: purge pre-v055o WARP/SEC_WARP
        // residue rows so they never surface in the TV tunnel lists, unpack
        // bundled remote blocklists, and initialize Play Smart DNS default.
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { WireguardManager.deleteResidueWgs() }
            ensureRemoteBlocklistsSeeded()
            if (prevVersion == 0 && Utilities.isPlayStoreFlavour()) {
                setDefaultSmartDnsPrivacyForNewInstalls()
            } else if (prevVersion != 0) {
                migrateSmartDnsSelectionIfNeeded()
            }
        }
    }

    private suspend fun ensureRemoteBlocklistsSeeded() {
        runCatching {
            val ts = persistentState.remoteBlocklistTimestamp
            if (ts <= Constants.PACKAGED_REMOTE_FILETAG_TIMESTAMP) {
                RemoteFileTagUtil.moveFileToLocalDir(applicationContext, persistentState)
                return
            }
            val filePresent = Utilities.hasRemoteBlocklists(applicationContext, ts)
            val tagsEmpty = remoteFileTagDao.getAllTags().isEmpty()
            if (tagsEmpty && filePresent) {
                RethinkBlocklistManager.readJson(
                    applicationContext,
                    RethinkBlocklistManager.DownloadType.REMOTE,
                    ts,
                )
            } else if (!filePresent) {
                RemoteFileTagUtil.moveFileToLocalDir(applicationContext, persistentState)
            }
        }.onFailure { e ->
            Logger.w(Logger.LOG_TAG_UI, "tv launcher: err seeding remote blocklists: ${e.message}")
        }
    }

    private suspend fun setDefaultSmartDnsPrivacyForNewInstalls() {
        try {
            if (!appConfig.isRethinkDnsConnected()) return
            val privacy = smartDnsEndpointRepository.getSmartDnsEndpoints()
                .firstOrNull { SmartDnsEndpoint.isPrivacyMode(it.dnsMode) } ?: return
            Logger.i(Logger.LOG_TAG_UI, "tv launcher: defaulting new install to smart dns privacy (id: ${privacy.id})")
            appConfig.enableSmartDns(privacy.id)
        } catch (e: Exception) {
            Logger.w(Logger.LOG_TAG_UI, "tv launcher: err setting default smart dns: ${e.message}", e)
        }
    }

    private suspend fun migrateSmartDnsSelectionIfNeeded() {
        try {
            if (!appConfig.isSmartDnsEnabled()) return
            val endpoints = smartDnsEndpointRepository.getSmartDnsEndpoints()
            val target = endpoints.firstOrNull { SmartDnsEndpoint.isPrivacyMode(it.dnsMode) } ?: return
            val selected = appConfig.getSelectedSmartDnsEndpoint()
            if (selected != null) {
                return
            }
            Logger.i(Logger.LOG_TAG_UI, "tv launcher: migrating smart dns selection (id: ${target.id})")
            appConfig.enableSmartDns(target.id)
        } catch (e: Exception) {
            Logger.w(Logger.LOG_TAG_UI, "tv launcher: err migrating smart dns selection: ${e.message}", e)
        }
    }
}
