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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Constants
import androidx.compose.material3.Text as M3Text
import java.net.URI
import java.util.Locale
import java.util.regex.Pattern

/**
 * Shared form building blocks for the TV DNS add screens
 * (DoH / DoT / DNSCrypt / DNS Proxy / ODoH).
 */
@Composable
internal fun FormField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    hint: String,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        M3Text(
            text = label,
            style = MaterialTheme.typography.titleSmall,
        )
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = { M3Text(hint, style = MaterialTheme.typography.bodyMedium) },
            singleLine = true,
            keyboardOptions = keyboardOptions,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = MaterialTheme.colorScheme.onSurface,
                unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
                cursorColor = MaterialTheme.colorScheme.primary,
                focusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
                unfocusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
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
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        M3Text(
            text = label,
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
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            focusedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            focusedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            pressedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            pressedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
        ),
    ) {
        Box(modifier = Modifier.padding(horizontal = 28.dp, vertical = 14.dp)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun SecondaryButton(label: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            focusedContainerColor = MaterialTheme.colorScheme.primary,
            focusedContentColor = MaterialTheme.colorScheme.onPrimary,
            pressedContainerColor = MaterialTheme.colorScheme.primary,
            pressedContentColor = MaterialTheme.colorScheme.onPrimary,
        ),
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

private val base64StampRegex = Pattern.compile("/1:([A-Za-z0-9+/=]+)(?:[.?#]|$)")
private val base32StampRegex =
    Pattern.compile("(?:^|//)1-([a-z2-7]+)(?:\\.[^/]+)?\\.rethinkdns\\.com")
private val rawBase64StampRegex = Pattern.compile("^1:[A-Za-z0-9+/=]+$")
private val rawBase32StampRegex = Pattern.compile("^1-[a-z2-7]+$")

internal fun extractRdnsStamp(text: String): String? {
    val input = text.trim()
    if (rawBase64StampRegex.matcher(input).matches() ||
        rawBase32StampRegex.matcher(input).matches()
    ) {
        return input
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

    val base64Match = base64StampRegex.matcher(input)
    if (base64Match.find()) {
        return "${Constants.RETHINK_STAMP_VERSION}:${base64Match.group(1)}"
    }

    val base32Match = base32StampRegex.matcher(input)
    if (base32Match.find()) {
        return "${Constants.RETHINK_STAMP_VERSION}-${base32Match.group(1)}"
    }
    return null
}
