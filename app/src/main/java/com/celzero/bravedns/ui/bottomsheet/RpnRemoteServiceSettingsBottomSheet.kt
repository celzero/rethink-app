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
import android.widget.EditText
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.celzero.bravedns.R
import com.celzero.bravedns.databinding.BottomsheetRpnRemoteServiceSettingsBinding
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.net.go.RemoteServiceConfig
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.util.Themes
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.textfield.TextInputLayout
import org.koin.android.ext.android.inject

/**
 * Optional listener settings (port / sign-in) for the remote service.
 * Edits are drafts until Save; dismissing discards them. The result is
 * broadcast on [RESULT_KEY] so the caller can re-render its summary.
 */
class RpnRemoteServiceSettingsBottomSheet : BaseBottomSheetDialogFragment() {

    private var _binding: BottomsheetRpnRemoteServiceSettingsBinding? = null
    private val b
        get() = checkNotNull(_binding) { "Binding accessed outside of view lifecycle" }

    private val persistentState by inject<PersistentState>()

    /** Raw field state; parsed and validated only on Save. */
    private class Draft(
        var portText: String = "",
        var userName: String = "",
        var password: String = "",
        var authRequired: Boolean = false
    )

    private val drafts =
        linkedMapOf(
            GoVpnAdapter.RemoteServiceType.SOCKS5 to Draft(),
            GoVpnAdapter.RemoteServiceType.HTTP to Draft()
        )

    private var selected: GoVpnAdapter.RemoteServiceType = GoVpnAdapter.RemoteServiceType.SOCKS5

    private var suppressChipCallback = false
    private var suppressSwitchCallback = false

    private enum class Field {
        PORT,
        USER,
        PASSWORD
    }

