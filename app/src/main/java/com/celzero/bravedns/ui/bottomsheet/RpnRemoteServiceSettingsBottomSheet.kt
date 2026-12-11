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

import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.celzero.bravedns.R
import com.celzero.bravedns.databinding.BottomsheetRpnRemoteServiceSettingsBinding
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.net.go.RemoteServiceConfig
import com.celzero.bravedns.net.go.RemoteServicePortPair
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.util.Themes
import com.google.android.material.bottomsheet.BottomSheetBehavior
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

/**
 * Per-server SOCKS5/HTTP port settings for the remote service.
 * Authentication is shared globally via [RpnRemoteServiceAuthBottomSheet].
 * Edits are drafts until Save; dismissing discards them.
 */
class RpnRemoteServiceSettingsBottomSheet : BaseBottomSheetDialogFragment() {

    private var _binding: BottomsheetRpnRemoteServiceSettingsBinding? = null
    private val b
        get() = checkNotNull(_binding) { "Binding accessed outside of view lifecycle" }

    private val persistentState by inject<PersistentState>()

    private val portDrafts =
        linkedMapOf(
            GoVpnAdapter.RemoteServiceType.SOCKS5 to "",
            GoVpnAdapter.RemoteServiceType.HTTP to ""
        )

    private var serverKey: String = RemoteServiceConfig.AUTO_KEY
    private var serverTitle: String = ""
    private var selected: GoVpnAdapter.RemoteServiceType = GoVpnAdapter.RemoteServiceType.SOCKS5

    private var suppressChipCallback = false
    private var isSaving = false

