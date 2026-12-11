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

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Utilities
import java.net.URI
import java.util.Locale
import java.util.regex.Pattern

/**
 * Shared form building blocks for the TV DNS add screens
 * (DoH / DoT / DNSCrypt / DNS Proxy / ODoH).
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun FormField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    hint: String,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    allowPaste: Boolean = false,
) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleSmall,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        ) {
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
                shape = TvShapes.Medium,
                keyboardOptions = keyboardOptions,
                colors = TvSurfaceStyles.outlinedTextFieldColors(),
                modifier = Modifier.weight(1f),
            )
            if (allowPaste) {
                SecondaryButton(
                    label = stringResource(android.R.string.paste),
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val pasted = cm?.primaryClip
                            ?.takeIf { it.itemCount > 0 }
                            ?.getItemAt(0)
                            ?.coerceToText(context)
                            ?.toString()
                            ?.trim()
                            .orEmpty()
                        if (pasted.isNotEmpty()) {
                            onValueChange(pasted)
                        } else {
                            Utilities.showToastUiCentered(
                                context,
                                context.getString(R.string.tv_clipboard_empty),
                                Toast.LENGTH_SHORT,
                            )
                        }
                    },
                )
            }
        }
    }
}

/**
 * D-pad segmented choice — two or more mutually-exclusive pill chips
 * (e.g. DNSCrypt Server | Relay). The label reads like [FormField]'s
 * so the row slots into the same form stack.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun SegmentedChoice(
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
        Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
            options.forEachIndexed { index, option ->
                TvSelectableChip(
                    label = option,
                    selected = index == selectedIndex,
                    onClick = { onSelect(index) },
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PrimaryButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    com.celzero.bravedns.tv.ui.common.Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = TvSurfaceStyles.primaryButtonColors(),
        border = TvSurfaceStyles.primaryButtonBorder(),
    ) {
        Box(modifier = Modifier.padding(horizontal = 28.dp, vertical = 14.dp)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun SecondaryButton(label: String, onClick: () -> Unit) {
    com.celzero.bravedns.tv.ui.common.Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = TvSurfaceStyles.secondaryButtonColors(),
        border = TvSurfaceStyles.interactiveBorder(),
    ) {
        Box(modifier = Modifier.padding(horizontal = 28.dp, vertical = 14.dp)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
        }
    }
}

/**
 * The phone's `checkUrl` (DohListFragment / ODoHListFragment): https
 * with a host and a path, no query or fragment. Shared so ODoH
 * validates its resolver and optional proxy with the same rule.
 */
internal fun isValidHttpsDnsUrl(url: String): Boolean {
    return try {
        val parsed = java.net.URL(url)
        parsed.protocol == "https" &&
            parsed.host.isNotEmpty() &&
            parsed.path.isNotEmpty() &&
            parsed.query == null &&
            parsed.ref == null
    } catch (e: java.net.MalformedURLException) {
        false
    }
}

private val base64StampRegex = Pattern.compile("/1:([A-Za-z0-9+/=_-]+)(?:\\.|$)")
private val base32SubdomainRegex =
    Pattern.compile("(?:^|//)1-([A-Za-z2-7]+)(?:\\.[^/]+)?\\.rethinkdns\\.com")
private val base32PathRegex = Pattern.compile("/1-([A-Za-z2-7]+)(?:\\.|$)")
private val rawBase64StampRegex = Pattern.compile("^1:[A-Za-z0-9+/=_-]+$")
private val rawBase32StampRegex = Pattern.compile("^1-[A-Za-z2-7]+$")

internal fun extractRdnsStamp(text: String): String? {
    val input = text.trim()
    if (rawBase64StampRegex.matcher(input).matches()) {
        return input
    }
    if (rawBase32StampRegex.matcher(input).matches()) {
        return input.lowercase(Locale.ROOT)
    }

    val uri = runCatching {
        URI(if (input.contains("://")) input else "https://$input")
    }.getOrNull() ?: return null
    val host = uri.host?.lowercase(Locale.ROOT) ?: return null
    if (host != Constants.RETHINKDNS_DOMAIN &&
        !host.endsWith(".${Constants.RETHINKDNS_DOMAIN}")
    ) {
        return null
    }

    val cleanPath = uri.path?.trimEnd('/').orEmpty()
    val base64Match = base64StampRegex.matcher(cleanPath)
    if (base64Match.find()) {
        return "${Constants.RETHINK_STAMP_VERSION}:${base64Match.group(1)}"
    }

    val base32SubMatch = base32SubdomainRegex.matcher(input)
    if (base32SubMatch.find()) {
        return "${Constants.RETHINK_STAMP_VERSION}-${base32SubMatch.group(1)?.lowercase(Locale.ROOT)}"
    }

    val base32PathMatch = base32PathRegex.matcher(cleanPath)
    if (base32PathMatch.find()) {
        return "${Constants.RETHINK_STAMP_VERSION}-${base32PathMatch.group(1)?.lowercase(Locale.ROOT)}"
    }
    return null
}
