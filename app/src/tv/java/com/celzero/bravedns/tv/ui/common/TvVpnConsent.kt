/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.common

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.celzero.bravedns.R
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.util.Utilities

/**
 * Returns a click handler that safely drives Android's VPN startup consent sequence
 * on TV (including API 37+ `ACCESS_LOCAL_NETWORK` permission and `VpnService.prepare`
 * exception handling with user-visible feedback).
 */
@SuppressLint("InlinedApi")
@Composable
fun rememberTvVpnStarter(onStarted: () -> Unit = {}): () -> Unit {
    val context = LocalContext.current

    val vpnConsentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            VpnController.start(context)
            onStarted()
        } else {
            Toast.makeText(
                context,
                context.getString(R.string.lbl_cancel),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    val startAfterLocalNetCheck = remember(context, vpnConsentLauncher, onStarted) {
        {
            prepareAndStartVpn(
                context = context,
                onNeedsConsent = { intent ->
                    try {
                        vpnConsentLauncher.launch(intent)
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(
                            context,
                            context.getString(R.string.tv_vpn_consent_no_screen),
                            Toast.LENGTH_LONG,
                        ).show()
                    } catch (_: SecurityException) {
                        Toast.makeText(
                            context,
                            context.getString(R.string.tv_vpn_consent_blocked),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                },
                onStarted = onStarted,
            )
        }
    }

    val localNetworkLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startAfterLocalNetCheck()
        } else {
            Toast.makeText(
                context,
                context.getString(R.string.hsf_local_network_permission_dialog_heading),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    return remember(context, startAfterLocalNetCheck, localNetworkLauncher) {
        {
            if (
                Utilities.isAtleast37() &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACCESS_LOCAL_NETWORK,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                try {
                    localNetworkLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                } catch (_: Exception) {
                    startAfterLocalNetCheck()
                }
            } else {
                startAfterLocalNetCheck()
            }
        }
    }
}

private fun prepareAndStartVpn(
    context: Context,
    onNeedsConsent: (Intent) -> Unit,
    onStarted: () -> Unit,
) {
    val consentIntent: Intent? = try {
        VpnService.prepare(context)
    } catch (_: NullPointerException) {
        Toast.makeText(
            context,
            context.getString(R.string.tv_vpn_consent_unsupported),
            Toast.LENGTH_LONG,
        ).show()
        return
    } catch (_: IllegalStateException) {
        Toast.makeText(
            context,
            context.getString(R.string.tv_vpn_consent_always_on_lockdown),
            Toast.LENGTH_LONG,
        ).show()
        return
    } catch (_: SecurityException) {
        Toast.makeText(
            context,
            context.getString(R.string.tv_vpn_consent_restricted_profile),
            Toast.LENGTH_LONG,
        ).show()
        return
    }
    if (consentIntent == null) {
        VpnController.start(context)
        onStarted()
    } else {
        onNeedsConsent(consentIntent)
    }
}
