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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing

/**
 * Dialog with a free-form content slot: the TV equivalent of the phone
 * bottom sheets that host toggles, chips or text fields (plain alerts
 * use [com.celzero.bravedns.tv.ui.rpn.TvMessageDialog] on billed builds
 * or [RulesConfirmDialog] here). Focus lands on the first focusable in
 * [content]; the action row is rendered below it.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvSheetDialog(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    confirmLabel: String? = null,
    onConfirm: (() -> Unit)? = null,
    dismissLabel: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        androidx.tv.material3.Surface(
            shape = TvShapes.Medium,
            colors = SurfaceDefaults.colors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
            border = com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles.cardBorder(TvShapes.Medium),
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 48.dp),
        ) {
            Column(
                modifier = Modifier
                    .padding(28.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
            ) {
                Text(text = title, style = MaterialTheme.typography.titleLarge)
                content()
                if (onConfirm != null && confirmLabel != null || dismissLabel != null) {
                    Spacer(Modifier.height(4.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (onConfirm != null && confirmLabel != null) {
                            TvButton(text = confirmLabel, onClick = onConfirm)
                        }
                        if (dismissLabel != null) {
                            TvButton(
                                text = dismissLabel,
                                onClick = onDismiss,
                                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}
