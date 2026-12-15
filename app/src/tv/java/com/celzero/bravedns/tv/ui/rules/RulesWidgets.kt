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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import com.celzero.bravedns.R
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import androidx.tv.material3.Text
import androidx.compose.material3.Text as M3Text

/**
 * Row captured for the delete-confirmation dialog the rules screen
 * hosts; keeps the row models (and their delete calls) untouched.
 */
internal sealed interface PendingRuleDelete {
    data class DomainRule(val row: DomainRuleRow) : PendingRuleDelete
    data class IpRule(val row: IpRuleRow) : PendingRuleDelete
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun RuleFormField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleSmall,
        )
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = {
                Text(
                    text = hint,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            singleLine = true,
            keyboardOptions = keyboardOptions,
            colors = TvSurfaceStyles.outlinedTextFieldColors(),
            shape = TvShapes.Small,
            modifier = Modifier
                .fillMaxWidth()
                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier),
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun RuleSegmentedChoice(
    label: String,
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleSmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap)) {
            options.forEachIndexed { index, option ->
                val isSelected = index == selectedIndex
                Surface(
                    onClick = { onSelect(index) },
                    shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
                    colors = TvSurfaceStyles.chipColors(selected = isSelected),
                    border = TvSurfaceStyles.chipBorder(selected = isSelected, shape = TvShapes.Small),
                ) {
                    Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(
                            text = option,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun RulePrimaryButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
        colors = if (destructive) {
            TvSurfaceStyles.destructiveButtonColors()
        } else {
            TvSurfaceStyles.primaryButtonColors()
        },
        border = TvSurfaceStyles.primaryButtonBorder(shape = TvShapes.Small),
        modifier = modifier,
    ) {
        Box(modifier = Modifier.padding(horizontal = 28.dp, vertical = 14.dp)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun RuleSecondaryButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
        colors = TvSurfaceStyles.secondaryButtonColors(),
        border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Small),
        modifier = modifier,
    ) {
        Box(modifier = Modifier.padding(horizontal = 28.dp, vertical = 14.dp)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
        }
    }
}

/**
 * Modal delete confirmation for the rules screens: scrim + centered
 * panel, focus parked on the confirm action. Follows the same overlay
 * conventions as the logs app-filter picker.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun RulesConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    neutralLabel: String? = null,
    onNeutral: (() -> Unit)? = null,
    dismissLabel: String? = null,
    confirmDestructive: Boolean = true,
) {
    val confirmFocus = remember { FocusRequester() }
    val dismissFocus = remember { FocusRequester() }
    LaunchedEffect(confirmDestructive) {
        runCatching {
            if (confirmDestructive) dismissFocus.requestFocus() else confirmFocus.requestFocus()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(TvColors.Scrim.copy(alpha = 0.76f))
                .padding(32.dp),
            contentAlignment = Alignment.Center,
        ) {
            androidx.tv.material3.Surface(
                shape = TvShapes.ExtraLarge,
                colors = SurfaceDefaults.colors(
                    containerColor = TvColors.SurfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
                border = TvSurfaceStyles.cardBorder(TvShapes.ExtraLarge),
                modifier = Modifier.fillMaxWidth(0.52f),
            ) {
                Column(
                    modifier = Modifier.padding(28.dp),
                    verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
                ) {
                    Text(text = title, style = MaterialTheme.typography.headlineSmall)
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap)) {
                        RulePrimaryButton(
                            label = confirmLabel,
                            destructive = confirmDestructive,
                            onClick = onConfirm,
                            modifier = Modifier.focusRequester(confirmFocus),
                        )
                        if (neutralLabel != null && onNeutral != null) {
                            RuleSecondaryButton(label = neutralLabel, onClick = onNeutral)
                        }
                        RuleSecondaryButton(
                            label = dismissLabel ?: stringResource(R.string.lbl_cancel),
                            onClick = onDismiss,
                            modifier = Modifier.focusRequester(dismissFocus),
                        )
                    }
                }
            }
        }
    }
}
