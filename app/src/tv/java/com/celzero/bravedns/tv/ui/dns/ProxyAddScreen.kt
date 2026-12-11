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

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.navigation.NavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.DnsProxyEndpoint
import com.celzero.bravedns.database.DnsProxyEndpointDAO
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.util.Utilities
import inet.ipaddr.IPAddressString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import androidx.compose.material3.Text as M3Text

/**
 * Custom DNS Proxy add screen (`dns/proxy/add`).
 *
 * Name + IP(s) + Port only — no app picker; the endpoint is stored
 * as an external proxy with no app binding. Validation matches the
 * phone's `DnsProxyListFragment` dialog: every entry must parse as
 * an IP, the port must parse as an Int, and LAN IPs require a valid
 * local port. Saving inserts, re-reads the row (auto-generated id is
 * not written back onto the inserted entity) and activates it via
 * [AppConfig.handleDnsProxyChanges], which restarts the VPN through
 * the usual connected-dns pipeline.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun ProxyAddScreen(navController: NavController? = null, endpointId: Int = -1) {
    val context = LocalContext.current
    val appConfig = koinInject<AppConfig>()
    val dnsProxyDao = koinInject<DnsProxyEndpointDAO>()
    val scope = rememberCoroutineScope()

    val defaultName = stringResource(R.string.cd_custom_dns_proxy_name_default)
    var name by remember { mutableStateOf(defaultName) }
    var ip by remember { mutableStateOf("127.0.0.1") }
    var port by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<DnsProxyEndpoint?>(null) }

    LaunchedEffect(endpointId) {
        if (endpointId <= 0) return@LaunchedEffect
        val ep = withContext(Dispatchers.IO) {
            try { dnsProxyDao.getById(endpointId) } catch (e: Exception) { null }
        }
        if (ep != null) {
            editing = ep
            name = ep.proxyName
            ip = ep.proxyIP.orEmpty()
            port = ep.proxyPort.toString()
        }
    }

    TvScreenScaffold(
        title = stringResource(if (editing != null) R.string.cd_custom_dns_proxy_title else R.string.dns_proxy_dialog_header_dns),
        subtitle = stringResource(R.string.tv_dns_proxy_subtitle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
        ) {
            FormField(
                label = stringResource(R.string.cd_dns_crypt_dialog_name),
                value = name,
                onValueChange = { name = it },
                hint = stringResource(R.string.cd_doh_dialog_resolver_name),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            )
            FormField(
                label = stringResource(R.string.lbl_ip),
                value = ip,
                onValueChange = { ip = it },
                hint = stringResource(R.string.tv_dns_proxy_ip_hint),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                allowPaste = true,
            )
            FormField(
                label = stringResource(R.string.settings_socks5_dialog_hint_port),
                value = port,
                onValueChange = { port = it },
                hint = stringResource(R.string.tv_dns_proxy_port_hint),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done,
                ),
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
                    label = stringResource(
                        when {
                            saving -> R.string.lbl_saving
                            editing != null -> R.string.lbl_save
                            else -> R.string.tv_dns_save_activate
                        },
                    ),
                    enabled = !saving,
                    onClick = {
                        when (val form = parseProxyForm(context, ip, port)) {
                            is ProxyForm.Error -> saveError = form.message
                            is ProxyForm.Input -> {
                                saving = true
                                saveError = null
                                val epName = name.trim()
                                val proxyType = context.getString(
                                    R.string.cd_dns_proxy_mode_external,
                                )
                                scope.launch {
                                    var saved = false
                                    try {
                                        val err = withContext(Dispatchers.IO) {
                                            val existing = editing
                                            if (existing != null) {
                                                val finalName = epName.ifBlank {
                                                    context.getString(R.string.cd_custom_dns_proxy_name_default)
                                                }
                                                val ipsCsv = form.ips.joinToString(",")
                                                val exists = dnsProxyDao.getAll().any {
                                                    it.id != existing.id &&
                                                        it.proxyName == finalName &&
                                                        it.proxyIP == ipsCsv &&
                                                        it.proxyPort == form.port
                                                }
                                                if (exists) {
                                                    context.getString(R.string.tv_dns_err_exists)
                                                } else {
                                                    existing.proxyName = finalName
                                                    existing.proxyIP = ipsCsv
                                                    existing.proxyPort = form.port
                                                    if (existing.isSelected && appConfig.getDnsType() == AppConfig.DnsType.DNS_PROXY) {
                                                        appConfig.handleDnsProxyChanges(existing)
                                                    } else {
                                                        dnsProxyDao.update(existing)
                                                    }
                                                    null
                                                }
                                            } else {
                                                persistDnsProxy(context, appConfig, dnsProxyDao, epName, proxyType, form)
                                            }
                                        }
                                        if (err == null) saved = true else saveError = err
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        saveError = e.message ?: context.getString(R.string.tv_dns_err_save_failed)
                                    } finally {
                                        saving = false
                                    }
                                    if (saved) {
                                        navController?.popBackStack()
                                    }
                                }
                            }
                        }
                    },
                )
                SecondaryButton(
                    label = stringResource(R.string.lbl_cancel),
                    onClick = { navController?.popBackStack() },
                )
            }
        }
    }
}

private sealed interface ProxyForm {
    data class Error(val message: String) : ProxyForm
    data class Input(val ips: List<String>, val port: Int) : ProxyForm
}

// Same rules as the phone's DnsProxyListFragment dialog: every entry
// must parse as an IP, the port as an Int, LAN IPs need a local port.
private fun parseProxyForm(context: Context, ip: String, port: String): ProxyForm {
    val ips = ip.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    val invalidIps = ips.filter { raw ->
        val parsed = IPAddressString(raw)
        !parsed.isIPAddress || parsed.isPrefixed
    }
    val portInt = port.trim().toIntOrNull()
    val lanPortInvalid = portInt != null &&
        ips.any { Utilities.isLanIpv4(it) && !Utilities.isValidLocalPort(portInt) }
    return when {
        ips.isEmpty() -> ProxyForm.Error(context.getString(R.string.tv_dns_proxy_err_no_ip))
        invalidIps.isNotEmpty() ->
            ProxyForm.Error(context.getString(R.string.tv_dns_proxy_err_bad_ip_fmt, invalidIps.joinToString(", ")))
        portInt == null -> ProxyForm.Error(context.getString(R.string.tv_dns_proxy_err_port_nan))
        portInt !in 1..65535 -> ProxyForm.Error(context.getString(R.string.tv_dns_proxy_err_port_range))
        lanPortInvalid ->
            ProxyForm.Error(context.getString(R.string.tv_dns_proxy_err_port_lan_fmt, portInt))
        else -> ProxyForm.Input(ips, portInt)
    }
}

private suspend fun persistDnsProxy(
    context: Context,
    appConfig: AppConfig,
    dnsProxyDao: DnsProxyEndpointDAO,
    rawName: String,
    proxyType: String,
    form: ProxyForm.Input,
): String? {
    val finalName = rawName.ifBlank { context.getString(R.string.cd_custom_dns_proxy_name_default) }
    val ipsCsv = form.ips.joinToString(",")
    val exists = dnsProxyDao.getAll().any {
        it.proxyName == finalName && it.proxyIP == ipsCsv && it.proxyPort == form.port
    }
    if (exists) return context.getString(R.string.tv_dns_err_exists)
    val endpoint = DnsProxyEndpoint(
        id = 0,
        proxyName = finalName,
        proxyType = proxyType,
        proxyAppName = "",
        proxyIP = ipsCsv,
        proxyPort = form.port,
        isSelected = false,
        isCustom = true,
        modifiedDataTime = 0L,
        latency = 0,
    )
    val inserted = appConfig.insertDnsproxyEndpoint(endpoint).let { id ->
        if (id > 0) dnsProxyDao.getById(id.toInt()) else null
    } ?: dnsProxyDao.getAll().firstOrNull {
        it.proxyIP == endpoint.proxyIP &&
            it.proxyPort == endpoint.proxyPort &&
            it.proxyName == endpoint.proxyName
    } ?: return context.getString(R.string.tv_dns_err_save_failed)
    inserted.isSelected = true
    appConfig.handleDnsProxyChanges(inserted)
    return null
}
