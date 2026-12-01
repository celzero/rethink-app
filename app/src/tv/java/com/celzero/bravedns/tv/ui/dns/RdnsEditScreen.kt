/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.dns

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.RethinkDnsEndpointRepository
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import androidx.compose.material3.Text as M3Text

/**
 * Edit screen for custom RDNS endpoints (route `dns/rdns/edit`). The
 * phone has no edit UI for these rows; the URL must stay a
 * rethinkdns.com address or `GoVpnAdapter.getRdnsUrl` drops the
 * transport, so that rule is enforced inline.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RdnsEditScreen(name: String, url: String, navController: NavController? = null) {
    val context = LocalContext.current
    val appConfig = koinInject<AppConfig>()
    val rethinkRepository = koinInject<RethinkDnsEndpointRepository>()
    val scope = rememberCoroutineScope()

    var editedUrl by remember { mutableStateOf(url) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }

    TvScreenScaffold(
        title = "Edit RDNS endpoint",
        subtitle = name,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
        ) {
            FormField(
                label = "Name (read-only)",
                value = name,
                onValueChange = {},
                hint = name,
            )
            FormField(
                label = "URL",
                value = editedUrl,
                onValueChange = { editedUrl = it },
                hint = "https://sky.rethinkdns.com/1:…",
            )
            M3Text(
                text = "Must be a rethinkdns.com address.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            saveError?.let { msg ->
                M3Text(
                    text = msg,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            Spacer(Modifier.height(TvSpacing.RowGap))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap)) {
                PrimaryButton(
                    label = if (saving) "Saving…" else "Save",
                    enabled = !saving && editedUrl.isNotBlank(),
                    onClick = {
                        val newUrl = editedUrl.trim()
                        if (!newUrl.contains(Constants.RETHINKDNS_DOMAIN)) {
                            saveError = "URL must be a rethinkdns.com address."
                            return@PrimaryButton
                        }
                        saving = true
                        saveError = null
                        scope.launch {
                            var saved = false
                            try {
                                saved = withContext(Dispatchers.IO) {
                                    val count = rethinkRepository.getGlobalRethinkEndpoints()
                                        .firstOrNull { it.name == name && it.url == url }
                                        ?.blocklistCount ?: 0
                                    runCatching {
                                        appConfig.editRethinkEndpoint(name, newUrl, count)
                                    }.isSuccess
                                }
                            } catch (e: Exception) {
                                saveError = e.message ?: "Save failed"
                            }
                            if (saved) {
                                withContext(Dispatchers.Main) {
                                    navController?.popBackStack()
                                }
                            }
                            saving = false
                        }
                    },
                )
                SecondaryButton(label = "Cancel") { navController?.popBackStack() }
            }
        }
    }
}

private fun showToast(context: android.content.Context, msg: String) {
    Utilities.showToastUiCentered(context, msg, Toast.LENGTH_SHORT)
}
