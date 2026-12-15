/* Copyright 2026 RethinkDNS and its authors. Licensed under Apache-2.0. */
package com.celzero.bravedns.ui.compose.rpn

import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import com.celzero.bravedns.net.go.GoVpnAdapter.RemoteServiceType
import com.celzero.bravedns.ui.bottomsheet.RpnRemoteServiceBottomSheet.Mode
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.celzero.bravedns.R
import com.celzero.bravedns.ui.compose.themeColor

/** View-lifecycle-owned presentation; controller retains all service and clipboard operations. */
internal class RemoteServiceState {
    var busy by mutableStateOf(false)
    var mode by mutableStateOf(Mode.SOCKS5)
    var onMode: (Mode) -> Unit = {}
    val endpoints = RemoteServiceType.entries.associateWith { Endpoint() }
    val rmtStartStop = RpnControlState().apply { visibility = View.GONE }
    val rmtNoTunnel = RpnControlState().apply { visibility = View.GONE }

    class Endpoint {
        val rmtCopy = RpnControlState()
        val rmtAddrCard = RpnControlState().apply { visibility = View.GONE }
        val rmtAddr = RpnControlState()
        var status by mutableStateOf("")
    }
}

@Composable
internal fun RemoteServiceContent(state: RemoteServiceState) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 18.dp)) {
        Box(Modifier.align(Alignment.CenterHorizontally).padding(top = 12.dp, bottom = 10.dp)
            .size(40.dp, 4.dp).alpha(.5f).background(themeColor(R.attr.border)))
        Text(stringResource(R.string.rpn_remote_service_title), Modifier.padding(horizontal = 24.dp),
            color = themeColor(R.attr.primaryTextColor), fontSize = 16.sp, fontWeight = FontWeight.Medium)
        Text(stringResource(R.string.rpn_remote_service_subtitle), Modifier.padding(horizontal = 24.dp).padding(top = 6.dp).alpha(.8f),
            color = themeColor(R.attr.primaryLightColorText), fontSize = 13.sp)
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Mode.entries.forEach { mode ->
                val label = when (mode) {
                    Mode.SOCKS5 -> R.string.rpn_remote_service_mode_socks5
                    Mode.HTTP -> R.string.rpn_remote_service_mode_http
                    Mode.BOTH -> R.string.rpn_remote_service_mode_both
                }
                FilterChip(selected = mode == state.mode, enabled = !state.busy && !state.rmtNoTunnel.isVisible,
                    onClick = { state.onMode(mode) }, label = { Text(stringResource(label)) })
            }
        }
        Text(stringResource(state.mode.captionRes), Modifier.padding(horizontal = 24.dp))
        state.endpoints.forEach { (type, endpoint) ->
            if (!endpoint.rmtAddrCard.isVisible) return@forEach
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 14.dp), shape = RoundedCornerShape(14.dp)) {
                Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${type.name} · ${endpoint.status}", Modifier.alpha(.7f),
                            color = themeColor(R.attr.primaryLightColorText), fontSize = 10.sp, letterSpacing = .8.sp)
                        SelectionContainer {
                            Text(endpoint.rmtAddr.text.toString(), Modifier.padding(top = 4.dp).testTag("remote_service_address"),
                                color = themeColor(R.attr.primaryTextColor), fontSize = 16.sp,
                                fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                        }
                    }
                    IconButton(enabled = endpoint.rmtCopy.isEnabled, onClick = { endpoint.rmtCopy.performClick() }, modifier = Modifier.testTag("remote_service_copy")) {
                        Icon(painterResource(R.drawable.ic_copy), stringResource(android.R.string.copy), tint = themeColor(R.attr.primaryLightColorText))
                    }
                }
            }
        }
        if (state.rmtNoTunnel.isVisible) {
            Text(stringResource(R.string.rpn_remote_service_no_tunnel), Modifier.padding(horizontal = 24.dp).padding(top = 14.dp).alpha(.8f),
                color = themeColor(R.attr.primaryTextColor), fontSize = 14.sp)
        }
        if (state.rmtStartStop.isVisible) {
            Button(onClick = { state.rmtStartStop.performClick() }, enabled = !state.busy && state.rmtStartStop.isEnabled,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 16.dp).testTag("remote_service_start_stop"),
                shape = RoundedCornerShape(14.dp), colors = ButtonDefaults.buttonColors(containerColor = themeColor(R.attr.accentGood))) {
                Text(state.rmtStartStop.text.toString())
            }
        }
    }
}