    companion object {
        const val TAG = "RpnRemoteSvcSetBtmSheet"
        const val RESULT_KEY = "rpn_remote_service_settings"
        const val RESULT_SERVER_KEY = "result_server_key"

        private const val ARG_SERVER_KEY = "server_key"
        private const val ARG_SERVER_TITLE = "server_title"
        private const val ARG_TYPE = "type"
        private const val STATE_SERVER_KEY = "state_server_key"
        private const val STATE_SERVER_TITLE = "state_server_title"
        private const val STATE_TYPE = "state_type"
        private const val STATE_PORT_PREFIX = "state_port_"

        fun newInstance(
            serverKey: String = RemoteServiceConfig.AUTO_KEY,
            serverTitle: String = "",
            type: GoVpnAdapter.RemoteServiceType = GoVpnAdapter.RemoteServiceType.SOCKS5
        ): RpnRemoteServiceSettingsBottomSheet {
            return RpnRemoteServiceSettingsBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_SERVER_KEY, RemoteServiceConfig.normalizeServerKey(serverKey))
                    putString(ARG_SERVER_TITLE, serverTitle)
                    putString(ARG_TYPE, type.name)
                }
            }
        }
    }

    private fun isDarkThemeOn(): Boolean =
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES

    override fun getTheme(): Int =
        Themes.getBottomSheetCurrentTheme(isDarkThemeOn(), persistentState.theme)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomsheetRpnRemoteServiceSettingsBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        dialog?.window?.let { window ->
            Themes.applyBottomSheetSystemBarAppearance(window, isDarkThemeOn(), persistentState.theme)
        }

        dialog?.setOnShowListener {
            val sheet = dialog?.findViewById<View>(
                com.google.android.material.R.id.design_bottom_sheet
            ) ?: return@setOnShowListener
            BottomSheetBehavior.from(sheet).state = BottomSheetBehavior.STATE_EXPANDED
        }

        b.rmtssPort.isSaveEnabled = false
        b.rmtssChips.isSaveEnabled = false
        b.rmtssChipSocks5.isSaveEnabled = false
        b.rmtssChipHttp.isSaveEnabled = false

        if (savedInstanceState != null) {
            serverKey = RemoteServiceConfig.normalizeServerKey(savedInstanceState.getString(STATE_SERVER_KEY))
            serverTitle = savedInstanceState.getString(STATE_SERVER_TITLE).orEmpty()
            selected = typeOf(savedInstanceState.getString(STATE_TYPE))
            GoVpnAdapter.RemoteServiceType.entries.forEach { type ->
                portDrafts[type] = savedInstanceState.getString(STATE_PORT_PREFIX + type.name).orEmpty()
            }
        } else {
            serverKey = RemoteServiceConfig.normalizeServerKey(arguments?.getString(ARG_SERVER_KEY))
            serverTitle = arguments?.getString(ARG_SERVER_TITLE).orEmpty()
            selected = typeOf(arguments?.getString(ARG_TYPE))
            GoVpnAdapter.RemoteServiceType.entries.forEach { type ->
                val port = persistentState.getRemoteServicePort(serverKey, type)
                portDrafts[type] = portText(port)
            }
        }

        val resolvedTitle = serverTitle.ifBlank {
            if (RemoteServiceConfig.isAutoServerKey(serverKey)) {
                getString(R.string.server_settings_config_mode_auto)
            } else {
                serverKey
            }
        }
        b.rmtssTitle.text = getString(
            R.string.two_argument_dot,
            resolvedTitle,
            getString(R.string.lbl_listen_port)
        )
        val globalUser = persistentState.getRemoteServiceGlobalUser()
        b.rmtssAuthNote.text = if (globalUser.isNotBlank() && persistentState.hasRemoteServiceGlobalAuth()) {
            getString(
                R.string.two_argument_dot,
                getString(R.string.dc_global_heading),
                getString(R.string.socks5_auth_user, globalUser)
            )
        } else {
            getString(R.string.socks5_auth_none)
        }

        wireListeners()
        syncChips()
        fillForm()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SERVER_KEY, serverKey)
        outState.putString(STATE_SERVER_TITLE, serverTitle)
        outState.putString(STATE_TYPE, selected.name)
        portDrafts.forEach { (type, value) ->
            outState.putString(STATE_PORT_PREFIX + type.name, value)
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private fun typeOf(name: String?): GoVpnAdapter.RemoteServiceType {
        return GoVpnAdapter.RemoteServiceType.entries.firstOrNull { it.name == name }
            ?: GoVpnAdapter.RemoteServiceType.SOCKS5
    }

    private fun portText(port: Int): String =
        if (port == RemoteServiceConfig.AUTO_PORT) "" else port.toString()

    private fun wireListeners() {
        b.rmtssChips.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressChipCallback) return@setOnCheckedStateChangeListener
            val checked = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val type = if (checked == R.id.rmtss_chip_http) {
                GoVpnAdapter.RemoteServiceType.HTTP
            } else {
                GoVpnAdapter.RemoteServiceType.SOCKS5
            }
            onChipClicked(type)
        }
        b.rmtssPort.doAfterTextChanged {
            portDrafts[selected] = it?.toString().orEmpty()
            b.rmtssPortLayout.error = null
        }
        b.rmtssReset.setOnClickListener {
            portDrafts[selected] = ""
            b.rmtssPortLayout.error = null
            fillForm()
        }
        b.rmtssSave.setOnClickListener { onSave() }
    }

    private fun onChipClicked(type: GoVpnAdapter.RemoteServiceType) {
        if (type == selected) return
        if (validatePortSyntax(selected) == null) {
            syncChips()
            return
        }
        switchTo(type)
    }

    private fun switchTo(type: GoVpnAdapter.RemoteServiceType) {
        if (type == selected) return
        selected = type
        syncChips()
        b.rmtssPortLayout.error = null
        fillForm()
    }

    private fun syncChips() {
        suppressChipCallback = true
        val target = if (selected == GoVpnAdapter.RemoteServiceType.SOCKS5) {
            b.rmtssChipSocks5
        } else {
            b.rmtssChipHttp
        }
        target.isChecked = true
        suppressChipCallback = false
    }

    private fun fillForm() {
        b.rmtssPort.setText(portDrafts.getValue(selected))
    }

    private fun onSave() {
        if (isSaving) return
        val activeType = selected
        val otherType = if (activeType == GoVpnAdapter.RemoteServiceType.SOCKS5) {
            GoVpnAdapter.RemoteServiceType.HTTP
        } else {
            GoVpnAdapter.RemoteServiceType.SOCKS5
        }
        val activePort = validatePortSyntax(activeType) ?: return
        val otherPort = validatePortSyntax(otherType) ?: return

        val socksPort = if (activeType == GoVpnAdapter.RemoteServiceType.SOCKS5) activePort else otherPort
        val httpPort = if (activeType == GoVpnAdapter.RemoteServiceType.HTTP) activePort else otherPort

        if (RemoteServiceConfig.hasPortConflict(socksPort, httpPort)) {
            fail(activeType, getString(R.string.rpn_remote_service_error_same_port))
            return
        }

        isSaving = true
        b.rmtssSave.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            val conflictInfo = withContext(Dispatchers.IO) {
                val enabledKeys = RpnProxyManager.getEnabledConfigs()
                    .map { RemoteServiceConfig.normalizeServerKey(it.key) }
                    .toSet()
                val activeServerKeys = enabledKeys + RemoteServiceConfig.AUTO_KEY + serverKey

                val configured = persistentState.getAllRemoteServicePorts()
                    .filterKeys { it in activeServerKeys }
                    .toMutableMap()
                configured[serverKey] = RemoteServicePortPair(socks5Port = socksPort, httpPort = httpPort)

                val runningPorts = linkedMapOf<GoVpnAdapter.RemoteServiceKey, Int>()
                VpnController.getActiveRemoteServices().forEach { (key, pair) ->
                    val bound = pair.second.port.toIntOrNull()
                    if (bound != null && bound in RemoteServiceConfig.MIN_PORT..RemoteServiceConfig.MAX_PORT) {
                        runningPorts[key] = bound
                    }
                }

                for (checkType in listOf(activeType, otherType)) {
                    val candidatePort = if (checkType == GoVpnAdapter.RemoteServiceType.SOCKS5) {
                        socksPort
                    } else {
                        httpPort
                    }
                    val conflict = RemoteServiceConfig.findPortConflict(
                        targetServerKey = serverKey,
                        targetType = checkType,
                        port = candidatePort,
                        configuredPorts = configured,
                        runningPorts = runningPorts
                    )
                    if (conflict != null) {
                        val conflictName = if (RemoteServiceConfig.isAutoServerKey(conflict.serverKey)) {
                            getString(R.string.server_settings_config_mode_auto)
                        } else {
                            RpnProxyManager.getCountryConfigByKey(conflict.serverKey)
                                ?.countryName
                                ?.ifBlank { conflict.serverKey }
                                ?: conflict.serverKey
                        }
                        return@withContext Triple(checkType, conflict, conflictName)
                    }
                }
                null
            }

            if (!isAdded) return@launch
            isSaving = false
            b.rmtssSave.isEnabled = true

            if (conflictInfo != null) {
                val (conflictTab, conflict, conflictName) = conflictInfo
                val typeLabel = getString(
                    if (conflict.type == GoVpnAdapter.RemoteServiceType.SOCKS5) {
                        R.string.lbl_socks5
                    } else {
                        R.string.lbl_http
                    }
                )
                val msg = getString(
                    R.string.two_argument_colon,
                    getString(R.string.settings_http_proxy_error_text2),
                    getString(R.string.two_argument_parenthesis, conflictName, typeLabel)
                )
                fail(conflictTab, msg)
                return@launch
            }

            persistentState.setRemoteServicePorts(serverKey, socksPort, httpPort)
            parentFragmentManager.setFragmentResult(
                RESULT_KEY,
                Bundle().apply { putString(RESULT_SERVER_KEY, serverKey) }
            )
            dismiss()
        }
    }

    private fun validatePortSyntax(type: GoVpnAdapter.RemoteServiceType): Int? {
        val portText = portDrafts.getValue(type).trim()
        val port = RemoteServiceConfig.parsePort(portText)
        if (port == null) {
            val errorRes = if (portText.toIntOrNull() == null) {
                R.string.settings_http_proxy_error_text2
            } else {
                R.string.settings_http_proxy_error_text1
            }
            fail(type, getString(errorRes))
            return null
        }
        return port
    }

    private fun fail(type: GoVpnAdapter.RemoteServiceType, message: String) {
        if (type != selected) switchTo(type)
        b.rmtssPortLayout.error = message
        b.rmtssPort.requestFocus()
    }
}
