/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.rules

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.navigation.NavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import com.celzero.bravedns.R
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.material3.Text as M3Text

/**
 * Add a custom domain rule (block or trust) for the current scope —
 * universal (UID_EVERYBODY) or a picked app. Mirrors the phone's
 * add-domain dialog: one text field, Domain/Wildcard choice, inline
 * validation via [DomainRulesManager]. Validation and insert run on
 * Dispatchers.IO (extractHost/isValidDomain can be expensive and the
 * insert touches the Room-backed managers).
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun AddDomainRuleScreen(navController: NavController, uid: Int = Constants.UID_EVERYBODY) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val fieldFocus = remember { FocusRequester() }

    var input by rememberSaveable { mutableStateOf("") }
    var type by rememberSaveable { mutableStateOf(DomainRulesManager.DomainType.DOMAIN) }
    var error by remember { mutableStateOf<String?>(null) }
    var idnNotice by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { runCatching { fieldFocus.requestFocus() } }

    fun updateLiveFeedback(value: String, selectedType: DomainRulesManager.DomainType) {
        when (val feedback = DomainRulesManager.previewDomainInput(value, selectedType)) {
            DomainRulesManager.DomainInputFeedback.None -> {
                error = null
                idnNotice = null
            }
            is DomainRulesManager.DomainInputFeedback.IdnConverted -> {
                error = null
                idnNotice = context.getString(
                    R.string.cd_dialog_idn_converted_hint,
                    feedback.punycodeDomain,
                )
            }
            DomainRulesManager.DomainInputFeedback.InvalidNonAscii -> {
                error = context.getString(R.string.cd_dialog_error_non_ascii)
                idnNotice = null
            }
        }
    }

    // Mirror the phone dialog: input starting with * is a wildcard (*.example.com).
    fun onInputChanged(value: String) {
        input = value
        val nextType = if (value.trim().startsWith("*")) {
            DomainRulesManager.DomainType.WILDCARD
        } else {
            DomainRulesManager.DomainType.DOMAIN
        }
        type = nextType
        updateLiveFeedback(value, nextType)
    }

    fun submit(status: DomainRulesManager.Status) {
        if (saving) return
        saving = true
        error = null
        idnNotice = null
        val raw = input
        val selectedType = type
        scope.launch(Dispatchers.IO) {
            suspend fun fail(msg: String) {
                withContext(Dispatchers.Main) {
                    error = msg
                    idnNotice = null
                    saving = false
                }
            }

            when (val result = DomainRulesManager.validateDomainInput(raw, selectedType)) {
                is DomainRulesManager.DomainValidationResult.Valid -> {
                    DomainRulesManager.addDomainRule(
                        Utilities.removeLeadingAndTrailingDots(result.normalizedDomain),
                        status,
                        selectedType,
                        uid = uid,
                    )
                    withContext(Dispatchers.Main) {
                        saving = false
                        navController.popBackStack()
                    }
                }
                DomainRulesManager.DomainValidationResult.InvalidNonAscii -> {
                    fail(context.getString(R.string.cd_dialog_error_non_ascii))
                }
                DomainRulesManager.DomainValidationResult.InvalidWildcard -> {
                    fail(context.getString(R.string.cd_dialog_error_invalid_wildcard))
                }
                DomainRulesManager.DomainValidationResult.InvalidDomain -> {
                    fail(context.getString(R.string.cd_dialog_error_invalid_domain))
                }
            }
        }
    }

    TvScreenScaffold(
        title = stringResource(R.string.cd_dialog_title),
        subtitle = stringResource(
            if (uid == Constants.UID_EVERYBODY) {
                R.string.tv_rules_add_domain_subtitle_universal
            } else {
                R.string.tv_rules_add_domain_subtitle_app
            },
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
        ) {
            RuleFormField(
                label = stringResource(R.string.lbl_domain),
                value = input,
                onValueChange = ::onInputChanged,
                hint = stringResource(
                    if (type == DomainRulesManager.DomainType.WILDCARD) {
                        R.string.tv_rules_add_domain_hint_wildcard
                    } else {
                        R.string.tv_rules_add_domain_hint_domain
                    },
                ),
                focusRequester = fieldFocus,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            )
            RuleSegmentedChoice(
                label = stringResource(R.string.tv_rules_add_domain_rule_type),
                options = listOf(
                    stringResource(R.string.lbl_domain),
                    stringResource(R.string.lbl_wildcard),
                ),
                selectedIndex = if (type == DomainRulesManager.DomainType.DOMAIN) 0 else 1,
                onSelect = { index ->
                    val nextType = if (index == 0) {
                        DomainRulesManager.DomainType.DOMAIN
                    } else {
                        DomainRulesManager.DomainType.WILDCARD
                    }
                    type = nextType
                    updateLiveFeedback(input, nextType)
                },
            )

            val activeError = error
            val activeNotice = idnNotice
            if (activeError != null) {
                M3Text(
                    text = activeError,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else if (activeNotice != null) {
                M3Text(
                    text = activeNotice,
                    color = TvColors.Warning,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            Spacer(Modifier.height(TvSpacing.RowGap))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap)) {
                RulePrimaryButton(
                    label = stringResource(if (saving) R.string.tv_rules_add_adding else R.string.block),
                    enabled = !saving && input.isNotBlank(),
                    onClick = { submit(DomainRulesManager.Status.BLOCK) },
                )
                RulePrimaryButton(
                    label = stringResource(R.string.ci_trust_rule),
                    enabled = !saving && input.isNotBlank(),
                    onClick = { submit(DomainRulesManager.Status.TRUST) },
                )
                RuleSecondaryButton(
                    label = stringResource(R.string.lbl_cancel),
                    onClick = { navController.popBackStack() },
                )
            }
        }
    }
}