    companion object {
        const val TAG = "RpnRemoteSvcSetBtmSheet"

        const val RESULT_KEY = "rpn_remote_service_settings"

        private const val ARG_TYPE = "type"
        private const val STATE_TYPE = "state_type"
        private const val STATE_DRAFT = "state_draft_"

        fun newInstance(type: GoVpnAdapter.RemoteServiceType): RpnRemoteServiceSettingsBottomSheet {
            return RpnRemoteServiceSettingsBottomSheet().apply {
                arguments = Bundle().apply { putString(ARG_TYPE, type.name) }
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

        // Drafts, not the view hierarchy, own state for both proxy types.
        b.rmtssPort.isSaveEnabled = false
        b.rmtssUser.isSaveEnabled = false
        b.rmtssPassword.isSaveEnabled = false
        b.rmtssAuthSwitch.isSaveEnabled = false
        b.rmtssChips.isSaveEnabled = false
        b.rmtssChipSocks5.isSaveEnabled = false
        b.rmtssChipHttp.isSaveEnabled = false

        if (savedInstanceState != null) {
            selected = typeOf(savedInstanceState.getString(STATE_TYPE))
            drafts.forEach { (type, draft) ->
                draft.portText = savedInstanceState.getString(STATE_DRAFT + type.name + "_port").orEmpty()
                draft.userName = savedInstanceState.getString(STATE_DRAFT + type.name + "_user").orEmpty()
                draft.password = savedInstanceState.getString(STATE_DRAFT + type.name + "_pass").orEmpty()
                draft.authRequired = savedInstanceState.getBoolean(
                    STATE_DRAFT + type.name + "_auth",
                    draft.userName.isNotEmpty() || draft.password.isNotEmpty()
                )
            }
        } else {
            selected = typeOf(arguments?.getString(ARG_TYPE))
            drafts[GoVpnAdapter.RemoteServiceType.SOCKS5] = draftFromPrefs(GoVpnAdapter.RemoteServiceType.SOCKS5)
            drafts[GoVpnAdapter.RemoteServiceType.HTTP] = draftFromPrefs(GoVpnAdapter.RemoteServiceType.HTTP)
        }

        wireListeners()
        syncChips()
        fillForm()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_TYPE, selected.name)
        drafts.forEach { (type, draft) ->
            outState.putString(STATE_DRAFT + type.name + "_port", draft.portText)
            outState.putString(STATE_DRAFT + type.name + "_user", draft.userName)
            outState.putString(STATE_DRAFT + type.name + "_pass", draft.password)
            outState.putBoolean(STATE_DRAFT + type.name + "_auth", draft.authRequired)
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

    private fun draftFromPrefs(type: GoVpnAdapter.RemoteServiceType): Draft {
        val isSocks5 = type == GoVpnAdapter.RemoteServiceType.SOCKS5
        val port = if (isSocks5) persistentState.remoteSvcSocks5Port else persistentState.remoteSvcHttpPort
        val user = if (isSocks5) persistentState.remoteSvcSocks5User else persistentState.remoteSvcHttpUser
        val pass = if (isSocks5) persistentState.remoteSvcSocks5Password else persistentState.remoteSvcHttpPassword
        return Draft(portText(port), user, pass, user.isNotEmpty() || pass.isNotEmpty())
    }

    private fun portText(port: Int): String {
        return if (port == RemoteServiceConfig.AUTO_PORT) "" else port.toString()
    }

    private fun otherOf(type: GoVpnAdapter.RemoteServiceType): GoVpnAdapter.RemoteServiceType {
        return if (type == GoVpnAdapter.RemoteServiceType.SOCKS5) {
            GoVpnAdapter.RemoteServiceType.HTTP
        } else {
            GoVpnAdapter.RemoteServiceType.SOCKS5
        }
    }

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
        b.rmtssAuthRow.setOnClickListener { b.rmtssAuthSwitch.performClick() }
        b.rmtssAuthSwitch.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            drafts.getValue(selected).authRequired = checked
            b.rmtssUserLayout.isVisible = checked
            b.rmtssPasswordLayout.isVisible = checked
            if (!checked) {
                // a half-set pair is rejected on save, so clearing both keeps the draft valid
                drafts.getValue(selected).userName = ""
                drafts.getValue(selected).password = ""
                b.rmtssUser.setText("")
                b.rmtssPassword.setText("")
            }
        }
        b.rmtssPort.doAfterTextChanged {
            drafts.getValue(selected).portText = it?.toString().orEmpty()
            b.rmtssPortLayout.error = null
        }
        b.rmtssUser.doAfterTextChanged {
            drafts.getValue(selected).userName = it?.toString().orEmpty()
            b.rmtssUserLayout.error = null
        }
        b.rmtssPassword.doAfterTextChanged {
            drafts.getValue(selected).password = it?.toString().orEmpty()
            b.rmtssPasswordLayout.error = null
        }
        b.rmtssReset.setOnClickListener { resetShown() }
        b.rmtssSave.setOnClickListener { onSave() }
    }

    private fun onChipClicked(type: GoVpnAdapter.RemoteServiceType) {
        if (type == selected) return
        // leaving a type with invalid input loses the invalid text, so block until fixed
        if (!validateType(selected)) {
            syncChips()
            return
        }
        switchTo(type)
    }

    private fun switchTo(type: GoVpnAdapter.RemoteServiceType) {
        if (type == selected) return
        selected = type
        syncChips()
        clearErrors()
        fillForm()
    }

    private fun syncChips() {
        suppressChipCallback = true
        val target =
            if (selected == GoVpnAdapter.RemoteServiceType.SOCKS5) b.rmtssChipSocks5 else b.rmtssChipHttp
        target.isChecked = true
        suppressChipCallback = false
    }

    private fun fillForm() {
        val draft = drafts.getValue(selected)
        suppressSwitchCallback = true
        b.rmtssPort.setText(draft.portText)
        b.rmtssUser.setText(draft.userName)
        b.rmtssPassword.setText(draft.password)
        b.rmtssAuthSwitch.isChecked = draft.authRequired
        b.rmtssUserLayout.isVisible = draft.authRequired
        b.rmtssPasswordLayout.isVisible = draft.authRequired
        suppressSwitchCallback = false
    }

    private fun resetShown() {
        drafts[selected] = Draft()
        clearErrors()
        fillForm()
    }

    private fun onSave() {
        if (!validateType(selected)) return
        if (!validateType(otherOf(selected))) return
        val socksPort = RemoteServiceConfig.parsePort(
            drafts.getValue(GoVpnAdapter.RemoteServiceType.SOCKS5).portText.trim()
        ) ?: RemoteServiceConfig.AUTO_PORT
        val httpPort = RemoteServiceConfig.parsePort(
            drafts.getValue(GoVpnAdapter.RemoteServiceType.HTTP).portText.trim()
        ) ?: RemoteServiceConfig.AUTO_PORT
        if (RemoteServiceConfig.hasPortConflict(socksPort, httpPort)) {
            fail(selected, R.string.rpn_remote_service_error_same_port, Field.PORT)
            return
        }
        drafts.forEach { (type, draft) ->
            val port = RemoteServiceConfig.parsePort(draft.portText.trim()) ?: RemoteServiceConfig.AUTO_PORT
            val user = draft.userName.trim()
            if (type == GoVpnAdapter.RemoteServiceType.SOCKS5) {
                persistentState.remoteSvcSocks5Port = port
                persistentState.remoteSvcSocks5User = user
                persistentState.remoteSvcSocks5Password = draft.password
            } else {
                persistentState.remoteSvcHttpPort = port
                persistentState.remoteSvcHttpUser = user
                persistentState.remoteSvcHttpPassword = draft.password
            }
        }
        parentFragmentManager.setFragmentResult(RESULT_KEY, Bundle())
        dismiss()
    }

    private fun validateType(type: GoVpnAdapter.RemoteServiceType): Boolean {
        val draft = drafts.getValue(type)
        val portText = draft.portText.trim()
        val port = RemoteServiceConfig.parsePort(portText)
        if (port == null) {
            // a number outside the bindable range reads differently from gibberish
            val error = if (portText.toIntOrNull() == null) {
                R.string.settings_http_proxy_error_text2
            } else {
                R.string.settings_http_proxy_error_text1
            }
            return fail(type, error, Field.PORT)
        }
        val config = RemoteServiceConfig(
            port = port,
            userName = draft.userName.trim(),
            password = draft.password
        )
        if (!config.isAuthValid(draft.authRequired)) {
            // highlight the missing half of the pair
            val missing = if (config.userName.isBlank()) Field.USER else Field.PASSWORD
            return fail(type, R.string.rpn_remote_service_error_credentials, missing)
        }
        return true
    }

    private fun fail(type: GoVpnAdapter.RemoteServiceType, errorRes: Int, field: Field): Boolean {
        if (type != selected) switchTo(type)
        val layout: TextInputLayout = when (field) {
            Field.PORT -> b.rmtssPortLayout
            Field.USER -> b.rmtssUserLayout
            Field.PASSWORD -> b.rmtssPasswordLayout
        }
        val input: EditText = when (field) {
            Field.PORT -> b.rmtssPort
            Field.USER -> b.rmtssUser
            Field.PASSWORD -> b.rmtssPassword
        }
        layout.error = getString(errorRes)
        input.requestFocus()
        return false
    }

    private fun clearErrors() {
        b.rmtssPortLayout.error = null
        b.rmtssUserLayout.error = null
        b.rmtssPasswordLayout.error = null
    }
}
