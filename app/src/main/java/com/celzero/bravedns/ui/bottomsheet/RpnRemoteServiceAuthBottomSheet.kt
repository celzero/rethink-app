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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.celzero.bravedns.R
import com.celzero.bravedns.databinding.BottomsheetRpnRemoteServiceAuthBinding
import com.celzero.bravedns.net.go.RemoteServiceConfig
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.util.Themes
import com.google.android.material.bottomsheet.BottomSheetBehavior
import org.koin.android.ext.android.inject

/**
 * Shared global sign-in settings (username & password) applied across all remote
 * service servers and protocols. Edits are drafts until Save; dismissing discards them.
 */
class RpnRemoteServiceAuthBottomSheet : BaseBottomSheetDialogFragment() {

    private var _binding: BottomsheetRpnRemoteServiceAuthBinding? = null
    private val b
        get() = checkNotNull(_binding) { "Binding accessed outside of view lifecycle" }

    private val persistentState by inject<PersistentState>()

    private var authRequired: Boolean = false
    private var userName: String = ""
    private var password: String = ""
    private var suppressSwitchCallback = false

    companion object {
        const val TAG = "RpnRemoteSvcAuthBtmSheet"
        const val RESULT_KEY = "rpn_remote_service_auth"

        private const val STATE_AUTH = "state_auth_required"
        private const val STATE_USER = "state_auth_user"
        private const val STATE_PASS = "state_auth_pass"

        fun newInstance(): RpnRemoteServiceAuthBottomSheet = RpnRemoteServiceAuthBottomSheet()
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
        _binding = BottomsheetRpnRemoteServiceAuthBinding.inflate(inflater, container, false)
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

        val baseBottomPadding = view.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(
                v.paddingLeft,
                v.paddingTop,
                v.paddingRight,
                baseBottomPadding + maxOf(bars.bottom, ime.bottom)
            )
            insets
        }
        ViewCompat.requestApplyInsets(view)

        b.rmtsaAuthSwitch.isSaveEnabled = false
        b.rmtsaUser.isSaveEnabled = false
        b.rmtsaPassword.isSaveEnabled = false

        if (savedInstanceState != null) {
            userName = savedInstanceState.getString(STATE_USER).orEmpty()
            password = savedInstanceState.getString(STATE_PASS).orEmpty()
            authRequired = savedInstanceState.getBoolean(
                STATE_AUTH,
                userName.isNotEmpty() || password.isNotEmpty()
            )
        } else {
            userName = persistentState.getRemoteServiceGlobalUser()
            password = persistentState.getRemoteServiceGlobalPassword()
            authRequired = persistentState.hasRemoteServiceGlobalAuth()
        }

        wireListeners()
        fillForm()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_AUTH, authRequired)
        outState.putString(STATE_USER, userName)
        outState.putString(STATE_PASS, password)
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private fun wireListeners() {
        b.rmtsaAuthRow.setOnClickListener { b.rmtsaAuthSwitch.performClick() }
        b.rmtsaAuthSwitch.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            authRequired = checked
            b.rmtsaUserLayout.isVisible = checked
            b.rmtsaPasswordLayout.isVisible = checked
            clearErrors()
            if (!checked) {
                userName = ""
                password = ""
                b.rmtsaUser.setText("")
                b.rmtsaPassword.setText("")
            }
        }
        b.rmtsaUser.doAfterTextChanged {
            userName = it?.toString().orEmpty()
            b.rmtsaUserLayout.error = null
        }
        b.rmtsaPassword.doAfterTextChanged {
            password = it?.toString().orEmpty()
            b.rmtsaPasswordLayout.error = null
        }
        b.rmtsaReset.setOnClickListener {
            authRequired = false
            userName = ""
            password = ""
            clearErrors()
            fillForm()
        }
        b.rmtsaSave.setOnClickListener { onSave() }
    }

    private fun fillForm() {
        suppressSwitchCallback = true
        b.rmtsaAuthSwitch.isChecked = authRequired
        b.rmtsaUser.setText(userName)
        b.rmtsaPassword.setText(password)
        b.rmtsaUserLayout.isVisible = authRequired
        b.rmtsaPasswordLayout.isVisible = authRequired
        suppressSwitchCallback = false
    }

    private fun onSave() {
        val trimmedUser = userName.trim()
        val cfg = RemoteServiceConfig(
            port = RemoteServiceConfig.AUTO_PORT,
            userName = if (authRequired) trimmedUser else "",
            password = if (authRequired) password else ""
        )
        if (!cfg.isAuthValid(authRequired)) {
            if (trimmedUser.isBlank()) {
                b.rmtsaUserLayout.error = getString(R.string.rpn_remote_service_error_credentials)
                b.rmtsaUser.requestFocus()
            } else {
                b.rmtsaPasswordLayout.error = getString(R.string.rpn_remote_service_error_credentials)
                b.rmtsaPassword.requestFocus()
            }
            return
        }
        if (authRequired) {
            persistentState.setRemoteServiceGlobalAuth(trimmedUser, password)
        } else {
            persistentState.setRemoteServiceGlobalAuth("", "")
        }
        parentFragmentManager.setFragmentResult(RESULT_KEY, Bundle())
        dismiss()
    }

    private fun clearErrors() {
        b.rmtsaUserLayout.error = null
        b.rmtsaPasswordLayout.error = null
    }
}
