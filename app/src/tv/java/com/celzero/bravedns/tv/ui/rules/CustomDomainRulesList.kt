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
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import com.celzero.bravedns.R
import com.celzero.bravedns.tv.ui.common.Surface
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.database.CustomDomain
import com.celzero.bravedns.database.CustomDomainDAO
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

internal data class DomainRuleRow(
    val domain: String,
    val uid: Int,
    val ips: String,
    val status: DomainRulesManager.Status,
    val type: DomainRulesManager.DomainType,
    val proxyId: String,
    val proxyCC: String,
    val modifiedTs: Long,
    val deletedTs: Long,
    val version: Long,
) {
    val key: String = "$uid/$domain"
}

@Composable
internal fun CustomDomainRulesList(
    uid: Int,
    query: String,
    appName: String?,
    onDeleteRequest: (DomainRuleRow) -> Unit,
) {
    val dao = koinInject<CustomDomainDAO>()
    val scope = rememberCoroutineScope()

    val rows by produceState(initialValue = emptyList<DomainRuleRow>(), uid, dao) {
        dao.observeDomainsByUID(uid)
            .map { list -> list.map { it.toRow() } }
            .flowOn(Dispatchers.IO)
            .collect { value = it }
    }

    val filtered = remember(rows, query) {
        if (query.isBlank()) rows
        else rows.filter { it.domain.contains(query.trim(), ignoreCase = true) }
    }

    val scopeLabel = if (uid == Constants.UID_EVERYBODY) {
        stringResource(R.string.firewall_act_universal_tab)
    } else {
        appName ?: stringResource(R.string.tv_rules_unknown_app)
    }

    if (filtered.isEmpty()) {
        EmptyRulesState(
            when {
                rows.isEmpty() -> if (uid == Constants.UID_EVERYBODY) {
                    stringResource(R.string.cd_no_rules_text)
                } else {
                    stringResource(R.string.tv_rules_domain_empty_scope_fmt, scopeLabel)
                }
                else -> stringResource(R.string.tv_rules_domain_empty_search_fmt, query)
            },
        )
        return
    }

    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = 24.dp),
    ) {
        items(filtered, key = { it.key }) { row ->
            DomainRuleCard(
                row = row,
                next = nextDomainStatus(row.status),
                onSelect = {
                    scope.launch(Dispatchers.IO) {
                        applyDomainStatus(row, nextDomainStatus(row.status))
                    }
                },
                onDelete = { onDeleteRequest(row) },
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun DomainRuleCard(
    row: DomainRuleRow,
    next: DomainRulesManager.Status,
    onSelect: () -> Unit,
    onDelete: () -> Unit,
) {
    androidx.tv.material3.Surface(
        shape = TvShapes.Medium,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Medium),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = row.domain,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DomainStatusPill(row.status)
                    RuleTag(label = domainTypeLabel(row))
                }
            }
            Spacer(Modifier.width(TvSpacing.GroupGap))
            Row(
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    onClick = onSelect,
                    shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
                    colors = TvSurfaceStyles.rowColors(
                        container = TvColors.SurfaceContainerHigh,
                        content = TvColors.OnSurface,
                    ),
                    border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Small),
                ) {
                    Text(
                        text = stringResource(
                            R.string.tv_rules_set_status_fmt,
                            stringResource(statusLabelRes(next)),
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                }
                DeleteRuleButton(onDelete = onDelete)
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun DeleteRuleButton(onDelete: () -> Unit) {
    Surface(
        onClick = onDelete,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
        colors = TvSurfaceStyles.destructiveButtonColors(),
        border = TvSurfaceStyles.primaryButtonBorder(shape = TvShapes.Small),
    ) {
        Text(
            text = stringResource(R.string.lbl_delete),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}

@Composable
internal fun EmptyRulesState(text: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 32.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Text(
            text = text,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

@Composable
private fun DomainStatusPill(status: DomainRulesManager.Status) {
    val (label, container, content) = when (status) {
        DomainRulesManager.Status.NONE -> Triple(
            stringResource(R.string.settings_notification_desc3),
            TvColors.SurfaceContainerHighest,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
        DomainRulesManager.Status.BLOCK -> Triple(
            stringResource(R.string.block),
            TvColors.ErrorContainer,
            TvColors.OnErrorContainer,
        )
        DomainRulesManager.Status.TRUST -> Triple(
            stringResource(R.string.ci_trust_rule),
            TvColors.SuccessContainer,
            TvColors.OnSuccessContainer,
        )
    }
    Box(
        modifier = Modifier
            .background(container, TvShapes.ExtraSmall)
            .border(1.dp, content.copy(alpha = 0.24f), TvShapes.ExtraSmall)
            .padding(horizontal = 10.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            color = content,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
        )
    }
}

@Composable
internal fun RuleTag(label: String) {
    Box(
        modifier = Modifier
            .background(TvColors.SurfaceContainerHighest, TvShapes.ExtraSmall)
            .border(1.dp, TvColors.BorderVariant, TvShapes.ExtraSmall)
            .padding(horizontal = 9.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            color = TvColors.OnSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
        )
    }
}

internal fun CustomDomain.toRow() = DomainRuleRow(
    domain = domain,
    uid = uid,
    ips = ips,
    status = DomainRulesManager.Status.getStatus(status),
    type = DomainRulesManager.DomainType.getType(type),
    proxyId = proxyId,
    proxyCC = proxyCC,
    modifiedTs = modifiedTs,
    deletedTs = deletedTs,
    version = version,
)

internal fun DomainRuleRow.toEntity(): CustomDomain = CustomDomain(
    domain,
    uid,
    ips,
    type.id,
    status.id,
    proxyId,
    proxyCC,
    modifiedTs,
    deletedTs,
    version,
)

internal suspend fun applyDomainStatus(row: DomainRuleRow, next: DomainRulesManager.Status) {
    val customDomain = row.toEntity()
    when (next) {
        DomainRulesManager.Status.NONE -> DomainRulesManager.noRule(customDomain)
        DomainRulesManager.Status.BLOCK -> DomainRulesManager.block(customDomain)
        DomainRulesManager.Status.TRUST -> DomainRulesManager.trust(customDomain)
    }
}

internal fun nextDomainStatus(status: DomainRulesManager.Status): DomainRulesManager.Status = when (status) {
    DomainRulesManager.Status.NONE -> DomainRulesManager.Status.BLOCK
    DomainRulesManager.Status.BLOCK -> DomainRulesManager.Status.TRUST
    DomainRulesManager.Status.TRUST -> DomainRulesManager.Status.NONE
}

@androidx.annotation.StringRes
private fun statusLabelRes(status: DomainRulesManager.Status): Int = when (status) {
    DomainRulesManager.Status.NONE -> R.string.settings_notification_desc3
    DomainRulesManager.Status.BLOCK -> R.string.block
    DomainRulesManager.Status.TRUST -> R.string.ci_trust_rule
}

@Composable
private fun domainTypeLabel(row: DomainRuleRow): String = when (row.type) {
    DomainRulesManager.DomainType.DOMAIN -> stringResource(R.string.lbl_domain)
    DomainRulesManager.DomainType.WILDCARD -> {
        val value = row.domain.removePrefix("*.").removePrefix(".")
        stringResource(
            if (value.isNotBlank() && !value.contains('.')) {
                R.string.tv_rules_type_tld
            } else {
                R.string.lbl_wildcard
            },
        )
    }
}
